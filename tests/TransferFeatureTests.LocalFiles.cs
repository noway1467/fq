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
        private static T Property<T>(object target, string name)
        {
            return (T)target.GetType().GetProperty(name,
                BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic).GetValue(target, null);
        }

        private static void CheckStorage(MainForm main)
        {
            main.CheckLocalFilesAsync(main.TransferRecords);
            Pump(() => !Field<bool>(main, "checkingLocalFiles"), "后台文件核验未完成");
        }

        private static ContextMenuStrip ChatMenu(BubbleHistory history, ChatRecord record)
        {
            int index = Array.FindIndex(history.Records, row => row.Packet == record.Packet && row.Outgoing == record.Outgoing);
            typeof(BubbleHistory).GetField("selected", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(history, index);
            history.ContextMenuStrip.Show(history, new Point(30, 40));
            return history.ContextMenuStrip;
        }

        private static void CheckMissingMenu(ContextMenuStrip menu, bool retry)
        {
            foreach (string name in new[]
            {
                "打开文件",
                "打开方式",
                "打开文件所在目录",
                "复制文件路径",
                "删除本机文件"
            }

            )
                Check(!menu.Items.Cast<ToolStripItem>().Any(item => item.Text == name && item.Available), "缺失文件仍显示操作：" + name);
            Check(menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "重新接收" && item.Available) == retry, "重新接收菜单可见性错误");
        }

        private static void ClickFileCard(BubbleHistory history, int id)
        {
            history.Refresh();
            Rectangle area = Field<List<Tuple<Rectangle, ChatRecord, int>>>(history, "fileHits").Single(hit => hit.Item3 == id).Item1;
            var click = new MouseEventArgs(MouseButtons.Left, 1, area.Left + 15, area.Top + area.Height / 2, 0);
            typeof(BubbleHistory).GetMethod("OnMouseDown",
                BindingFlags.Instance | BindingFlags.NonPublic).Invoke(history, new object[] { click });
            typeof(BubbleHistory).GetMethod("OnMouseUp",
                BindingFlags.Instance | BindingFlags.NonPublic).Invoke(history, new object[] { click });
        }

        private static void CheckGrayCard(BubbleHistory history, int id, string snapshot)
        {
            history.Refresh();
            Rectangle area = Field<List<Tuple<Rectangle, ChatRecord, int>>>(history, "fileHits").Single(hit => hit.Item3 == id).Item1;
            using (var image = new Bitmap(history.Width, history.Height))
            {
                history.DrawToBitmap(image, history.ClientRectangle);
                int inset = (int)Math.Round(8 * history.DeviceDpi / 96.0);
                Check(image.GetPixel(area.Left + inset, area.Top + area.Height / 2).ToArgb() == Theme.Ice.ToArgb(), "缺失文件徽章未变灰");
                image.Save(Path.Combine(output, snapshot + ".png"), System.Drawing.Imaging.ImageFormat.Png);
            }
        }

        private static AppSettings LocalFileSettings(LocalStore store)
        {
            return new AppSettings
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
                        Login = "local-file-peer",
                        Nickname = "本地文件 中文 English"
                    }
                }
            };
        }

        private static ChatRecord LocalFileRecord(Peer peer, long packet, string path, bool outgoing = false, string status = "已保存")
        {
            return new ChatRecord
            {
                PeerId = peer.Id,
                Packet = packet,
                Sender = peer.Nickname,
                Text = "",
                Time = DateTime.Now,
                Outgoing = outgoing,
                State = outgoing ? "已送达" : "已收到",
                HasAttachments = true,
                LocalFiles = new[]
                {
                    path
                },
                Transfers = new[]
                {
                    new FileTransferState
                    {
                        Id = 0,
                        Name = Path.GetFileName(path),
                        Size = 32768,
                        Modified = 1,
                        Sha256 = new string ('a', 64),
                        LocalPath = path,
                        Status = status,
                        Percent = 100
                    }
                }
            };
        }

        private static void SavedLocalFileMissingRegression()
        {
            foreach (bool dark in new[]
            {
                false,
                true
            }

            )
            {
                Theme.Configure(dark, "blue");
                var store = new LocalStore(Path.Combine(root, "local-click-" + dark));
                using (var network = new LanService(LocalFileSettings(store), FreePort(), true, "local-click"))
                using (var main = new MainForm(network, store))
                {
                    Peer peer = network.Peers.Single();
                    string path = Path.Combine(store.Root, "已保存 中文 English.bin");
                    File.WriteAllText(path, "saved");
                    ChatRecord record = LocalFileRecord(peer, 401, path);
                    store.Append(record);
                    main.TrackTransfer(record);
                    main.Show();
                    main.OpenChat(peer);
                    main.OpenTransfers();
                    ChatForm chat = main.ActiveChat;
                    BubbleHistory history = Field<BubbleHistory>(chat, "history");
                    TransferWindow window = Field<TransferWindow>(main, "transferWindow");
                    CheckStorage(main);
                    Field<System.Windows.Forms.Timer>(chat, "storageTimer").Stop();
                    Field<System.Windows.Forms.Timer>(window, "storageTimer").Stop();
                    ListBox list = Field<ListBox>(window, "list");
                    history.Refresh();
                    Check(list.Items.Count == 1 && Property<bool>(list.Items[0], "Complete"), "已保存初始状态错误");
                    File.Delete(path);
                    string notice = FinishDialogs(() => ClickFileCard(history, 0), null, null);
                    Check(notice != null && notice.StartsWith("无法打开文件\n") && notice.Contains("文件已移动、删除或尚未接收完成。"),
                        "点击缺失卡片没有保留原错误提示：" + notice);
                    Check(history.FileProgressLabel(record, record.Transfers[0]) == "本机文件已删除 · 32.0 KB", "气泡仍显示100%或已保存");
                    CheckGrayCard(history, 0, "local-missing-card-" + dark);
                    object row = list.Items[0];
                    Check(Property<string>(row, "State") == "本机文件已删除" && Property<int>(row, "DisplayPercent") == 0 &&
                        Property<string>(row, "StatusText") == "本机已删除" &&
                        !Property<bool>(row, "Complete") && Property<bool>(row, "Ended"), "传输行没有同步缺失终态");
                    Check(Field<Label>(window, "summary").Text.Contains("0 个已完成") && Field<Label>(window,
                        "detail").Text == "本机文件已移动或删除：" + path, "缺失文件计数或路径提示错误");
                    Check(Field<Button>(window, "action").Text == "重新接收" && Field<Button>(window, "action").Enabled, "非访客主按钮不能重新接收");
                    Field<RoundedButton[]>(window, "filters")[3].PerformClick();
                    Check(list.Items.Count == 0, "缺失入站文件没有退出已完成筛选");
                    Field<RoundedButton[]>(window, "filters")[0].PerformClick();
                    ContextMenuStrip menu = ChatMenu(history, record);
                    CheckMissingMenu(menu, true);
                    Check(!menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "拒绝这批文件" && item.Available), "全部保存过的批次提供假拒收操作");
                    SaveMenu(menu, "local-missing-menu-" + dark);
                    Check(record.Transfers[0].LocalPath == path && new LocalStore(store.Root).History(peer.Id,
                        1).Single().Transfers[0].LocalPath == path, "自动核验破坏性清除了旧路径");
                    // 暂停全局调度，检查点击重收先落盘订正并入队，不依赖不存在的对端。
                    typeof(MainForm).GetField("automaticReceiving", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(main, true);
                    menu.Items.Cast<ToolStripItem>().Single(item => item.Text == "重新接收").PerformClick();
                    menu.Close();
                    Check(record.Transfers[0].LocalPath == null && record.Transfers[0].Status == "排队中" &&
                        record.Transfers[0].SavedBefore && chat.HasQueuedFile, "聊天菜单重收未订正或入队");
                    ChatRecord disk = new LocalStore(store.Root).History(peer.Id, 1).Single();
                    Check(disk.Transfers[0].LocalPath == null && disk.Transfers[0].SavedBefore &&
                        disk.Transfers[0].Percent == 0, "重收订正未落盘");
                    Check(history.Records.Single().Transfers[0].LocalPath == null, "传输记录与聊天副本未同步");
                    Application.DoEvents();
                    ClickFileCard(history, 0);
                    Check(!chat.ReceiveScheduled(record.Packet, 0) && record.Transfers[0].Status == "本机文件已删除",
                        "点击排队重收的叉号未取消，或丢失了原来的已删除状态");
                    ClickFileCard(history, 0);
                    Check(chat.HasQueuedFile && record.Transfers[0].SavedBefore, "取消排队后无法立即重新接收");
                    main.ExitApplication();
                }
            }
        }

        private static void LocalFileAutomaticRestoreRegression()
        {
            var store = new LocalStore(Path.Combine(root, "local-restore"));
            Theme.Configure(false, "blue");
            using (var network = new LanService(LocalFileSettings(store), FreePort(), true, "local-restore"))
            using (var main = new MainForm(network, store))
            {
                Peer peer = network.Peers.Single();
                string path = Path.Combine(store.Root, "移走.bin"), moved = Path.Combine(store.Root, "移走暂存.bin");
                File.WriteAllText(path, "saved");
                ChatRecord record = LocalFileRecord(peer, 402, path);
                store.Append(record);
                main.TrackTransfer(record);
                File.Move(path, moved);
                main.Show();
                main.OpenChat(peer);
                main.OpenTransfers();
                ChatForm chat = main.ActiveChat;
                BubbleHistory history = Field<BubbleHistory>(chat, "history");
                TransferWindow window = Field<TransferWindow>(main, "transferWindow");
                ListBox list = Field<ListBox>(window, "list");
                Pump(() => main.IsLocalFileMissing(path), "打开会话没有自动核验外部移动");
                CheckStorage(main);
                Check(history.EffectiveStatus(record, record.Transfers[0]) == "本机文件已删除", "打开会话没有同步气泡");
                File.Move(moved, path);
                Tick(Field<System.Windows.Forms.Timer>(chat, "storageTimer"));
                Pump(() => !main.IsLocalFileMissing(path), "聊天独立定时器未恢复文件状态");
                Check(Property<bool>(list.Items[0], "Complete") && history.EffectiveStatus(record,
                    record.Transfers[0]) == "已保存", "移回后未恢复完成态");
                ContextMenuStrip menu = ChatMenu(history, record);
                Check(menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "打开文件" && item.Available), "移回后打开菜单未恢复");
                menu.Close();
                File.Move(path, moved);
                Tick(Field<System.Windows.Forms.Timer>(window, "storageTimer"));
                Pump(() => main.IsLocalFileMissing(path), "传输页独立定时器没有核验");
                File.Move(moved, path);
                typeof(Form).GetMethod("OnActivated", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(main,
                    new object[] { EventArgs.Empty });
                Pump(() => !main.IsLocalFileMissing(path), "回到主窗口没有补查");
                File.Move(path, moved);
                typeof(ChatForm).GetMethod("LoadLatest", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(chat, null);
                Pump(() => main.IsLocalFileMissing(path), "载入最新记录没有补查");
                File.Move(moved, path);
                Check(chat.LocateMessage(record), "历史定位失败");
                Pump(() => !main.IsLocalFileMissing(path), "历史定位没有补查");
                File.Move(path, moved);
                using (var dialog = new HistoryDialog(store, peer, main))
                {
                    dialog.Show();
                    Pump(() => main.IsLocalFileMissing(path), "历史搜索没有后台核验");
                    BubbleHistory body = Controls(dialog).OfType<BubbleHistory>().Single();
                    Check(body.EffectiveStatus(record, record.Transfers[0]) == "本机文件已删除", "历史搜索未显示缺失状态");
                    File.Move(moved, path);
                    CheckStorage(main);
                    Check(body.EffectiveStatus(record, record.Transfers[0]) == "已保存", "历史搜索没有同步恢复");
                    dialog.Close();
                }

                CheckStorage(main);
                int invalidations = 0;
                history.Invalidated += delegate
                {
                    invalidations++;
                };
                list.Invalidated += delegate
                {
                    invalidations++;
                };
                PumpFor(100);
                invalidations = 0;
                CheckStorage(main);
                Check(invalidations == 0, "无状态变化的后台核验仍重绘");
                // 单选菜单即时补查；此时不等待定时器。
                File.Delete(path);
                menu = ChatMenu(history, record);
                CheckMissingMenu(menu, true);
                menu.Close();
                typeof(MainForm).GetField("automaticReceiving", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(main, true);
                ClickFileCard(history, 0);
                Check(record.Transfers[0].Status == "排队中" && record.Transfers[0].SavedBefore && chat.HasQueuedFile, "已标缺失的左键卡片没有重新接收");
                main.ExitApplication();
            }
        }

        private static void MissingMixedBatchRegression()
        {
            var store = new LocalStore(Path.Combine(root, "local-mixed"));
            using (var network = new LanService(LocalFileSettings(store), FreePort(), true, "local-mixed"))
            using (var main = new MainForm(network, store))
            {
                Peer peer = network.Peers.Single();
                string path = Path.Combine(store.Root, "已移走.bin");
                ChatRecord record = LocalFileRecord(peer, 403, path);
                record.Transfers = record.Transfers.Concat(new[] { new FileTransferState { Id = 1,
                    Name = "未接收 中文 English.bin", Status = "已暂停", Sha256 = new string ('b', 64), Size = 1024, Percent = 25 } }).ToArray();
                store.Append(record);
                main.TrackTransfer(record);
                main.Show();
                main.OpenChat(peer);
                CheckStorage(main);
                ChatForm chat = main.ActiveChat;
                BubbleHistory history = Field<BubbleHistory>(chat, "history");
                ContextMenuStrip menu = ChatMenu(history, record);
                CheckMissingMenu(menu, true);
                ToolStripItem reject = menu.Items.Cast<ToolStripItem>().Single(item => item.Text == "拒绝这批文件");
                Check(reject.Available && reject.ForeColor.ToArgb() == Theme.Danger.ToArgb(), "混合批次缺少危险色拒收入口");
                string notice = FinishDialogs(() => reject.PerformClick(), "拒绝这批文件？", "拒绝", () => record.Transfers[1].Status == "已拒绝");
                menu.Close();
                Check(notice == null, "拒收弹出意外错误：" + notice);
                Check(record.Transfers[0].LocalPath == path && history.EffectiveStatus(record,
                    record.Transfers[0]) == "本机文件已删除" && record.Transfers[1].Percent == 0 && chat.PendingFileCount == 0, "拒收改写已删项或残留接收队列");
                ChatRecord disk = new LocalStore(store.Root).History(peer.Id, 1).Single();
                Check(disk.Transfers[0].LocalPath == path && disk.Transfers[1].Status == "已拒绝", "混合拒收未正确持久化");
                menu = ChatMenu(history, record);
                Check(!menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "拒绝这批文件" && item.Available), "全部终态仍有拒收入口");
                menu.Close();
                record.Transfers[1].Status = "本机文件已删除";
                main.TrySave(record);
                chat.Delivery(record);
                menu = ChatMenu(history, record);
                var receive = menu.Items.OfType<ToolStripMenuItem>().Single(item => item.Text == "重新接收");
                Check(receive.DropDownItems.Count == 2,
                    "多项缺失没有按文件列出重收菜单：" + receive.DropDownItems.Count + "；气泡 " + String.Join("/",
                    history.Records.Single().Transfers.Select(file =>
                    history.EffectiveStatus(history.Records.Single(), file))) + "；记录 " + String.Join("/",
                    record.Transfers.Select(file => file.Status)));
                menu.Close();
                main.ExitApplication();
            }
        }

        private static void OutgoingLocalMissingRegression()
        {
            foreach (bool dark in new[]
            {
                false,
                true
            }

            )
            {
                Theme.Configure(dark, "blue");
                var store = new LocalStore(Path.Combine(root, "local-outgoing-" + dark));
                using (var network = new LanService(LocalFileSettings(store), FreePort(), true, "local-outgoing"))
                using (var main = new MainForm(network, store))
                {
                    Peer peer = network.Peers.Single();
                    string path = Path.Combine(store.Root, "原文件 中文 English.bin");
                    File.WriteAllText(path, "source");
                    ChatRecord waiting = LocalFileRecord(peer, 404, path, true, "等待对方接收"),
                        complete = LocalFileRecord(peer, 405, path, true, "对方已校验保存");
                    foreach (ChatRecord record in new[]
                    {
                        waiting,
                        complete
                    }

                    )
                    {
                        store.Append(record);
                        main.TrackTransfer(record);
                    }

                    main.Show();
                    main.OpenChat(peer);
                    main.OpenTransfers();
                    CheckStorage(main);
                    BubbleHistory history = Field<BubbleHistory>(main.ActiveChat, "history");
                    TransferWindow window = Field<TransferWindow>(main, "transferWindow");
                    ListBox list = Field<ListBox>(window, "list");
                    File.Delete(path);
                    CheckStorage(main);
                    Check(history.FileProgressLabel(waiting, waiting.Transfers[0]) == "文件已删除或不可用 · 32.0 KB", "出站缺失气泡仍显示100%或等待对方接收");
                    Check(history.EffectiveStatus(complete, complete.Transfers[0]) == "对方已校验保存" &&
                        history.EffectivePercent(complete, complete.Transfers[0]) == 100, "聊天气泡覆盖了对方保存证明");
                    history.SetRecords(new[] { waiting });
                    CheckGrayCard(history, 0, "local-outgoing-card-" + dark);
                    ContextMenuStrip menu = ChatMenu(history, waiting);
                    CheckMissingMenu(menu, false);
                    menu.Close();
                    object row = list.Items[TransferIndex(list, waiting.Packet, 0)];
                    Check(Property<string>(row, "State") == "文件已删除或不可用" && Property<int>(row,
                        "DisplayPercent") == 0 && Property<bool>(row, "Ended"), "未完成出站没有显示不可用终态");
                    list.SelectedIndex = TransferIndex(list, complete.Packet, 0);
                    row = list.SelectedItem;
                    Check(Property<bool>(row, "Complete") && Property<int>(row, "DisplayPercent") == 100 &&
                        Property<string>(row, "StatusText") == "本机已删除 · 100% · 对方已保存" &&
                        Field<Label>(window, "detail").Text == "本机原文件已移动或删除：" + path, "出站原文件缺失覆盖了对方保存证明");
                    File.WriteAllText(path, "source");
                    CheckStorage(main);
                    Check(history.EffectiveStatus(waiting, waiting.Transfers[0]) == "等待对方接收", "源文件恢复未订正气泡");
                    menu = ChatMenu(history, waiting);
                    ToolStripItem open = menu.Items.Cast<ToolStripItem>().Single(item => item.Text == "打开文件");
                    Check(open.Available, "源文件恢复后菜单未出现");
                    File.Delete(path);
                    string notice = FinishDialogs(() => open.PerformClick(), null, null);
                    menu.Close();
                    Check(notice != null && notice.StartsWith("无法打开文件\n") && main.IsLocalFileMissing(path), "菜单打开竞态没有同步缺失");
                    File.WriteAllText(path, "source");
                    CheckStorage(main);
                    list.SelectedIndex = TransferIndex(list, waiting.Packet, 0);
                    RightClickTransfer(list, list.SelectedIndex);
                    ContextMenuStrip transferMenu = Field<ContextMenuStrip>(window, "menu");
                    ToolStripItem reveal = transferMenu.Items.Cast<ToolStripItem>().Single(item => item.Text == "打开文件位置");
                    File.Delete(path);
                    notice = FinishDialogs(() => reveal.PerformClick(), null, null);
                    transferMenu.Close();
                    Check(notice != null && notice.StartsWith("无法定位文件\n") && history.EffectiveStatus(waiting,
                        waiting.Transfers[0]) == "文件已删除或不可用", "传输定位竞态未同步聊天");
                    main.ExitApplication();
                }
            }
        }

        private static void LocalFileCacheBoundaryRegression()
        {
            Theme.Configure(false, "blue");
            var store = new LocalStore(Path.Combine(root, "local-boundary"));
            using (var network = new LanService(LocalFileSettings(store), FreePort(), true, "local-boundary"))
            using (var main = new MainForm(network, store))
            {
                Peer peer = network.Peers.Single();
                string path = Path.Combine(store.Root, "后台竞态.bin");
                ChatRecord record = LocalFileRecord(peer, 406, path);
                main.TrackTransfer(record);
                main.Show();
                main.CheckLocalFilesAsync(new[] { record });
                record.Transfers[0].Status = "接收中";
                Pump(() => !Field<bool>(main, "checkingLocalFiles"), "竞态核验未结束");
                Check(!main.IsLocalFileMissing(path), "旧缺失快照覆盖了活跃接收");
                record.Transfers[0].Status = "已保存";
                main.CheckLocalFilesAsync(new[] { record });
                main.CheckLocalFilesAsync(new[] { record });
                main.CheckLocalFilesAsync(new[] { record });
                Pump(() => !Field<bool>(main, "checkingLocalFiles"), "合并核验没有结束");
                Check(main.IsLocalFileMissing(path), "合并核验遗漏请求");
                string alias = Path.Combine(store.Root, "子目录", "..", Path.GetFileName(path)).ToUpperInvariant();
                Check(main.IsLocalFileMissing(alias) && !main.IsLocalFileMissing("saved") &&
                    !main.SetLocalFileMissing("saved", true), "路径规范化、大小写或非绝对路径契约被破坏");
                File.WriteAllText(path, "restored");
                main.ReportMissingLocalFile(record, alias);
                CheckStorage(main);
                Check(!main.IsLocalFileMissing(path), "恢复没有清除规范化缺失路径");
                // 传输页主按钮及右键重收都通过最新对象订正。
                store.Append(record);
                main.OpenChat(peer);
                main.OpenTransfers();
                CheckStorage(main);
                TransferWindow window = Field<TransferWindow>(main, "transferWindow");
                ListBox list = Field<ListBox>(window, "list");
                typeof(MainForm).GetField("automaticReceiving", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(main, true);
                File.Delete(path);
                CheckStorage(main);
                Field<Button>(window, "action").PerformClick();
                Check(record.Transfers[0].LocalPath == null && record.Transfers[0].Status == "排队中" &&
                    record.Transfers[0].SavedBefore, "传输页主按钮重收失败");
                ChatRecord second = LocalFileRecord(peer, 407, Path.Combine(store.Root, "另一缺失.bin"));
                store.Append(second);
                main.TrackTransfer(second);
                CheckStorage(main);
                RightClickTransfer(list, TransferIndex(list, 407, 0));
                ContextMenuStrip menu = Field<ContextMenuStrip>(window, "menu");
                Check(menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "重新接收") &&
                    !menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "删除文件" || item.Text == "打开文件"), "传输右键缺失操作错误");
                menu.Items.Cast<ToolStripItem>().Single(item => item.Text == "重新接收").PerformClick();
                menu.Close();
                Check(second.Transfers[0].Status == "排队中" && second.Transfers[0].SavedBefore, "传输右键重收未入队");
                main.ExitApplication();
            }

            string imagePath = Path.Combine(store.Root, "缺失媒体.png");
            using (var image = new Bitmap(120, 300))
                image.Save(imagePath, System.Drawing.Imaging.ImageFormat.Png);
            using (var host = new Form
            {
                ClientSize = new Size(650, 450)
            }

            )
            using (var history = new BubbleHistory
            {
                Dock = DockStyle.Fill
            }

            )
            {
                host.Controls.Add(history);
                host.Show();
                var media = new ChatRecord
                {
                    PeerId = "legacy",
                    Packet = 1,
                    Text = "",
                    LocalFiles = new[]
                    {
                        imagePath
                    },
                    Time = DateTime.Now,
                    State = "已保存"
                };
                history.SetRecords(new[] { media });
                history.Refresh();
                Pump(() => Field<Dictionary<string, Bitmap>>(history, "previews").ContainsKey(imagePath), "旧媒体缩略图没有加载");
                File.Delete(imagePath);
                Rectangle hit = Field<List<Tuple<Rectangle, string>>>(history, "mediaHits").Single().Item1;
                string notice = FinishDialogs(() =>
                {
                    var click = new MouseEventArgs(MouseButtons.Left, 1, hit.Left + 10, hit.Top + hit.Height / 2, 0);
                    typeof(BubbleHistory).GetMethod("OnMouseDown",
                        BindingFlags.Instance | BindingFlags.NonPublic).Invoke(history, new object[] { click });
                    typeof(BubbleHistory).GetMethod("OnMouseUp",
                        BindingFlags.Instance | BindingFlags.NonPublic).Invoke(history, new object[] { click });
                }, null, null);
                history.Refresh();
                Check(notice != null && !Field<Dictionary<string, Bitmap>>(history,
                    "previews").ContainsKey(imagePath) && Field<List<Tuple<Rectangle, string>>>(history,
                    "mediaHits").Count == 0, "独立气泡缺失兜底未清理旧媒体缩略图");
                host.Close();
            }
        }

        private static void LocalFileRegressions()
        {
            Run("单文件删除保护发送原件，确认后复核占用并刷新同路径任务", SingleFileDeletionRegression);
            Run("批次按附件编号统计保存、拒收和曾保存后删", () =>
            {
                var saved = new FileTransferState
                {
                    Id = 0,
                    Status = "已保存",
                    LocalPath = "saved"
                };
                var deleted = new FileTransferState
                {
                    Id = 1,
                    Status = "本机文件已删除",
                    SavedBefore = true
                };
                var rejected = new FileTransferState
                {
                    Id = 2,
                    Status = "已拒绝"
                };
                Check(ChatRecord.ReceivedBatchStatus(new[] { saved, deleted, rejected,
                    saved }) == "已接收 2 / 3 · 本机已删除 1 · 已拒绝 1", "分母或历史保存数错误");
            });
            Run("外部删除已保存入站文件：点击提示、灰徽章、菜单、完成筛选与重收落盘", SavedLocalFileMissingRegression);
            Run("本地文件自动核验：会话、定时器、前台、历史搜索、恢复与静止零重绘", LocalFileAutomaticRestoreRegression);
            Run("缺失与待接收混合批次：拒收保留历史、移除假按钮与多项重收菜单", MissingMixedBatchRegression);
            Run("出站原文件缺失：灰徽章、保存证明、自动恢复及打开定位竞态同步", OutgoingLocalMissingRegression);
            Run("存在性缓存边界：活跃竞态、请求合并、规范化、双入口重收与独立媒体兜底", LocalFileCacheBoundaryRegression);
        }

        private static void SingleFileDeletionRegression()
        {
            var store = new LocalStore(Path.Combine(root, "single-delete-busy"));
            using (var network = new LanService(LocalFileSettings(store), FreePort(), true, "single-delete-busy"))
            using (var main = new MainForm(network, store))
            using (var window = new TransferWindow(main))
            {
                Peer peer = network.Peers.Single();
                string path = Path.Combine(store.Root, "正在转发 中文 English.txt");
                ChatRecord received = SavedFile(store, 920, path, false, peer.Id);
                ChatRecord outgoing = LocalFileRecord(peer, 921, path, true, "发送中");
                main.TrackTransfer(received);
                main.TrackTransfer(outgoing);
                main.Show();
                window.Show();
                string notice = FinishDialogs(() => main.DeleteTransferFile(received, path),
                    null, null);
                Check(File.Exists(path) && notice != null && notice.Contains("请先处理文件"),
                    "单文件删除破坏了正在发送的原件");
                outgoing.Transfers[0].Status = "对方已校验保存";
                notice = FinishDialogs(() => main.DeleteTransferFile(received, path),
                    "删除这个文件？", "删除文件", null, () => outgoing.Transfers[0].Status = "发送中");
                Check(File.Exists(path) && notice != null && notice.Contains("请先处理文件"),
                    "确认期间开始发送后仍删除了原件");
                outgoing.Transfers[0].Status = "对方已校验保存";
                int changed = 0;
                main.LocalFilesChanged += paths => { if (paths.Contains(path)) changed++; };
                FinishDialogs(() => main.DeleteTransferFile(received, path), "删除这个文件？", "删除文件");
                var list = Field<ListBox>(window, "list");
                var alias = list.Items[TransferIndex(list, 921, 0)];
                Check(!File.Exists(path) && changed == 1 && main.IsLocalFileMissing(path)
                    && Field<bool>(alias, "LocalMissing") && outgoing.Transfers[0].LocalPath == path
                    && outgoing.Transfers[0].Status == "对方已校验保存",
                    "单文件删除没有刷新同路径任务或破坏了保存回执");
                main.ExitApplication();
            }
        }
    }
}
