using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Windows.Forms;
using SynchronizationContext = System.Threading.SynchronizationContext;

namespace FeiqLight.Tests
{
    internal static partial class TransferFeatureTests
    {
        private static void SelectionRegressions()
        {
            Run("传输列表缩略图、换序长按、多选删除及部分失败重试", TaskPicturesAndDelete);
            Run("多选删除确认期间重查搜索范围、移走的文件和同名替换件", SelectedDeleteChanges);
            Run("传输页删除缺失记录：混选、取消、写失败重试及迟到的聊天快照", MissingRecords);
            Run("删除发出记录先撤邀请，保留发送原件、本机接收副本和登记", DeleteOfferedRecords);
            Run("中英文传输菜单图标与短进度文案", TransferLabels);
            Run("缩略图解码期间关闭任务窗口和缺少同步上下文时的回调", ThumbnailDispatch);
            Run("传输列表仅暂停和继续所选接收，切换范围退出多选", SelectedReceives);
        }

        private static void TransferLabels()
        {
            string original = I18n.Language;
            try
            {
                var commands = new Dictionary<string, string> {
                    { "多选", "multi-select" }, { "选择多条消息", "multi-select" }, { "查看所在会话", "chat" },
                    { "暂停并保留断点", "pause" }, { "继续接收", "play" }, { "全选当前列表", "select" },
                    { "暂停所选接收 ({0})", "pause" }, { "继续所选接收 ({0})", "play" }, { "退出多选", "close" },
                    { "删除文件", "trash" }, { "删除记录", "trash" }, { "删除所选文件 ({0})", "trash" },
                    { "删除所选记录 ({0})", "trash" }
                };
                var stages = new Dictionary<string, string> {
                    { "传输中断或保存确认未送达", "传输中断" }, { FileTransferState.PeerPaused, "对方已暂停" },
                    { FileTransferState.AwaitingSave, "等待对方保存" }, { FileTransferState.ReplayAwaitingSave, "重发待确认" },
                    { FileTransferState.ReplayInterrupted, "重发中断" }
                };
                foreach (string language in new[] { I18n.Zh, I18n.En })
                {
                    I18n.Configure(language);
                    foreach (var command in commands)
                    {
                        string label = I18n.Tf(command.Key, 3);
                        Check(!I18n.IsEnglish || label.All(c => c < 128), "菜单未翻译：" + label);
                        Check(Theme.MenuGlyph(label) == command.Value, "图标不匹配：" + label);
                    }
                    foreach (var stage in stages)
                    {
                        var file = new FileTransferState { Status = stage.Key, Percent = 37 };
                        string label = BubbleHistory.FileProgressLabel(file);
                        Check(label.Contains(I18n.T(stage.Value)) && file.Status == stage.Key
                            && (!I18n.IsEnglish || label.All(c => c < 128 || c == '·')), "阶段显示错误：" + label);
                    }
                    var sent = new FileTransferState { Status = "传输中断或保存确认未送达", Percent = 100 };
                    Check(BubbleHistory.FileProgressLabel(sent).Contains(I18n.T("待对方确认")), "发完未确认仍报中断");
                }
            }
            finally { I18n.Configure(original); }
        }

        private static void ChooseFiles(TransferWindow window, int files, int records)
        {
            var menu = Field<ContextMenuStrip>(window, "menu");
            var button = Field<Button>(window, "deleteSelected");
            Check(button.AccessibleName == "选择删除方式", "混选时应先明确删除对象");
            button.PerformClick();
            Check(menu.Visible && menu.Items.Count == 2 && menu.Items[0].Text == "删除所选文件 (" + files + ")"
                && menu.Items[1].Text == "删除所选记录 (" + records + ")", "混选菜单缺少删除方式或数量有误");
            menu.Items[0].PerformClick();
            menu.Close();
        }

        private static void PressRow(TransferWindow window, int index, bool hold)
        {
            var list = Field<ListBox>(window, "list");
            Rectangle bounds = list.GetItemRectangle(index);
            if (!list.ClientRectangle.Contains(bounds.Left + 32, bounds.Top + 24))
            {
                list.TopIndex = index;
                bounds = list.GetItemRectangle(index);
            }
            MouseMessage(list, 0x0201, 1, 32, bounds.Top + 24);
            if (hold) Tick(Field<Timer>(window, "longPress"));
            MouseMessage(list, 0x0202, 0, 32, bounds.Top + 24);
            Application.DoEvents();
        }

