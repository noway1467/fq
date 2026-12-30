using System;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading;
using FeiqLight;

internal static partial class SendPreparationRecoveryTests
{
    private static void ConfirmCardAction(Action action, bool accept)
    {
        using (var click = new System.Windows.Forms.Timer { Interval = 25 })
        {
            click.Tick += delegate
            {
                var dialog = System.Windows.Forms.Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault();
                if (dialog == null) return;
                click.Stop();
                if (accept) dialog.AcceptButton.PerformClick();
                else dialog.CancelButton.PerformClick();
            };
            click.Start();
            action();
            Check(!click.Enabled, "放弃操作未弹出确认");
        }
    }

    private static void CancelRemainingBatch(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "cancel-remaining")))
        {
            var folder = Directory.CreateDirectory(Path.Combine(f.Store.Root, "批次")).FullName;
            for (int i = 0; i < 21; i++) File.WriteAllText(Path.Combine(folder, i + ".txt"), i.ToString());
            Check(f.Chat.ForwardContent("首批配文", new[] { folder }), "文件夹未进入队列");
            string draft = Directory.GetFiles(f.Store.HistoryRoot, "*.prepare-*.json").Single();
            int calls = 0;
            FileStream held = null;
            f.Local.CommitOutgoing = row =>
            {
                if (++calls == 2) throw new IOException("第二批失败");
                f.Store.Append(row);
                held = File.Open(draft, FileMode.Open, FileAccess.Read, FileShare.Read);
            };
            try
            {
                f.Online();
                Pump(() => f.Inbox.Count == 1 && Preparations(f.Chat).Any(p => p.Submit != null), "未进入部分提交");
                var card = Preparations(f.Chat).Single();
                Check(card.CancelText == "取消剩余", "缺少单独的取消剩余操作");
                Check(held != null && File.Exists(draft), "未建立首批发布后草稿清理被锁定的场景");
                ConfirmCardAction(card.Cancel, false);
                Check(f.Chat.HasPreparingSends, "返回时误删了剩余批次");
                ConfirmCardAction(card.Cancel, true);
                card.Submit();
                Check(!f.Chat.HasPreparingSends && Preparations(f.Chat).Length == 0,
                    "草稿清理被占用导致取消剩余文件失败");
                Check(calls == 2 && f.Inbox.Single().Files.Count == 20 && Directory.GetFiles(folder).Length == 21,
                    "取消后多发、撤回已提交文件或误删原文件");
                var sent = f.Store.History(f.Target.Id, 10).Single();
                Check(f.Local.CanCancelOutgoingFile(f.Target.Id, sent.Packet, sent.Transfers[0].Id), "首批邀请已失效");
                lock (Field(f.Store, "gate"))
                    Check(new LocalStore(f.Store.Root).LoadPreparationDrafts(f.Target.Id).Count == 0 && File.Exists(draft),
                        "已取消的部分批次因锁定草稿副本在冷读时复活");
            }
            finally
            {
                if (held != null) held.Dispose();
            }
            lock (Field(f.Store, "gate"))
                Check(new LocalStore(f.Store.Root).LoadPreparationDrafts(f.Target.Id).Count == 0 && !File.Exists(draft),
                    "解除占用后未清理已提交的草稿副本");
        }
    }

    private static void DiscardRestoredDraft(string root)
    {
        string directory = Path.Combine(root, "discard-draft");
        using (var f = new Fixture(directory))
        {
            var editor = (System.Windows.Forms.TextBoxBase)Field(f.Chat, "editor");
            editor.Text = "附件配文";
            f.Chat.QueueSharedFiles(new[] { f.Source });
            ((System.Windows.Forms.Button)Field(f.Chat, "sendButton")).PerformClick();
            editor.Text = "正在编辑的新草稿";
            Preparations(f.Chat).Single().Cancel();
            Check(!f.Chat.HasPreparingSends && f.Store.LoadPreparationDrafts(f.Target.Id).Count == 1, "未保留草稿");
        }
        using (var f = new Fixture(directory))
        {
            var card = Preparations(f.Chat).Single();
            Check(card.CancelText == "丢弃草稿" && card.Title == Path.GetFileName(f.Source), "恢复卡片无法区分文件或丢弃");
            string path = Directory.GetFiles(f.Store.HistoryRoot, "*.prepare-*.json").Single();
            using (File.Open(path, FileMode.Open, FileAccess.Read, FileShare.Read))
                ConfirmCardAction(card.Cancel, true);
            Check(File.Exists(path) && Preparations(f.Chat).Length == 1, "清理失败时丢失草稿入口");
            ConfirmCardAction(card.Cancel, true);
            card.Submit();
            Check(!f.Chat.HasPreparingSends && Preparations(f.Chat).Length == 0, "旧的重发回调复活了已丢弃草稿");
            Check(!File.Exists(path) && File.Exists(f.Source) && f.Inbox.IsEmpty, "丢弃范围错误");
        }
        using (var f = new Fixture(directory))
        {
            Check(Preparations(f.Chat).Length == 0 && f.Store.LoadDraft(f.Target.Id) == "正在编辑的新草稿",
                "重启复活了丢弃的草稿或覆盖输入框");
        }
    }

    private static void ForwardedDraftRestart(string root)
    {
        string directory = Path.Combine(root, "forwarded-draft");
        using (var f = new Fixture(directory))
        {
            var editor = (System.Windows.Forms.TextBoxBase)Field(f.Chat, "editor");
            editor.Text = "输入框草稿不能被拖入或转发带走";
            f.Send();
            f.Local.Settings.AutoSendDroppedFiles = true;
            var data = new System.Windows.Forms.DataObject(System.Windows.Forms.DataFormats.FileDrop, new[] { f.Source });
            var drop = new System.Windows.Forms.DragEventArgs(data, 0, 0, 0,
                System.Windows.Forms.DragDropEffects.Copy, System.Windows.Forms.DragDropEffects.None);
            typeof(ChatForm).GetMethod("FileDropped", System.Reflection.BindingFlags.NonPublic |
                System.Reflection.BindingFlags.Instance).Invoke(f.Chat, new object[] { f.Chat, drop });
            Check(f.Store.LoadPreparationDrafts(f.Target.Id).Count == 2, "转发或自动拖入未持久化");
            Check(f.Store.History(f.Target.Id, 10).Count == 0, "离线准备误写入正式历史");
            Check(editor.Text == "输入框草稿不能被拖入或转发带走", "发送清空了新草稿");
        }
        using (var f = new Fixture(directory))
        {
            var cards = Preparations(f.Chat);
            Check(cards.Length == 2 && cards.All(card => card.Status == "未发送 · 重启已中断"),
                "重启未恢复两批可操作草稿");
            f.Online();
            Check(!f.Chat.HasPreparingSends && f.Inbox.IsEmpty, "重启后的草稿静默发送");
            foreach (bool dark in new[] { false, true })
            {
                f.Local.Settings.FollowSystemTheme = false;
                f.Local.Settings.DarkMode = dark;
                typeof(MainForm).GetMethod("ApplyThemeMode", System.Reflection.BindingFlags.NonPublic |
                    System.Reflection.BindingFlags.Instance).Invoke(f.Main, new object[] { dark });
                using (var image = new System.Drawing.Bitmap(f.Chat.Width, f.Chat.Height))
                {
                    f.Chat.DrawToBitmap(image, new System.Drawing.Rectangle(System.Drawing.Point.Empty, image.Size));
                    image.Save(Path.Combine(output, "windows-restarted-drafts-" + dark + ".png"));
                }
            }
            ConfirmCardAction(cards[0].Submit, false);
            Check(f.Inbox.IsEmpty && Preparations(f.Chat).Length == 2, "取消重发确认后误发或丢失草稿");
            ConfirmCardAction(cards[0].Submit, true);
            cards[0].Submit();
            Pump(() => f.Inbox.Count == 1 && !f.Chat.HasPreparingSends, "草稿未成功重发");
            Check(f.Store.LoadPreparationDrafts(f.Target.Id).Count == 1, "提交后未清理原草稿或误删另一批");
            ConfirmCardAction(Preparations(f.Chat).Single().Cancel, true);
            Check(f.Store.LoadPreparationDrafts(f.Target.Id).Count == 0 && File.Exists(f.Source), "丢弃范围不正确");
            Check(f.Store.History(f.Target.Id, 10).Count == 1 && f.Inbox.Count == 1, "连续重发产生重复消息");
        }
        using (var f = new Fixture(directory))
        {
            Check(Preparations(f.Chat).Length == 0, "已提交或丢弃的草稿重启后复活");
            Check(f.Store.LoadDraft(f.Target.Id) == "输入框草稿不能被拖入或转发带走", "重发影响编辑器草稿");
        }
    }

    private static void ContinueBatch(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "continue")))
        {
            f.Online();
            f.Local.Settings.AutoRetryTransfers = false;
            var folder = Directory.CreateDirectory(Path.Combine(f.Store.Root, "批次")).FullName;
            for (int i = 0; i < 100; i++) File.WriteAllText(Path.Combine(folder, i + ".txt"), i.ToString());
            int calls = 0;
            f.Local.CommitOutgoing = row => {
                if (++calls == 3) throw new IOException("第三批失败");
                f.Store.Append(row);
            };
            Check(f.Chat.ForwardContent("仅首批", new[] { folder }), "未提交文件夹");
            Pump(() => Preparations(f.Chat).Any(p => p.ActionText == "继续剩余"), "没有恢复剩余文件的入口");
            Check(f.Store.History(f.Target.Id, 10).Count == 2, "失败时已发送数量有误");
            File.WriteAllText(Path.Combine(folder, "新加.txt"), "不应发送");
            Action resume = Preparations(f.Chat).Single().Submit;
            resume();
            resume();
            Pump(() => f.Inbox.Count == 5 && !f.Chat.HasPreparingSends, "未按游标发送完五批");
            var rows = f.Inbox.Select(item => item.Record).ToArray();
            var files = f.Inbox.SelectMany(item => item.Files).ToArray();
            Check(files.Length == 100 && files.Select(file => file.Name).Distinct().Count() == 100, "续发重复或漏项");
            Check(files.All(file => file.RelativePath.StartsWith("批次/") && file.Name != "新加.txt"), "续发重扫或丢失相对路径");
            Check(rows.Count(row => row.Text.Contains("仅首批")) == 1, "配文不应重复");
        }
    }

    private static void EditedTextDraft(string root)
    {
        foreach (string edit in new[] { "unchanged", "appearance", "different", "same" })
        {
            using (var f = new Fixture(Path.Combine(root, "text-draft-" + edit)))
            using (var entered = new ManualResetEventSlim())
            using (var release = new ManualResetEventSlim())
            {
                f.Local.Settings.AutoRetryTransfers = false;
                f.Online();
                const string original = "明天再发一次 中文 English";
                string expected = original;
                if (edit == "unchanged" || edit == "appearance") expected = "";
                else if (edit == "different") expected = "后来编辑的新草稿";
                var editor = (System.Windows.Forms.TextBoxBase)Field(f.Chat, "editor");
                var button = (System.Windows.Forms.Button)Field(f.Chat, "sendButton");
                Action<ChatRecord> commit = f.Local.CommitOutgoing;
                f.Local.CommitOutgoing = record =>
                {
                    entered.Set();
                    Check(release.Wait(8000), "发送提交没有解除阻塞");
                    commit(record);
                };
                editor.Text = original;
                f.Chat.SaveDraft();
                button.PerformClick();
                try
                {
                    Check(entered.Wait(8000), "未进入真实文本发送提交点");
                    if (edit == "appearance")
                    {
                        f.Local.Settings.ChatFontSize = 15;
                        f.Chat.ApplyAppearance();
                    }
                    else if (edit != "unchanged")
                    {
                        editor.Text = "中途编辑";
                        editor.Text = expected;
                        f.Chat.SaveDraft();
                    }
                }
                finally { release.Set(); }
                Pump(() => !(bool)Field(f.Chat, "textSending") && f.Inbox.Count == 1, "文本发送未结束");
                Check(editor.Text == expected && new LocalStore(f.Store.Root).LoadDraft(f.Target.Id) == expected,
                    "旧发送清空新草稿，或未编辑的发送正文未清理：" + edit);
                Check(f.Inbox.Single().Record.DisplayText() == original &&
                    f.Store.History(f.Target.Id, 10).Count == 1, "草稿改动影响了已提交的正文或产生重复消息");
            }
        }
    }

    private static void OutgoingCommit(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "outgoing-commit")))
        {
            f.Online();
            var target = f.Local.Peers.Single(p => p.Id == f.Target.Id);
            string history = (string)typeof(LocalStore).GetMethod("HistoryPath",
                System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic)
                .Invoke(f.Store, new object[] { target.Id });
            using (File.Open(history, FileMode.OpenOrCreate, FileAccess.Read, FileShare.Read))
            {
                foreach (var paths in new[] { new string[0], new[] { f.Source } })
                {
                    bool failed = false;
                    try { f.Local.SendMessage(target, "待提交", paths); }
                    catch (IOException) { failed = true; }
                    Check(failed && f.Local.PendingMessageCount == 0 && f.Inbox.IsEmpty, "写入失败后仍发布了消息");
                }
            }
            Check(f.Store.History(target.Id, 10).Count == 0, "失败记录污染历史");
            ChatRecord sent = f.Local.SendMessage(target, "重试", new[] { f.Source });
            Pump(() => f.Inbox.Count == 1 && sent.State == "已送达", "恢复后附件没有送达");
            Check(f.Store.History(target.Id, 10).Single().Packet == sent.Packet, "发送或确认重复入库");
        }
    }

    private static void RestoredOfferLocalTime(string root)
    {
        string directory = Path.Combine(root, "local-time");
        string source = Path.Combine(directory, "clock.txt");
        DateTime expected = DateTime.Today.AddHours(12).AddMinutes(28);
        using (var f = new Fixture(directory))
        {
            f.Online();
            File.WriteAllText(source, "time");
            var target = f.Local.Peers.Single(p => p.Id == f.Target.Id);
            f.Local.CommitOutgoing = row =>
            {
                row.Time = expected;
                f.Store.Append(row);
            };
            var sent = f.Local.SendMessage(target, "本机时间", new[] { source });
            Pump(() => sent.State == "已送达", "测试附件未送达");
        }
        using (var f = new Fixture(directory))
        {
            var stored = f.Store.History(f.Target.Id, 10).Single();
            var restored = f.Local.OutgoingRecord(f.Target.Id, stored.Packet);
            var history = (BubbleHistory)Field(f.Chat, "history");
            var shown = history.Records.Single();
            Check(restored != null && ReferenceEquals(restored, shown), "未使用重启恢复的附件邀请");
            Console.WriteLine("本地历史 " + stored.Time.ToString("o") + "，气泡 " + shown.Time.ToString("o"));
            Check(shown.Time.Kind == DateTimeKind.Local && shown.Time == expected && stored.Time == expected,
                "重启后发出的附件时间与本机历史不一致");
            var stamp = typeof(BubbleHistory).GetMethod("StampTime",
                System.Reflection.BindingFlags.Static | System.Reflection.BindingFlags.NonPublic);
            Check((string)stamp.Invoke(null, new object[] { shown }) == "12:28", "附件气泡未显示本机时间");
            f.Store.Append(shown);
            Check(new LocalStore(directory).History(f.Target.Id, 1).Single().Time.ToUniversalTime() == expected.ToUniversalTime(),
                "再次写回改变了原始时间");

            DateTime early = expected.Date.AddMinutes(28);
            f.Store.Append(new ChatRecord { PeerId = "clock", Packet = 1, Text = "跨日", Time = early });
            f.Store.Append(new ChatRecord { PeerId = "clock", Packet = 2, Text = "缺失时间" });
            var rows = f.Store.History("clock", 2);
            Console.WriteLine("凌晨历史 " + rows[0].Time.ToString("o") + "，缺失时间 " + rows[1].Time.ToString("o"));
            Check(rows[0].Time == early && (string)stamp.Invoke(null, new object[] { rows[0] }) == "00:28",
                "凌晨消息恢复后跨日或时刻错误");
            Check(rows[1].Time == default(DateTime) && (string)stamp.Invoke(null, new object[] { rows[1] }) == "",
                "历史中缺失的时间被转换成了可见时刻");
            // 模拟历史已提交而网络邀请快照仍为旧值的退出时序。
            stored.SetDelivery(ChatRecord.SourceChanged, SendRetry.Stopped);
            stored.Transfers[0].SetOutgoingProgress(0, "原附件已改变", 0);
            f.Store.Append(stored);
        }
        using (var f = new Fixture(directory))
        {
            var history = (BubbleHistory)Field(f.Chat, "history");
            ChatRecord shown = history.Records.Single();
            Check(f.Local.OutgoingRecord(f.Target.Id, shown.Packet) == null &&
                !f.Local.CanCancelOutgoing(f.Target.Id, shown.Packet) &&
                !f.Local.CanCancelOutgoingFile(f.Target.Id, shown.Packet, 0) &&
                !shown.CanRetryManually && shown.State == ChatRecord.SourceChanged &&
                shown.Transfers[0].Status == "原附件已改变", "旧邀请快照覆盖了原附件已改变终态");
        }
    }

    private static void UnifiedStoreHydration(string root)
    {
        string dir = Path.Combine(root, "hydrate-" + Guid.NewGuid().ToString("N").Substring(0, 8));
        var writer = new LocalStore(dir);
        const string peer = "device:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        DateTime utc = DateTime.UtcNow;
        var incoming = new ChatRecord
        {
            PeerId = peer, Packet = 7001, Sender = "对方", Text = "配文\n[文件] 取消.bin", Time = utc, State = "已收到",
            HasAttachments = true, AttachmentNames = new[] { "取消.bin" },
            Transfers = new[] { new FileTransferState { Id = 0, Name = "取消.bin", Size = 12, Status = "等待接收" } }
        };
        var outgoing = new ChatRecord
        {
            PeerId = peer, Packet = 7002, Sender = "我", Text = "[文件] 发出.bin", Time = utc.AddSeconds(5), Outgoing = true,
            State = "等待确认", HasAttachments = true, AttachmentNames = new[] { "发出.bin" },
            Transfers = new[] { new FileTransferState { Id = 0, Name = "发出.bin", Size = 24, Status = "等待对方接收" } }
        };
        writer.Append(incoming);
        writer.Append(outgoing);
        var reopened = new LocalStore(dir);
        Check(reopened.FindReplyTarget(peer, 7001, false).State == "已收到", "取消前引用状态不符");
        reopened.CommitIncomingCancellation(peer, 7001, null);
        Check(reopened.FindReplyTarget(peer, 7001, false).State == "对方已取消发送", "缓存仍返回取消前引用");
        const string stale = "上次退出，未确认送达";
        Check(reopened.FindReplyTarget(peer, 7002, true).State == stale, "冷引用仍显示等待确认");
        var filtered = reopened.ReadArchive(peer, "", 0, null, CancellationToken.None, record => record.State == stale);
        Check(filtered.Total == 1 && filtered.Records.Single().Packet == 7002, "归档第一遍过滤与展示状态不符");
        var later = new ChatRecord { PeerId = peer, Packet = 7003, Outgoing = true, Text = "新消息", Time = utc, State = "等待确认" };
        var snapshot = reopened.ReadArchive(peer, "", 0, null, CancellationToken.None, record => {
            if (record.Packet == 7001) reopened.Append(later);
            return true;
        });
        Check(snapshot.Total == 2, "当前归档混入了打开文件后追加的记录");
        var archive = reopened.ReadArchive(peer, "", 0, null, CancellationToken.None);
        Check(archive.Records.Single(row => row.Packet == later.Packet).State == "等待确认", "新归档误标当前进程的待确认消息");
        foreach (var rows in new[] { archive.Records, reopened.AttachmentHistory(peer), reopened.History(peer, 50) })
        {
            var first = rows.Single(row => row.Packet == 7001);
            var second = rows.Single(row => row.Packet == 7002);
            Check(first.Time.Kind == DateTimeKind.Local && second.Time.Kind == DateTimeKind.Local, "返回时间未转为本地时间");
            Check(first.State == "对方已取消发送" && first.Transfers[0].Status == first.State, "消息与逐项取消不符");
            Check(second.State == stale, "上次退出后的出站状态不符");
        }
        var received = reopened.ReceivedFileRecords().Single(row => row.Packet == 7001);
        Check(received.State == "对方已取消发送" && received.Transfers[0].Status == received.State, "接收登记未水合取消");

        var sample = new LocalStore(Path.Combine(root, "attachment-index"));
        var attached = outgoing.Snapshot();
        attached.State = "已送达";
        attached.Transfers[0].Name = "A.bin";
        sample.Append(attached);
        var cached = sample.AttachmentHistory(peer).Single();
        cached.Transfers[0].Name = "调用方修改";
        Check(sample.AttachmentHistory(peer).Single().Transfers[0].Name == "A.bin", "调用方污染索引");
        attached.Transfers[0].Name = "B.bin";
        sample.Append(attached);
        Check(sample.AttachmentHistory(peer).Single().Transfers[0].Name == "B.bin", "追加后索引过期");
        string history = Directory.GetFiles(sample.Root, "history-*.jsonl").Single();
        string replacement = Path.Combine(sample.Root, "replacement.tmp");
        File.WriteAllText(replacement, File.ReadAllText(history).Replace("B.bin", "C.bin"), new UTF8Encoding(false));
        File.SetLastWriteTimeUtc(replacement, File.GetLastWriteTimeUtc(history));
        File.Replace(replacement, history, null);
        Check(sample.AttachmentHistory(peer).Single().Transfers[0].Name == "C.bin", "同长度同时间替换后未重建");
        sample.CompactHistory(peer);
        Check(sample.AttachmentHistory(peer).Single().Transfers[0].Name == "C.bin", "整理后索引错误");
        sample.DeleteRecords(peer, new[] { attached });
        Check(sample.AttachmentHistory(peer).Count == 0 && sample.RetryHistory(peer).Count == 0, "删除后缓存复活了附件");

        var text = new ChatRecord { PeerId = "text-only", Packet = 1, Text = "普通文本", Time = utc, State = "已收到" };
        writer.Append(text);
        File.WriteAllText(Path.Combine(dir, "incoming-cancellations.json"), "null");
        var cold = new LocalStore(dir);
        Check(cold.FindReplyTarget(text.PeerId, 1, false).Text == text.Text, "纯文本引用依赖附件取消登记");
        Check(cold.History(text.PeerId, 5).Count == 1, "纯文本会话读取依赖附件取消登记");
    }

    private static void IncomingBatchVectors()
    {
        FeiqLight.Tests.IncomingBatchVectorTests.RunAll();
        bool published = false;
        bool failedNotified = false;
        bool caught = false;
        try
        {
            CommitPublish.Run(
                () => { throw new IOException("模拟提交失败"); },
                () => { published = true; },
                _ => { failedNotified = true; },
                "提交失败");
        }
        catch (IOException) { caught = true; }
        Check(caught && failedNotified && !published, "CommitPublish 写失败后仍执行了发布回调");
        var unexpected = new InvalidOperationException("模拟提交编程错误");
        var dispatchFailure = new IOException("模拟发布异常");
        foreach (bool failInCommit in new[] { true, false })
        {
            Exception propagated = null;
            try
            {
                System.Threading.Tasks.Task.Run(() => CommitPublish.RunAsync(
                    () =>
                    {
                        if (failInCommit) throw unexpected;
                        return true;
                    },
                    _ => { throw dispatchFailure; },
                    _ => { throw new Exception("错误地报告为写盘失败"); },
                    action => action())).GetAwaiter().GetResult();
            }
            catch (Exception error) { propagated = error; }
            Check(Object.ReferenceEquals(propagated, failInCommit ? (Exception)unexpected : dispatchFailure),
                "异步提交或发布的原始异常丢失");
        }
    }

    private static void S1LegacyPersistenceAndTextMutation(string root)
    {
        string dir = Path.Combine(root, "s1-legacy-" + Guid.NewGuid().ToString("N").Substring(0, 6));
        var store = new LocalStore(dir);
        const string peer = "device:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        DateTime utc = DateTime.UtcNow.AddMinutes(-30);
        var manualNew = new ChatRecord { PeerId = peer, Packet = 101, Outgoing = true, Text = "手动4", Time = utc };
        manualNew.SetDelivery("自定义手动提示", SendRetry.Manual);
        var manualLegacy0 = new ChatRecord { PeerId = peer, Packet = 102, Outgoing = true, Text = "旧0手动", Time = utc.AddSeconds(1), State = ChatRecord.StoppedText, SendRetryCode = 0 };
        var stoppedDelivered = new ChatRecord { PeerId = peer, Packet = 103, Outgoing = true, Text = "已送达改文案", Time = utc.AddSeconds(2) };
        stoppedDelivered.SetDelivery("已送达", SendRetry.Stopped);
        var stoppedCanceled = new ChatRecord { PeerId = peer, Packet = 104, Outgoing = true, Text = "已取消改文案", Time = utc.AddSeconds(3) };
        stoppedCanceled.SetDelivery("已取消发送", SendRetry.Stopped);
        var retryableOut = new ChatRecord { PeerId = peer, Packet = 105, Outgoing = true, Text = "可重试发件", Time = utc.AddSeconds(4), TextRecipient = peer };
        retryableOut.SetDelivery("发送失败", SendRetry.Retryable);
        string sha = new string('e', 64);
        var incomingMixed = new ChatRecord
        {
            PeerId = peer, Packet = 201, Outgoing = false, Sender = "对端", Text = "[文件] 混合", Time = utc.AddSeconds(5),
            State = "已收到", HasAttachments = true,
            Transfers = new[]
            {
                new FileTransferState { Id = 0, Name = "saved.bin", Size = 10, Sha256 = sha, Status = "已保存", Percent = 100, ReceiveRetryCode = (int)ReceiveRetry.Stopped },
                new FileTransferState { Id = 1, Name = "refused.bin", Size = 10, Sha256 = sha, Status = "已拒绝", ReceiveRetryCode = (int)ReceiveRetry.Stopped },
                new FileTransferState { Id = 2, Name = "paused.bin", Size = 10, Sha256 = sha, Status = "已暂停", ReceiveRetryCode = (int)ReceiveRetry.Stopped },
                new FileTransferState { Id = 3, Name = "canceled.bin", Size = 10, Sha256 = sha, Status = "对方已取消发送", ReceiveRetryCode = (int)ReceiveRetry.Stopped },
                new FileTransferState { Id = 4, Name = "retryable.bin", Size = 10, Sha256 = sha, Status = "接收失败 · 点击续传", ReceiveRetryCode = (int)ReceiveRetry.Interrupted }
            }
        };
        foreach (var row in new[] { manualNew, manualLegacy0, stoppedDelivered, stoppedCanceled, retryableOut, incomingMixed })
            store.Append(row);

        string historyFile = Directory.GetFiles(dir, "history-*.jsonl").Single();
        string mutated = File.ReadAllText(historyFile, new UTF8Encoding(false))
            .Replace("\"已送达\"", "\"连接失败_改文案\"")
            .Replace("\"已取消发送\"", "\"发送失败_改文案\"")
            .Replace("\"已保存\"", "\"接收失败_改文案_保存\"")
            .Replace("\"已拒绝\"", "\"接收失败_改文案_拒绝\"")
            .Replace("\"已暂停\"", "\"接收失败_改文案_暂停\"")
            .Replace("\"对方已取消发送\"", "\"接收失败_改文案_取消\"");
        File.WriteAllText(historyFile, mutated, new UTF8Encoding(false));

        var reopened = new LocalStore(dir);
        var rows = reopened.History(peer, 50);
        Check(rows.Count == 6, "S1: 旧 JSONL 改文案后应全部可读，实际=" + rows.Count);
        var r101 = rows.Single(r => r.Packet == 101);
        var r102 = rows.Single(r => r.Packet == 102);
        var r103 = rows.Single(r => r.Packet == 103);
        var r104 = rows.Single(r => r.Packet == 104);
        var r105 = rows.Single(r => r.Packet == 105);
        var r201 = rows.Single(r => r.Packet == 201);
        Check(r101.DeliveryPolicy == SendRetry.Manual && r101.CanRetryManually && !r101.CanAutoRetrySend(true), "S1: 编号4手动重试资格异常");
        Check(r102.DeliveryPolicy == SendRetry.Manual && r102.CanRetryManually && !r102.CanAutoRetrySend(true), "S1: 旧编号0+手动文案兼容异常");
        Check(r103.DeliveryPolicy == SendRetry.Stopped && !r103.CanRetryManually && !r103.CanAutoRetrySend(true), "S1: 送达改文案不应复活");
        Check(r104.DeliveryPolicy == SendRetry.Stopped && !r104.CanRetryManually && !r104.CanAutoRetrySend(true), "S1: 取消改文案不应复活");
        Check(r105.DeliveryPolicy == SendRetry.Retryable && r105.CanAutoRetrySend(false), "S1: 允许重试的原号任务应保持资格");
        for (int i = 0; i < 4; i++)
            Check(r201.Transfers[i].RetryPolicy == ReceiveRetry.Stopped && !ReceiveRetryPolicy.Eligible(r201.Transfers[i].RetryPolicy, true),
                "S1: 入站终态/暂停改文案复活 id=" + i);
        Check(r201.Transfers[4].RetryPolicy == ReceiveRetry.Interrupted && ReceiveRetryPolicy.Eligible(r201.Transfers[4].RetryPolicy, true),
            "S1: 入站中断项应保留自动重试资格");
        var page = reopened.RetryHistoryPage(peer, false, null, 64, true, false);
        Check(page.Records.Count == 1 && page.Records[0].Packet == 201, "S1: RetryHistoryPage 仅应返回含可重试入站项的记录");
    }

    private static int RunR1CrashChild(string dir, string peerId, string recipientBinding)
    {
        var store = new LocalStore(dir);
        var record = new ChatRecord
        {
            PeerId = peerId,
            Packet = 88088,
            Outgoing = true,
            Sender = "我",
            Text = "R1隔离进程异常退出恢复正文",
            Time = DateTime.UtcNow,
            TextRecipient = recipientBinding
        };
        record.SetDelivery("等待确认", SendRetry.AwaitingAck);
        store.Append(record);
        Environment.Exit(0);
        return 0;
    }

    private static void R1EditorDraftAndCrashRecovery(string root)
    {
        string baseDir = Path.Combine(root, "r1-draft-crash");
        using (var f = new Fixture(Path.Combine(baseDir, "editor")))
        {
            f.Online();
            var anchor = new ChatRecord { PeerId = f.Target.Id, Packet = 701, Outgoing = false, Sender = "对方", Text = "被引用消息", Time = DateTime.Now, State = "已收到" };
            f.Store.AppendIncoming(anchor);
            var editor = (System.Windows.Forms.TextBoxBase)Field(f.Chat, "editor");
            var setReply = typeof(ChatForm).GetMethod("SetReply",
                System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic,
                null, new[] { typeof(ChatRecord) }, null);
            var sendMsg = typeof(ChatForm).GetMethod("SendMessage",
                System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic,
                null, Type.EmptyTypes, null);
            editor.Text = "R1编辑器草稿文字";
            setReply.Invoke(f.Chat, new object[] { anchor });
            string historyPath = (string)typeof(LocalStore).GetMethod("HistoryPath", System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic)
                .Invoke(f.Store, new object[] { f.Target.Id });
            using (File.Open(historyPath, FileMode.OpenOrCreate, FileAccess.Read, FileShare.Read))
            {
                sendMsg.Invoke(f.Chat, null);
                Pump(() => !(bool)Field(f.Chat, "textSending"), "R1: 等待写失败返回超时");
                Check(f.Inbox.IsEmpty, "R1: 文本写失败不应投递到对端");
                Check(editor.Text == "R1编辑器草稿文字", "R1: 文本写失败后草稿丢失");
                var keptReply = Field(f.Chat, "replyTarget") as ChatRecord;
                Check(keptReply != null && keptReply.Packet == 701, "R1: 文本写失败后引用目标丢失");
            }
            sendMsg.Invoke(f.Chat, null);
            Pump(() => f.Inbox.Count == 1 && editor.Text.Length == 0, "R1: 解除故障后从编辑器发送未送达或未清草稿");
            var delivered = f.Inbox.Single();
            Check(delivered.Record.Text == "R1编辑器草稿文字" && delivered.Record.ReplyPacket == 701, "R1: 恢复后正文或引用不符");
            Check(f.Store.History(f.Target.Id, 20).Count(r => r.Outgoing) == 1, "R1: 本机历史应仅有一条发件");
        }

        string crashDir = Path.Combine(baseDir, "crash-recovery");
        Directory.CreateDirectory(crashDir);
        string targetPeerId;
        string recipientBinding;
        using (var init = new Fixture(crashDir))
        {
            targetPeerId = init.Target.Id;
            recipientBinding = init.Target.DeviceId + "/" + init.Target.Fingerprint;
        }
        string selfExe = System.Reflection.Assembly.GetExecutingAssembly().Location;
        var psi = new System.Diagnostics.ProcessStartInfo
        {
            FileName = selfExe,
            Arguments = "--r1-crash-child \"" + crashDir + "\" \"" + targetPeerId + "\" \"" + recipientBinding + "\"",
            UseShellExecute = false,
            CreateNoWindow = true
        };
        using (var proc = System.Diagnostics.Process.Start(psi))
        {
            Check(proc != null && proc.WaitForExit(15000) && proc.ExitCode == 0, "R1: 隔离异常退出子进程失败");
        }
        var coldCheck = new LocalStore(crashDir).History(targetPeerId, 10).Single();
        Check(coldCheck.Packet == 88088 && coldCheck.State == "上次退出，未确认送达" && coldCheck.DeliveryPolicy == SendRetry.Retryable,
            "R1: 异常退出重建后未按预期水合: " + coldCheck.State + "/" + coldCheck.DeliveryPolicy);

        using (var rebuilt = new Fixture(crashDir))
        {
            rebuilt.Online();
            Pump(() => rebuilt.Inbox.Count == 1 && rebuilt.Store.History(rebuilt.Target.Id, 10).Single().State == "已送达",
                "R1: 隔离进程重建后未按原号自动恢复送达");
            var recv = rebuilt.Inbox.Single();
            Check(recv.Record.Packet == 88088 && recv.Record.Text == "R1隔离进程异常退出恢复正文", "R1: 对端收到的消息号或正文不符");
            Check(rebuilt.Store.History(rebuilt.Target.Id, 10).Count(r => r.Outgoing) == 1, "R1: 原号恢复后本机出现重复记录");
        }
    }

    private static void R3RealTlsInterruptContinueBatch(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "r3-tls-interrupt")))
        {
            f.Online();
            f.Local.Settings.AutoRetryTransfers = false;
            var anchor = new ChatRecord { PeerId = f.Target.Id, Packet = 910, Outgoing = false, Sender = "对方", Text = "R3引用源", Time = DateTime.Now, State = "已收到" };
            f.Store.AppendIncoming(anchor);
            var folder = Directory.CreateDirectory(Path.Combine(f.Store.Root, "R3混排目录")).FullName;
            Directory.CreateDirectory(Path.Combine(folder, "子目录中文"));
            Directory.CreateDirectory(Path.Combine(folder, "sub_en"));
            for (int i = 0; i < 40; i++) File.WriteAllText(Path.Combine(folder, "中文_" + i + ".txt"), "cn-" + i);
            for (int i = 0; i < 30; i++) File.WriteAllText(Path.Combine(folder, "english_" + i + ".txt"), "en-" + i);
            for (int i = 0; i < 10; i++) File.WriteAllBytes(Path.Combine(folder, "empty_" + i + ".dat"), new byte[0]);
            for (int i = 0; i < 10; i++) File.WriteAllText(Path.Combine(folder, "子目录中文", "nested_" + i + ".txt"), "subcn-" + i);
            for (int i = 0; i < 10; i++) File.WriteAllText(Path.Combine(folder, "sub_en", "leaf_" + i + ".txt"), "suben-" + i);

            int committedBatches = 0;
            int epochBefore = f.Local.TransportEpoch;
            int epochAfter = epochBefore;
            f.Local.CommitOutgoing = row => {
                int batch = Interlocked.Increment(ref committedBatches);
                if (batch == 3)
                {
                    var wait = System.Diagnostics.Stopwatch.StartNew();
                    while (f.Inbox.Count < 2 && wait.ElapsedMilliseconds < 5000) Thread.Sleep(10);
                    typeof(LanService).GetMethod("ResetNetwork",
                        System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic).Invoke(f.Local, null);
                    epochAfter = f.Local.TransportEpoch;
                    throw new LanService.TransportUnavailableException("回环网络代次切换，旧 TLS 连接已关闭");
                }
                f.Store.Append(row);
            };
            var setReply = typeof(ChatForm).GetMethod("SetReply",
                System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic,
                null, new[] { typeof(ChatRecord) }, null);
            setReply.Invoke(f.Chat, new object[] { anchor });
            var editor = (System.Windows.Forms.TextBoxBase)Field(f.Chat, "editor");
            var attachments = (System.Collections.Generic.List<string>)Field(f.Chat, "attachments");
            editor.Text = "R3真实TLS首批配文";
            attachments.Add(folder);
            typeof(ChatForm).GetMethod("SendMessage",
                System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic,
                null, Type.EmptyTypes, null).Invoke(f.Chat, null);

            Pump(() => Preparations(f.Chat).Any(p => p.ActionText == "继续剩余"), "R3: 真实TLS中断后未出现继续剩余入口");
            Check(epochAfter > epochBefore, "R3: 未实际切换网络代次");
            Check(f.Inbox.Count == 2 && f.Inbox.SelectMany(x => x.Files).Count() == 40, "R3: 中断前应正好提交前40项");

            File.WriteAllText(Path.Combine(folder, "新增不混入.txt"), "should-not-be-sent");
            f.Local.Probe(new System.Net.IPEndPoint(System.Net.IPAddress.Loopback, f.Remote.Port));
            Pump(() => f.Local.Peers.Any(p => p.DeviceId == f.Remote.Settings.DeviceId && p.Online), "R3: 切网后联系人未重新上线");
            Action resume = Preparations(f.Chat).Single(p => p.ActionText == "继续剩余").Submit;
            resume();
            resume();
            Pump(() => f.Inbox.Count == 5 && !f.Chat.HasPreparingSends, "R3: 真实TLS恢复连点继续后未发完5批");
            var rows = f.Inbox.Select(item => item.Record).ToArray();
            var files = f.Inbox.SelectMany(item => item.Files).ToArray();
            Check(files.Length == 100 && files.Select(x => x.RelativePath).Distinct().Count() == 100, "R3: 100项路径重复或遗漏: " + files.Length);
            Check(files.Count(x => x.Size == 0) == 10, "R3: 0字节空文件数不符");
            Check(files.All(x => x.Name != "新增不混入.txt"), "R3: 续发混入了新增文件");
            Check(rows.Count(r => r.Text.Contains("R3真实TLS首批配文")) == 1, "R3: 配文重复");
            Check(rows.Count(r => r.ReplyPacket == 910) == 1, "R3: 引用重复");

            string deletedFolder = Directory.CreateDirectory(Path.Combine(f.Store.Root, "R3变更目录")).FullName;
            for (int i = 0; i < 25; i++) File.WriteAllText(Path.Combine(deletedFolder, "chg_" + i + ".txt"), "c" + i);
            int subCalls = 0;
            f.Local.CommitOutgoing = row => {
                int call = Interlocked.Increment(ref subCalls);
                if (call == 2)
                {
                    File.Delete(Path.Combine(deletedFolder, "chg_24.txt"));
                    typeof(LanService).GetMethod("ResetNetwork",
                        System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic).Invoke(f.Local, null);
                    throw new LanService.TransportUnavailableException("回环切网中断变更测试");
                }
                f.Store.Append(row);
            };
            Check(f.Chat.ForwardContent("来源变化测试", new[] { deletedFolder }), "R3: 未提交变更测试目录");
            Pump(() => Preparations(f.Chat).Any(p => p.ActionText == "继续剩余"), "R3: 变更测试未进入继续剩余");
            f.Local.Probe(new System.Net.IPEndPoint(System.Net.IPAddress.Loopback, f.Remote.Port));
            Pump(() => f.Local.Peers.Any(p => p.DeviceId == f.Remote.Settings.DeviceId && p.Online), "R3: 变更测试未重新上线");
            int beforeRevoke = f.Inbox.Count;
            f.Local.ForgetSecurity(f.Target);
            Preparations(f.Chat).Single(p => p.ActionText == "继续剩余").Submit();
            Pump(() => !f.Chat.HasPreparingSends, "R3: 撤信后继续剩余未终止");
            Check(f.Inbox.Count == beforeRevoke, "R3: 撤信后不应继续投递剩余批次");
        }
    }

    private static void R4LargeBatchRedownloadAndMixed(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "r4-large-batch")))
        {
            f.Online();
            string srcDir = Directory.CreateDirectory(Path.Combine(f.Store.Root, "r4-src")).FullName;
            var paths = new string[10];
            for (int i = 0; i < 10; i++)
            {
                paths[i] = Path.Combine(srcDir, "item-" + i + ".bin");
                File.WriteAllBytes(paths[i], Encoding.UTF8.GetBytes("R4-PAYLOAD-" + i + "-" + new string('z', 256)));
            }
            var recipient = new Peer
            {
                DeviceId = f.Local.Settings.DeviceId, Fingerprint = f.Local.Security.Fingerprint,
                Login = "local", Endpoint = new System.Net.IPEndPoint(System.Net.IPAddress.Loopback, f.Local.Port)
            };
            var savedReceipts = new System.Collections.Concurrent.ConcurrentDictionary<int, bool>();
            f.Remote.TransferChanged += (rec, fileId, pct, st, bps) => {
                if (rec.Outgoing && st == "对方已校验保存") savedReceipts[fileId] = true;
            };
            var sent = f.Remote.SendMessage(recipient, "R4十项批次", paths);
            Pump(() => f.Store.IncomingAttachments(f.Target.Id, sent.Packet).Count == 1, "R4: 10项邀请未落盘");
            var record = f.Store.IncomingAttachments(f.Target.Id, sent.Packet).Single();
            var target = f.Local.Peers.Single(p => p.DeviceId == f.Target.DeviceId);
            Directory.CreateDirectory(f.Local.Settings.ReceiveFolder);

            for (int i = 0; i < 10; i++)
            {
                var file = record.Transfers[i];
                string dest = Path.Combine(f.Local.Settings.ReceiveFolder, file.Name);
                var task = f.Local.ReceiveFileAsync(target, sent.Packet,
                    new Attachment { Id = file.Id, Name = file.Name, Size = file.Size, Sha256 = file.Sha256 },
                    dest, null, CancellationToken.None);
                Pump(() => task.IsCompleted, "R4: 第 " + i + " 项接收超时");
                string saved = task.GetAwaiter().GetResult();
                file.LocalPath = saved;
                file.Percent = 100;
                file.SetReceiveStatus("已保存", ReceiveRetry.Stopped);
                file.MarkCurrent();
            }
            record.LocalFiles = record.Transfers.Select(t => t.LocalPath).ToArray();
            record.State = ChatRecord.ReceivedBatchStatus(record.Transfers);
            f.Store.Append(record);
            Check(record.State == "已接收 10 / 10" || record.State == "已保存", "R4: 10项收完汇总不符: " + record.State);
            Pump(() => savedReceipts.Count == 10, "R4: 发送端应收到全部10项校验保存回执，实际=" + savedReceipts.Count);

            for (int i = 0; i < 2; i++) f.Store.DeleteReceivedFile(record, record.Transfers[i].LocalPath, true, i);
            var after2 = f.Store.IncomingAttachments(f.Target.Id, sent.Packet).Single();
            int savedAfter2 = after2.Transfers.Count(t => t.Status == "已保存");
            int deletedAfter2 = after2.Transfers.Count(t => t.Status == "本机文件已删除");
            Check(savedAfter2 == 8 && deletedAfter2 == 2 && savedAfter2 + deletedAfter2 == 10,
                "R4: 删2项后计数错误 saved=" + savedAfter2 + " deleted=" + deletedAfter2);
            Check(after2.State.Contains("10 / 10") && after2.State.Contains("2"), "R4: 删2项后摘要应维持10/10且注明本机删除: " + after2.State);

            for (int i = 2; i < 10; i++) f.Store.DeleteReceivedFile(after2, after2.Transfers[i].LocalPath, true, i);
            var afterAll = f.Store.IncomingAttachments(f.Target.Id, sent.Packet).Single();
            Check(afterAll.Transfers.Count(t => t.Status == "已保存") == 0 && afterAll.Transfers.Count(t => t.Status == "本机文件已删除") == 10,
                "R4: 全删后保留数应为0、已删除为10");
            Check(afterAll.State.Contains("10 / 10") || afterAll.State.Contains("本机文件已删除"), "R4: 全删后摘要异常: " + afterAll.State);

            var redl = afterAll.Transfers[0];
            redl.Percent = 40;
            redl.SetReceiveStatus("接收中", ReceiveRetry.Active);
            string redlSummary = ChatRecord.ReceivedBatchStatus(afterAll.Transfers);
            Check(redlSummary.Contains("接收") || redlSummary.Contains("10"), "R4: 重收状态摘要异常: " + redlSummary);
            string redlDest = Path.Combine(f.Local.Settings.ReceiveFolder, "redl-0.bin");
            var redlTask = f.Local.ReceiveFileAsync(target, sent.Packet,
                new Attachment { Id = redl.Id, Name = redl.Name, Size = redl.Size, Sha256 = redl.Sha256 },
                redlDest, null, CancellationToken.None);
            Pump(() => redlTask.IsCompleted, "R4: 重收超时");
            redl.LocalPath = redlTask.GetAwaiter().GetResult();
            redl.Percent = 100;
            redl.SetReceiveStatus("已保存", ReceiveRetry.Stopped);
            Check(File.ReadAllBytes(redl.LocalPath).SequenceEqual(File.ReadAllBytes(paths[0])), "R4: 重收字节不符");
            Check(afterAll.Transfers.Count(t => t.Status == "已保存") == 1 && afterAll.Transfers.Count(t => t.Status == "本机文件已删除") == 9,
                "R4: 重收后保留数应为1、其余9项保持本机已删除");

            var mixed = new[]
            {
                new FileTransferState { Id = 0, Name = "m0", Status = "已保存", Percent = 100, LocalPath = Path.Combine(f.Local.Settings.ReceiveFolder, "m0"), ReceiveRetryCode = 0 },
                new FileTransferState { Id = 1, Name = "m1", Status = "本机文件已删除", ReceiveRetryCode = 0 },
                new FileTransferState { Id = 2, Name = "m2", Status = "已拒绝", ReceiveRetryCode = 0 },
                new FileTransferState { Id = 3, Name = "m3", Status = "对方已取消发送", ReceiveRetryCode = 0 },
                new FileTransferState { Id = 4, Name = "m4", Status = "待接收 · 点击接收", ReceiveRetryCode = 1 }
            };
            string beforeEnd = ChatRecord.ReceivedBatchStatus(mixed);
            Check(beforeEnd.Contains("2 / 5") && beforeEnd.Contains("已拒绝 1") && beforeEnd.Contains("对方已取消发送 1"),
                "R4: 混合未终结汇总不符: " + beforeEnd);
            mixed[4].SetReceiveStatus("已拒绝", ReceiveRetry.Stopped);
            string afterEnd = ChatRecord.ReceivedBatchStatus(mixed);
            Check(afterEnd.Contains("2 / 5") && afterEnd.Contains("已拒绝 2") && !afterEnd.Contains("接收中"),
                "R4: 混合终结后汇总不符: " + afterEnd);
        }
    }
}
