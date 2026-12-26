using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static partial class TransferFeatureTests
    {
        [DllImport("user32.dll")]
        private static extern IntPtr GetWindow(IntPtr window, int command);

        private static bool Above(Form front, Form back)
        {
            const int next = 2;
            var visited = new HashSet<IntPtr>();
            for (IntPtr handle = front.Handle; handle != IntPtr.Zero && visited.Add(handle); handle = GetWindow(handle, next))
                if (handle == back.Handle) return true;
            return false;
        }

        private static void TransferOperationsRegression()
        {
            foreach (bool dark in new[]
            {
                false,
                true
            }

            )
            {
                Theme.Configure(dark, "blue");
                var store = new LocalStore(Path.Combine(root, "transfer-actions-" + dark));
                var settings = new AppSettings
                {
                    CloseToTray = false,
                    Notifications = false,
                    AutoReceiveFiles = false,
                    ReceiveFolder = Path.Combine(store.Root, "received"),
                    Conversations = new[]
                    {
                        new SavedConversation
                        {
                            Endpoint = "127.0.0.1:" + FreePort(),
                            Login = "actions-peer",
                            Nickname = "传输操作设备"
                        }
                    }
                };
                using (var network = new LanService(settings, FreePort(), true, "transfer-actions"))
                using (var main = new MainForm(network, store))
                using (var window = new TransferWindow(main))
                {
                    Peer peer = network.Peers.Single();
                    string saved = Path.Combine(store.Root, "聊天接收.txt"), guestFile = Path.Combine(store.Root, "访客接收.txt");
                    File.WriteAllText(saved, "saved");
                    File.WriteAllText(guestFile, "guest");
                    var file = new FileTransferState
                    {
                        Id = 0,
                        Name = "拒绝.bin",
                        Status = "已暂停",
                        Size = 4096,
                        Modified = 1,
                        Sha256 = new string ('a', 64),
                        RelativePath = "拒绝/空子目录/拒绝.bin",
                        Percent = 30
                    };
                    var record = new ChatRecord
                    {
                        PeerId = peer.Id,
                        Packet = 101,
                        Text = "混合状态邀请",
                        Sender = peer.Nickname,
                        Time = DateTime.Now,
                        State = "已接收 1 / 3",
                        HasAttachments = true,
                        LocalFiles = new[]
                        {
                            saved
                        },
                        Transfers = new[]
                        {
                            file,
                            new FileTransferState
                            {
                                Id = 1,
                                Name = "聊天接收.txt",
                                LocalPath = saved,
                                Status = "已保存",
                                Percent = 100
                            },
                            new FileTransferState
                            {
                                Id = 2,
                                Name = "之前删除.txt",
                                Status = "本机文件已删除"
                            }
                        }
                    };
                    var canceled = new ChatRecord
                    {
                        PeerId = peer.Id,
                        Packet = 102,
                        Text = "清理暂停断点",
                        Sender = peer.Nickname,
                        Time = DateTime.Now.AddMinutes(-2),
                        HasAttachments = true,
                        Transfers = new[]
                        {
                            new FileTransferState
                            {
                                Id = 0,
                                Name = "暂停.bin",
                                Status = "已暂停",
                                Size = 4096,
                                Modified = 1,
                                Sha256 = new string ('b', 64),
                                RelativePath = "暂停/暂停.bin",
                                Percent = 40
                            }
                        }
                    };
                    var guest = new ChatRecord
                    {
                        PeerId = "browser-guests",
                        Packet = 103,
                        Sender = "浏览器访客",
                        Text = "访客接收记录",
                        Time = DateTime.Now.AddMinutes(-1),
                        State = "已保存",
                        HasAttachments = true,
                        LocalFiles = new[]
                        {
                            guestFile
                        },
                        Transfers = new[]
                        {
                            new FileTransferState
                            {
                                Id = 0,
                                Name = "访客接收.txt",
                                LocalPath = guestFile,
                                Status = "已保存",
                                Percent = 100
                            }
                        }
                    };
                    foreach (ChatRecord item in new[]
                    {
                        record,
                        canceled,
                        guest
                    }

                    )
                    {
                        store.Append(item);
                        main.TrackTransfer(item);
                    }

                    Func<ChatRecord, string> partPath = item =>
                    {
                        FileTransferState state = item.Transfers[0];
                        var attachment = new Attachment
                        {
                            Id = state.Id,
                            Name = state.Name,
                            Size = state.Size,
                            Modified = state.Modified,
                            Sha256 = state.Sha256,
                            RelativePath = state.RelativePath
                        };
                        return LanService.PartialPath(peer, item.Packet, attachment,
                            SendBatch.Destination(settings.ReceiveFolder, attachment));
                    };
                    string rejectedPart = partPath(record), canceledPart = partPath(canceled);
                    File.WriteAllBytes(rejectedPart, new byte[128]);
                    File.WriteAllBytes(canceledPart, new byte[128]);
                    main.Show();
                    window.Show();
                    PumpFor(60);
                    ListBox list = Field<ListBox>(window, "list");
                    Button secondary = Field<Button>(window, "secondary"), more = Field<Button>(window, "more");
                    Check(main.ActiveChat == null && list.SelectedIndex == 0 && secondary.Visible &&
                        secondary.Text == "拒绝" && Field<Button>(window, "action").Text == "继续接收", "默认任务未选中或拒绝次操作缺失");
                    var footer = (TableLayoutPanel)secondary.Parent;
                    Check(footer.ColumnCount == 4 && footer.GetColumn(secondary) == 2 && footer.GetColumn(more) == 3, "次操作未位于主操作和菜单之间");
                    window.ClientSize = new Size(620, 560);
                    Application.DoEvents();
                    foreach (Button button in footer.Controls.OfType<Button>().Where(button => button.Visible))
                        Check(footer.ClientRectangle.Contains(button.Bounds), "窄窗传输操作越界：" + button.Text);
                    SaveSnapshot(window, "transfer-refuse-" + (dark ? "dark" : "light"));
                    if (!dark)
                    {
                        string historyPath = (string)typeof(LocalStore).GetMethod("HistoryPath",
                            BindingFlags.Instance | BindingFlags.NonPublic).Invoke(store, new object[] { peer.Id });
                        bool failedToSave = false;
                        using (File.Open(historyPath, FileMode.Open, FileAccess.Read, FileShare.Read))
                        {
                            try { main.RejectTransfer(record, 0).GetAwaiter().GetResult(); }
                            catch (IOException) { failedToSave = true; }
                        }
                        Check(failedToSave && record.Transfers[0].Status == "已暂停", "写失败提前发布了拒收");
                        Check(File.ReadAllBytes(rejectedPart).Length == 128, "写失败清掉了可重试断点");
                        Check(store.IncomingAttachments(peer.Id, 101).Single().Transfers[0].Status == "已暂停",
                            "写失败后历史与内存不一致");
                    }
                    FinishDialogs(() => secondary.PerformClick(), "拒绝此文件？", "拒绝", () =>
                        store.IncomingAttachments(peer.Id, 101).Single().Transfers[0].Status == "已拒绝");
                    ChatRecord refused = store.IncomingAttachments(peer.Id, 101).Single();
                    Check(refused.State == "已接收 2 / 3 · 本机已删除 1 · 已拒绝 1" && refused.Transfers[1].Status == "已保存" &&
                        refused.Transfers[2].Status == "本机文件已删除" && File.Exists(saved) &&
                        !File.Exists(rejectedPart) && !Directory.Exists(Path.GetDirectoryName(rejectedPart)), "未打开会话拒绝误改已存附件或残留断点");
                    typeof(TransferWindow).GetMethod("RefreshRows", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(window, null);
                    RightClickTransfer(list, TransferIndex(list, 101, 1));
                    ContextMenuStrip menu = Field<ContextMenuStrip>(window, "menu");
                    Check(menu.Visible && secondary.Text == "打开位置" && Field<Button>(window, "action").Text == "打开文件", "已保存文件主/次操作或右键菜单缺失");
                    foreach (string text in new[]
                    {
                        "打开文件",
                        "打开方式",
                        "打开文件位置",
                        "删除文件",
                        "查看所在会话"
                    }

                    )
                        Check(menu.Items.Cast<ToolStripItem>().Any(item => item.Text == text), "已存任务缺少菜单：" + text);
                    SaveMenu(menu, "transfer-saved-menu-" + (dark ? "dark" : "light"));
                    if (!dark)
                    {
                        var entry = menu.Items.Cast<ToolStripItem>().Single(item => item.Text == "删除文件");
                        string result = FinishDialogs(entry.PerformClick, "删除这个文件？", "删除文件", null, () =>
                        {
                            File.Move(saved, saved + ".old");
                            File.WriteAllText(saved, "同名替换件");
                        });
                        Check(result.Contains("文件已变更") && File.ReadAllText(saved) == "同名替换件", "误删了同名替换件");
                        File.Delete(saved);
                        File.Move(saved + ".old", saved);
                        menu.Close();
                        RightClickTransfer(list, TransferIndex(list, 101, 1));
                    }
                    FinishDialogs(() => menu.Items.Cast<ToolStripItem>().Single(item =>
                        item.Text == "删除文件").PerformClick(), "删除这个文件？", "删除文件", null, () =>
                        {
                            var dialog = Application.OpenForms.OfType<ConfirmDialog>().Single();
                            Check(dialog.Owner == window, "删除确认框没有归属于传输窗口");
                            Check(Above(dialog, window) && Above(window, main), "窗口顺序应为确认框、传输任务、主窗口");
                            var work = Screen.FromControl(window).WorkingArea;
                            Check(Math.Abs(dialog.Left + dialog.Width / 2 - work.Left - work.Width / 2) <= 1
                                && Math.Abs(dialog.Top + dialog.Height / 2 - work.Top - work.Height / 2) <= 1,
                                "删除确认框未在当前屏幕工作区居中：" + dialog.Bounds + " / " + work);
                            SaveSnapshot(dialog, "transfer-delete-" + (dark ? "dark" : "light"));
                        });
                    menu.Close();
                    Check(!File.Exists(saved) && store.IncomingAttachments(peer.Id,
                        101).Single().Transfers[1].Status == "本机文件已删除", "任务菜单删除文件未执行或未落盘");
                    more.PerformClick();
                    Check(menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "重新接收"), "已删除聊天附件缺少重新接收入口");
                    menu.Close();
                    RightClickTransfer(list, TransferIndex(list, 102, 0));
                    var actions = menu.Items.Cast<ToolStripItem>().Select(item => item.Text).ToArray();
                    Check(actions.Contains("继续接收") && actions.Contains("继续当前列表中的接收"), "待处理任务菜单缺少继续操作");
                    Check(!actions.Contains("暂停当前列表中的接收"), "没有排队或活跃接收时出现了批量暂停");
                    FinishDialogs(() => menu.Items.Cast<ToolStripItem>().Single(item =>
                        item.Text == "取消接收并清理断点").PerformClick(), null, null, () =>
                        store.IncomingAttachments(peer.Id, 102).Single().Transfers[0].Status == "已取消 · 点击重试");
                    menu.Close();
                    Check(!File.Exists(canceledPart) && store.IncomingAttachments(peer.Id,
                        102).Single().Transfers[0].Percent == 0, "取消暂停任务未清断点或清进度");
                    RightClickTransfer(list, TransferIndex(list, 103, 0));
                    Check(more.Visible && menu.Visible && secondary.Text == "打开位置" && Field<Button>(window, "action").Text == "打开文件" &&
                        !menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "查看所在会话"), "访客文件菜单缺失或显示了假会话操作");
                    SaveMenu(menu, "transfer-guest-menu-" + (dark ? "dark" : "light"));
                    FinishDialogs(() => menu.Items.Cast<ToolStripItem>().Single(item =>
                        item.Text == "删除文件").PerformClick(), "删除这个文件？", "删除文件");
                    menu.Close();
                    Check(!File.Exists(guestFile) &&
                        new LocalStore(store.Root).AttachmentHistory("browser-guests").Single(
                        ).Transfers[0].Status == "本机文件已删除", "访客本机文件删除未持久化");
                    window.Close();
                    main.ExitApplication();
                }
            }
        }

        private static void QuickBatchAndOpenFileRegression()
        {
            var store = new LocalStore(Path.Combine(root, "quick-batch"));
            string savedPath = Path.Combine(store.Root, "done.txt");
            Directory.CreateDirectory(store.Root);
            File.WriteAllText(savedPath, "ok");
            var peer = new Peer
            {
                ConversationId = "device:quickbatch0000000000000000000001",
                DeviceId = "quickbatch0000000000000000000001",
                Fingerprint = new string('a', 64),
                Login = "qb",
                Nickname = "快捷批量对端",
                Endpoint = new IPEndPoint(IPAddress.Loopback, 34567),
                Online = false
            };
            using (var network = new LanService(new AppSettings
            {
                CloseToTray = false,
                Notifications = false,
                AutoReceiveFiles = false,
                ReceiveFolder = Path.Combine(store.Root, "received")
            }, FreePort(), true, "quick-batch"))
            using (var main = new MainForm(network, store))
            {
                var peers = Field<Dictionary<string, Peer>>(network, "peers");
                peers[peer.Id] = peer;
                var failed1 = new FileTransferState { Id = 0, Name = "f1.bin", Size = 10, Status = "接收失败 · 点击续传", Sha256 = new string('1', 64), ReceiveRetryCode = (int)ReceiveRetry.Interrupted };
                var failed2 = new FileTransferState { Id = 1, Name = "f2.bin", Size = 10, Status = "连接中断 · 点击重试", Sha256 = new string('2', 64), ReceiveRetryCode = (int)ReceiveRetry.Interrupted };
                var queued = new FileTransferState { Id = 2, Name = "q1.bin", Size = 10, Status = "排队中", Sha256 = new string('3', 64) };
                var saved = new FileTransferState { Id = 3, Name = "done.txt", Size = 2, Status = "已保存", Percent = 100, LocalPath = savedPath };
                var canceled = new FileTransferState
                {
                    Id = 4, Name = "canceled.bin", Size = 10, Sha256 = new string('4', 64)
                };
                canceled.SetReceiveStatus("已取消 · 点击重试", ReceiveRetry.Stopped);
                var checking = new FileTransferState
                {
                    Id = 5, Name = "checking.bin", Status = "正在校验 45%", Percent = 100
                };
                var record = new ChatRecord
                {
                    PeerId = peer.Id,
                    Packet = 501,
                    Sender = peer.DisplayName,
                    Time = DateTime.Now,
                    HasAttachments = true,
                    Transfers = new[] { failed1, failed2, queued, saved, canceled, checking }
                };
                var acknowledged = new ChatRecord
                {
                    PeerId = peer.Id, Packet = 502, Time = DateTime.Now, Outgoing = true, HasAttachments = true,
                    Transfers = new[]
                    {
                        new FileTransferState { Name = "interrupted.txt", Status = "传输中断或保存确认未送达" }
                    }
                };
                acknowledged.SetDelivery("已送达", SendRetry.Stopped);
                store.Append(acknowledged);
                main.TrackTransfer(acknowledged);
                store.Append(record);
                main.TrackTransfer(record);
                typeof(MainForm).GetField("automaticReceiving", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(main, true);
                using (var window = new TransferWindow(main))
                {
                    main.Show();
                    window.Show();
                    PumpFor(80);
                    RoundedButton quickRetry = Field<RoundedButton>(window, "quickRetryFailed");
                    RoundedButton quickPause = Field<RoundedButton>(window, "quickPauseAll");
                    RoundedButton quickResume = Field<RoundedButton>(window, "quickResumeAll");
                    var filters = Field<RoundedButton[]>(window, "filters");
                    ListBox list = Field<ListBox>(window, "list");
                    filters[1].PerformClick();
                    Check(list.Items.Cast<object>().Any(item => item.ToString().Contains(checking.Name)),
                        "续传校验进度未列入进行中");
                    filters[0].PerformClick();
                    Check(quickRetry.Visible && quickRetry.Text == "重试失败 (2)", "顶部重试失败计数异常：" + quickRetry.Text);
                    Check(quickPause.Visible && quickPause.Text == "全部暂停", "存在排队项时未显示全部暂停");
                    Check(quickResume.Visible && quickResume.Text == "全部继续", "存在可继续项时未显示全部继续");

                    list.SelectedIndex = TransferIndex(list, 501, 3);
                    Check(Field<Button>(window, "action").Text == "打开文件" && Field<Button>(window, "secondary").Text == "打开位置",
                        "已完成文件主/次按钮未统一为打开文件与打开位置");

                    quickPause.PerformClick();
                    PumpFor(60);
                    Check(queued.Status == "已暂停" && !quickPause.Visible, "点击全部暂停未暂停排队项或未隐藏按钮");

                    quickRetry.PerformClick();
                    PumpFor(60);
                    TransferWindow.FailedRetryDialog retryDialog =
                        Application.OpenForms.OfType<TransferWindow.FailedRetryDialog>().FirstOrDefault();
                    Check(retryDialog != null && retryDialog.Visible, "点击重试失败未打开待重试失败项窗口");
                    Button retryAll = Field<Button>(retryDialog, "retryAllButton");
                    Check(retryAll != null && retryAll.Enabled, "待重试失败项窗口缺少全部重试按钮");
                    retryAll.PerformClick();
                    PumpFor(60);
                    Check(failed1.Status == "排队中" && failed2.Status == "排队中" && !quickRetry.Visible,
                        "点击全部重试未发起失败项或未隐藏按钮");
                    Check(quickPause.Visible, "重试进入排队后未重新显示全部暂停");
                    Check(canceled.Status == "已取消 · 点击重试" && !acknowledged.CanRetryManually,
                        "只重试失败项误处理了手动取消或已经送达的任务");
                    retryDialog.Close();

                    window.Close();
                    main.ExitApplication();
                }
            }
        }

        private static void SavedDuringRejectionRegression()
        {
            foreach (bool mixed in new[] { false, true })
            {
                var store = new LocalStore(Path.Combine(root, "saved-during-reject-" + mixed));
                var server = new TcpListener(IPAddress.Loopback, 0);
                server.Start();
                var settings = new AppSettings {
                    Notifications = false, AutoReceiveFiles = false, CloseToTray = false,
                    ReceiveFolder = Path.Combine(store.Root, "received"),
                    Conversations = new[] { new SavedConversation { Endpoint = server.LocalEndpoint.ToString(), Login = "source" } }
                };
                using (var network = new LanService(settings, FreePort(), true, "saved-during-reject"))
                using (var main = new MainForm(network, store))
                using (var source = new TlsFilePeer(store.Root, (IPEndPoint)server.LocalEndpoint, network))
                using (var connected = new ManualResetEventSlim())
                using (var send = new ManualResetEventSlim())
                {
                    Peer peer = network.Peers.Single();
                    peer.DeviceId = source.Peer.DeviceId;
                    peer.Fingerprint = source.Peer.Fingerprint;
                    byte[] bytes = { 4, 3, 2, 1 };
                    var file = new Attachment { Id = 0, Name = "完成.bin", Size = bytes.Length, Sha256 = SecureIdentity.Hash(bytes) };
                    var record = new ChatRecord {
                        PeerId = peer.Id, Packet = 202, Text = "落盘后拒收", State = "已收到", Time = DateTime.Now, HasAttachments = true,
                        Transfers = Enumerable.Range(0, mixed ? 2 : 1).Select(id => new FileTransferState {
                            Id = id, Name = id == 0 ? file.Name : "仍待接收.bin", Size = file.Size, Sha256 = file.Sha256, Status = "等待接收"
                        }).ToArray()
                    };
                    Task sender = Task.Run(() => {
                        using (TcpClient client = server.AcceptTcpClient())
                        {
                            long offset;
                            using (Stream stream = source.Open(client, file, out offset))
                            {
                                connected.Set();
                                Check(send.Wait(5000), "未释放发送端");
                                stream.Write(bytes, 0, bytes.Length);
                                Check(SecureIdentity.ReadText(stream, 128) == "STORED\n" + file.Sha256, "未收到正式落盘回执");
                            }
                        }
                    });
                    try
                    {
                        store.Append(record);
                        main.TrackTransfer(record);
                        main.Show();
                        main.OpenChat(peer);
                        main.TransferAction(record, 0, false);
                        Pump(() => connected.IsSet, "下载未连接到回环文件源");
                        // 主线程暂停派发保存回调，实际 TLS 下载、校验、改名和 STORED 都已完成。
                        send.Set();
                        Check(sender.Wait(5000), "下载未在拒收前落盘");
                        Task reject = main.RejectTransfer(record, mixed ? (int?)null : 0);
                        // STORED 前已提交文件路径和保存态，UI 回调仍在队列中。拒收只作用于同批剩余项。
                        var committed = store.IncomingAttachments(peer.Id, 202).Single();
                        Check(committed.Transfers[0].Status == "已保存" && File.Exists(committed.Transfers[0].LocalPath),
                            "保存回执之后、界面回调之前的拒收覆盖了已保存文件");
                        Check(!mixed || committed.Transfers[1].Status == "已拒绝", "未拒收同批剩余项");
                        Pump(() => reject.IsCompleted && !main.ReceivingTask(record, 0), "保存及拒收回调没有结束");
                        reject.GetAwaiter().GetResult();
                        ChatRecord restored;
                        int[] refused;
                        // 新读取器查磁盘时串行化原实例的后台原子替换，不模拟产品互斥禁止的并行资料实例。
                        lock (Field<object>(store, "gate"))
                        {
                            var persisted = new LocalStore(store.Root);
                            restored = persisted.IncomingAttachments(peer.Id, 202).Single();
                            refused = persisted.PendingRejections().Where(item => item.Packet == 202)
                                .SelectMany(item => item.FileIds).ToArray();
                        }
                        Check(restored.Transfers[0].Status == "已保存"
                            && File.ReadAllBytes(restored.Transfers[0].LocalPath).SequenceEqual(bytes),
                            "拒收改写了正式文件或重启后的保存态");
                        string status = mixed ? "已接收 1 / 2 · 已拒绝 1" : "已保存";
                        Check(restored.State == status && Field<Label>(main.ActiveChat, "fileStatus").Text == status,
                            "聊天状态栏与最终历史不一致");
                        Check(Field<Label>(main, "status").Text == (mixed ? status : "文件已保存：" + file.Name), "主窗口状态栏不正确");
                        Check(refused.SequenceEqual(mixed ? new[] { 1 } : new int[0]), "拒收通知包含已保存项或遗漏剩余项");
                        main.ExitApplication();
                    }
                    finally
                    {
                        send.Set();
                        server.Stop();
                        if (!sender.IsCompleted) sender.Wait(5000);
                    }
                }
            }
        }

        private static void ActiveTransferOperationsRegression()
        {
            foreach (bool reject in new[]
            {
                false,
                true
            }

            )
            {
                Console.WriteLine("DETAIL 活跃接收开始：" + (reject ? "拒绝" : "取消"));
                Theme.Configure(reject, "blue");
                var store = new LocalStore(Path.Combine(root, "active-actions-" + reject));
                TcpListener server = new TcpListener(IPAddress.Loopback, 0);
                server.Start();
                using (var release = new ManualResetEventSlim(false))
                {
                    Task serving = null;
                    var settings = new AppSettings
                    {
                        CloseToTray = false,
                        Notifications = false,
                        AutoReceiveFiles = false,
                        ReceiveFolder = Path.Combine(store.Root, "received"),
                        Conversations = new[]
                        {
                            new SavedConversation
                            {
                                Endpoint = server.LocalEndpoint.ToString(),
                                Login = "source",
                                Host = "host",
                                Nickname = "真实停滞发送端"
                            }
                        }
                    };
                    try
                    {
                        using (var network = new LanService(settings, FreePort(), true, "active-actions"))
                        using (var main = new MainForm(network, store))
                        using (var window = new TransferWindow(main))
                        using (var source = new TlsFilePeer(store.Root, (IPEndPoint)server.LocalEndpoint, network))
                        {
                            Peer peer = network.Peers.Single();
                            string saved = Path.Combine(store.Root, "此前已存.txt");
                            File.WriteAllText(saved, "keep");
                            peer.DeviceId = source.Peer.DeviceId;
                            peer.Fingerprint = source.Peer.Fingerprint;
                            serving = Task.Run(() =>
                            {
                                try
                                {
                                    using (TcpClient socket = server.AcceptTcpClient())
                                    {
                                        long offset;
                                        using (Stream stream = source.Open(socket, new Attachment { Size = 1048576,
                                            Sha256 = new string ('a', 64) }, out offset))
                                        {
                                            byte[] bytes = new byte[131072];
                                            Thread.Sleep(320);
                                            stream.Write(bytes, 0, bytes.Length);
                                            release.Wait(15000);
                                        }
                                    }
                                }
                                catch (IOException)
                                {
                                }
                                catch (SocketException)
                                {
                                }
                            });
                            var active = new FileTransferState
                            {
                                Id = 0,
                                Name = "活跃.bin",
                                Size = 1048576,
                                Modified = 1,
                                Sha256 = new string ('a', 64),
                                RelativePath = "活跃/空目录/活跃.bin",
                                Status = "已暂停"
                            };
                            var paused = new FileTransferState
                            {
                                Id = 1,
                                Name = "同批暂停.bin",
                                Size = 4096,
                                Modified = 1,
                                Sha256 = new string ('b', 64),
                                RelativePath = "另一断点/同批暂停.bin",
                                Status = "已暂停",
                                Percent = 30
                            };
                            var record = new ChatRecord
                            {
                                PeerId = peer.Id,
                                Packet = 201,
                                Sender = peer.Nickname,
                                Text = "活跃接收取消边界",
                                Time = DateTime.Now,
                                State = "已接收 1 / 4",
                                HasAttachments = true,
                                LocalFiles = new[]
                                {
                                    saved
                                },
                                Transfers = new[]
                                {
                                    active,
                                    paused,
                                    new FileTransferState
                                    {
                                        Id = 2,
                                        Name = "此前已存.txt",
                                        Status = "已保存",
                                        Percent = 100,
                                        LocalPath = saved
                                    },
                                    new FileTransferState
                                    {
                                        Id = 3,
                                        Name = "此前已删.txt",
                                        Status = "本机文件已删除"
                                    }
                                }
                            };
                            store.Append(record);
                            main.TrackTransfer(record);
                            Func<FileTransferState, string> partPath = file =>
                            {
                                var attachment = new Attachment
                                {
                                    Id = file.Id,
                                    Name = file.Name,
                                    Size = file.Size,
                                    Modified = file.Modified,
                                    Sha256 = file.Sha256,
                                    RelativePath = file.RelativePath
                                };
                                return LanService.PartialPath(peer, record.Packet, attachment,
                                    SendBatch.Destination(settings.ReceiveFolder, attachment));
                            };
                            string activePart = partPath(active), pausedPart = partPath(paused);
                            File.WriteAllBytes(pausedPart, new byte[128]);
                            main.Show();
                            main.OpenChat(peer);
                            Console.WriteLine("DETAIL 活跃接收排队");
                            main.TransferAction(record, 0, false);
                            Pump(() => main.ReceivingTask(record, 0) && File.Exists(activePart) &&
                                new FileInfo(activePart).Length > 0, "真实接收未形成非空活跃断点");
                            var reopened = new LocalStore(store.Root).IncomingAttachments(peer.Id, record.Packet).Single();
                            Check(reopened.Transfers[0].RetryPolicy == ReceiveRetry.Active &&
                                reopened.Transfers[1].RetryPolicy == ReceiveRetry.Stopped,
                                "开传后没有持久化进行中状态，或同批暂停项被误改");
                            Console.WriteLine("DETAIL 活跃断点已形成");
                            string disposable = Path.Combine(store.Root, "传输期间删除 中文 English.txt");
                            File.WriteAllText(disposable, "delete independently");
                            var completed = new ChatRecord
                            {
                                PeerId = peer.Id,
                                Packet = 202,
                                Text = "独立已保存消息",
                                Time = DateTime.Now,
                                HasAttachments = true,
                                LocalFiles = new[]
                                {
                                    disposable
                                },
                                Transfers = new[]
                                {
                                    new FileTransferState
                                    {
                                        Id = 0,
                                        Name = Path.GetFileName(disposable),
                                        LocalPath = disposable,
                                        Status = "已保存",
                                        Percent = 100
                                    }
                                }
                            };
                            main.TrySave(completed);
                            FinishDialogs(() => main.DeleteTransferFile(completed, disposable), "删除这个文件？", "删除文件");
                            Check(!File.Exists(disposable) && main.ReceivingTask(record, 0) &&
                                File.Exists(activePart) && File.Exists(saved), "删除独立文件中断了正在接收的文件");
                            Check(new LocalStore(store.Root).History(peer.Id, 20).Single(item =>
                                item.Packet == 202).Transfers[0].Status == "本机文件已删除", "传输期间删除未持久化");
                            window.Show();
                            PumpFor(50);
                            ListBox list = Field<ListBox>(window, "list");
                            list.SelectedIndex = TransferIndex(list, 201, 0);
                            Check(Field<Button>(window, "secondary").Text == "取消接收" && Field<Button>(window,
                                "action").Text == "暂停接收", "活跃接收主次操作文案错误");
                            Console.WriteLine("DETAIL 传输窗口已选中活跃任务");
                            Pump(() => active.BytesPerSecond > 0, "停流前未收到真实速度");
                            Pump(() => BubbleHistory.FileProgressLabel(active).Contains("等待数据"), "停流后旧速率未失效");
                            Tick(Field<System.Windows.Forms.Timer>(window, "timer"));
                            string label = Field<string>(list.SelectedItem, "Fingerprint");
                            Check(label.Contains("等待数据") && !label.Contains("剩余约") && active.BytesPerSecond == 0 &&
                                active.Percent > 0 && active.RetryPolicy == ReceiveRetry.Active, "停流丢失进度或任务列表仍显示过时预计时间");
                            SaveSnapshot(window, "transfer-waiting-" + (reject ? "dark" : "light"));
                            if (reject)
                            {
                                RightClickTransfer(list, list.SelectedIndex);
                                ContextMenuStrip menu = Field<ContextMenuStrip>(window, "menu");
                                Check(menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "暂停并保留断点"), "活跃接收菜单没有暂停操作");
                                FinishDialogs(() => menu.Items.Cast<ToolStripItem>().Single(item =>
                                    item.Text == "拒绝此文件").PerformClick(), "拒绝此文件？", "拒绝", () =>
                                    !main.ReceivingTask(record, 0) && main.ActiveChat.PendingFileCount == 1);
                                menu.Close();
                            }
                            else
                            {
                                Field<Button>(window, "secondary").PerformClick();
                                Pump(() => !main.ReceivingTask(record, 0) && !File.Exists(activePart) &&
                                    store.IncomingAttachments(peer.Id,
                                    201).Single().Transfers[0].Status == "已取消 · 点击重试", "直接取消接收未停止真实下载或清断点");
                            }

                            Console.WriteLine("DETAIL 活跃操作完成");
                            ChatRecord stored = new LocalStore(store.Root).IncomingAttachments(peer.Id, 201).Single();
                            Check(!File.Exists(activePart) && !Directory.Exists(Path.GetDirectoryName(activePart)) &&
                                File.ReadAllText(saved) == "keep" && stored.Transfers[2].Status == "已保存" &&
                                stored.Transfers[3].Status == "本机文件已删除", "活跃取消/拒绝误删已保存文件、覆盖终态或残留断点目录");
                            Check(stored.Transfers[1].Status == "已暂停" && File.Exists(pausedPart), "单附件操作误改同批暂停文件");
                            Check(reject ? stored.Transfers[0].Status == "已拒绝" &&
                                main.ActiveChat.PendingFileCount == 1 : stored.Transfers[0].Percent == 0 &&
                                main.ActiveChat.PendingFileCount == 2, "活跃操作清理范围或持久化状态错误");
                            Check(!Application.OpenForms.OfType<NoticeDialog>().Any() && !Field<Label>(main,
                                "status").Text.Contains("接收失败"), "正常取消或拒绝出现迟到失败提示");
                            SaveSnapshot(window, "transfer-active-" + (reject ? "reject-dark" : "cancel-light"));
                            window.Close();
                            main.ExitApplication();
                        }
                    }
                    finally
                    {
                        release.Set();
                        server.Stop();
                        if (serving != null)
                            Check(serving.Wait(5000), "停滞接收测试进程未退出");
                    }
                }
            }

            Theme.Configure(false, "blue");
        }
    }
}