        private static void TaskPicturesAndDelete()
        {
            Theme.Configure(false, "blue");
            var store = new LocalStore(Path.Combine(root, "selected-images"));
            var settings = new AppSettings { CloseToTray = false, Notifications = false, AutoReceiveFiles = false,
                ReceiveFolder = Path.Combine(store.Root, "received") };
            using (var network = new LanService(settings, FreePort(), true, "selected-images"))
            using (var main = new MainForm(network, store))
            using (var window = new TransferWindow(main))
            {
                var paths = new[] { "相册 English.WEBP", "保留.png", "长文件名" + new string('图', 50) + ".jpg",
                    "发送原件.png", "损坏.webp" }.Select(name => Path.Combine(store.Root, name)).ToArray();
                File.WriteAllBytes(paths[0], Convert.FromBase64String(
                    "UklGRjIAAABXRUJQVlA4TCUAAAAvR8NoAAdQ5kbUrP8BAEX6/58i+p/63//+97///e9///vf/0wAAA=="));
                using (var image = new Bitmap(240, 320))
                using (Graphics g = Graphics.FromImage(image))
                {
                    g.Clear(Color.Coral);
                    g.FillEllipse(Brushes.Gold, 20, 60, 200, 200);
                    image.Save(paths[1], ImageFormat.Png);
                    g.Clear(Color.MidnightBlue);
                    g.FillRectangle(Brushes.LightBlue, 15, 80, 165, 120);
                    image.Save(paths[2], ImageFormat.Jpeg);
                    image.Save(paths[3], ImageFormat.Png);
                }
                File.WriteAllBytes(paths[4], new byte[0]);
                Func<int, FileTransferState> saved = id => new FileTransferState
                {
                    Id = id, Status = "已保存", Name = Path.GetFileName(paths[id]), LocalPath = paths[id],
                    Size = new FileInfo(paths[id]).Length, Percent = 100
                };
                var record = new ChatRecord { PeerId = "test-peer", Sender = "图片测试", Packet = 186,
                    Text = "[文件] 相册", Time = DateTime.Now, HasAttachments = true, LocalFiles = paths.Take(3).ToArray(),
                    Transfers = new[] { saved(0), saved(1), saved(2) } };
                store.Append(record);
                main.TrackTransfer(record);
                var outgoing = new ChatRecord { PeerId = record.PeerId, Sender = "图片测试", Packet = 187,
                    Time = record.Time.AddMinutes(-1), Outgoing = true, Transfers = new[] { saved(3), saved(4) } };
                main.TrackTransfer(outgoing);
                main.Show();
                window.Show();
                window.Location = Screen.FromControl(window).WorkingArea.Location;
                window.ClientSize = new Size(760, Math.Min(840, Screen.FromControl(window).WorkingArea.Height - 8));
                var list = Field<ListBox>(window, "list");
                window.Height -= Math.Max(0, list.ClientSize.Height - list.ItemHeight * 3);
                var cache = Field<Dictionary<string, Bitmap>>(window, "thumbnails");
                try { Pump(() => paths.Take(3).All(path => cache.ContainsKey(path)), "三张图片没有全部完成解码"); }
                catch
                {
                    Console.WriteLine("列表高度 {0}，行高 {1}，首行 {2}，缓存 {3}，解码中 {4}，待调度 {5}",
                        list.ClientSize.Height, list.ItemHeight, list.TopIndex, cache.Count,
                        Field<HashSet<string>>(window, "decoding").Count, Field<bool>(window, "thumbnailUpdatePosted"));
                    throw;
                }
                Check(paths.Take(3).All(path => cache[path] != null), "可读图片退成格式图标");
                Check(cache[paths[0]].GetPixel(8, 8).G == 204, "WebP 缩略图像素错误");
                SaveSnapshot(window, "task-images");
                list.TopIndex = list.Items.Count - 1;
                Pump(() => cache.ContainsKey(paths[4]) && cache.ContainsKey(paths[3]), "滚动后未处理末行");
                Check(cache[paths[4]] == null && cache[paths[3]] != null, "损坏图未回落或发送原图缺失");
                Check(list.TopIndex > 0 && !cache.ContainsKey(paths[0]), "滚动后未释放离屏预览");
                list.TopIndex = 0;
                Pump(() => cache.ContainsKey(paths[0]) && cache[paths[0]] != null, "返回开头未重载 WebP");
                PressRow(window, 0, true);
                var marked = Field<HashSet<string>>(window, "marked");
                Check(marked.Count == 1 && Field<Label>(window, "selectedCount").Visible, "长按未进入多选");
                PressRow(window, 2, false);
                PressRow(window, TransferIndex(list, 187, 3), false);
                outgoing.Time = DateTime.Now.AddHours(1);
                window.RefreshLocalFiles();
                Check(marked.Count == 3 && list.Items[0].ToString().Contains("发送原件"), "刷新换序后丢失选择");
                SaveSnapshot(window, "task-selected-light");
                Theme.Change(true, "blue");
                window.ClientSize = new Size(620, 680);
                SaveSnapshot(window, "task-selected-dark");
                var delete = Field<Button>(window, "deleteSelected");
                Check(delete.AccessibleName == "选择删除方式" && ((RoundedButton)delete).Glyph == "trash", "删除图标或操作名称错误");
                Check(delete.Enabled && !Field<Button>(window, "resumeSelected").Enabled, "多选动作状态错误");
                using (File.Open(paths[2], FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    string notice = FinishDialogs(() => ChooseFiles(window, 2, 3), "删除所选文件？", "删除文件");
                    Check(notice.Contains("部分文件未删除") && !File.Exists(paths[0]) && File.Exists(paths[2]),
                        "部分删除失败时提交范围错误：" + notice);
                }
                Check(delete.Enabled, "部分失败后无法重试");
                FinishDialogs(() => ChooseFiles(window, 1, 3), "删除所选文件？", "删除文件");
                Check(!File.Exists(paths[2]) && File.Exists(paths[1]) && File.Exists(paths[3]), "重试误删或未提交");
                var reopened = new LocalStore(store.Root).History(record.PeerId, 10).Single(r => r.Packet == record.Packet);
                Check(reopened.Transfers.Select(f => f.Status).SequenceEqual(new[] { "本机文件已删除", "已保存", "本机文件已删除" }),
                    "持久化删除错误地波及同批其他附件");
                Check(marked.Count == 0 && !window.IsBatchBusy, "删除成功未退出多选");
                RightClickTransfer(list, TransferIndex(list, 186, 1));
                var menu = Field<ContextMenuStrip>(window, "menu");
                menu.Items.Cast<ToolStripItem>().Single(item => item.Text == "多选").PerformClick();
                menu.Close();
                FinishDialogs(delete.PerformClick, "删除所选文件？", "删除文件", null,
                    () => Field<TextBox>(window, "query").Text = "发送原件");
                Check(File.Exists(paths[1]) && marked.Count == 0, "确认期间改筛选仍删除旧范围");
                Field<TextBox>(window, "query").Clear();
                PressRow(window, TransferIndex(list, 186, 1), true);
                string changed = FinishDialogs(delete.PerformClick, "删除所选文件？", "删除文件", null,
                    () => File.WriteAllText(paths[1], "替换后的新文件"));
                Check(changed.Contains("部分文件未删除") && File.ReadAllText(paths[1]) == "替换后的新文件",
                    "确认期间替换的文件未保留");
                window.Close();
                main.ExitApplication();
            }
            Theme.Configure(false, "blue");
        }

        private static void SelectedDeleteChanges()
        {
            var store = new LocalStore(Path.Combine(root, "selection-changes"));
            using (var network = new LanService(LocalFileSettings(store), FreePort(), true, "selection-changes"))
            using (var main = new MainForm(network, store))
            {
                Peer peer = network.Peers.Single();
                string outside = Path.Combine(store.Root, "仅设备名匹配.txt");
                string moved = Path.Combine(store.Root, "English-moved.txt");
                string replaced = Path.Combine(store.Root, "English-replaced.txt");
                string kept = Path.Combine(store.Root, "English-kept.txt");
                var records = new[] { outside, moved, replaced, kept }
                    .Select((path, index) => SavedFile(store, 301 + index, path, false, peer.Id)).ToArray();
                foreach (var record in records) main.TrackTransfer(record);
                main.Show();
                main.OpenChat(peer);
                main.OpenTransfers();
                var window = Field<TransferWindow>(main, "transferWindow");
                var list = Field<ListBox>(window, "list");
                var delete = Field<Button>(window, "deleteSelected");
                CheckStorage(main);
                Field<TextBox>(window, "query").Text = "English";
                PressRow(window, TransferIndex(list, 301, 0), true);
                PressRow(window, TransferIndex(list, 302, 0), false);
                PressRow(window, TransferIndex(list, 303, 0), false);
                string notice = FinishDialogs(delete.PerformClick, "删除所选文件？", "删除文件", null, () =>
                {
                    peer.Nickname = "新设备名";
                    File.Move(moved, moved + ".bak");
                    DateTime write = File.GetLastWriteTimeUtc(replaced);
                    byte[] bytes = File.ReadAllBytes(replaced);
                    bytes[0] ^= 1;
                    File.Move(replaced, replaced + ".bak");
                    File.WriteAllBytes(replaced, bytes);
                    File.SetLastWriteTimeUtc(replaced, write);
                });
                var history = new LocalStore(store.Root).History(peer.Id, 10);
                var removed = history.Single(r => r.Packet == 302).Transfers.Single();
                Check(File.Exists(outside) && File.Exists(replaced) && File.Exists(kept) && File.Exists(moved + ".bak")
                    && removed.LocalPath == null && removed.Status == IncomingBatchState.Deleted
                    && notice.Contains("1 个已删除跳过") && notice.Contains("1 个删除失败") && delete.Enabled,
                    "删除范围或缺失处理错误，范围外/替换件/已移走记录：" + File.Exists(outside) + "/" + File.Exists(replaced)
                        + "/" + removed.Status + "，" + notice);
                var shown = Field<BubbleHistory>(main.ActiveChat, "history").Records.Single(r => r.Packet == 302);
                Check(shown.Transfers.Single().LocalPath == null, "聊天仍保留已移走文件的路径");
                FinishDialogs(() => ChooseFiles(window, 1, 2), "删除所选文件？", "删除文件");
                Check(File.Exists(replaced), "部分失败后直接重试误删了确认期间的同名替换件");
                var outgoing = LocalFileRecord(peer, 305, kept, true, "已送达");
                main.TrackTransfer(outgoing);
                window.RefreshLocalFiles();
                var result = main.DeleteSelectedTransferFiles(new[] {
                    new MainForm.SelectedTransfer(records[3], records[3].Transfers[0])
                });
                var alias = list.Items[TransferIndex(list, 305, 0)];
                Check(result.DeletedCount == 1 && !File.Exists(kept) && main.IsLocalFileMissing(kept)
                    && Field<bool>(alias, "LocalMissing") && outgoing.Transfers[0].LocalPath == kept,
                    "删除成功后同路径任务仍可用，或改写了发送记录");
                string folder = Path.Combine(store.Root, "offline");
                var offline = SavedFile(store, 306, Path.Combine(folder, "保存.txt"), false, peer.Id);
                var reused = LocalFileRecord(peer, 307, outside);
                string legacyPath = Path.Combine(store.Root, "旧附件.txt");
                File.WriteAllText(legacyPath, "未登记");
                var legacy = LocalFileRecord(peer, 308, legacyPath);
                var protectedRecords = new[] { offline, reused, legacy };
                foreach (var record in protectedRecords) main.TrackTransfer(record);
                var reviewed = protectedRecords.Select(r => new MainForm.SelectedTransfer(r, r.Transfers[0])).ToArray();
                Directory.Move(folder, folder + "-moved");
                result = main.DeleteSelectedTransferFiles(reviewed);
                Check(result.FailedCount == 2 && result.SkippedDeletedCount == 1
                    && File.Exists(legacyPath) && File.Exists(outside)
                    && reused.Transfers[0].LocalPath != null && legacy.Transfers[0].LocalPath != null
                    && offline.Transfers[0].LocalPath == null
                    && new LocalStore(store.Root).History(peer.Id, 10).Single(r => r.Packet == 306).Transfers[0].LocalPath == null,
                    "父目录缺失未订正，或其他消息登记/无登记文件未受保护");
                main.ExitApplication();
            }
        }

        private static void DeleteOfferedRecords()
        {
            string folder = Path.Combine(root, "delete-offers");
            var store = new LocalStore(folder);
            var settings = new AppSettings { Notifications = false, CloseToTray = false, AutoReceiveFiles = false,
                ReceiveFolder = Path.Combine(folder, "receive") };
            using (var sender = new LanService(settings, FreePort(), true, "delete-offers"))
            using (var main = new MainForm(sender, store))
            using (var receiver = new LanService(new AppSettings(), FreePort(), true, "delete-receiver"))
            {
                sender.ConfigureSecurity(Path.Combine(folder, "sender"), (name, code) => true);
                receiver.ConfigureSecurity(Path.Combine(folder, "receiver"), (name, code) => true);
                long delivered = 0;
                long withdrawn = 0;
                receiver.MessageReceived += message => System.Threading.Interlocked.Exchange(ref delivered, message.Record.Packet);
                receiver.OfferFileCanceled += (from, packet, id) => System.Threading.Interlocked.Exchange(ref withdrawn, packet);
                sender.Start();
                receiver.Start();
                main.Show();
                main.NetworkStarted();
                sender.Probe(new IPEndPoint(IPAddress.Loopback, receiver.Port));
                Pump(() => sender.Peers.Any(p => p.Login == "delete-receiver"), "未发现删除回环接收端");
                var peer = sender.Peers.Single(p => p.Login == "delete-receiver");
                sender.VerifyPeer(peer);
                string original = Path.Combine(folder, "sender-original.txt");
                string saved = Path.Combine(folder, "接收副本.txt");
                File.WriteAllText(original, "发送原件");
                File.WriteAllText(saved, "已保存的副本");
                var outgoing = sender.SendMessage(peer, "", new[] { original });
                main.Sent(peer, outgoing);
                Pump(() => outgoing.State == "已送达" && delivered == outgoing.Packet, "文件邀请未确认");
                var received = LocalFileRecord(peer, 801, saved);
                received.Transfers[0].Size = new FileInfo(saved).Length;
                main.TrySave(received);
                main.OpenTransfers();
                var window = Field<TransferWindow>(main, "transferWindow");
                var list = Field<ListBox>(window, "list");
                var menu = Field<ContextMenuStrip>(window, "menu");
                Pump(() => list.Items.Count == 2, "收发记录未显示");
                int index = TransferIndex(list, outgoing.Packet, 0);
                var offers = Field<System.Collections.IDictionary>(sender, "offers");
                var clients = Field<HashSet<TcpClient>>(offers[outgoing.Packet + ":0"], "ActiveClients");
                using (var active = new TcpClient())
                {
                    lock (Field<object>(sender, "gate")) clients.Add(active);
                    RightClickTransfer(list, index);
                    Check(!menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "删除记录"), "在途出站可删除");
                    menu.Close();
                    lock (Field<object>(sender, "gate")) clients.Remove(active);
                }
                RightClickTransfer(list, index);
                Check(menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "删除记录")
                    && !menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "删除文件"), "发送原件操作错误");
                menu.Close();
                RightClickTransfer(list, TransferIndex(list, 801, 0));
                Check(menu.Items.Cast<ToolStripItem>().Count(item => item.Text == "删除记录" || item.Text == "删除文件") == 2,
                    "已保存文件应同时提供删记录和删文件");
                menu.Close();
                list.Focus();
                Check(CommandKey(list, Keys.Control | Keys.A), "Ctrl+A 未被处理");
                RightClickTransfer(list, index);
                var delete = menu.Items.Cast<ToolStripItem>().Single(item => item.Text == "删除所选记录 (2)");
                Check(sender.CanCancelOutgoingFile(peer.Id, outgoing.Packet, 0), "未建立可撤销邀请");
                FinishDialogs(delete.PerformClick, "删除 2 条附件记录？", "删除记录", () => !window.IsBatchBusy, () =>
                {
                    var confirm = Application.OpenForms.OfType<ConfirmDialog>().Single();
                    string detail = Controls(confirm).OfType<TextBoxBase>().Single().Text;
                    Check(detail.Contains("停止未完成的发送邀请") && detail.Contains("已保存文件均保留"), "未说明撤回和保留范围");
                });
                menu.Close();
                Check(list.Items.Count == 0 && !sender.CanCancelOutgoingFile(peer.Id, outgoing.Packet, 0), "删记录遗留邀请");
                Pump(() => withdrawn == outgoing.Packet, "对方未收到逐件撤销通知");
                var reopened = new LocalStore(folder);
                Check(reopened.History(peer.Id, 10).Count == 0 && reopened.ReceivedFileRecords()
                    .Any(record => record.Deleted && record.GetLocalFiles().Contains(saved)), "重启记录复活或接收登记丢失");
                Check(File.ReadAllText(original) == "发送原件" && File.ReadAllText(saved) == "已保存的副本", "删记录改动了文件");
                var another = sender.SendMessage(peer, "", new[] { original });
                main.Sent(peer, another);
                Pump(() => another.State == "已送达" && delivered == another.Packet, "第二条邀请未确认");
                Peer back = receiver.Peers.Single(p => p.DeviceId == sender.Settings.DeviceId);
                receiver.NotifyReceivePaused(back, another.Packet, 0);
                Pump(() => another.Transfers[0].DisplayStatus() == "对方已暂停", "发送端未收到暂停状态");
                Field<RoundedButton[]>(window, "filters")[2].PerformClick();
                Pump(() => list.Items.Count == 1, "暂停项离开待处理筛选");
                RightClickTransfer(list, 0);
                Check(menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "取消此文件")
                    && !menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "重新发送"), "暂停后失去取消或误入重试");
                var pausedDelete = menu.Items.Cast<ToolStripItem>().Single(item => item.Text == "删除记录");
                FinishDialogs(pausedDelete.PerformClick, "删除 1 条附件记录？", "删除记录", () => !window.IsBatchBusy);
                menu.Close();
                Pump(() => withdrawn == another.Packet, "待处理项未撤销邀请");
                Check(new LocalStore(folder).History(peer.Id, 10).Count == 0 && File.ReadAllText(original) == "发送原件",
                    "撤销使任务离开筛选后，漏删记录或误删原件");
                // 反向发一个真实邀请，经传输页入口入队后同步暂停，先于下一条 UI 消息调度下载。
                var stages = new System.Collections.Concurrent.ConcurrentQueue<string>();
                receiver.TransferChanged += (record, id, percent, stage, rate) => stages.Enqueue(stage);
                var reverse = receiver.SendMessage(back, "", new[] { original });
                Pump(() => main.TransferRecords.Any(r => !r.Outgoing && r.Packet == reverse.Packet), "未收到反向邀请");
                var incoming = main.TransferRecords.Single(r => !r.Outgoing && r.Packet == reverse.Packet);
                main.TransferAction(incoming, 0, false);
                main.TransferAction(incoming, 0, true);
                Pump(() => stages.Contains("对方已暂停"), "传输页主动暂停未通知发送端");
                Check(incoming.Transfers[0].Status == "已暂停" && receiver.CanCancelOutgoingFile(back.Id, reverse.Packet, 0),
                    "暂停未保留接收或取消发送资格");
                main.TransferAction(incoming, 0, false);
                Pump(() => stages.Contains("对方已校验保存") && incoming.Transfers[0].Status == "已保存", "传输页恢复后未完成");
                Check(stages.Contains("发送中") && File.ReadAllText(incoming.Transfers[0].LocalPath) == "发送原件",
                    "暂停后没有重新发送或正式文件内容错误");
                window.Close();
                main.ExitApplication();
            }
        }

        private static void MissingRecords()
        {
            var store = new LocalStore(Path.Combine(root, "missing-records"));
            using (var network = new LanService(LocalFileSettings(store), FreePort(), true, "missing-records"))
            using (var main = new MainForm(network, store))
            {
                Peer peer = network.Peers.Single();
                string keep = Path.Combine(store.Root, "剩余 English.txt");
                string removedFolder = Path.Combine(store.Root, "外部移走的目录");
                Directory.CreateDirectory(removedFolder);
                string original = Path.Combine(removedFolder, "原件.jpg");
                string photo = Path.Combine(removedFolder, "旧图.jpg");
                string video = Path.Combine(removedFolder, "旧视频.mp4");
                foreach (string path in new[] { original, photo, video }) File.WriteAllText(path, "曾经保存的内容");
                Directory.Move(removedFolder, removedFolder + "-moved");
                File.WriteAllText(keep, "保留内容");
                var batch = LocalFileRecord(peer, 31, keep);
                batch.Transfers = new[] { batch.Transfers[0],
                    new FileTransferState { Id = 5, Name = "旧图.jpg", Status = "已保存", LocalPath = photo },
                    new FileTransferState { Id = 8, Name = "旧视频.mp4", Status = "已保存", LocalPath = video } };
                batch.Text = "保留配文\n[文件] 剩余 English.txt、旧图.jpg、旧视频.mp4";
                var sent = LocalFileRecord(peer, 32, original, true, "对方已校验保存");
                sent.Text = "[文件] 原件.jpg";
                var guest = new ChatRecord { Packet = 33, PeerId = "browser-guests", Sender = "浏览器访客",
                    Time = DateTime.Now, Text = "[文件] 资料.pdf", HasAttachments = true,
                    Transfers = new[] { new FileTransferState { Id = 0, Name = "资料.pdf", Status = IncomingBatchState.Deleted } } };
                foreach (var record in new[] { batch, sent, guest }) main.TrySave(record);
                var stale = store.History(peer.Id, 10);
                main.Show();
                main.OpenChat(peer);
                main.OpenTransfers();
                var window = Field<TransferWindow>(main, "transferWindow");
                var list = Field<ListBox>(window, "list");
                var menu = Field<ContextMenuStrip>(window, "menu");
                var remove = Field<Button>(window, "deleteSelected");
                CheckStorage(main);
                Action<int, string> removeRow = (id, button) =>
                {
                    RightClickTransfer(list, TransferIndex(list, 31, id));
                    Check(menu.Items.Cast<ToolStripItem>().Any(item => item.Text == "重新接收"), "重收入口丢失");
                    var entry = menu.Items.Cast<ToolStripItem>().Single(item => item.Text == "删除记录");
                    FinishDialogs(entry.PerformClick, "删除 1 条附件记录？", button);
                    menu.Close();
                };
                removeRow(5, "取消");
                Check(list.Items.Count == 5, "取消后任务消失");
                removeRow(5, "删除记录");
                Check(list.Items.Count == 4 && batch.Transfers.Length == 2, "删除记录未按附件生效");
                PressRow(window, TransferIndex(list, 31, 8), true);
                Check(remove.Visible && remove.Enabled && remove.AccessibleName == "删除记录"
                    && !Field<Button>(window, "pauseSelected").Enabled && !Field<Button>(window, "resumeSelected").Enabled,
                    "仅勾选缺失文件时操作错误");
                PressRow(window, TransferIndex(list, 31, 0), false);
                PressRow(window, TransferIndex(list, 32, 0), false);
                PressRow(window, TransferIndex(list, 33, 0), false);
                Check(remove.Enabled && remove.AccessibleName == "选择删除方式", "混选时缺少删除方式");
                FinishDialogs(() => ChooseFiles(window, 1, 4), "删除所选文件？", "取消");
                Check(File.Exists(keep) && list.Items.Count == 4, "取消删除文件后文件或记录消失");
                PressRow(window, TransferIndex(list, 31, 0), false);
                Check(remove.AccessibleName == "删除记录" && Field<ToolTip>(window, "tips").GetToolTip(remove) == "删除记录",
                    "取消勾选接收文件后垃圾桶没有切回删除记录");
                foreach (bool dark in new[] { false, true })
                {
                    Theme.Change(dark, "blue");
                    window.ClientSize = new Size(620, 620);
                    SaveSnapshot(window, "missing-records-" + (dark ? "dark" : "light"));
                    Check(((RoundedButton)remove).Glyph == "trash" && remove.Parent.Controls.OfType<Button>().Count() == 4,
                        "多选栏应该只有退出、暂停、继续和一个垃圾桶");
                }
                Theme.Change(false, "blue");
                string historyPath = (string)typeof(LocalStore).GetMethod("HistoryPath",
                    BindingFlags.Instance | BindingFlags.NonPublic).Invoke(store, new object[] { peer.Id });
                using (File.Open(historyPath, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    string feedback = FinishDialogs(remove.PerformClick, "删除 3 条附件记录？", "删除记录", null, () =>
                    {
                        var confirm = Application.OpenForms.OfType<ConfirmDialog>().Single();
                        Check(!Controls(confirm).OfType<TextBoxBase>().Single().Text.Contains("跳过"), "全选缺失项时多余提示");
                        SaveSnapshot(confirm, "missing-records-confirm");
                    });
                    Check(feedback.Contains("删除未完成") && remove.Visible && batch.Transfers.Length == 2,
                        "写失败后错误发布或无法重试");
                }
                Check(store.History(guest.PeerId, 10).Count == 0, "后续写失败时已提交的访客记录未清理");
                string skipped = FinishDialogs(remove.PerformClick, "删除 2 条附件记录？", "删除记录", null,
                    () =>
                    {
                        Directory.CreateDirectory(removedFolder);
                        File.WriteAllText(original, "恢复的原件");
                        sent.Transfers[0].Status = "发送中";
                    });
                Check(skipped.Contains("跳过 1 项") && File.ReadAllText(original) == "恢复的原件", "确认期间开始传输的记录未保留");
                CheckStorage(main);
                Check(!remove.Enabled && !Field<Button>(window, "pauseSelected").Enabled
                    && !Field<Button>(window, "resumeSelected").Enabled, "活动发送仍可批量删除");
                Check(CommandKey(list, Keys.Escape), "部分完成后应能退出多选");
                sent.Transfers[0].Status = "对方已校验保存";
                CheckStorage(main);
                PressRow(window, TransferIndex(list, 32, 0), true);
                FinishDialogs(remove.PerformClick, "删除 1 条附件记录？", "删除记录");
                Check(File.ReadAllText(original) == "恢复的原件", "删除已保存出站记录误删原件");
                var reopened = new LocalStore(store.Root);
                var last = reopened.History(peer.Id, 10).Single();
                Check(last.DisplayText() == "保留配文" && last.Transfers.Single().Id == 0 && File.ReadAllText(keep) == "保留内容",
                    "误删配文、同批未选附件或保存内容");
                Check(reopened.History(guest.PeerId, 10).Count == 0 && list.Items.Count == 1, "访客或发出记录未清理");
                var history = Field<BubbleHistory>(main.ActiveChat, "history");
                Check(history.Records.Single().Transfers.Length == 1, "已打开的聊天未同步");
                typeof(ChatForm).GetMethod("ApplyLoadedHistory", BindingFlags.Instance | BindingFlags.NonPublic)
                    .Invoke(main.ActiveChat, new object[] { stale, true });
                Check(history.Records.Single().Transfers.Single().Id == 0, "迟到的历史快照恢复了已删除消息");
                window.Close();
                main.ExitApplication();
            }
        }

        private static void ThumbnailDispatch()
        {
            var store = new LocalStore(Path.Combine(root, "thumbnail-dispatch"));
            using (var network = new LanService(LocalFileSettings(store), FreePort(), true, "thumbnail-dispatch"))
            using (var main = new MainForm(network, store))
            using (var window = new TransferWindow(main))
            {
                string path = Path.Combine(store.Root, "thumbnail.webp");
                File.WriteAllBytes(path, Convert.FromBase64String(
                    "UklGRjIAAABXRUJQVlA4TCUAAAAvR8NoAAdQ5kbUrP8BAEX6/58i+p/63//+97///e9///vf/0wAAA=="));
                main.TrackTransfer(LocalFileRecord(network.Peers.Single(), 401, path));
                main.Show();
                window.Show();
                var list = Field<ListBox>(window, "list");
                var cache = Field<Dictionary<string, Bitmap>>(window, "thumbnails");
                var decoding = Field<HashSet<string>>(window, "decoding");
                Pump(() => cache.ContainsKey(path), "初次缩略图未完成");
                object gate = typeof(WebpPreview).GetField("gate", BindingFlags.Static | BindingFlags.NonPublic).GetValue(null);
                var reset = typeof(TransferWindow).GetMethod("ResetThumbnails", BindingFlags.Instance | BindingFlags.NonPublic);
                var load = typeof(TransferWindow).GetMethod("LoadVisibleThumbnails", BindingFlags.Instance | BindingFlags.NonPublic);
                int ui = Environment.CurrentManagedThreadId;
                int refreshThread = 0;
                list.Invalidated += delegate
                {
                    if (cache.ContainsKey(path))
                        System.Threading.Interlocked.CompareExchange(ref refreshThread, Environment.CurrentManagedThreadId, 0);
                };
                var context = SynchronizationContext.Current;
                try
                {
                    lock (gate)
                    {
                        SynchronizationContext.SetSynchronizationContext(null);
                        reset.Invoke(window, null);
                        load.Invoke(window, null);
                        Check(decoding.Contains(path), "无上下文时未调度解码");
                    }
                }
                finally { SynchronizationContext.SetSynchronizationContext(context); }
                Pump(() => System.Threading.Volatile.Read(ref refreshThread) != 0, "无上下文时未显示缩略图");
                Check(refreshThread == ui && cache[path] != null, "缩略图刷新线程：" + refreshThread + "，UI 线程：" + ui);
                lock (gate)
                {
                    reset.Invoke(window, null);
                    Pump(() => decoding.Contains(path), "关闭前未进入解码");
                    window.Close();
                }
                Pump(() => decoding.Count == 0, "关闭后未完成解码收尾");
                Check(cache.Count == 0, "关闭后的缩略图回写了缓存");
                main.ExitApplication();
            }
        }

        private static void SelectedReceives()
        {
            var store = new LocalStore(Path.Combine(root, "selected-receives"));
            var contact = new SavedConversation { DeviceId = new string('6', 32), Endpoint = "127.0.0.1:" + FreePort(),
                Login = "selected", Nickname = "选中项" };
            var settings = new AppSettings { CloseToTray = false, Notifications = false, AutoReceiveFiles = false,
                ReceiveFolder = Path.Combine(store.Root, "received"), Conversations = new[] { contact } };
            using (var network = new LanService(settings, FreePort(), true, "selected-receives"))
            using (var main = new MainForm(network, store))
            using (var window = new TransferWindow(main))
            {
                var record = new ChatRecord { PeerId = network.Peers.Single().Id, Sender = contact.Nickname,
                    Packet = 50, Text = "[文件] 图片", Time = DateTime.Now, HasAttachments = true,
                    Transfers = Enumerable.Range(0, 3).Select(id => new FileTransferState { Id = id, Name = id + ".png",
                        Size = 2048, Sha256 = new string('a', 64), Status = "已暂停" }).ToArray() };
                store.Append(record);
                main.TrackTransfer(record);
                typeof(MainForm).GetField("automaticReceiving", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(main, true);
                main.Show();
                window.Show();
                Pump(() => Field<ListBox>(window, "list").Items.Count == 3, "未显示接收任务");
                var list = Field<ListBox>(window, "list");
                // 原生列表会先滚动再通知 MouseDown，保证实际按到只露出一半的第三行。
                window.Height += list.ItemHeight * 5 / 2 - list.ClientSize.Height;
                Check(list.GetItemRectangle(2).Top + 24 < list.Height && list.GetItemRectangle(2).Bottom > list.Height,
                    "未覆盖半可见末行");
                PressRow(window, 0, true);
                PressRow(window, 2, false);
                Check(Field<HashSet<string>>(window, "marked").Count == 2, "点击半可见末行漏选");
                Field<Button>(window, "resumeSelected").PerformClick();
                Check(record.Transfers.Select(file => file.Status).SequenceEqual(new[] { "排队中", "已暂停", "排队中" }),
                    "继续未准确命中两项：" + String.Join(",", record.Transfers.Select(file => file.Status)));
                PressRow(window, 2, false);
                Field<Button>(window, "pauseSelected").PerformClick();
                Check(record.Transfers.Select(file => file.Status).SequenceEqual(new[] { "已暂停", "已暂停", "排队中" }),
                    "暂停越过所选范围");
                Check(CommandKey(list, Keys.Escape) && !Field<Label>(window, "selectedCount").Visible, "Esc 未退出");
                var menu = Field<ContextMenuStrip>(window, "menu");
                var marked = Field<HashSet<string>>(window, "marked");
                PressRow(window, 0, true);
                RightClickTransfer(list, 0);
                Check(marked.Count == 1 && menu.Items[0].Text == "继续所选接收 (1)", "右键已选项改变选集");
                menu.Close();
                RightClickTransfer(list, 2);
                Check(marked.Count == 2 && menu.Items.OfType<ToolStripMenuItem>().Select(i => i.Text).SequenceEqual(
                    new[] { "暂停所选接收 (1)", "继续所选接收 (1)", "全选当前列表", "退出多选" }), "右键加选或适用项计数错误");
                SaveMenu(menu, "selection-receives");
                menu.Items.Cast<ToolStripItem>().Single(i => i.Text == "全选当前列表").PerformClick();
                menu.Close();
                RightClickTransfer(list, 1);
                Check(marked.Count == 3 && !menu.Items.Cast<ToolStripItem>().Any(i => i.Text == "全选当前列表"), "全选未生效");
                menu.Items.Cast<ToolStripItem>().Single(i => i.Text == "退出多选").PerformClick();
                menu.Close();
                Check(marked.Count == 0, "菜单退出未清除选集");
                foreach (string stage in new[] { "连接中", "接收中", "保存中" })
                {
                    var file = record.Transfers[0];
                    file.Status = stage + " · 点击取消";
                    var item = list.Items[TransferIndex(list, 50, 0)];
                    string label = (string)item.GetType().GetProperty("StatusText", BindingFlags.Instance |
                        BindingFlags.NonPublic).GetValue(item, null);
                    Check(label.Contains(stage) && !label.Contains("点击取消") && BubbleHistory.FileProgressLabel(file)
                        .Contains("点击取消"), "传输列表和聊天取消提示混用：" + label);
                }
                record.Transfers[0].Status = "已暂停";
                PressRow(window, 1, true);
                Field<RoundedButton[]>(window, "filters")[3].PerformClick();
                Check(list.Items.Count == 0 && !Field<Button>(window, "deleteSelected").Visible, "空筛选残留多选");
                window.Close();
                main.ExitApplication();
            }
        }
    }
}
