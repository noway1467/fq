using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using FeiqLight;

internal static class Recheck128Tests
{
    private static readonly List<Exception> uiErrors = new List<Exception>();
    private static void Check(bool value, string reason) { if (!value) throw new Exception(reason); }
    private static T Field<T>(object target, string name)
    {
        return (T)target.GetType().GetField(name,
            BindingFlags.Instance | BindingFlags.NonPublic | BindingFlags.Public).GetValue(target);
    }
    private static void Click(object window, string name)
    {
        Field<Button>(window, name).PerformClick();
        Application.DoEvents();
    }
    private static void Snapshot(Form window, string path)
    {
        window.Refresh();
        Application.DoEvents();
        using (var image = new Bitmap(window.Width, window.Height))
        {
            window.DrawToBitmap(image, new Rectangle(Point.Empty, window.Size));
            image.Save(path);
        }
    }
    private static IEnumerable<Control> Controls(Control control)
    {
        yield return control;
        foreach (Control child in control.Controls)
            foreach (Control nested in Controls(child)) yield return nested;
    }
    private static void Pump(Func<bool> ready, string reason)
    {
        var watch = System.Diagnostics.Stopwatch.StartNew();
        while (!ready() && watch.ElapsedMilliseconds < 10000)
        {
            Application.DoEvents();
            Thread.Sleep(20);
        }
        Check(ready(), reason);
    }
    private static void Invoke(object target, string name, params object[] arguments)
    {
        target.GetType().GetMethod(name, BindingFlags.Instance | BindingFlags.NonPublic).Invoke(target, arguments);
    }
    private static Peer Contact(string name, bool online = true, bool hidden = false)
    {
        return new Peer { Login = name, Nickname = name, Endpoint = new IPEndPoint(IPAddress.Loopback, 2425),
            Online = online, Hidden = hidden };
    }
    private static void VisibleRecipients(string root)
    {
        var store = new LocalStore(Path.Combine(root, "recipients"));
        var settings = new AppSettings { CloseToTray = false, Notifications = false, AutoCheckUpdates = false };
        using (var node = new LanService(settings, 2425, true, "recheck128"))
        using (var main = new MainForm(node, store))
        {
            Peer visible = Contact("可见 English"), hidden = Contact("已隐藏", true, true), offline = Contact("离线", false);
            var peers = Field<Dictionary<string, Peer>>(node, "peers");
            foreach (Peer peer in new[] { visible, hidden, offline }) peers[peer.Id] = peer;
            Check(main.OnlineVisiblePeers().SequenceEqual(new[] { visible }), "在线可见联系人筛选错误");
            main.Show();
            Action<Action> inspectPicker = open =>
            {
                Exception failure = null;
                bool checkedDialog = false;
                using (var timer = new System.Windows.Forms.Timer { Interval = 30 })
                {
                    timer.Tick += delegate
                    {
                        var dialog = Application.OpenForms.OfType<ForwardDialog>().FirstOrDefault();
                        if (dialog == null) return;
                        timer.Stop();
                        try
                        {
                            var rows = Controls(dialog).OfType<ListBox>().Single().Items.Cast<string>().ToArray();
                            Check(rows.Length == 1 && rows[0].Contains(visible.Nickname), "选择列表混入隐藏或离线联系人");
                            checkedDialog = true;
                        }
                        catch (Exception error) { failure = error; }
                        finally { dialog.DialogResult = DialogResult.Cancel; }
                    };
                    timer.Start();
                    open();
                    if (failure != null) throw failure;
                    Check(checkedDialog, "没有打开联系人选择框");
                }
            };
            inspectPicker(() => main.Forward(new ChatRecord { Text = "合成转发内容" }));
            string source = Path.Combine(store.Root, "分享.txt");
            File.WriteAllText(source, "合成分享内容");
            WindowsShare.Enqueue(store.Root, new[] { source });
            typeof(MainForm).GetField("started", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(main, true);
            inspectPicker(() => typeof(System.Windows.Forms.Timer)
                .GetMethod("OnTick", BindingFlags.Instance | BindingFlags.NonPublic)
                .Invoke(Field<System.Windows.Forms.Timer>(main, "shareTimer"), new object[] { EventArgs.Empty }));
            using (var restore = new ForwardDialog(new[] { hidden }, -1))
                Check(Controls(restore).OfType<ListBox>().Single().Items.Count == 1, "恢复隐藏联系人入口被错误过滤");
            main.ExitApplication();
        }
    }
    private static void PaddedPairingCode()
    {
        string code = "feiq://pair/v1?id=" + new string('1', 32) + "&fp=" + new string('a', 64)
            + "&ep=192.168.1.20:2425";
        foreach (string value in new[] { code, "  " + code + " \r\n", " 127.0.0.1:3425 " })
        {
            using (var dialog = new AddressDialog(2425))
            {
                dialog.Show();
                Field<TextBox>(dialog, "address").Text = value;
                ((Button)dialog.AcceptButton).PerformClick();
                Check(dialog.DialogResult == DialogResult.OK, "首尾空白没有被裁剪");
                if (value.Contains("feiq://")) Check(dialog.ConnectionString == code, "连接码分流或归一化错误");
                else Check(dialog.Endpoint.Port == 3425, "正常 IP 路径受影响");
            }
        }
        bool rejected = false;
        try { PairingCode.Parse(code.Replace("pair/v1", "pair/ v1")); }
        catch (IOException) { rejected = true; }
        Check(rejected, "连接码内部空白被错误放行");
    }
    private static LanService PairingNode(string root, string name)
    {
        int port;
        using (var socket = new System.Net.Sockets.UdpClient(new IPEndPoint(IPAddress.Loopback, 0)))
            port = ((IPEndPoint)socket.Client.LocalEndPoint).Port;
        var settings = new AppSettings
        {
            CloseToTray = false, Notifications = false, AutoCheckUpdates = false,
            ReceiveFolder = Path.Combine(root, name + "-received"), Nickname = name
        };
        return new LanService(settings, port, true, name);
    }

    private static void ScannedPairingWindow(string root, string output)
    {
        var store = new LocalStore(Path.Combine(root, "pairing-" + Guid.NewGuid().ToString("N")));
        using (var receiver = PairingNode(store.Root, "receiver"))
        using (var main = new MainForm(receiver, store))
        {
            main.Show();
            receiver.ConfigureSecurity(store.Root, main.ConfirmSecurity);
            receiver.Start();
            // 仅用于生成展示码，通信仍走实际回环监听端口。
            Field<List<LanNetwork.Link>>(receiver, "links").Add(new LanNetwork.Link
            {
                Address = IPAddress.Parse("192.168.1.8"), Mask = IPAddress.Parse("255.255.255.0")
            });
            typeof(MainForm).GetField("started", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(main, true);
            using (var scanner = PairingNode(store.Root, "scanner"))
            {
                scanner.ConfigureSecurity(Path.Combine(store.Root, "scanner"), (name, digits) => false);
                scanner.Start();
                var code = new PairingCode
                {
                    DeviceId = receiver.Settings.DeviceId, Fingerprint = receiver.Security.Fingerprint,
                    Endpoints = new[] { new IPEndPoint(IPAddress.Loopback, receiver.Port) }
                };
                Exception failure = null;
                bool completed = false;
                main.BeginInvoke((Action)delegate
                {
                    var address = Application.OpenForms.OfType<AddressDialog>().Single();
                    try
                    {
                        var own = Controls(address).OfType<Button>().Single(b => b.Text == "我的连接二维码");
                        var input = Field<TextBox>(address, "address");
                        input.Text = "保留 English 123";
                        Action previous = null;
                        Action<Action<ConnectionCodeDialog>> inspect = check =>
                        {
                            address.BeginInvoke((Action)delegate
                            {
                                var qr = Application.OpenForms.OfType<ConnectionCodeDialog>().Single();
                                try
                                {
                                    Pump(() => receiver.ScannedPairingCompleted != null, "二维码没有登记成功通知");
                                    check(qr);
                                }
                                catch (Exception error) { failure = error; }
                                finally { if (qr.DialogResult == DialogResult.None) qr.DialogResult = DialogResult.Cancel; }
                            });
                            own.PerformClick();
                            if (failure != null) throw failure;
                            Check(receiver.ScannedPairingCompleted == null, "关闭二维码后仍保留回调");
                            Check(address.Visible && input.Text == "保留 English 123" && main.Visible, "关闭二维码影响了父窗口");
                        };
                        Theme.Configure(true, "blue");
                        inspect(qr =>
                        {
                            previous = receiver.ScannedPairingCompleted;
                            Snapshot(qr, Path.Combine(output, "pairing-qr-dark.png"));
                        });
                        Theme.Configure(false, "blue");
                        Peer peer = null;
                        inspect(qr =>
                        {
                            previous();
                            Application.DoEvents();
                            Check(qr.DialogResult == DialogResult.None, "旧回调关闭了新二维码");
                            Snapshot(qr, Path.Combine(output, "pairing-qr.png"));
                            bool owned = false;
                            bool allow = false;
                            using (var timer = new System.Windows.Forms.Timer { Interval = 30 })
                            {
                                timer.Tick += delegate
                                {
                                    var prompt = Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault();
                                    if (prompt == null) return;
                                    owned = prompt.Owner == qr && prompt.Text == "扫码配对请求";
                                    ((Button)(allow ? prompt.AcceptButton : prompt.CancelButton)).PerformClick();
                                };
                                timer.Start();
                                Task<Peer> denied = Task.Run(() => scanner.PairFromCode(code));
                                Pump(() => denied.IsCompleted, "拒绝扫码配对超时");
                                Check(denied.IsFaulted && denied.Exception.GetBaseException() is SecureIdentity.TrustException,
                                    "取消后仍完成配对或未正确识别拒绝");
                                Application.DoEvents();
                                Check(qr.DialogResult == DialogResult.None && owned, "拒绝配对后二维码被关闭或确认框归属错误");
                                allow = true;
                                owned = false;
                                Task<Peer> pairing = Task.Run(() => scanner.PairFromCode(code));
                                Pump(() => pairing.IsCompleted, "回环扫码配对超时");
                                peer = pairing.GetAwaiter().GetResult();
                            }
                            Check(owned && peer != null, "扫码确认窗口归属或配对结果错误");
                            Pump(() => qr.DialogResult == DialogResult.OK, "连接成功后二维码没有自动关闭");
                        });
                        inspect(qr =>
                        {
                            scanner.VerifyPeer(peer);
                            Application.DoEvents();
                            Check(qr.DialogResult == DialogResult.None, "普通身份核验关闭了二维码");
                        });
                        completed = true;
                    }
                    catch (Exception error) { failure = error; }
                    finally { address.DialogResult = DialogResult.Cancel; }
                });
                Invoke(main, "AddPeer");
                if (failure != null) throw failure;
                Check(completed, "未执行扫码窗口检查");
            }
            main.ExitApplication();
        }
    }
    private static void LegacyMedia(string root, string output)
    {
        var store = new LocalStore(Path.Combine(root, "legacy-media"));
        Peer peer = Contact("旧媒体");
        string imagePath = Path.Combine(store.Root, "旧图片 English.png");
        using (var bitmap = new Bitmap(120, 80))
        {
            using (Graphics graphics = Graphics.FromImage(bitmap)) graphics.Clear(Color.CornflowerBlue);
            bitmap.Save(imagePath);
        }
        var record = new ChatRecord { PeerId = peer.Id, Packet = 128, Text = "旧媒体", Sender = "旧设备",
            Time = DateTime.UtcNow, State = "已保存", HasAttachments = true,
            AttachmentNames = new[] { Path.GetFileName(imagePath) }, LocalFiles = new[] { imagePath } };
        store.Append(record);
        foreach (bool dark in new[] { false, true })
        {
            Theme.Configure(dark, "blue");
            using (var dialog = new HistoryDialog(store, peer, null, "", true))
            {
                dialog.Show();
                var grid = Controls(dialog).OfType<MediaBrowserGrid>().Single();
                Rectangle preview = grid.PreviewBounds(0);
                int x = preview.Left + preview.Width / 2;
                int y = preview.Top + preview.Height / 2;
                using (var bitmap = new Bitmap(grid.Width, grid.Height))
                {
                    Pump(() =>
                    {
                        grid.DrawToBitmap(bitmap, grid.ClientRectangle);
                        return bitmap.GetPixel(x, y).ToArgb() == Color.CornflowerBlue.ToArgb();
                    }, "旧媒体未从本机路径加载正确缩略图");
                    Check(bitmap.GetPixel(0, 0).ToArgb() == Theme.Wallpaper.ToArgb(), "媒体与历史背景不一致");
                }
                Check(grid.AccessibilityObject.GetChild(0).Name == Path.GetFileName(imagePath), "旧文件名未展示");
                Snapshot(dialog, Path.Combine(output, "legacy-media-" + (dark ? "dark" : "light") + ".png"));
                var click = new MouseEventArgs(MouseButtons.Left, 1, x, y, 0);
                Invoke(grid, "OnMouseDown", click);
                Invoke(grid, "OnMouseUp", click);
                Check(dialog.LocatedRecord.Packet == 128, "媒体点击未定位原消息");
            }
        }
    }
    private static void RestoredDraftChanges(string root)
    {
        var store = new LocalStore(Path.Combine(root, "draft"));
        var settings = new AppSettings { CloseToTray = false, Notifications = false, AutoCheckUpdates = false };
        using (var node = new LanService(settings, 2425, true, "recheck128"))
        using (var main = new MainForm(node, store))
        {
            Peer peer = Contact("草稿", false);
            main.Show();
            main.OpenChat(peer);
            ChatForm chat = main.ActiveChat;
            string source = Path.Combine(store.Root, "原附件.txt");
            File.WriteAllText(source, "保留原附件");
            string draftId = Guid.NewGuid().ToString("N");
            Type queuedType = typeof(ChatForm).GetNestedType("QueuedSend", BindingFlags.NonPublic);
            object request = Activator.CreateInstance(queuedType, true);
            Action<string, object> set = (name, value) => queuedType.GetField(name,
                BindingFlags.Instance | BindingFlags.NonPublic).SetValue(request, value);
            set("DraftId", draftId);
            set("FromEditor", true);
            set("DetachedDraft", true);
            set("Text", "恢复配文");
            set("Paths", new[] { source });
            Invoke(chat, "RestorePreparedDraft", request);
            Field<System.Windows.Forms.Timer>(chat, "draftTimer").Stop();
            var quote = new ChatRecord { PeerId = peer.Id, Packet = 299, Sender = "引用者", Text = "引用 English" };
            Invoke(chat, "SetReply", quote);
            Check(new LocalStore(store.Root).LoadPreparationDrafts(peer.Id)[draftId].ReplyPacket == 299,
                "修改引用后没有立即写盘");
            Invoke(chat, "SetReply", new object[] { null });
            Check(new LocalStore(store.Root).LoadPreparationDrafts(peer.Id)[draftId].ReplyPacket == 0,
                "取消引用没有立即写盘");
            IDataObject previous = Clipboard.GetDataObject();
            try
            {
                using (var bitmap = new Bitmap(32, 24)) Clipboard.SetImage(bitmap);
                Invoke(chat, "PasteClipboard");
                ChatRecord saved = new LocalStore(store.Root).LoadPreparationDrafts(peer.Id)[draftId];
                Check(saved.GetLocalFiles().Length == 2 && saved.GetLocalFiles().All(File.Exists),
                    "粘图后未立即保存路径和文件");
                Invoke(chat, "SetReply", quote);
                saved = new LocalStore(store.Root).LoadPreparationDrafts(peer.Id)[draftId];
                Check(saved.ReplyPacket == 299 && saved.GetLocalFiles().Length == 2, "引用和图片互相覆盖");
            }
            finally
            {
                if (previous != null) Clipboard.SetDataObject(previous, true);
                else Clipboard.Clear();
                ((CancellationTokenSource)queuedType.GetField("Cancellation",
                    BindingFlags.Instance | BindingFlags.NonPublic).GetValue(request)).Dispose();
                main.ExitApplication();
            }
        }
    }
    private static object PreparedDraft(LocalStore store, Peer peer, string text, long replyPacket)
    {
        Type type = typeof(ChatForm).GetNestedType("QueuedSend", BindingFlags.NonPublic);
        object request = Activator.CreateInstance(type, true);
        string id = Guid.NewGuid().ToString("N");
        var reply = new ChatRecord {PeerId = peer.Id, Packet = replyPacket, Sender = "引用者", Text = "引用" + replyPacket};
        foreach (var item in new Dictionary<string, object>
        {
            {"DraftId", id}, {"FromEditor", true}, {"DetachedDraft", true}, {"Text", text}, {"Paths", new string[0]},
            {"Reply", reply}, {"Title", "未发送批次"}, {"BadgeName", "长文本.txt"}
        }) type.GetField(item.Key, BindingFlags.Instance | BindingFlags.NonPublic).SetValue(request, item.Value);
        store.SavePreparationDraft(peer.Id, id, new ChatRecord
        {
            PeerId = peer.Id, Text = text, LocalFiles = new string[0], ReplyPacket = replyPacket,
            ReplySender = reply.Sender, ReplyPreview = reply.Text
        });
        return request;
    }
    private static void DraftHandoff(string root, bool locked, bool keepText)
    {
        string suffix = locked ? "locked" : keepText ? "occupied" : "three";
        var store = new LocalStore(Path.Combine(root, "handoff-" + suffix));
        var settings = new AppSettings {CloseToTray = false, Notifications = false, AutoCheckUpdates = false};
        using (var node = new LanService(settings, 2425, true, "handoff"))
        using (var main = new MainForm(node, store))
        {
            Peer peer = Contact("批次交接", false);
            main.Show();
            main.OpenChat(peer);
            ChatForm chat = main.ActiveChat;
            var editor = Field<ChatEditor>(chat, "editor");
            object first = PreparedDraft(store, peer, new string('A', 17000), 101);
            object second = PreparedDraft(store, peer, new string('B', 17001), 102);
            object third = PreparedDraft(store, peer, new string('C', 17002), 103);
            string firstId = Field<string>(first, "DraftId"), secondId = Field<string>(second, "DraftId");
            string thirdId = Field<string>(third, "DraftId");
            object queue = Field<object>(chat, "sendQueue");
            Type requestType = first.GetType();
            object active = Activator.CreateInstance(requestType, true);
            requestType.GetField("Paths", BindingFlags.Instance | BindingFlags.NonPublic)
                .SetValue(active, new string[0]);
            Action<object> enqueue = request => queue.GetType().GetMethod("Enqueue").Invoke(queue, new[] {request});
            var activeField = typeof(ChatForm).GetField("activeSend", BindingFlags.Instance | BindingFlags.NonPublic);
            FileStream heldFile = null;
            try
            {
                Invoke(chat, "RestorePreparedDraft", first);
                enqueue(active);
                enqueue(second);
                enqueue(third);
                activeField.SetValue(chat, active);
                editor.Text = keepText ? "正在编辑的新草稿" : "";
                Field<System.Windows.Forms.Timer>(chat, "draftTimer").Stop();
                if (locked)
                {
                    string firstPath = Directory.GetFiles(store.HistoryRoot, "*.prepare-" + firstId + ".json").Single();
                    heldFile = new FileStream(firstPath, FileMode.Open, FileAccess.Read, FileShare.None);
                }
                Invoke(chat, "CancelPreparingSend", second);
                Invoke(chat, "CancelPreparingSend", second);
                if (locked || keepText)
                {
                    Check(Object.ReferenceEquals(first, Field<object>(chat, "editorPreparationDraft")),
                        "无法交接时仍替换了旧草稿归属");
                    Check(editor.Text == (keepText ? "正在编辑的新草稿" : ""), "等待批次覆盖了编辑器");
                    var failed = (System.Collections.IList)Field<object>(chat, "failedPreparations");
                    Check(failed.Count == 1 && Object.ReferenceEquals(failed[0], second), "失败批次未单独保留或重复登记");
                    if (heldFile != null)
                    {
                        heldFile.Dispose();
                        heldFile = null;
                    }
                    var saved = new LocalStore(store.Root).LoadPreparationDrafts(peer.Id);
                    Check(saved[firstId].Text.Length == 17000 && saved[secondId].Text.Length == 17001,
                        "交接受阻时两份磁盘草稿互相覆盖");
                    if (locked)
                    {
                        chat.SaveDraft();
                        Check(!new LocalStore(store.Root).LoadPreparationDrafts(peer.Id).ContainsKey(firstId),
                            "文件锁解除后旧草稿不能重试清理");
                        Check(new LocalStore(store.Root).LoadPreparationDrafts(peer.Id)[secondId].ReplyPacket == 102,
                            "锁解除后待恢复批次引用丢失");
                    }
                }
                else
                {
                    var saved = new LocalStore(store.Root).LoadPreparationDrafts(peer.Id);
                    Check(!saved.ContainsKey(firstId) && saved[secondId].Text.Length == 17001
                        && saved[secondId].ReplyPacket == 102, "第二批覆盖第一批或旧草稿未清理");
                    editor.Clear();
                    Field<System.Windows.Forms.Timer>(chat, "draftTimer").Stop();
                    Invoke(chat, "CancelPreparingSend", third);
                    saved = new LocalStore(store.Root).LoadPreparationDrafts(peer.Id);
                    Check(saved.Count == 1 && saved[thirdId].Text.Length == 17002
                        && saved[thirdId].ReplyPacket == 103, "三批连续交接留下重复草稿或串写引用");
                    main.CloseChat(chat);
                    Check(new LocalStore(store.Root).LoadPreparationDrafts(peer.Id).Count == 1,
                        "关闭会话后又写回旧批次");
                }
            }
            finally
            {
                if (heldFile != null) heldFile.Dispose();
                queue.GetType().GetMethod("Clear").Invoke(queue, null);
                activeField.SetValue(chat, null);
                main.ExitApplication();
                foreach (object request in new[] {first, second, third, active})
                    Field<CancellationTokenSource>(request, "Cancellation").Dispose();
            }
        }
    }
    private static void GuestTextReopen(string root, string output)
    {
        foreach (bool dark in new[] { false, true })
        {
            Theme.Configure(dark, "blue");
            var store = new LocalStore(Path.Combine(root, "guest-" + dark));
            var settings = new AppSettings { CloseToTray = false, Notifications = false,
                AutoCheckUpdates = false, ReceiveFolder = Path.Combine(store.Root, "received") };
            using (var node = new LanService(settings, 2425, true, "recheck128"))
            using (var main = new MainForm(node, store))
            using (var window = new GuestWindow(main, node))
            {
                main.Show();
                window.Show();
                Application.DoEvents();
                Field<ToggleSwitch>(window, "allowText").Checked = true;
                Click(window, "start");
                GuestTransfer session = Field<GuestTransfer>(window, "session");
                Check(session != null && session.Active, "隔离文本会话未启动");
                try
                {
                    Click(window, "textTransfer");
                    var text = Field<GuestTextWindow>(window, "textWindow");
                    Check(text != null && text.Visible, "文本窗口未显示");
                    Field<ChatEditor>(text, "draft").Text = "草稿 English 😀 " + new string('长', 180);
                    Click(window, "textTransfer");
                    Check(Object.ReferenceEquals(text, Field<GuestTextWindow>(window, "textWindow")), "重复创建了窗口");
                    text.WindowState = FormWindowState.Minimized;
                    Application.DoEvents();
                    Click(window, "textTransfer");
                    Check(text.WindowState == FormWindowState.Normal && text.Visible, "最小化窗口没有恢复");
                    Check(Field<ChatEditor>(text, "draft").Text.StartsWith("草稿 English"), "重复打开丢失草稿");
                    Snapshot(text, Path.Combine(output, "guest-text-" + (dark ? "dark" : "light") + ".png"));
                    text.Close();
                    Click(window, "textTransfer");
                    Check(!Object.ReferenceEquals(text, Field<GuestTextWindow>(window, "textWindow")), "关闭后未重新创建");
                }
                finally
                {
                    session.End(GuestTransfer.StopReason.Manual);
                }
                main.ExitApplication();
            }
        }
    }
    [STAThread]
    public static int Main(string[] args)
    {
        Application.EnableVisualStyles();
        Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
        Application.ThreadException += (sender, error) => uiErrors.Add(error.Exception);
        string root = Path.GetFullPath(args[0]), output = Path.GetFullPath(args[1]);
        string filter = args.Length > 2 ? args[2] : "";
        Directory.CreateDirectory(root);
        Directory.CreateDirectory(output);
        int passed = 0, failed = 0;
        Action<string, Action> run = (name, test) =>
        {
            if (!filter.Split('|').Any(name.Contains)) return;
            try
            {
                int previousErrors = uiErrors.Count;
                test();
                Check(uiErrors.Count == previousErrors, "UI 线程异常：" + String.Join("\n", uiErrors));
                passed++;
                Console.WriteLine("PASS " + name);
            }
            catch (Exception error)
            {
                failed++;
                Console.WriteLine("FAIL " + name + ": " + error);
            }
        };
        run("A 文本互传重复打开、最小化恢复与关闭后重开", () => GuestTextReopen(root, output));
        run("C Windows 转发和系统分享排除隐藏联系人", () => VisibleRecipients(root));
        run("C 连接码首尾空白与 IP 分流", PaddedPairingCode);
        run("C 扫码配对成功仅关闭本次二维码", () => ScannedPairingWindow(root, output));
        run("C 旧格式历史媒体渲染与定位", () => LegacyMedia(root, output));
        run("C 恢复草稿改引用及粘图立即写盘", () => RestoredDraftChanges(root));
        run("D 三批恢复草稿连续取消不串写且清理旧副本", () => DraftHandoff(root, false, false));
        run("D 草稿文件占用时保留两批且解除后可清理", () => DraftHandoff(root, true, false));
        run("D 已有正文时取消另一批不覆盖草稿", () => DraftHandoff(root, false, true));
        Console.WriteLine("RESULT passed=" + passed + " failed=" + failed);
        return failed == 0 && passed > 0 ? 0 : 1;
    }
}
