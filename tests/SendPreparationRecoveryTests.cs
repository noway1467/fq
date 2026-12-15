using System;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;
using FeiqLight;

internal static partial class SendPreparationRecoveryTests
{
    private static string output;
    private static readonly ConcurrentQueue<Exception> uiErrors = new ConcurrentQueue<Exception>();
    private static void Check(bool value, string reason) { if (!value) throw new Exception(reason); }
    private static void Pump(Func<bool> done, string reason)
    {
        var elapsed = Stopwatch.StartNew();
        while (!done() && elapsed.ElapsedMilliseconds < 15000) { Application.DoEvents(); Thread.Sleep(10); }
        Check(done(), reason);
    }
    private static object Field(object target, string name)
    {
        return target.GetType().GetField(name, BindingFlags.Instance | BindingFlags.NonPublic).GetValue(target);
    }
    private static void Reset(LanService node)
    {
        typeof(LanService).GetMethod("ResetNetwork", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(node, null);
        Application.DoEvents();
    }
    private static BubbleHistory.Preparation[] Preparations(ChatForm chat)
    {
        return (BubbleHistory.Preparation[])Field(Field(chat, "history"), "preparations");
    }
    private sealed class Fixture : IDisposable
    {
        internal readonly LanService Local, Remote;
        internal readonly MainForm Main;
        internal readonly LocalStore Store;
        internal readonly Peer Target;
        internal readonly string Source;
        internal readonly ConcurrentQueue<IncomingMessage> Inbox = new ConcurrentQueue<IncomingMessage>();
        internal ChatForm Chat { get { return Main.ActiveChat; } }

        internal Fixture(string root)
        {
            Store = new LocalStore(root);
            Source = Path.Combine(root, "待发送 中文 English 长文件名.txt");
            File.WriteAllText(Source, "切网后继续发给同一个联系人 😀");
            Local = new LanService(new AppSettings { DeviceId = new string('1', 32), AutoRetryTransfers = true,
                AutoReceiveFiles = false, Notifications = false, CloseToTray = false },
                FeiqLight.Tests.LoopbackPorts.Chat(), true, "local");
            Remote = new LanService(new AppSettings { DeviceId = new string('2', 32), Nickname = "同一联系人 English",
                AutoReceiveFiles = false, Notifications = false }, FeiqLight.Tests.LoopbackPorts.Chat(), true, "remote");
            Local.ConfigureSecurity(Path.Combine(root, "a"), (name, code) => true);
            Remote.ConfigureSecurity(Path.Combine(root, "b"), (name, code) => true);
            Target = new Peer { DeviceId = Remote.Settings.DeviceId, Fingerprint = Remote.Security.Fingerprint,
                Login = "remote", Nickname = "同一联系人 English",
                Endpoint = new IPEndPoint(IPAddress.Loopback, FeiqLight.Tests.LoopbackPorts.Chat()) };
            Local.Security.EnsureTrusted(Target.DeviceId, Target.Fingerprint, Target.Nickname);
            Remote.Security.EnsureTrusted(Local.Settings.DeviceId, Local.Security.Fingerprint, "本机");
            Remote.MessageReceived += Inbox.Enqueue;
            Local.Start();
            Main = new MainForm(Local, Store);
            Main.ShowInTaskbar = false;
            Main.Show();
            Main.NetworkStarted();
            Main.OpenChat(Target);
        }

        internal void Send() { Check(Chat.ForwardContent("配文", new[] { Source }), "文件没有进入准备队列"); }
        internal void Online()
        {
            Remote.Start();
            Local.Probe(new IPEndPoint(IPAddress.Loopback, Remote.Port));
            Pump(() => Local.Peers.Any(p => p.DeviceId == Remote.Settings.DeviceId && p.Online), "联系人没有上线");
            Main.TriggerAutoRetry();
        }
        public void Dispose()
        {
            Main.ExitApplication();
            Main.Dispose();
            Local.Dispose();
            Remote.Dispose();
        }
    }

    private static void IncomingCommit(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "incoming")))
        {
            f.Remote.HeartbeatRetry = TimeSpan.FromMilliseconds(200);
            f.Online();
            var recipient = new Peer { DeviceId = f.Local.Settings.DeviceId, Fingerprint = f.Local.Security.Fingerprint,
                Login = "local", Endpoint = new IPEndPoint(IPAddress.Loopback, f.Local.Port) };
            string history = (string)typeof(LocalStore).GetMethod("HistoryPath", BindingFlags.Instance | BindingFlags.NonPublic)
                .Invoke(f.Store, new object[] { f.Target.Id });
            ChatRecord sent;
            File.WriteAllBytes(history, new byte[0]);
            using (new FileStream(history, FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                sent = f.Remote.SendMessage(recipient, "保存后才确认", new string[0]);
                Pump(() => sent.CanRetryManually || sent.State == "已送达", "等待接收历史写入失败超时");
                Check(sent.State != "已送达" && f.Store.History(f.Target.Id, 10).Count == 0, "历史未保存就确认送达");
            }
            using (var acknowledged = new ManualResetEventSlim())
            {
                f.Remote.DeliveryChanged += row => { if (row.Packet == sent.Packet && row.State == "已送达") acknowledged.Set(); };
                f.Remote.RetryMessage(recipient, sent);
                Check(acknowledged.Wait(10000), "界面忙时原号未送达");
                // 用户在显示回调前返回最新历史，此时磁盘上已有本条消息。
                f.Chat.RefreshHistory();
                Application.DoEvents();
                var visible = ((BubbleHistory)Field(f.Chat, "history")).Records;
                Check(visible.Count(row => row.Packet == sent.Packet && !row.Outgoing) == 1, "重载历史后出现重复气泡");
            }
            ChatRecord saved = new LocalStore(f.Store.Root).History(f.Target.Id, 10).Single();
            Check(saved.Packet == sent.Packet && saved.Text == sent.Text, "原号或历史正文不一致");
        }
    }

    private static void IncomingCancellationCommit(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "incoming-cancel")))
        {
            f.Remote.Start();
            var target = new Peer { DeviceId = f.Local.Settings.DeviceId, Fingerprint = f.Local.Security.Fingerprint,
                Login = "local", Endpoint = new IPEndPoint(IPAddress.Loopback, f.Local.Port) };
            const long packet = 814;
            string key = f.Target.Id + ":" + packet + ":0";
            var record = new ChatRecord { PeerId = f.Target.Id, Packet = packet, Text = "原配文", State = "已收到",
                Time = DateTime.Now, Transfers = new[] {
                    new FileTransferState { Id = 0, Name = "pending.txt", Status = "待接收 · 点击接收" },
                    new FileTransferState { Id = 1, Name = "saved.txt", Status = "已保存", LocalPath = f.Source, Percent = 100 }
                } };
            f.Store.AppendIncoming(record);
            f.Main.TrackTransfer(record);
            f.Local.Settings.ReceiveFolder = Path.Combine(f.Store.Root, "incoming");
            Directory.CreateDirectory(f.Local.Settings.ReceiveFolder);
            var item = new Attachment { Name = "pending.txt", Id = 0 };
            string partial = LanService.PartialPath(f.Target, packet, item,
                Path.Combine(f.Local.Settings.ReceiveFolder, item.Name));
            File.WriteAllBytes(partial, new byte[] { 4, 2 });
            MethodInfo send = typeof(LanService).GetMethod("SendReleaseFiles", BindingFlags.Instance | BindingFlags.NonPublic);
            Action<long> deliver = number => send.Invoke(f.Remote, new object[] { target, "cancel:" + number + ":0" });
            f.Store.SaveIncomingCancellations(new string[0]);
            Check(!f.Local.Peers.Any(p => p.DeviceId == f.Remote.Settings.DeviceId), "冷启动夹具提前发现了发送方");
            deliver(packet - 1);
            string early = f.Target.Id + ":" + (packet - 1) + ":0";
            bool coldSaved = new LocalStore(f.Store.Root).IncomingCancellations().Contains(early);
            f.Local.Probe(new IPEndPoint(IPAddress.Loopback, f.Remote.Port));
            Pump(() => f.Local.Peers.Any(p => p.DeviceId == f.Remote.Settings.DeviceId && p.Online), "已配对联系人未就绪");
            bool acknowledged = true;
            using (File.Open(Path.Combine(f.Store.Root, "incoming-cancellations.json"), FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                try { deliver(packet); }
                catch (TargetInvocationException e) { if (!(e.InnerException is IOException)) throw; acknowledged = false; }
                Console.WriteLine("OBSERVED 首轮发现前保存=" + coldSaved + " 已知联系人写失败时确认=" + acknowledged);
                Check(!acknowledged, "取消记录无法写入时，接收方仍返回了成功回执");
                Application.DoEvents();
                Check(!f.Store.IncomingOfferCanceled(f.Target.Id, packet, 0), "写入失败污染了内存取消键");
                Check(File.ReadAllBytes(partial).SequenceEqual(new byte[] { 4, 2 }), "失败通知提前清理了断点");
                Check(new LocalStore(f.Store.Root).IncomingAttachments(f.Target.Id, packet).Single().Transfers[0].Status
                    == "待接收 · 点击接收", "写入失败改写了磁盘任务");
                Check(f.Main.TransferRecords.Single(row => row.Packet == packet).Transfers[0].Status == "待接收 · 点击接收",
                    "写入失败提前更新了界面任务");
            }
            Check(coldSaved, "冷启动收到成功回执但未保存早到取消");
            deliver(packet);
            deliver(packet);
            var reopened = new LocalStore(f.Store.Root);
            Check(reopened.IncomingCancellations().SequenceEqual(new[] { early, key }), "重投确认后取消记录缺失或重复");
            ChatRecord saved = reopened.History(f.Target.Id, 10).Single();
            Check(saved.Transfers[0].Status == "对方已取消发送" && saved.Transfers[1].Status == "已保存"
                && saved.Transfers[1].LocalPath == f.Source && saved.Text == "原配文", "重开后取消状态或同批已保存文件不正确");
            Application.DoEvents();
            var shown = f.Main.TransferRecords.Single(row => row.Packet == packet);
            Check(!File.Exists(partial), "取消提交成功后未清理断点");
            Check(shown.Transfers[0].Status == "对方已取消发送" && shown.Transfers[1].Status == "已保存", "任务列表仍显示旧邀请");
            reopened.CommitIncomingCancellation(f.Target.Id, packet, null);
            string mixed = "已接收 1 / 2 · 对方已取消发送 1";
            Check(reopened.AttachmentHistory(f.Target.Id).Single().State == mixed, "整批取消覆盖了混合状态");
            Check(reopened.ReadArchive(f.Target.Id, "", 0, null, CancellationToken.None,
                row => row.State == mixed).Records.Single().State == mixed, "归档筛选和任务列表不一致");
            var full = new[] { key }.Concat(Enumerable.Range(1, 2047).Select(i => "fixture:" + i)).ToArray();
            reopened.SaveIncomingCancellations(full);
            string history = (string)typeof(LocalStore).GetMethod("HistoryPath", BindingFlags.Instance | BindingFlags.NonPublic)
                .Invoke(reopened, new object[] { f.Target.Id });
            using (File.Open(history, FileMode.Open, FileAccess.Read, FileShare.None))
            {
                try { reopened.CommitIncomingCancellation(f.Target.Id, packet + 1, null); }
                catch (IOException) { }
                Check(reopened.IncomingCancellations().SequenceEqual(full), "历史不可写时仍淘汰旧键或发布新键");
            }
            reopened.CommitIncomingCancellation(f.Target.Id, packet + 1, null);
            var evicted = new LocalStore(f.Store.Root);
            Check(!evicted.IncomingCancellations().Contains(key) && evicted.AttachmentHistory(f.Target.Id).Single().State == mixed,
                "取消键淘汰后旧邀请复活");
        }
    }

    private static void ReverseAtCapacity(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "reverse-capacity")))
        {
            var flags = BindingFlags.Instance | BindingFlags.NonPublic;
            var register = typeof(LanService).GetMethod("RegisterConnection", flags);
            var accept = typeof(LanService).GetMethod("AcceptReverse", flags);
            var kind = register.GetParameters()[1].ParameterType;
            var requests = (System.Collections.IDictionary)Field(f.Local, "reverseRequests");
            f.Local.PeerConnector = (direct, address) => {
                lock (Field(f.Local, "gate"))
                {
                    f.Local.ReleaseConnection(direct);
                    for (int i = 0; i < 12; i++)
                        Check((bool)register.Invoke(f.Local, new object[] {
                            new System.Net.Sockets.TcpClient(), Enum.Parse(kind, "Tool"), true }), "工具夹具未占满");
                    using (var incoming = new System.Net.Sockets.TcpClient())
                    {
                        register.Invoke(f.Local, new object[] { incoming, Enum.Parse(kind, "Control"), false });
                        string ticket = requests.Keys.Cast<string>().Single();
                        using (var bytes = new MemoryStream(System.Text.Encoding.ASCII.GetBytes(ticket)))
                            Check(!(bool)accept.Invoke(f.Local, new object[] { incoming, bytes }), "超额回连被接纳");
                        f.Local.ReleaseConnection(incoming);
                    }
                }
                throw new IOException("直连已结束");
            };
            var elapsed = Stopwatch.StartNew();
            try { using (f.Local.ConnectPeer(f.Target, f.Target.Endpoint.Port)) { } }
            catch (IOException error)
            {
                Check(error.Message.Contains("额度") && elapsed.ElapsedMilliseconds < 2000, "回连满额迟报或误报：" + error.Message);
                Check(requests.Count == 0 && (int)Field(f.Local, "toolActive") == 12, "票据或工具槽错误");
                return;
            }
            throw new Exception("额度满时没有返回错误");
        }
    }

    private static void Recovery(string root)
    {
        foreach (bool dark in new[] { false, true })
        {
            Theme.Configure(dark, "blue");
            using (var f = new Fixture(Path.Combine(root, "resume-" + dark)))
            {
                f.Send();
                Check(Preparations(f.Chat).Single().Status == "等待上线自动发送", "离线等待文案不准确");
                Check(f.Store.History(f.Target.Id, 10).Count == 0, "准备阶段误写历史");
                var retryTimer = (System.Windows.Forms.Timer)Field(f.Chat, "preparationRetryTimer");
                Check(retryTimer == null || !retryTimer.Enabled, "离线准备仍安排定时唤醒");
                Check(!((System.Windows.Forms.Timer)Field(f.Main, "autoRetryTimer")).Enabled,
                    "离线准备触发了历史扫描定时器");
                f.Chat.Width = 400;
                Application.DoEvents();
                using (var image = new Bitmap(f.Main.Width, f.Main.Height))
                {
                    f.Main.DrawToBitmap(image, new Rectangle(Point.Empty, image.Size));
                    image.Save(Path.Combine(output, "waiting-" + (dark ? "dark" : "light") + ".png"));
                }
                Reset(f.Local);
                Check(f.Chat.HasPreparingSends, "切网丢失准备任务");
                f.Online();
                Pump(() => f.Inbox.Count == 1 && !f.Chat.HasPreparingSends, "上线后未自动恢复");
                IncomingMessage received;
                Check(f.Inbox.TryDequeue(out received), "文件邀请缺失");
                var download = f.Remote.ReceiveFileAsync(received.Peer, received.Record.Packet,
                    received.Files.Single(), Path.Combine(f.Store.Root, "received.txt"), null, CancellationToken.None);
                Pump(() => download.IsCompleted, "实际文件下载未结束");
                Check(File.ReadAllBytes(download.Result).SequenceEqual(File.ReadAllBytes(f.Source)), "文件内容不一致");
                f.Main.TriggerAutoRetry();
                Application.DoEvents();
                Check(f.Inbox.IsEmpty, "恢复重复发送");
            }
        }
    }

    private static void Cancel(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "cancel")))
        {
            f.Send();
            Preparations(f.Chat).Single().Cancel();
            Check(!f.Chat.HasPreparingSends && File.Exists(f.Source), "取消未结束任务或删除原文件");
            Reset(f.Local);
            f.Online();
            Application.DoEvents();
            Check(f.Inbox.IsEmpty, "取消任务切网后复活");
        }
    }

    private static void CancelHead(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "cancel-head")))
        {
            f.Send();
            f.Send();
            var queue = (System.Collections.IEnumerable)Field(f.Chat, "sendQueue");
            object first = queue.Cast<object>().First();
            var active = typeof(ChatForm).GetField("activeSend", BindingFlags.Instance | BindingFlags.NonPublic);
            active.SetValue(f.Chat, first);
            f.Online();
            typeof(MainForm).GetMethod("UpdateAutoRetryPresence", BindingFlags.NonPublic | BindingFlags.Instance).Invoke(f.Main, null);
            Type type = first.GetType();
            type.GetField("Attempts", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(first, 4);
            type.GetField("AttemptToken", BindingFlags.Instance | BindingFlags.NonPublic)
                .SetValue(first, f.Main.PreparationRecoveryToken(f.Target.Id));
            active.SetValue(f.Chat, null);
            f.Chat.ResumeSendPreparations();
            Check(Preparations(f.Chat).First().Status == "等待再次上线重试", "未建立首批等待场景");
            Pump(() => f.Inbox.Count == 1 && Preparations(f.Chat).Length == 1, "耗尽的队首阻塞后续在线批次");
            Preparations(f.Chat).First().Cancel();
            Pump(() => f.Inbox.Count == 1 && !f.Chat.HasPreparingSends, "取消首批后后续任务没有启动");
            Check(f.Inbox.Count == 1, "取消批次仍被发送或后续重复发送");
        }
    }

    private static void LongFolderInvitations()
    {
        string prefix = String.Concat(Enumerable.Repeat(new string('深', 72) + "/", 24));
        var items = Enumerable.Range(0, 20).Select(i => new SendBatch.Item {
            Path = i + ".txt", Relative = prefix + i + ".txt"
        }).ToList();
        string body = new string('x', MessageText.FileThreshold);
        for (int start = 0; start < items.Count;)
        {
            int end = SendBatch.BatchEnd(items, start, body);
            Check(end > start && end - start < 20, "长路径未按字节拆批");
            var files = items.GetRange(start, end - start).Select((item, id) => new Attachment {
                Id = id, Name = item.Path, RelativePath = item.Relative, Sha256 = new string('a', 64)
            }).ToList();
            byte[] wire = Protocol.EncodeReply(1L << 52, "test", "host",
                Protocol.SendMessage | Protocol.FileAttach | Protocol.Utf8, body, Protocol.FileList(files),
                new string('1', 32), null, new string('b', 64), new string('2', 32), 123);
            Packet packet;
            Check(Protocol.TryParse(wire, out packet) && Protocol.ParseFiles(packet.Extra)
                .Select(file => file.RelativePath).SequenceEqual(files.Select(file => file.RelativePath)),
                "长路径拆批后丢失附件");
            start = end;
            body = "";
        }
        foreach (var item in items) item.Relative = null;
        Check(SendBatch.BatchEnd(items, 0, "") == 20, "普通文件未保留每批 20 项");
        Check(SendBatch.BatchEnd(items, 0, new string('x', MessageText.FileThreshold + 1)) == 19, "未给 TXT 留位");
    }

    private static void TextRecovery(string root)
    {
        string data = Path.Combine(root, "stored-text");
        long first;
        using (var f = new Fixture(data))
        {
            string temporary = Path.Combine(data, "a", "message-sequence.new");
            using (File.Open(temporary, FileMode.CreateNew, FileAccess.Write, FileShare.None))
            {
                bool failed = false;
                try { f.Local.Security.NextMessageNumber(); }
                catch (IOException) { failed = true; }
                Check(failed && !File.Exists(Path.Combine(data, "a", "message-sequence")), "未写入上界却分配了消息号");
            }
            f.Chat.ForwardContent("只转发一次 😀", new string[0]);
            ChatRecord queued = f.Store.History(f.Target.Id, 10).Single();
            first = queued.Packet;
            Check(queued.State == ChatRecord.WaitingText && f.Local.PendingMessageCount == 0, "离线转发没有先落盘");
            var attempts = Field(f.Main, "autoRetriedSends");
            string key = f.Target.Id + "/" + first;
            MethodInfo mark = typeof(MainForm).GetMethod("MarkAutoRetry", BindingFlags.Static | BindingFlags.NonPublic);
            MethodInfo ready = typeof(MainForm).GetMethod("AutoRetryReady", BindingFlags.Instance | BindingFlags.NonPublic);
            for (int i = 0; i < 4; i++) mark.Invoke(null, new object[] { attempts, key, "同代" });
            for (int i = 0; i < 5000; i++) mark.Invoke(null, new object[] { attempts, "批次/" + i, "同代" });
            object[] check = { attempts, key, "同代" };
            Check(!(bool)ready.Invoke(f.Main, check), "大批量任务重置了同轮已耗尽的重试额度");
            Check((bool)ready.Invoke(f.Main, new object[] { attempts, key, "上线后" }), "重新上线未恢复额度");
            var timer = (System.Windows.Forms.Timer)Field(f.Main, "autoRetryTimer");
            timer.Stop();
            Check(f.Main.RetryText(f.Target, queued, false) && (bool)ready.Invoke(f.Main, check) && timer.Enabled,
                "离线手动重发没有恢复本条额度和调度");
            using (var image = new Bitmap(f.Main.Width, f.Main.Height))
            {
                f.Main.DrawToBitmap(image, f.Main.ClientRectangle);
                image.Save(Path.Combine(output, "text-waiting.png"));
            }
            f.Chat.ForwardContent("取消这条", new string[0]);
            Check(f.Main.StopText(f.Store.History(f.Target.Id, 10).Last(), "已取消发送"), "离线取消失败");
            Reset(f.Local);
        }
        using (var f = new Fixture(data))
        {
            var reply = new ChatRecord { PeerId = f.Target.Id, Packet = 81, Text = "原文", Sender = "对方" };
            ((Control)Field(f.Chat, "editor")).Text = "引用回复";
            typeof(ChatForm).GetMethod("SetReply", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(f.Chat, new object[] { reply });
            typeof(ChatForm).GetMethod("SendMessage", BindingFlags.Instance | BindingFlags.NonPublic,
                null, Type.EmptyTypes, null).Invoke(f.Chat, null);
            Check(((Control)Field(f.Chat, "editor")).Text == "", "已持久化的编辑器草稿未清理");
            f.Online();
            Pump(() => f.Inbox.Count == 2 && f.Store.History(f.Target.Id, 10).Count(r => r.State == "已送达") == 2,
                "重启与上线后未按原号送达两条");
            var received = f.Inbox.ToArray();
            Check(received[0].Record.Packet == first && received[1].Record.ReplyPacket == 81, "次序、消息号或引用丢失");
            Check(received[1].Record.Packet >= first + 4096, "重启后复用了预留中的消息号");
            Check(f.Store.History(f.Target.Id, 10).Count == 3, "重发新增了气泡");
        }
    }

    private static void ClipboardConfirmation(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "clipboard-modal")))
        using (var item = new ToolStripMenuItem())
        using (var click = new System.Windows.Forms.Timer { Interval = 25 })
        {
            f.Online();
            f.Local.ForgetSecurity(f.Target);
            f.Local.Security.ConfirmPeer = (name, code) => false;
            bool confirmed = false, sawFailure = false;
            click.Tick += delegate {
                Form dialog = Application.OpenForms.Cast<Form>().LastOrDefault(window => window is ConfirmDialog || window is NoticeDialog);
                if (dialog is ConfirmDialog) confirmed = true;
                if (dialog is NoticeDialog) sawFailure = true;
                if (dialog != null && dialog.AcceptButton != null) dialog.AcceptButton.PerformClick();
            };
            click.Start();
            SynchronizationContext.SetSynchronizationContext(null);
            var task = (System.Threading.Tasks.Task)typeof(ChatForm).GetMethod("ToggleClipboardSync",
                BindingFlags.Instance | BindingFlags.NonPublic).Invoke(f.Chat, new object[]{item});
            Pump(() => task.IsCompleted, "验证完成后没有回到会话界面");
            task.GetAwaiter().GetResult();
            Check(confirmed && sawFailure && item.Enabled && !item.Checked, "错误提示、开关或第二次操作状态错误");
        }
    }

    private static void TextDuringHash(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "text-hash")))
        using (var hashing = new ManualResetEventSlim())
        using (var release = new ManualResetEventSlim())
        {
            f.Online();
            var original = f.Local.HashOutgoingFile;
            f.Local.HashOutgoingFile = path => {
                hashing.Set();
                Check(release.Wait(15000), "文本发送等待被阻塞的文件哈希");
                return original(path);
            };
            try
            {
                var file = new ChatRecord { Packet = 94001, PeerId = f.Target.Id, Outgoing = true, State = "发送失败",
                    Time = DateTime.Now, Text = "[文件] " + Path.GetFileName(f.Source), HasAttachments = true,
                    AttachmentNames = new[]{Path.GetFileName(f.Source)}, LocalFiles = new[]{f.Source} };
                f.Store.Append(file);
                f.Main.TriggerAutoRetry();
                Pump(() => hashing.IsSet, "历史文件未进入哈希");
                f.Send();
                f.Chat.ForwardContent("文件哈希期间自动重发", new string[0]);
                Pump(() => f.Inbox.Any(m => m.Record.Text == "文件哈希期间自动重发"), "历史扫描被文件重发阻塞");
                var manual = new ChatRecord { Packet = 94002, PeerId = f.Target.Id, Outgoing = true, State = "发送失败",
                    Time = DateTime.Now, Text = "有准备批次时手动重发" };
                f.Store.Append(manual);
                typeof(ChatForm).GetMethod("RetryMessage", BindingFlags.Instance | BindingFlags.NonPublic)
                    .Invoke(f.Chat, new object[]{manual});
                Pump(() => f.Inbox.Any(m => m.Record.Packet == manual.Packet), "准备批次吞掉手动重发");
            }
            finally { release.Set(); }
            Pump(() => !f.Chat.HasPreparingSends, "文件准备未正常收尾");
        }
    }

    private static void TextStops(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "stopped-text")))
        {
            f.Chat.ForwardContent("关闭开关", new string[0]);
            SetAutoRetry(f, false);
            SetAutoRetry(f, true);
            f.Chat.ForwardContent("撤销配对", new string[0]);
            f.Main.RevokeDeviceTrust(f.Target);
            f.Local.Security.EnsureTrusted(f.Target.DeviceId, f.Target.Fingerprint, f.Target.DisplayName);
            f.Online();
            var rows = f.Store.History(f.Target.Id, 5);
            Check(rows.Count == 2 && rows[0].State == ChatRecord.StoppedText && rows[1].State.Contains("撤销"), "停止状态未持久化");
            Check(f.Inbox.IsEmpty && f.Local.PendingMessageCount == 0, "重新配对或开启开关后恢复了已停止的文本");
        }
    }

    private static void CancelWithoutBlockingUi(string root, bool whole = false)
    {
        using (var f = new Fixture(Path.Combine(root, whole ? "cancel-whole" : "cancel-responsive")))
        using (var entered = new ManualResetEventSlim())
        using (var release = new ManualResetEventSlim())
        using (var click = new System.Windows.Forms.Timer { Interval = 30 })
        {
            f.Online();
            f.Send();
            Pump(() => f.Inbox.Count == 1 && !f.Chat.HasPreparingSends, "文件邀请未完成");
            int uiThread = Thread.CurrentThread.ManagedThreadId;
            bool confirmDisposed = false;
            ((Control)Field(f.Main, "status")).TextChanged += delegate {
                if (Thread.CurrentThread.ManagedThreadId != uiThread)
                    uiErrors.Enqueue(new Exception("取消发送回调从后台线程修改状态控件"));
            };
            ChatRecord record = f.Store.History(f.Target.Id, 10).Single(entry => entry.HasAttachments);
            object writer = Field(f.Local, "offerWriter");
            var held = System.Threading.Tasks.Task.Run(() =>
            {
                lock (writer)
                {
                    entered.Set();
                    Check(release.Wait(5000), "取消操作阻塞了界面，未能释放慢写入");
                }
            });
            Check(entered.Wait(1000), "未进入写盘等待场景");
            click.Tick += delegate
            {
                var dialog = Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault();
                if (dialog != null)
                {
                    click.Stop();
                    dialog.Disposed += delegate {
                        confirmDisposed = true;
                        if (Thread.CurrentThread.ManagedThreadId != uiThread)
                            uiErrors.Enqueue(new Exception("取消发送从后台线程释放确认窗口"));
                    };
                    dialog.AcceptButton.PerformClick();
                }
            };
            try
            {
                click.Start();
                Stopwatch elapsed = Stopwatch.StartNew();
                SynchronizationContext.SetSynchronizationContext(null);
                if (whole)
                    typeof(ChatForm).GetMethod("CancelSendMessage", BindingFlags.Instance | BindingFlags.NonPublic)
                        .Invoke(f.Chat, new object[]{record});
                else f.Main.CancelTransfer(record, record.Transfers[0].Id);
                Check(confirmDisposed, "确认窗口仍跨异步写盘存活，可能与主窗口释放竞争");
                Application.DoEvents();
                Check(elapsed.ElapsedMilliseconds < 1000, "取消等待占用了主线程");
                Check(!held.IsCompleted, "夹具未覆盖持久化等待");
                release.Set();
                Pump(() => !f.Local.CanCancelOutgoingFile(record.PeerId, record.Packet, record.Transfers[0].Id),
                    "解除写盘等待后取消未生效");
                held.GetAwaiter().GetResult();
            }
            finally { release.Set(); }
        }
    }

    private static void InFlight(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "inflight")))
        using (var entered = new ManualResetEventSlim())
        using (var release = new ManualResetEventSlim())
        {
            f.Online();
            var original = f.Local.HashOutgoingFile;
            f.Local.HashOutgoingFile = path => {
                entered.Set();
                Check(release.Wait(10000), "哈希夹具未释放");
                return original(path);
            };
            string folder = Path.Combine(f.Store.Root, "待发送目录");
            Directory.CreateDirectory(folder);
            File.Copy(f.Source, Path.Combine(folder, Path.GetFileName(f.Source)));
            Check(f.Chat.ForwardContent("配文", new[] { folder }), "文件夹未进入准备队列");
            Pump(() => entered.IsSet, "发送没有进入哈希阶段");
            Reset(f.Local);
            release.Set();
            f.Local.Probe(new IPEndPoint(IPAddress.Loopback, f.Remote.Port));
            Pump(() => f.Inbox.Count == 1 && !f.Chat.HasPreparingSends, "准备过程中切网未恢复");
            Check(f.Store.History(f.Target.Id, 10).Count(r => r.Outgoing) == 1, "重复写入文件消息");
        }
    }

    private static void SameEpochAndLocalAddress(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "same-epoch")))
        {
            f.Chat.ForwardContent("离线文本", new string[0]);
            f.Send();
            var requests = (System.Collections.IEnumerable)Field(f.Chat, "sendQueue");
            object batch = requests.Cast<object>().Single();
            var defer = typeof(ChatForm).GetMethod("DeferPreparation", BindingFlags.NonPublic | BindingFlags.Instance);
            var udp = typeof(LanService).GetField("udp", BindingFlags.NonPublic | BindingFlags.Instance);
            object socket = udp.GetValue(f.Local);
            try
            {
                udp.SetValue(f.Local, null);
                try
                {
                    f.Local.CheckSendTarget(f.Local.TransportEpoch, f.Target.DeviceId, f.Target.Fingerprint, true);
                    throw new Exception("失去传输时仍准许提交");
                }
                catch (LanService.TransportUnavailableException error)
                {
                    Check((bool)defer.Invoke(f.Chat, new object[] {batch, error}), "同代次的节点不可用丢失了准备批次");
                }
                Check(!(bool)defer.Invoke(f.Chat, new object[] {batch, new FileNotFoundException()}), "错误重试已删除的原文件");
                Check(!(bool)defer.Invoke(f.Chat, new object[] {batch, new SecureIdentity.TrustException("拒绝")}), "错误重试证书拒绝");
            }
            finally { udp.SetValue(f.Local, socket); }
            Reset(f.Local);
            Reset(f.Local);
            f.Online();
            Pump(() => f.Inbox.Count == 2 && !f.Chat.HasPreparingSends, "连续切网未能同时送达图文");
            Check(f.Inbox.Count(m => m.Files.Count == 1) == 1 && f.Inbox.Count(m => m.Record.Text == "离线文本") == 1,
                "图文重复或缺失");
        }

        using (var node = new LanService(new AppSettings(), 2425, true, "self-endpoint"))
        using (var socket = new System.Net.Sockets.TcpClient())
        {
            // 不启动监听。仅为绑定检查提供合成网卡，避开开发机网卡与路由。
            typeof(LanService).GetField("LoopbackOnly").SetValue(node, false);
            var links = (System.Collections.Generic.List<LanNetwork.Link>)Field(node, "links");
            links.Add(new LanNetwork.Link {Address = IPAddress.Loopback, Mask = IPAddress.Parse("255.0.0.0")});
            var bind = typeof(LanService).GetMethod("BindClient", BindingFlags.NonPublic | BindingFlags.Instance);
            try
            {
                bind.Invoke(node, new object[] {socket, new IPEndPoint(IPAddress.Loopback, node.Port)});
                throw new Exception("允许连接本机聊天端口");
            }
            catch (TargetInvocationException error)
            {
                Check(error.InnerException is LanService.TransportUnavailableException && !socket.Client.IsBound,
                    "本机端点没有在绑定之前被识别");
            }
            bind.Invoke(node, new object[] {socket, new IPEndPoint(IPAddress.Loopback, node.Port + 5)});
            Check(socket.Client.IsBound, "误拦同地址上另一个监听端口");
        }
    }

    private static void StopRecovery(string root)
    {
        foreach (bool revoke in new[] { false, true })
        using (var f = new Fixture(Path.Combine(root, "stop-" + revoke)))
        {
            f.Send();
            f.Main.Hide();
            if (revoke) f.Local.ForgetSecurity(f.Target);
            else SetAutoRetry(f, false);
            if (revoke) f.Main.TriggerAutoRetry();
            Pump(() => !f.Chat.HasPreparingSends, "关闭自动重试或撤信后仍在等待自动发送");
            f.Online();
            Application.DoEvents();
            Check(f.Inbox.IsEmpty && File.Exists(f.Source), "停止恢复后仍发出文件或删除原文件");
        }
    }

    private static void SetAutoRetry(Fixture f, bool enabled)
    {
        using (var save = new System.Windows.Forms.Timer { Interval = 25 })
            {
                save.Tick += delegate {
                    var dialog = Application.OpenForms.OfType<SettingsDialog>().FirstOrDefault();
                    if (dialog == null) return;
                    save.Stop();
                    AllControls(dialog).OfType<ToggleSwitch>()
                        .Single(toggle => toggle.Text == "断网/重启自动重试收发").Checked = enabled;
                    dialog.AcceptButton.PerformClick();
                };
                save.Start();
                f.Main.OpenSettings(SettingsPage.Files);
                Check(f.Local.Settings.AutoRetryTransfers == enabled, "自动重试开关未按设置生效");
            }
    }

    private static void ToggleRecovery(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "toggle-retry")))
        {
            f.Send();
            Check(f.Chat.HasPreparingSends && f.Inbox.IsEmpty, "开启后离线任务没有等待");
            f.Main.Hide();
            SetAutoRetry(f, false);
            Pump(() => !f.Chat.HasPreparingSends, "关闭后仍阻塞发送队列");
            SetAutoRetry(f, true);
            Check(!f.Chat.HasPreparingSends && f.Inbox.IsEmpty, "重新开启偷偷重发已退回草稿的批次");
            f.Send();
            Check(f.Chat.HasPreparingSends, "重新开启后新任务未进入等待");
            f.Remote.Start();
            f.Local.Probe(new IPEndPoint(IPAddress.Loopback, f.Remote.Port));
            Pump(() => f.Inbox.Count == 1 && !f.Chat.HasPreparingSends,
                "开启后未随真实上线事件自动发送，或被关闭的旧批次重复发送");
            SetAutoRetry(f, false);
            f.Send();
            Pump(() => f.Inbox.Count == 2 && !f.Chat.HasPreparingSends,
                "关闭自动重试误伤了在线时手动发送");
            Check(File.Exists(f.Source), "切换自动重试删除了原文件");
        }
    }

    private static void NoRePair(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "no-repair")))
        {
            f.Online();
            f.Local.ForgetSecurity(f.Target);
            f.Target.Endpoint = new IPEndPoint(IPAddress.Loopback, f.Remote.Port);
            bool rejected = false;
            try { f.Local.VerifyPeer(f.Target, CancellationToken.None, true); }
            catch (SecureIdentity.TrustException) { rejected = true; }
            Check(rejected && !f.Local.Security.IsTrusted(f.Target.DeviceId, f.Target.Fingerprint),
                "静默认证在撤信后重新配对");
        }
    }

    private static System.Collections.Generic.IEnumerable<Control> AllControls(Control parent)
    {
        foreach (Control child in parent.Controls)
        {
            yield return child;
            foreach (Control nested in AllControls(child)) yield return nested;
        }
    }

    private static void BatchMenus(string root)
    {
        foreach (bool dark in new[] {false, true})
        {
            Theme.Configure(dark, "blue");
            using (var f = new Fixture(Path.Combine(root, "batch-menus-" + dark)))
            using (var window = new TransferWindow(f.Main))
            {
                string[] states = {"对方已校验保存", "已保存", "已暂停", "排队中"};
                for (int index = 0; index < states.Length; index++)
                {
                    var record = new ChatRecord {PeerId = f.Target.Id, Packet = 1000 + index,
                        Time = DateTime.UtcNow.AddSeconds(index), Outgoing = index == 0, Text = "合成附件",
                        HasAttachments = true, State = states[index], Transfers = new[] {
                            new FileTransferState {Id = 0, Name = "中文 English " + index + ".txt",
                                Size = 100, Status = states[index], Percent = index < 2 ? 100 : 80}
                        }};
                    f.Main.TrySave(record);
                    f.Main.TrackTransfer(record);
                }
                window.Show(f.Main);
                var list = (ListBox)Field(window, "list");
                Pump(() => list.Items.Count == 4, "任务列表未加载四种状态");
                foreach (object item in list.Items.Cast<object>().ToArray())
                {
                    ChatRecord record = (ChatRecord)Field(item, "Record");
                    if (record.Packet > 1001) continue;
                    list.SelectedItem = item;
                    typeof(TransferWindow).GetMethod("ShowActions", BindingFlags.Instance | BindingFlags.NonPublic)
                        .Invoke(window, null);
                    var menu = (ContextMenuStrip)Field(window, "menu");
                    Check(menu.Items.Cast<ToolStripItem>().Any(entry => entry.Text == "继续当前列表中的接收"),
                        "选中出站或已完成项时丢失批量继续入口");
                    Check(menu.Items.Cast<ToolStripItem>().Any(entry => entry.Text == "暂停当前列表中的接收"),
                        "选中出站或已完成项时丢失批量暂停入口");
                    menu.Close();
                }
                using (var bitmap = new Bitmap(window.Width, window.Height))
                {
                    window.DrawToBitmap(bitmap, new Rectangle(Point.Empty, window.Size));
                    bitmap.Save(Path.Combine(output, "batch-menu-" + dark + ".png"));
                }
                window.Close();
            }
        }
    }

    [STAThread] public static int Main(string[] args)
    {
        Console.OutputEncoding = System.Text.Encoding.UTF8;
        output = args[1];
        Directory.CreateDirectory(output);
        int failed = 0, executed = 0;
        Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
        Control.CheckForIllegalCrossThreadCalls = true;
        Application.ThreadException += (sender, error) => {
            uiErrors.Enqueue(error.Exception);
            Console.WriteLine("UI EXCEPTION " + error.Exception);
        };
        Action<string, Action> run = (name, test) => {
            if (args.Length > 2 && !args[2].Split('|').Any(name.Contains)) return;
            executed++;
            try {
                test();
                Application.DoEvents();
                Exception unexpected;
                if (uiErrors.TryDequeue(out unexpected)) throw new Exception("UI 线程发生未处理异常", unexpected);
                Console.WriteLine("PASS " + name);
            }
            catch (Exception error) { failed++; Console.WriteLine("FAIL " + name + ": " + error); }
        };
        Application.EnableVisualStyles();
        run("接收历史保存失败不确认、解除占用后原号只保存一次", () => IncomingCommit(args[0]));
        run("附件取消回执等待保存，冷启动重投保留同批文件", () => IncomingCancellationCommit(args[0]));
        run("单一读出口统一历史、附件、归档、接收登记与引用水合", () => UnifiedStoreHydration(args[0]));
        run("跨端共用入站批次状态向量及混合拒收汇总", IncomingBatchVectors);
        run("工具回连额度满时立即唤醒并归还票据", () => ReverseAtCapacity(args[0]));
        run("普通文本断网、转发、引用、取消、重启原号与顺序", () => TextRecovery(args[0]));
        run("文件夹长中文路径拆批、正文和引用", LongFolderInvitations);
        run("普通文本关开关与撤信再配对停止", () => TextStops(args[0]));
        run("哈希阻塞期间普通文本自动和手动重发", () => TextDuringHash(args[0]));
        run("离线切网自动恢复、更新地址、真实传文件及明暗等待状态", () => Recovery(args[0]));
        run("手动取消不恢复", () => Cancel(args[0]));
        run("取消等待首批后继续同一联系人下一批", () => CancelHead(args[0]));
        run("取消发送等待写盘时界面仍响应", () => CancelWithoutBlockingUi(args[0]));
        run("整条消息模态取消后跨线程收尾", () => CancelWithoutBlockingUi(args[0], true));
        run("剪贴板同步模态确认后异步核验失败回到界面", () => ClipboardConfirmation(args[0]));
        run("准备过程中切网不重复提交", () => InFlight(args[0]));
        run("同代次节点不可用、连续切网图文恢复和本机端点", () => SameEpochAndLocalAddress(args[0]));
        run("关闭自动重试及撤信不恢复", () => StopRecovery(args[0]));
        run("自动重试开关连续切换、真实上线恢复及关闭后手动发送", () => ToggleRecovery(args[0]));
        run("静默身份核验不重新配对", () => NoRePair(args[0]));
        run("选中已完成或出站附件仍可批量继续暂停及明暗布局", () => BatchMenus(args[0]));
        Console.WriteLine("RESULT passed=" + (executed - failed) + " failed=" + failed);
        return executed > 0 && failed == 0 ? 0 : 1;
    }
}
