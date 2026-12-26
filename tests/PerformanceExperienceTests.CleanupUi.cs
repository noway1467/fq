using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal static partial class PerformanceExperienceTests
    {
        private static void TestU3FilteredHistoryCleanup(string root)
        {
            string dataDir = NewDir(root, "u3");
            string origDir = NewDir(root, "u3-orig");
            string recvDir = NewDir(root, "u3-recv");
            string unauthDir = NewDir(root, "u3-unauth");

            var store = new LocalStore(dataDir);
            string peerA = "peer-u3-a";
            string peerB = "peer-u3-b";
            string sha = new string('d', 64);

            // 同名发送原件 vs 已接收文件
            string originalFile = Path.Combine(origDir, "report.bin");
            string receivedLarge = Path.Combine(recvDir, "report.bin");
            string receivedSmall = Path.Combine(recvDir, "small.bin");
            string receivedPeerB = Path.Combine(recvDir, "peerb.bin");
            string unauthorizedFile = Path.Combine(unauthDir, "unregistered.bin");
            File.WriteAllBytes(originalFile, new byte[2 * 1024 * 1024]);
            string sibling = Path.Combine(recvDir, "同批-small.bin");
            byte[] siblingBytes = Enumerable.Repeat((byte)42, 42).ToArray();
            File.WriteAllBytes(sibling, siblingBytes);
            File.WriteAllBytes(receivedLarge, new byte[2 * 1024 * 1024]);
            File.WriteAllBytes(receivedSmall, new byte[512]);
            File.WriteAllBytes(receivedPeerB, new byte[2 * 1024 * 1024]);
            File.WriteAllBytes(unauthorizedFile, new byte[2 * 1024 * 1024]);

            DateTime oldDate = DateTime.Now.AddDays(-60);
            DateTime recentDate = DateTime.Now.AddDays(-1);

            // A: 旧大接收文件 (命中!)
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 1, Outgoing = false, Sender = "A", Text = "[文件] report.bin",
                Time = oldDate, HasAttachments = true, LocalFiles = new[] { receivedLarge, sibling },
                Transfers = new[]
                {
                    new FileTransferState { Id = 0, Name = "report.bin", Size = 2 * 1024 * 1024, Sha256 = sha,
                        Status = "已保存", Percent = 100, LocalPath = receivedLarge, ReceiveRetryCode = (int)ReceiveRetry.Stopped },
                    new FileTransferState { Id = 1, Name = "同批-small.bin", Size = 42, Sha256 = sha,
                        Status = "已保存", Percent = 100, LocalPath = sibling, ReceiveRetryCode = (int)ReceiveRetry.Stopped }
                }
            });
            // A: 旧大发送记录 (原件必须保护!)
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 2, Outgoing = true, Sender = "我", Text = "[文件] report.bin",
                Time = oldDate, HasAttachments = true, State = "已送达", LocalFiles = new[] { originalFile },
                Transfers = new[] { new FileTransferState { Id = 0, Name = "report.bin", Size = 2 * 1024 * 1024, Sha256 = sha,
                    Status = "对方已校验保存", Percent = 100, LocalPath = originalFile } }
            });
            // A: 旧小接收文件 (不满足 >= 1 MiB 筛选!)
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 3, Outgoing = false, Sender = "A", Text = "[文件] small.bin",
                Time = oldDate, HasAttachments = true, LocalFiles = new[] { receivedSmall },
                Transfers = new[] { new FileTransferState { Id = 0, Name = "small.bin", Size = 512, Sha256 = sha,
                    Status = "已保存", Percent = 100, LocalPath = receivedSmall,
                    ReceiveRetryCode = (int)ReceiveRetry.Stopped } }
            });
            // A: 新大接收记录在途 (不满足日期且在途!) + 旧大在途记录 (满足日期但必须保护!)
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 4, Outgoing = false, Sender = "A", Text = "[文件] inflight.bin",
                Time = oldDate, HasAttachments = true,
                Transfers = new[] { new FileTransferState { Id = 0, Name = "inflight.bin", Size = 2 * 1024 * 1024, Sha256 = sha,
                    Status = "接收中", Percent = 35,
                    ReceiveRetryCode = (int)ReceiveRetry.Active } }
            });
            // A: 未登记目录文件 (伪造未登记路径，验证 registeredOnly 保护!)
            // 先写记录再删 received-files.json 中的条目模拟未授权/外部文件
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 5, Outgoing = false, Sender = "A", Text = "[文件] unregistered.bin",
                Time = oldDate, HasAttachments = true, LocalFiles = new[] { unauthorizedFile },
                Transfers = new[] { new FileTransferState { Id = 0, Name = "unregistered.bin", Size = 3 * 1024 * 1024, Sha256 = sha,
                    Status = "已保存", Percent = 100, LocalPath = unauthorizedFile,
                    ReceiveRetryCode = (int)ReceiveRetry.Stopped } }
            });
            // B: 旧大接收文件 (联系人筛选为 A，必须不受影响!)
            store.Append(new ChatRecord
            {
                PeerId = peerB, Packet = 10, Outgoing = false, Sender = "B", Text = "[文件] peerb.bin",
                Time = oldDate, HasAttachments = true, LocalFiles = new[] { receivedPeerB },
                Transfers = new[] { new FileTransferState { Id = 0, Name = "peerb.bin", Size = 2 * 1024 * 1024, Sha256 = sha,
                    Status = "已保存", Percent = 100, LocalPath = receivedPeerB,
                    ReceiveRetryCode = (int)ReceiveRetry.Stopped } }
            });
            // A: 近期大文本记录 (不满足 30 天前)
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 6, Outgoing = false, Sender = "A", Text = "近期消息", Time = recentDate, State = "已收到"
            });

            var filter = new HistoryCleanupFilter
            {
                PeerId = peerA,
                BeforeLocal = DateTime.Now.Date.AddDays(-30),
                MinAttachmentBytes = 1L * 1024 * 1024
            };
            // 预览前记录文件长度验证「取消无写入」
            long historyLenBefore = Directory.GetFiles(dataDir, "history-*.jsonl").Sum(p => new FileInfo(p).Length);
            HistoryCleanupPreview preview = HistoryCleanupEngine.Preview(
                store, new[] { peerA, peerB }, filter, "联系人A", r => false, (r, f) => false);
            long historyLenAfterPreview = Directory.GetFiles(dataDir, "history-*.jsonl").Sum(p => new FileInfo(p).Length);

            Check(historyLenBefore == historyLenAfterPreview, "U3: 预览产生了写入副作用");
            // 文件登记长度不符时保护文件，聊天记录仍可单独删除。
            Check(preview.DeletableRecords.Count == 3, "U3: 预览命中可删除记录应为 3，实际=" + preview.DeletableRecords.Count);
            Check(preview.ProtectedBusyRecords.Count == 1, "U3: 在途记录应受保护，实际=" + preview.ProtectedBusyRecords.Count);
            Check(preview.ProtectedOriginalFiles == 1, "U3: 发送原件应被标记受保护，实际=" + preview.ProtectedOriginalFiles);
            Check(preview.DeletableReceivedFileCount == 1,
                "U3: 预览命中已登记接收文件应为 1，实际=" + preview.DeletableReceivedFileCount);
            Check(preview.ProtectedSummary() == "已保护  待处理记录 1 条 · 发送原件 1 个 · 未授权或已变更文件 1 个",
                "U3: 受保护分类或数量不正确：" + preview.ProtectedSummary());
            Check(preview.DeletableReceivedBytes == 2 * 1024 * 1024 && !preview.ReviewedReceivedPaths.ContainsKey(sibling),
                "U3: 同批小文件进入了大文件清理预览");
            Check(preview.ProtectedUnauthorizedFiles == 1, "U3: 长度不符/未登记文件应受保护，实际=" + preview.ProtectedUnauthorizedFiles);

            // 1) 分别确认：仅清理接收文件 -> 只删 receivedLarge，原件/未授权/B/所有历史记录保留
            ReceivedFilesDeletionResult fileRes = HistoryCleanupEngine.DeleteMatchedReceivedFiles(store, preview, (r, f) => false);
            Check(fileRes.DeletedCount == 1, "U3: 实际删除接收文件数应为 1，实际=" + fileRes.DeletedCount);
            Check(!File.Exists(receivedLarge), "U3: 命中接收文件未被删除");
            Check(File.Exists(originalFile), "U3: 同名发送原件被误删！");
            var kept = new LocalStore(dataDir).IncomingAttachments(peerA, 1).Single();
            Check(File.ReadAllBytes(sibling).SequenceEqual(siblingBytes) && kept.GetLocalFiles().Single() == sibling &&
                kept.Transfers.Single(file => file.Id == 1).Status == "已保存", "U3: 同批小文件或保存状态丢失");
            Check(File.Exists(receivedSmall), "U3: 小文件被误删");
            Check(File.Exists(receivedPeerB), "U3: 其他联系人 B 文件被误删");
            Check(File.Exists(unauthorizedFile), "U3: 未登记/不匹配文件被误删");
            Check(store.ReadPeerHistory(peerA).Count == 6, "U3: 清理接收文件不应删除聊天记录");

            // 2) 分别确认：删除聊天记录 -> 只删命中的 3 条，保护在途 #4、小文件 #3、近期 #6、以及联系人 B
            int deletedRecords = HistoryCleanupEngine.DeleteMatchedRecords(store, preview, r => false);
            Check(deletedRecords == 3, "U3: 实际删除记录数应为 3，实际=" + deletedRecords);
            var remainingA = store.ReadPeerHistory(peerA);
            Check(remainingA.Count == 3 && remainingA.Any(r => r.Packet == 4) &&
                remainingA.Any(r => r.Packet == 3) && remainingA.Any(r => r.Packet == 6),
                "U3: 在途、小文件或近期记录未正确保留");
            Check(store.ReadPeerHistory(peerB).Count == 1, "U3: 联系人 B 记录受影响");
            Check(File.Exists(originalFile), "U3: 删除记录后发送原件被误删");

            // 3) 审查补强：预览后文本变为 AwaitingAck 不应删除；预览后文件身份变化保留新文件
            string replacedFile = Path.Combine(recvDir, "changed-after-preview.bin");
            File.WriteAllBytes(replacedFile, new byte[2 * 1024 * 1024]);
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 7, Outgoing = false, Sender = "A", Text = "[文件] changed-after-preview.bin",
                Time = oldDate, HasAttachments = true, LocalFiles = new[] { replacedFile },
                Transfers = new[] { new FileTransferState { Id = 0, Name = "changed-after-preview.bin",
                    Size = 2 * 1024 * 1024, Sha256 = sha,
                    Status = "已保存", Percent = 100, LocalPath = replacedFile,
                    ReceiveRetryCode = (int)ReceiveRetry.Stopped } }
            });
            var lateText = new ChatRecord
            {
                PeerId = peerA, Packet = 8, Outgoing = true, Sender = "我", Text = "预览后重发文本",
                Time = oldDate, State = "已送达", SendRetryCode = (int)SendRetry.Stopped
            };
            store.Append(lateText);
            var recheckFilter = new HistoryCleanupFilter { PeerId = peerA, BeforeLocal = DateTime.Now.Date.AddDays(-30) };
            var undated = new ChatRecord { PeerId = peerA,
                Time = DateTimeOffset.FromUnixTimeMilliseconds(0).UtcDateTime };
            Check(!recheckFilter.Matches(undated) && new HistoryCleanupFilter().Matches(undated),
                "U3: 空时间只能在全部日期范围内清理");
            HistoryCleanupPreview recheckPreview = HistoryCleanupEngine.Preview(
                store, new[] { peerA }, recheckFilter, "联系人A", r => false, (r, f) => false);
            Check(recheckPreview.DeletableReceivedFileCount >= 1, "U3: 预览应包含 changed-after-preview.bin");
            Check(recheckPreview.DeletableRecords.Any(r => r.Packet == 8), "U3: 预览应包含 Packet 8");

            // 预览之后：修改文件内容(身份变化) & 将 Packet 8 切为等待确认
            byte[] newBytes = Encoding.UTF8.GetBytes("NEW-CONTENT-AFTER-PREVIEW");
            File.WriteAllBytes(replacedFile, newBytes);
            lateText.SetDelivery("等待确认", SendRetry.AwaitingAck);
            store.Append(lateText);

            var changedRes = HistoryCleanupEngine.DeleteMatchedReceivedFiles(store, recheckPreview, (r, f) => false);
            Check(changedRes.FailedCount >= 1 && File.Exists(replacedFile) && File.ReadAllBytes(replacedFile).SequenceEqual(newBytes),
                "U3: 预览后身份已变化的新文件必须被保留");
            HistoryCleanupEngine.DeleteMatchedRecords(store, recheckPreview, r => false);
            ChatRecord survivingLate = store.ReadPeerHistory(peerA).FirstOrDefault(r => r.Packet == 8);
            Check(survivingLate != null && survivingLate.DeliveryPolicy == SendRetry.AwaitingAck,
                "U3: 预览之后变为等待确认的记录不应被删除");
            CheckPendingCleanup(root);
            CheckClosedCleanup(root);
            Pass("U3 Windows 同批大小筛选、清理保护和提前关窗后的会话与任务刷新");
        }

        private static void CheckPendingCleanup(string root)
        {
            var store = new LocalStore(NewDir(root, "pending-cleanup"));
            const string peer = "cleanup-pending";
            var waiting = new ChatRecord {
                PeerId = peer, Packet = 11, Time = DateTime.Now, Outgoing = true,
                Text = "离线消息", TextRecipient = peer + "/" + new string('a', 64)
            };
            waiting.SetDelivery(ChatRecord.WaitingText, SendRetry.Retryable);
            store.Append(waiting);
            var stopped = waiting.Snapshot();
            stopped.Packet = 12;
            stopped.SetDelivery(ChatRecord.StoppedText, SendRetry.Manual);
            store.Append(stopped);
            store.Append(new ChatRecord {
                PeerId = peer, Packet = 13, Time = DateTime.Now, Sender = "A", State = "已收到",
                Text = "[文件] pending.bin", HasAttachments = true,
                Transfers = new[] { new FileTransferState { Id = 1, Name = "pending.bin", Size = 10,
                    Sha256 = new string('b', 64), Status = "待接收", ReceiveRetryCode = (int)ReceiveRetry.Invitation } }
            });
            var cold = new LocalStore(store.Root);
            var preview = HistoryCleanupEngine.Preview(cold, new[] { peer }, new HistoryCleanupFilter(), "全部联系人",
                r => false, (r, f) => false);
            int deleted = HistoryCleanupEngine.DeleteMatchedRecords(cold, preview, r => false);
            var remaining = new LocalStore(store.Root).ReadPeerHistory(peer);
            Console.WriteLine("待处理保护数=" + preview.ProtectedBusyRecords.Count + "，删除数=" + deleted +
                "，重读剩余编号=" + String.Join(",", remaining.Select(r => r.Packet)));
            Check(remaining.Any(r => r.Packet == 13 && r.HasWaitingInvitation()), "清理误删待接收邀请");
            Check(remaining.Any(r => r.Packet == 11 && r.WaitingForTextDelivery && r.TextRecipient == waiting.TextRecipient),
                "清理误删离线待发文字，无法继续按原号投递");
            Check(preview.ProtectedBusyRecords.Count == 2 && deleted == 1 && remaining.All(r => r.Packet != 12),
                "只应删除已停止自动发送的文字");
        }

        private static void CheckClosedCleanup(string root)
        {
            var store = new LocalStore(NewDir(root, "closed-cleanup"));
            var settings = new AppSettings { AutoCheckUpdates = false, CloseToTray = false, AutoReceiveFiles = false,
                ReceiveFolder = Path.Combine(store.Root, "received") };
            var peer = MakePeer("cleanup-close", "关窗测试", 54311);
            string path = Path.Combine(store.Root, "saved.txt");
            File.WriteAllBytes(path, new byte[] { 1, 2, 3 });
            var record = new ChatRecord {
                PeerId = peer.Id, Packet = 73, Time = DateTime.Now, Sender = peer.DisplayName, Text = "清理测试",
                State = "已保存", LocalFiles = new[] { path }, HasAttachments = true,
                Transfers = new[] { new FileTransferState { Id = 0, Size = 3, LocalPath = path,
                    Name = "saved.txt", Status = "已保存", Percent = 100 } }
            };
            store.Append(record);
            Peer pausedPeer = MakePeer("cleanup-paused", "未打开的暂停会话", 54312);
            var paused = new ChatRecord
            {
                PeerId = pausedPeer.Id, Packet = 74, Time = DateTime.Now, Text = "暂停附件", HasAttachments = true,
                State = "已暂停", Transfers = new[] { new FileTransferState
                {
                    Id = 0, Name = "partial.bin", Size = 10, Sha256 = new string('c', 64),
                    Status = "已暂停", ReceiveRetryCode = (int)ReceiveRetry.Stopped
                } }
            };
            store.Append(paused);
            var attachment = new Attachment { Id = 0, Name = "partial.bin", Size = 10, Sha256 = new string('c', 64) };
            string partial = LanService.PartialPath(pausedPeer, 74, attachment,
                SendBatch.Destination(settings.ReceiveFolder, attachment));
            File.WriteAllBytes(partial, new byte[] { 3, 1, 4 });
            string original = Path.Combine(store.Root, "outgoing.txt");
            File.WriteAllBytes(original, new byte[] { 8, 5, 9 });
            var outgoing = record.Snapshot();
            outgoing.Packet = 75;
            outgoing.Outgoing = true;
            outgoing.LocalFiles = new[] { original };
            outgoing.Transfers[0].LocalPath = original;
            outgoing.Transfers[0].Status = "等待对方接收";
            outgoing.Transfers[0].Percent = 0;
            outgoing.Transfers[0].Sha256 = SecureIdentity.HashFile(original);
            outgoing.SetDelivery("发送失败", SendRetry.Retryable);
            store.Append(outgoing);
            using (var identity = new SecureIdentity(store.Root))
            {
                identity.ConfirmPeer = (name, code) => true;
                Check(identity.EnsureTrusted(peer.DeviceId, peer.Fingerprint, peer.DisplayName), "夹具未建立信任");
            }
            string offers = Path.Combine(store.Root, "transfer-offers.json");
            File.WriteAllText(offers, new System.Web.Script.Serialization.JavaScriptSerializer().Serialize(new[]
            {
                new LanService.StoredOffer
                {
                    Key = "75:0", FileId = 0, Record = outgoing, Path = original, Size = 3,
                    ModifiedTicks = File.GetLastWriteTimeUtc(original).Ticks, ExpiresTicks = DateTime.UtcNow.AddDays(1).Ticks,
                    DeviceId = peer.DeviceId, Fingerprint = peer.Fingerprint, Sha256 = outgoing.Transfers[0].Sha256
                }
            }));
            using (var network = new LanService(settings, FeiqLight.Tests.LoopbackPorts.Chat(), true, "cleanup"))
            using (var main = new MainForm(network, store))
            {
                network.ConfigureSecurity(store.Root, (name, code) => true);
                Check(network.CanCancelOutgoingFile(peer.Id, 75, 0), "清理前未恢复真实出站授权");
                GetField<Dictionary<string, Peer>>(network, "peers").Add(peer.Id, peer);
                GetField<Dictionary<string, Peer>>(network, "peers").Add(pausedPeer.Id, pausedPeer);
                main.Show();
                main.OpenChat(peer);
                main.OpenTransfers();
                var tasks = GetField<TransferWindow>(main, "transferWindow");
                var rows = GetField<ListBox>(tasks, "list");
                var history = GetField<BubbleHistory>(main.ActiveChat, "history");
                Check(WaitUntil(() => rows.Items.Count == 3 && history.Records.Length == 2), "清理前任务未显示");
                CloseDuringCleanup(main, store, network, "ConfirmAndDeleteFilesAsync");
                Check(!File.Exists(path), "已确认的文件清理没有完成");
                bool fileRefreshed = history.Records.Single(r => r.Packet == 73).Transfers[0].Status == IncomingBatchState.Deleted &&
                    main.TransferRecords.Single(r => r.Packet == 73).Transfers[0].Status == IncomingBatchState.Deleted;
                ChatRecord retry = main.BeginRetry(outgoing);
                var preview = HistoryCleanupEngine.Preview(store, new[] { peer.Id }, new HistoryCleanupFilter(),
                    peer.DisplayName, main.IsCleanupRecordBusy, main.IsCleanupFileBusy);
                var committed = new List<HistoryCleanupEngine.RemovedBatch>();
                bool refused = false;
                using (new FileStream(offers, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    try { HistoryCleanupEngine.DeleteMatchedRecords(store, preview, main.IsCleanupRecordBusy, committed, network); }
                    catch (IOException) { refused = true; }
                }
                Check(refused && committed.Count == 0 && store.ReadPeerHistory(peer.Id).Count == 2
                    && File.Exists(partial) && !retry.RetryInvalidated, "撤销授权写失败时提前删除了记录或断点");
                CloseDuringCleanup(main, store, network, "ConfirmAndDeleteRecordsAsync");
                Check(store.ReadPeerHistory(peer.Id).Count == 0 && store.ReadPeerHistory(pausedPeer.Id).Count == 0,
                    "已确认的记录清理没有完成");
                bool rowsRefreshed = WaitUntil(() => history.Records.Length == 0 && rows.Items.Count == 0);
                Console.WriteLine("关窗后文件状态刷新=" + fileRefreshed + "，消息与任务移除=" + rowsRefreshed);
                Check(fileRefreshed && rowsRefreshed, "清理已落盘，但聊天或任务仍显示旧内容");
                Check(!File.Exists(partial) && !network.CanCancelOutgoingFile(peer.Id, 75, 0)
                    && retry.RetryInvalidated && File.Exists(original), "条件清理遗留断点、出站授权或重试快照，或误删原件");
                CheckScrollablePeerPicker(main, store, network);
                main.ExitApplication();
            }
        }

        private static void CheckScrollablePeerPicker(MainForm main, LocalStore store, LanService network)
        {
            var peerMap = GetField<Dictionary<string, Peer>>(network, "peers");
            for (int i = 1; i <= 16; i++)
            {
                Peer extra = MakePeer("scroll-peer-" + i, "滚动联系人 #" + i, 54400 + i);
                peerMap[extra.Id] = extra;
            }
            using (var dialog = new HistoryCleanupDialog(store, network, main))
            {
                dialog.Show(main);
                Check(WaitUntil(() => dialog.CurrentPreview != null), "多联系人清理弹窗未生成预览");
                Control picker = GetField<Control>(dialog, "peerPicker");
                picker.Focus();
                Pump(20);
                CheckBorderSymmetry(picker, "多联系人清理弹窗聚焦 peerPicker");
                ToolStripDropDown menu = OpenCleanupMenu(picker);
                var popup = (HistoryCleanupDialog.ICleanupPickerPopup)menu;
                Check(popup.ItemCount >= 17 && popup.MaxScroll > 0,
                    "联系人过多时未启用可滚动列表：count=" + popup.ItemCount + " maxScroll=" + popup.MaxScroll);
                Check(menu.Height <= 560, "联系人滚动弹窗高度未受控：" + menu.Height);
                popup.ListView.AutoScrollPosition = new Point(0, popup.MaxScroll);
                Pump(20);
                Check(popup.ScrollOffset > 0, "联系人滚动列表滚动后偏移未变化");
                int last = popup.ItemCount - 1;
                Check(popup.SelectRow(last), "无法选中滚到底部的联系人");
                if (menu.Visible) menu.Close(ToolStripDropDownCloseReason.ItemClicked);
                Check(WaitUntil(() => dialog.CurrentPreview != null && !String.IsNullOrEmpty(dialog.CurrentPreview.Filter.PeerId)),
                    "选中滚动列表末项后未更新筛选条件");
                dialog.Close();
            }
        }

        private static void CloseDuringCleanup(MainForm main, LocalStore store, LanService network, string method)
        {
            using (var dialog = new HistoryCleanupDialog(store, network, main))
            using (var timer = new System.Windows.Forms.Timer { Interval = 30 })
            {
                dialog.Show(main);
                Check(WaitUntil(() => dialog.CurrentPreview != null), "清理预览没有返回");
                timer.Tick += delegate {
                    var confirm = Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault();
                    if (confirm == null) return;
                    timer.Stop();
                    confirm.AcceptButton.PerformClick();
                };
                Task operation;
                // 保持存储锁直到窗口释放，确保后台提交一定发生在关窗之后。
                lock (GetField<object>(store, "gate"))
                {
                    timer.Start();
                    operation = (Task)typeof(HistoryCleanupDialog).GetMethod(method,
                        BindingFlags.Instance | BindingFlags.NonPublic).Invoke(dialog, null);
                    Check(!operation.IsCompleted && !timer.Enabled, "未进入已确认的后台清理阶段");
                    GetField<Button>(dialog, "closeButton").PerformClick();
                    Check(dialog.IsDisposed, "清理窗口未释放");
                }
                Check(WaitUntil(() => operation.IsCompleted), "关窗后清理回调未结束");
                operation.GetAwaiter().GetResult();
            }
        }

        private static void CheckDismissedHistory(string dataDir, AppSettings settings, Peer peer)
        {
            var store = new LocalStore(dataDir);
            using (var network = new LanService(settings, FeiqLight.Tests.LoopbackPorts.Chat(), true, "dismiss"))
            using (var main = new MainForm(network, store))
            using (var entered = new ManualResetEventSlim())
            using (var release = new ManualResetEventSlim())
            {
                store.HistoryScanHook = id => {
                    entered.Set();
                    Check(release.Wait(10000), "关闭聊天记录后没有释放扫描");
                };
                main.Show();
                main.OpenChat(peer);
                ChatForm chat = main.ActiveChat;
                var editor = GetField<RichTextBox>(chat, "editor");
                editor.Text = "保留草稿";
                Check(entered.Wait(3000), "未进入冷读");
                try
                {
                    Descendants(chat).OfType<Button>().Single(b => b.AccessibleName == "聊天记录").PerformClick();
                    var dialog = Application.OpenForms.OfType<HistoryDialog>().Single();
                    Check(!dialog.Modal && dialog.Owner == null && main.Enabled, "历史窗口阻塞了聊天");
                    dialog.Close();
                    Check(dialog.IsDisposed, "关闭后历史窗口未释放");
                }
                finally { release.Set(); }
                Check(WaitUntil(() => chat.InitialHistoryLoaded && !chat.IsLoadingHistory), "关闭历史窗口后仍在加载");
                Check(GetField<BubbleHistory>(chat, "history").Records.Last().Packet == 1200 && editor.Text == "保留草稿",
                    "关闭历史窗口后消息或草稿缺失");
                main.ExitApplication();
            }
        }

        private delegate bool WindowVisitor(IntPtr window, IntPtr state);

        [DllImport("user32.dll")]
        private static extern bool EnumThreadWindows(uint thread, WindowVisitor visit, IntPtr state);

        [DllImport("kernel32.dll")]
        private static extern uint GetCurrentThreadId();

        private static IEnumerable<Control> Descendants(Control root)
        {
            foreach (Control child in root.Controls)
            {
                yield return child;
                foreach (Control nested in Descendants(child)) yield return nested;
            }
        }

        private static ToolStripDropDown OpenCleanupMenu(Control picker)
        {
            picker.Focus();
            typeof(Control).GetMethod("OnClick", BindingFlags.Instance | BindingFlags.NonPublic)
                .Invoke(picker, new object[] { EventArgs.Empty });
            ToolStripDropDown menu = null;
            EnumThreadWindows(GetCurrentThreadId(), (window, state) =>
            {
                var candidate = Control.FromHandle(window) as ToolStripDropDown;
                var popup = candidate as HistoryCleanupDialog.ICleanupPickerPopup;
                if (candidate != null && candidate.Visible && popup != null && popup.SourcePicker == picker)
                {
                    menu = candidate;
                }
                return menu == null;
            }, IntPtr.Zero);
            Check(menu != null, "未打开筛选菜单：" + picker.AccessibleName);
            return menu;
        }

        private static void CheckBorderSymmetry(Control control, string label)
        {
            using (var bmp = new Bitmap(control.Width, control.Height))
            {
                control.DrawToBitmap(bmp, new Rectangle(0, 0, bmp.Width, bmp.Height));
                Color top = bmp.GetPixel(bmp.Width / 2, 0);
                Color bottom = bmp.GetPixel(bmp.Width / 2, bmp.Height - 1);
                Color left = bmp.GetPixel(0, bmp.Height / 2);
                Color right = bmp.GetPixel(bmp.Width - 1, bmp.Height / 2);
                Check(Math.Abs(top.R - bottom.R) + Math.Abs(top.G - bottom.G) + Math.Abs(top.B - bottom.B) <= 6,
                    label + " 上下边框不等粗或被裁切：" + top + " / " + bottom);
                Check(Math.Abs(left.R - right.R) + Math.Abs(left.G - right.G) + Math.Abs(left.B - right.B) <= 6,
                    label + " 左右边框不等粗或被裁切：" + left + " / " + right);
            }
        }

        private static void ExerciseCleanupPickers(HistoryCleanupDialog cleanup, bool dark)
        {
            Check(WaitUntil(() => cleanup.CurrentPreview != null), "UI: 清理弹窗未生成预览");
            Check(cleanup.ClientSize.Width >= 500 && cleanup.ClientSize.Height >= 400, "UI: 清理弹窗尺寸异常");
            foreach (string name in new[] { "peerPicker", "datePicker", "sizePicker" })
            {
                Control picker = GetField<Control>(cleanup, name);
                picker.Focus();
                Pump(20);
                CheckBorderSymmetry(picker, "聚焦 " + name);
                Console.WriteLine("打开并关闭 " + name);
                OpenCleanupMenu(picker).Close(ToolStripDropDownCloseReason.Keyboard);
                Pump(30);
                var menu = OpenCleanupMenu(picker);
                var popup = (HistoryCleanupDialog.ICleanupPickerPopup)menu;
                var before = cleanup.CurrentPreview;
                Check(popup.SelectRow(1), "无法选中第 2 项：" + name);
                if (menu.Visible) menu.Close(ToolStripDropDownCloseReason.ItemClicked);
                Check(WaitUntil(() => cleanup.CurrentPreview != null && cleanup.CurrentPreview != before),
                    "切换筛选后预览未刷新：" + name);
                var reopened = OpenCleanupMenu(picker);
                var reopenedPopup = (HistoryCleanupDialog.ICleanupPickerPopup)reopened;
                string rowLabel, rowIdentity, rowDetail;
                bool rowSelected;
                reopenedPopup.DescribeRow(1, out rowLabel, out rowIdentity, out rowDetail, out rowSelected);
                Check(rowSelected && reopenedPopup.SelectedIndex == 1, "重开后没有标记选中项：" + name);
                if (name == "peerPicker")
                {
                    Check(rowIdentity == cleanup.CurrentPreview.Filter.PeerId &&
                        !String.IsNullOrEmpty(rowDetail), "头像、地址和实际清理对象应一致");
                    CaptureCleanup(reopened, "contacts", dark);
                }
                reopened.Close(ToolStripDropDownCloseReason.AppClicked);
            }
            Check(cleanup.CurrentPreview.Filter.BeforeLocal == DateTime.Today.AddDays(-7) &&
                cleanup.CurrentPreview.Filter.MinAttachmentBytes == 1, "筛选条件没有正确应用");
            Check(GetField<Label>(cleanup, "recordCount").Text == cleanup.CurrentPreview.DeletableRecords.Count + " 条" &&
                GetField<Label>(cleanup, "fileCount").Text == cleanup.CurrentPreview.DeletableReceivedFileCount + " 个" &&
                GetField<Label>(cleanup, "fileSize").Text == Theme.SizeText(cleanup.CurrentPreview.DeletableReceivedBytes),
                "清理预览三项统计与筛选结果不一致");
            CaptureCleanup(cleanup, "cleanup", dark);
        }

        private static void CaptureCleanup(Control control, string name, bool dark)
        {
            string captureDir = Environment.GetEnvironmentVariable("FEIQ_UI_CAPTURE_DIR");
            if (String.IsNullOrEmpty(captureDir)) return;
            Directory.CreateDirectory(captureDir);
            using (var bmp = new Bitmap(control.Width, control.Height))
            {
                control.DrawToBitmap(bmp, new Rectangle(0, 0, bmp.Width, bmp.Height));
                bmp.Save(Path.Combine(captureDir, "windows-" + name + "-" + (dark ? "dark" : "light") + ".png"),
                    System.Drawing.Imaging.ImageFormat.Png);
            }
        }

        private static void CheckCleanupEntry(MainForm main, bool dark)
        {
            Exception failure = null;
            ThreadExceptionEventHandler capture = (sender, args) => failure = failure ?? args.Exception;
            Application.ThreadException += capture;
            try
            {
                using (var timer = new System.Windows.Forms.Timer { Interval = 50 })
                {
                    int opened = 0;
                    timer.Tick += delegate
                    {
                        Form form = Application.OpenForms.Cast<Form>().Last(f => f.Modal && f.Visible);
                        try
                        {
                            if (form is SettingsDialog)
                            {
                                var actions = Descendants(form).OfType<Button>().ToArray();
                                Button open = actions.Single(b => b.Text == "按条件清理聊天记录");
                                Check(open.Visible && open.Enabled, "存储管理缺少可用的条件清理入口");
                                var grid = (TableLayoutPanel)open.Parent;
                                Check(grid.ColumnCount == 2 && grid.RowCount == 2 && grid.Controls.Count == 4,
                                    "存储管理应为两行两列");
                                var body = GetField<Panel>(form, "body");
                                body.AutoScrollPosition = new Point(0, body.DisplayRectangle.Height);
                                Check(grid.Controls.Cast<Button>().All(b => b.BackColor != grid.BackColor &&
                                    b.Width >= TextRenderer.MeasureText(b.Text, b.Font).Width), "操作按钮底色或宽度异常");
                                CaptureCleanup(form, "storage", dark);
                                form.Size = form.MinimumSize;
                                body.AutoScrollPosition = new Point(0, body.DisplayRectangle.Height);
                                CaptureCleanup(form, "storage-narrow", dark);
                                Check(grid.Controls.Cast<Button>().All(b => b.Width >=
                                    TextRenderer.MeasureText(b.Text, b.Font, Size.Empty, TextFormatFlags.NoPadding).Width + 24),
                                    "窄窗存储管理按钮文字被截断：" + grid.Size);
                                actions.Single(b => b.Text == "聊天记录保存、导入与导出").PerformClick();
                                open.PerformClick();
                                if (failure == null) open.PerformClick();
                            }
                            else if (form is HistoryStorageDialog)
                            {
                                Check(!Descendants(form).OfType<Button>().Any(b => b.Text.Contains("清理")),
                                    "导入导出页仍显示清理入口");
                            }
                            else if (form is HistoryCleanupDialog)
                            {
                                timer.Stop();
                                ExerciseCleanupPickers((HistoryCleanupDialog)form, dark);
                                opened++;
                                timer.Start();
                            }
                        }
                        catch (Exception error) { failure = failure ?? error; }
                        finally { form.Close(); }
                    };
                    timer.Start();
                    main.OpenSettings(SettingsPage.Files);
                    timer.Stop();
                    if (failure != null) throw new Exception("从存储管理操作清理弹窗失败", failure);
                    Check(opened == 2, "未能从存储管理连续两次打开清理弹窗");
                }
            }
            finally { Application.ThreadException -= capture; }
        }
    }
}
