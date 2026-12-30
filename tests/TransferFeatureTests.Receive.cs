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
        private static void PauseResume()
        {
            var mixed = new[] {
                new FileTransferState { Status = "已保存" }, new FileTransferState { Status = "接收中" },
                new FileTransferState { Status = "已拒绝" }, new FileTransferState { Status = "连接已断开" }, null
            };
            if (MainForm.ResumeSummary(mixed) != "本次接收 1 / 5 · 失败 2 · 已停止 1")
                throw new Exception("批量续传混合状态汇总错误");
            byte[] content = new byte[4 * 1024 * 1024];
            new Random(17).NextBytes(content);
            TcpListener listener = new TcpListener(IPAddress.Loopback, 0);
            listener.Start();
            long resumed = -1;
            using (var node = new LanService(new AppSettings(), FreePort(), true, "receiver"))
            using (var cancel = new CancellationTokenSource())
            using (var sender = new TlsFilePeer(Path.Combine(root, "pause-fixture"), (IPEndPoint)listener.LocalEndpoint, node))
            {
                var file = new Attachment
                {
                    Id = 1,
                    Name = "pause.bin",
                    Size = content.Length,
                    Modified = 1,
                    Sha256 = SecureIdentity.Hash(content)
                };
                Peer peer = sender.Peer;
                string path = Path.Combine(root, "pause.bin"), partial = LanService.PartialPath(peer, 1, file, path);
                Task serving = Task.Run(() =>
                {
                    try
                    {
                        for (int attempt = 0; attempt < 2; attempt++)
                            using (TcpClient socket = listener.AcceptTcpClient())
                            {
                                long offset;
                                using (Stream stream = sender.Open(socket, file, out offset))
                                {
                                    if (attempt == 1)
                                        resumed = offset;
                                    try
                                    {
                                        for (long pos = offset; pos < content.Length; pos += 32768)
                                        {
                                            int count = (int)Math.Min(32768, content.Length - pos);
                                            stream.Write(content, (int)pos, count);
                                            Thread.Sleep(4);
                                        }

                                        SecureIdentity.ReadText(stream, 128);
                                    }
                                    catch (IOException)
                                    {
                                    }
                                }
                            }
                    }
                    finally
                    {
                        listener.Stop();
                    }
                });
                var progress = new Progress
                {
                    Update = value =>
                    {
                        if (value.Percent >= 10)
                            cancel.Cancel();
                    }
                };
                try
                {
                    node.ReceiveFileAsync(peer, 1, file, path, null, cancel.Token, true, progress, () => true).GetAwaiter().GetResult();
                    throw new Exception("暂停未中止下载");
                }
                catch (OperationCanceledException)
                {
                }

                long size = new FileInfo(partial).Length;
                Check(size > 0 && size < content.Length, "暂停未保留非空断点");
                string saved = node.ReceiveFileAsync(peer, 1, file, path, null, CancellationToken.None, true).GetAwaiter().GetResult();
                Check(resumed == size, "续传未使用落盘偏移");
                Check(File.ReadAllBytes(saved).SequenceEqual(content), "续传内容变化");
                Check(serving.Wait(5000), "发送测试未结束");
            }
        }

        private static void BatchDeleteRegression()
        {
            foreach (bool dark in new[]
            {
                false,
                true
            }

            )
            {
                Theme.Configure(dark, "blue");
                var store = new LocalStore(Path.Combine(root, "batch-delete-" + dark));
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
                            Login = "batch-peer",
                            Nickname = "批量删除 中文 English"
                        }
                    }
                };
                using (var network = new LanService(settings, FreePort(), true, "batch-delete"))
                using (var main = new MainForm(network, store))
                {
                    Peer peer = network.Peers.Single();
                    string saved = Path.Combine(store.Root, "已保存.txt"), missing = Path.Combine(store.Root,
                        "外部已删.txt"), original = Path.Combine(store.Root, "发送原文件.txt");
                    File.WriteAllText(saved, "received");
                    File.WriteAllText(missing, "removed externally");
                    File.Delete(missing);
                    File.WriteAllText(original, "sender original");
                    var pending = new FileTransferState
                    {
                        Id = 4,
                        Name = "待接收.bin",
                        Size = 4096,
                        Modified = 1,
                        Sha256 = new string ('a', 64),
                        RelativePath = "未接收/待接收.bin",
                        Status = "已暂停",
                        Percent = 40
                    };
                    var incoming = new ChatRecord
                    {
                        PeerId = peer.Id,
                        Packet = 11,
                        Sender = peer.Nickname,
                        Text = "保留整条消息",
                        Time = DateTime.Now,
                        State = "已收到",
                        HasAttachments = true,
                        LocalFiles = new[]
                        {
                            saved,
                            missing
                        },
                        Transfers = new[]
                        {
                            new FileTransferState
                            {
                                Id = 0,
                                Name = "已保存.txt",
                                LocalPath = saved,
                                Status = "已保存",
                                Percent = 100
                            },
                            new FileTransferState
                            {
                                Id = 1,
                                Name = "外部已删.txt",
                                LocalPath = missing,
                                Status = "已保存",
                                Percent = 100
                            },
                            new FileTransferState
                            {
                                Id = 2,
                                Name = "以前已删.txt",
                                Status = "本机文件已删除"
                            },
                            new FileTransferState
                            {
                                Id = 3,
                                Name = "旧保存记录.txt",
                                Status = "已保存",
                                Percent = 100
                            },
                            pending
                        }
                    };
                    string alias = Path.Combine(store.Root, "规范化目录", "..", Path.GetFileName(saved));
                    var duplicate = new ChatRecord
                    {
                        PeerId = peer.Id,
                        Packet = 12,
                        Sender = peer.Nickname,
                        Text = "同路径附件",
                        Time = DateTime.Now,
                        HasAttachments = true,
                        LocalFiles = new[]
                        {
                            alias
                        },
                        Transfers = new[]
                        {
                            new FileTransferState
                            {
                                Id = 0,
                                Name = "已保存.txt",
                                LocalPath = alias,
                                Status = "已保存",
                                Percent = 100
                            }
                        }
                    };
                    var outgoing = new ChatRecord
                    {
                        PeerId = peer.Id,
                        Packet = 13,
                        Sender = "自己",
                        Text = "原文件保留",
                        Time = DateTime.Now,
                        Outgoing = true,
                        State = "已送达",
                        HasAttachments = true,
                        LocalFiles = new[]
                        {
                            original
                        },
                        Transfers = new[]
                        {
                            new FileTransferState
                            {
                                Id = 0,
                                Name = "发送原文件.txt",
                                LocalPath = original,
                                Status = "等待对方接收"
                            }
                        }
                    };
                    foreach (ChatRecord record in new[]
                    {
                        incoming,
                        duplicate,
                        outgoing
                    }

                    )
                    {
                        store.Append(record);
                        main.TrackTransfer(record);
                    }

                    var attachment = new Attachment
                    {
                        Id = pending.Id,
                        Name = pending.Name,
                        Size = pending.Size,
                        Modified = pending.Modified,
                        Sha256 = pending.Sha256,
                        RelativePath = pending.RelativePath
                    };
                    string partial = LanService.PartialPath(peer, incoming.Packet, attachment,
                        SendBatch.Destination(settings.ReceiveFolder, attachment));
                    File.WriteAllBytes(partial, new byte[128]);
                    main.Show();
                    main.OpenChat(peer);
                    ChatForm chat = main.ActiveChat;
                    BubbleHistory history = Field<BubbleHistory>(chat, "history");
                    Button deleteFiles = Controls(chat).OfType<Button>().Single(button => button.AccessibleName == "批量删除本机文件");
                    history.SetRecords(new[] { outgoing });
                    history.SelectAllMessages();
                    Check(!deleteFiles.Enabled, "只选发送原文件时仍可批量删文件");
                    history.SetRecords(new[] { incoming, duplicate, outgoing });
                    history.SelectAllMessages();
                    typeof(BubbleHistory).GetField("selected", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(history, 0);
                    Check(deleteFiles.Enabled && deleteFiles.ForeColor.ToArgb() == Theme.Danger.ToArgb(), "混合入站附件未启用危险色删除文件按钮");
                    TableLayoutPanel bar = Controls(chat).OfType<TableLayoutPanel>().Single(panel => panel.AccessibleName == "消息多选操作栏");
                    Check(bar.ColumnCount == 5 && new[] { "全选", "删除", "取消" }.All(text =>
                        bar.Controls.OfType<Button>().Any(button => button.Text == text)), "旧多选按钮文案或列数被破坏");
                    main.ClientSize = new Size(720, 620);
                    Application.DoEvents();
                    foreach (Button button in bar.Controls.OfType<Button>())
                        Check(bar.ClientRectangle.Contains(button.Bounds) &&
                            button.Width >= TextRenderer.MeasureText(button.Text, button.Font, Size.Empty,
                            TextFormatFlags.NoPadding).Width + 8, "720px多选按钮裁切：" + button.Text);
                    SaveSnapshot(main, "batch-selection-" + (dark ? "dark" : "light") + "-720");
                    history.ContextMenuStrip.Show(history, new Point(20, 40));
                    Application.DoEvents();
                    Check(history.ContextMenuStrip.Items.OfType<ToolStripMenuItem>().Single(item =>
                        item.Text == "删除所选本机文件").Enabled, "多选右键缺少删除文件操作");
                    SaveMenu(history.ContextMenuStrip, "batch-menu-" + (dark ? "dark" : "light"));
                    history.ContextMenuStrip.Close();
                    FinishDialogs(() => deleteFiles.PerformClick(), "删除选中的本机文件？", "取消");
                    Check(File.Exists(saved) && incoming.Transfers[1].LocalPath == missing &&
                        incoming.Transfers[3].Status == "已保存" && history.SelectionMode, "确认取消后删除、订正了文件或退出多选");
                    string feedback = FinishDialogs(() => deleteFiles.PerformClick(), "删除选中的本机文件？", "删除文件", null, () =>
                    {
                        Check(File.Exists(saved) && File.Exists(original) && incoming.Transfers[1].LocalPath == missing, "确认之前已经修改文件");
                        pending.Status = "接收中";
                    });
                    string result = "已删除 1 个本机文件，3 个已删除跳过。";
                    Check(feedback != null && feedback.StartsWith("文件删除完成\n") && feedback.Contains(result) &&
                        feedback.Contains("1 个正在接收或处理的文件已跳过"), "删除统计错误：" + feedback);
                    Check(Field<Label>(main, "status").Text.Contains(result) && history.SelectionMode &&
                        feedback.Contains("1 个正在接收或处理的文件已跳过"), "活跃附件没有逐项跳过并保留多选");
                    Check(!File.Exists(saved) && File.ReadAllText(original) == "sender original" &&
                        File.Exists(partial) && pending.Status == "接收中", "批量删除误删发送原文件、断点或活跃接收状态");
                    ChatRecord[] restored = new LocalStore(store.Root).History(peer.Id, 10).ToArray();
                    Check(restored.Length == 3 && restored.Single(record => record.Packet == 11).Text == "保留整条消息", "文件删除同时删除了聊天记录");
                    Check(restored.Where(record => !record.Outgoing).SelectMany(record =>
                        record.Transfers).Where(file => file.Id != 4).All(file => file.LocalPath == null &&
                        file.Status == "本机文件已删除" && file.Percent == 0), "重启丢失文件删除或失效路径订正");
                    var unreceived = new ChatRecord
                    {
                        PeerId = peer.Id,
                        Packet = 21,
                        Text = "尚未接收",
                        Time = DateTime.Now,
                        HasAttachments = true,
                        Transfers = new[]
                        {
                            new FileTransferState
                            {
                                Id = 0,
                                Name = "未保存.bin",
                                Status = "已暂停",
                                Percent = 30
                            }
                        }
                    };
                    main.TrySave(unreceived);
                    history.SetRecords(new[] { unreceived });
                    history.SelectAllMessages();
                    feedback = FinishDialogs(() => deleteFiles.PerformClick(), null, null);
                    Check(feedback != null && feedback.Contains("没有可删除的本机文件") && feedback.Contains("传输任务") &&
                        history.SelectionMode && unreceived.Transfers[0].Status == "已暂停", "未接收附件没有正确提示或被改写");
                    unreceived.Transfers[0].Status = "接收中";
                    feedback = FinishDialogs(() => deleteFiles.PerformClick(), null, null);
                    Check(feedback != null && feedback.Contains("没有可删除") && feedback.Contains("1 个正在接收或处理的文件已跳过") &&
                        history.SelectionMode, "仅有活跃文件时没有说明跳过并保留多选");
                    main.ExitApplication();
                }
            }
        }

        private static void BatchDeleteFailureRegression()
        {
            var store = new LocalStore(Path.Combine(root, "batch-delete-failure"));
            string gone = Path.Combine(store.Root, "edge", "gone"), keep = Path.Combine(store.Root, "edge", "keep");
            Directory.CreateDirectory(gone);
            Directory.CreateDirectory(keep);
            Func<long, string[], ChatRecord> make = (packet, paths) => new ChatRecord
            {
                PeerId = "edge-peer",
                Packet = packet,
                Sender = "peer",
                Text = "files " + packet,
                Time = DateTime.Now,
                State = "已保存",
                HasAttachments = true,
                LocalFiles = paths,
                Transfers = paths.Select((path, index) => new FileTransferState { Id = index,
                    Name = Path.GetFileName(path), LocalPath = path, Status = "已保存", Percent = 100 }).ToArray()
            };
            string a = Path.Combine(gone, "a.txt"), b = Path.Combine(keep, "b.txt"), locked = Path.Combine(keep,
                "占用.txt"), c = Path.Combine(keep, "c.txt"), env = Path.Combine(keep, "%OS%.txt"),
                single = Path.Combine(keep, "%TEMP% 单个.txt");
            foreach (string path in new[]
            {
                a,
                b,
                locked,
                c,
                env,
                single
            }

            )
                File.WriteAllText(path, "x");
            Directory.Delete(gone, true);
            ChatRecord missingParent = make(1, new[] { a }), mixed = make(2, new[] { b, locked, c }), named = make(3,
                new[] { env }), one = make(4, new[] { single });
            ReceivedFilesDeletionResult planned = store.DeleteReceivedFiles(new[] { missingParent, mixed, named }, false);
            Check(planned.DeletedCount == 4 && planned.SkippedDeletedCount == 1 && planned.FailedCount == 0 &&
                File.Exists(b) && mixed.Transfers[0].Status == "已保存", "预览统计错误或提前修改文件");
            ReceivedFilesDeletionResult result;
            using (new FileStream(locked, FileMode.Open, FileAccess.Read, FileShare.None))
                result = store.DeleteReceivedFiles(new[] { missingParent, mixed, named });
            Check(result.DeletedCount == 3 && result.SkippedDeletedCount == 1 && result.FailedCount == 1 &&
                result.Text.StartsWith("已删除 3 个本机文件，1 个已删除跳过。") && result.Text.Contains("1 个删除失败") &&
                result.Text.Contains("占用.txt"), "占用或父目录缺失时统计错误：" + result.Text);
            Check(!File.Exists(b) && !File.Exists(c) && !File.Exists(env) && File.Exists(locked), "占用文件中断了同批其余文件，或含环境变量写法的文件名未删除");
            Check(missingParent.Transfers[0].Status == "本机文件已删除" && missingParent.Transfers[0].LocalPath == null &&
                mixed.Transfers[0].Status == "本机文件已删除" && mixed.Transfers[2].Status == "本机文件已删除" &&
                mixed.Transfers[1].Status == "已保存" && mixed.Transfers[1].LocalPath == locked &&
                named.Transfers[0].Status == "本机文件已删除", "失败项被错标或成功项未订正");
            ChatRecord restored = new LocalStore(store.Root).History("edge-peer", 10).Single(record => record.Packet == 2);
            Check(restored.Transfers[1].LocalPath == locked && restored.Transfers[1].Status == "已保存" &&
                restored.Transfers[0].Status == "本机文件已删除" && restored.GetLocalFiles().Single() == locked, "部分失败后的落盘状态错误");
            result = store.DeleteReceivedFiles(new[] { mixed });
            Check(result.DeletedCount == 1 && result.SkippedDeletedCount == 2 && result.FailedCount == 0 &&
                !File.Exists(locked) && mixed.Transfers[1].Status == "本机文件已删除", "解除占用后重试未完成：" + result.Text);
            store.DeleteReceivedFile(one, single);
            Check(!File.Exists(single) && one.Transfers[0].Status == "本机文件已删除", "单个删除仍展开文件名中的环境变量");
            string saving = Path.Combine(keep, "保存中.txt"), other = Path.Combine(keep, "另一份.txt");
            File.WriteAllText(saving, "active");
            File.WriteAllText(other, "ready");
            ChatRecord active = make(5, new[] { saving, other }), aliasRecord = make(6, new[] { Path.Combine(keep,
                "..", "keep", "保存中.txt") });
            active.Transfers[0].Status = "保存中";
            result = store.DeleteReceivedFiles(new[] { aliasRecord, active }, true, (record, file) => file.Status == "保存中");
            Check(result.DeletedCount == 1 && result.SkippedBusyCount == 1 && File.ReadAllText(saving) == "active" &&
                !File.Exists(other) && active.Transfers[0].Status == "保存中" &&
                aliasRecord.Transfers[0].LocalPath != null, "100%保存中或同路径旧记录未受到保护");

            var bytes = new byte[] { 11, 0, 37 };
            string removable = Directory.CreateDirectory(Path.Combine(keep, "可拔目录")).FullName;
            string pathToKeep = Path.Combine(removable, "原件.bin");
            File.WriteAllBytes(pathToKeep, bytes);
            ChatRecord original = make(7, new[] { pathToKeep });
            original.Transfers[0].Size = bytes.Length;
            original.Transfers = new[] {
                original.Transfers[0],
                new FileTransferState { Id = 1, Name = "取消.bin", Status = "等待接收" },
                new FileTransferState { Id = 2, Name = "待收.bin", Status = "等待接收" }
            };
            original.State = ChatRecord.ReceivedBatchStatus(original.Transfers);
            store.Append(original);
            string registry = Path.Combine(store.Root, "received-files.json");
            string history = Directory.GetFiles(store.Root, "history-*.jsonl").Single();
            var unlinked = make(8, new string[0]);
            unlinked.Transfers = new[]
            {
                new FileTransferState { Id = 0, Name = "旧附件.txt", Status = "已保存", Percent = 100 },
                new FileTransferState { Id = 1, Name = "refused.txt", Status = "已拒绝" }
            };
            store.Append(unlinked);
            var preview = store.DeleteReceivedFiles(new[] { unlinked }, false);
            Check(preview.SkippedDeletedCount == 1 && unlinked.State == "已保存" && unlinked.Transfers[0].Status == "已保存",
                "预览提前修改无路径的已保存附件");
            using (File.Open(history, FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                bool refused = false;
                try { store.DeleteReceivedFiles(new[] { unlinked }); }
                catch (IOException) { refused = true; }
                Check(refused && unlinked.State == "已保存" && unlinked.Transfers[0].Status == "已保存",
                    "订正写失败时提前发布了删除状态");
            }
            store.DeleteReceivedFiles(new[] { unlinked });
            var reread = new LocalStore(store.Root).History(unlinked.PeerId, 10).Single(item => item.Packet == unlinked.Packet);
            const string summary = "已接收 1 / 2 · 本机已删除 1 · 已拒绝 1";
            Check(unlinked.State == summary && reread.State == summary && reread.Transfers[0].Status == "本机文件已删除" &&
                reread.Transfers[1].Status == "已拒绝", "无路径订正后消息汇总或同批拒绝结果未写回");
            foreach (string lockedMetadata in new[] { registry, history })
            {
                using (new FileStream(lockedMetadata, FileMode.Open, FileAccess.Read, FileShare.Read))
                    result = store.DeleteReceivedFiles(new[] { original }, true, null, true);
                Check(result.FailedCount == 1 && result.DeletedCount == 0 && File.ReadAllBytes(pathToKeep).SequenceEqual(bytes),
                    "元数据写失败破坏了原文件：" + result.Text);
                var reopened = new LocalStore(store.Root).History(original.PeerId, 10).Single(r => r.Packet == original.Packet);
                Check(original.Transfers[0].LocalPath == pathToKeep && reopened.Transfers[0].LocalPath == pathToKeep,
                    "元数据写失败却发布了删除状态");
            }
            // 还原历史已提交、原文件尚未删除时的断电现场，重开须找回原位置与清理登记。
            var serializer = new JavaScriptSerializer();
            var entry = serializer.Deserialize<ReceivedFileRegistration[]>(File.ReadAllText(registry)).Single(r => r.Path == pathToKeep);
            string recovery = serializer.Serialize(new { Path = pathToKeep, Original = original.Snapshot(), Registration = entry,
                Length = entry.Length, WriteUtcTicks = entry.WriteUtcTicks });
            result = store.DeleteReceivedFiles(new[] { original }, true, null, true);
            Check(result.DeletedCount == 1 && !File.Exists(pathToKeep), "解除占用后原项未能重试");
            Directory.Delete(removable);
            File.WriteAllText(Path.Combine(store.Root, "received-delete.pending.json"), recovery);
            var recovered = new LocalStore(store.Root);
            Check(!recovered.HasPendingReceivedDeletion, "普通子目录已删除后恢复日志仍永久挂起");
            var later = recovered.History(original.PeerId, 10).Single(r => r.Packet == original.Packet);
            later.Text = "删除后更新的正文";
            recovered.Append(later);
            // 第三项仍待收时，写回阶段的取消处理不会自动重算整批汇总。
            recovered.CommitIncomingCancellation(later.PeerId, later.Packet, 1);
            string independent = Path.Combine(keep, "同一时段的其他文件.txt");
            File.WriteAllText(independent, "x");
            recovered.DeleteReceivedFile(make(8, new[] { independent }), independent);
            Check(!File.Exists(independent), "普通子目录删除后阻塞了无关附件清理");
            Directory.CreateDirectory(removable);
            File.WriteAllBytes(pathToKeep, bytes);
            File.SetLastWriteTimeUtc(pathToKeep, new DateTime(entry.WriteUtcTicks, DateTimeKind.Utc));
            File.WriteAllText(Path.Combine(store.Root, "received-delete.pending.json"), recovery);
            ChatRecord notification = null;
            using (new FileStream(registry, FileMode.Open, FileAccess.Read, FileShare.Read)) {
                recovered = new LocalStore(store.Root);
                recovered.ReceivedFileRecovered += (record, path) => notification = record.Snapshot();
                recovered.History(original.PeerId, 10);
                Check(recovered.HasPendingReceivedDeletion && File.Exists(pathToKeep), "登记写失败提前消费了恢复日志");
                Check(notification == null, "登记写失败提前发布了恢复通知");
            }
            var row = recovered.History(original.PeerId, 10).Single(r => r.Packet == original.Packet);
            Check(notification != null, "恢复成功后未发布通知");
            DateTime recoveredTime = notification.Time;
            Check(recoveredTime.Kind == DateTimeKind.Local && recoveredTime == later.Time,
                "重挂载恢复回调未使用本机时间：" + recoveredTime.ToString("o") + "，历史 " + later.Time.ToString("o"));
            Check(notification.Transfers[1].Status == IncomingBatchState.Canceled &&
                notification.Transfers[2].Status == "等待接收" && notification.State == "已接收 1 / 3 · 对方已取消发送 1" &&
                row.State == notification.State, "恢复后的取消项或批次汇总错误：" + notification.State);
            Check(!recovered.HasPendingReceivedDeletion && row.Text == later.Text, "恢复覆盖了后续消息或遗留日志");
            Check(row.Transfers[0].LocalPath == pathToKeep && File.ReadAllBytes(pathToKeep).SequenceEqual(bytes),
                "重启未恢复仍存在的原件");
            result = recovered.DeleteReceivedFiles(new[] { row }, true, null, true);
            Check(result.FailedCount == 0 && result.DeletedCount == 1 && !File.Exists(pathToKeep), "恢复后原登记不可重试");
        }

        private static void HistoryDeletionCommitRegression()
        {
            var store = new LocalStore(Path.Combine(root, "history-deletion"));
            var settings = new AppSettings { Notifications = false, AutoReceiveFiles = false,
                ReceiveFolder = Path.Combine(store.Root, "received") };
            var peer = new Peer { Endpoint = new IPEndPoint(IPAddress.Loopback, FreePort()),
                Login = "history", Host = "host", Nickname = "旧记录" };
            var file = new Attachment { Id = 1, Name = "中断.txt", Size = 1024, Sha256 = new string('a', 64) };
            var record = new ChatRecord { Packet = 123, PeerId = peer.Id, State = "已收到", Text = "保留断点",
                Time = DateTime.Now, HasAttachments = true, Transfers = new[] {
                    new FileTransferState { Id = file.Id, Name = file.Name, Size = file.Size, Sha256 = file.Sha256,
                        Status = "接收失败 · 点击续传" } } };
            store.Append(record);
            string path = Directory.GetFiles(store.Root, "history-*.jsonl").Single();
            string part = LanService.PartialPath(peer, record.Packet, file, SendBatch.Destination(settings.ReceiveFolder, file));
            byte[] bytes = { 1, 3, 5, 7 };
            File.WriteAllBytes(part, bytes);
            using (var node = new LanService(settings, FreePort(), true, "delete-history"))
            using (var main = new MainForm(node, store))
            {
                main.ShowInTaskbar = false;
                main.Show();
                bool deleted = false;
                Action remove = () => deleted = main.DeleteMessages(peer, new[] { record });
                using (new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
                {
                    string notice = FinishDialogs(remove, "删除这条消息？", "删除");
                    Check(!deleted && notice != null && notice.Contains("删除未完成"), "未报告历史写入失败");
                }
                Check(new LocalStore(store.Root).IncomingAttachments(peer.Id).Single().Packet == record.Packet &&
                    File.ReadAllBytes(part).SequenceEqual(bytes), "历史回滚后消息或断点丢失");
                using (new FileStream(part, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    string notice = FinishDialogs(remove, "删除这条消息？", "删除");
                    Check(deleted && notice == null && Field<Label>(main, "status").Text.Contains("断点未能清理"),
                        "历史已删除但断点占用，被错报为删除失败");
                }
                Check(!store.IncomingAttachments(peer.Id).Any(), "解除历史占用后没有提交删除");
                main.ExitApplication();
            }
        }

        private static void WaitingInvitationRecoveryRegression()
        {
            var store = new LocalStore(Path.Combine(root, "invitation-recovery"));
            var settings = new AppSettings { Notifications = false, AutoReceiveFiles = false, AutoRetryTransfers = true,
                ReceiveFolder = Path.Combine(store.Root, "received") };
            var peer = new Peer { Endpoint = new IPEndPoint(IPAddress.Loopback, FreePort()),
                Login = "invitation", Host = "host", Nickname = "接收开关" };
            using (var node = new LanService(settings, FreePort(), true, "invitation-recovery"))
            using (var main = new MainForm(node, store))
            {
                main.ShowInTaskbar = false;
                main.Show();
                main.OpenChat(peer);
                var record = new ChatRecord { PeerId = peer.Id, Packet = 101, State = "已收到", Text = "两件文件",
                    Time = DateTime.Now, HasAttachments = true, Transfers = new[] { 0, 1 }.Select(id =>
                        new FileTransferState { Id = id, Name = id + ".txt", Size = 1, Sha256 = new string('b', 64),
                            Status = "待接收 · 点击接收" }).ToArray() };
                store.Append(record);
                main.TrackTransfer(record);
                ChatForm chat = main.ActiveChat;
                chat.Append(record);
                var message = new IncomingMessage { Peer = peer, Record = record };
                message.Files.AddRange(record.Transfers.Select(file => new Attachment {
                    Id = file.Id, Name = file.Name, Size = file.Size, Sha256 = file.Sha256 }));
                chat.AddAttachments(message);
                chat.QueueTask(record, 1);
                chat.NetworkInterrupted();
                Application.DoEvents();
                var files = new LocalStore(store.Root).IncomingAttachments(peer.Id).Single().Transfers;
                Check(files[0].RetryPolicy == ReceiveRetry.Invitation && files[1].RetryPolicy == ReceiveRetry.Interrupted,
                    "切网后未区分手动项与从未接收的邀请");
                Check(!chat.QueueAutoRetryTask(record, 0), "自动接收关闭后仍恢复新邀请");
                settings.AutoReceiveFiles = true;
                Check(chat.QueueAutoRetryTask(record, 0), "重新开启后不能接管历史邀请");
                settings.AutoReceiveFiles = false;
                chat.NetworkInterrupted();
                Check(record.Transfers[0].RetryPolicy == ReceiveRetry.Invitation, "再次切网把排队邀请变成了中断项");
                main.ExitApplication();
            }
        }

        private static void ExpiredReReceiveRegression()
        {
            Theme.Configure(false, "blue");
            var store = new LocalStore(Path.Combine(root, "expired-rereceive"));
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
                        Login = "expired-peer",
                        Nickname = "失效邀请设备"
                    }
                }
            };
            using (var network = new LanService(settings, FreePort(), true, "expired-rereceive"))
            using (var main = new MainForm(network, store))
            {
                Peer peer = network.Peers.Single();
                string sha = new string ('c', 64);
                Func<int, string, string, bool, FileTransferState> file = (id, name, status, before) => new FileTransferState
                {
                    Id = id,
                    Name = name,
                    Size = 4096,
                    Modified = 1,
                    Sha256 = sha,
                    RelativePath = name,
                    Status = status,
                    Percent = status == "已暂停" ? 30 : 0,
                    SavedBefore = before
                };
                // 未打开会话：暂停中的重新接收遇到撤销通知，只恢复删除态。
                var closed = new ChatRecord
                {
                    PeerId = peer.Id,
                    Packet = 201,
                    Sender = peer.Nickname,
                    Text = "[文件] 重收.bin",
                    Time = DateTime.Now,
                    State = "已保存",
                    HasAttachments = true,
                    Transfers = new[]
                    {
                        file(0, "重收.bin", "已暂停", true),
                        file(1, "早已删除.bin", "本机文件已删除", false)
                    }
                };
                var mixed = new ChatRecord
                {
                    PeerId = peer.Id,
                    Packet = 202,
                    Sender = peer.Nickname,
                    Text = "[文件] 混合",
                    Time = DateTime.Now,
                    State = "已接收 1 / 2",
                    HasAttachments = true,
                    Transfers = new[]
                    {
                        file(0, "重收2.bin", "已暂停", true),
                        file(1, "未接收.bin", "已暂停", false)
                    }
                };
                var opened = new ChatRecord
                {
                    PeerId = peer.Id,
                    Packet = 203,
                    Sender = peer.Nickname,
                    Text = "[文件] 会话内重收.bin",
                    Time = DateTime.Now,
                    State = "已保存",
                    HasAttachments = true,
                    Transfers = new[]
                    {
                        file(0, "会话内重收.bin", "本机文件已删除", false)
                    }
                };
                foreach (ChatRecord record in new[]
                {
                    closed,
                    mixed,
                    opened
                }

                )
                {
                    store.Append(record);
                    main.TrackTransfer(record);
                }

                var attachment = new Attachment
                {
                    Id = 0,
                    Name = "重收.bin",
                    Size = 4096,
                    Modified = 1,
                    Sha256 = sha,
                    RelativePath = "重收.bin"
                };
                string partial = LanService.PartialPath(peer, 201, attachment, SendBatch.Destination(settings.ReceiveFolder, attachment));
                File.WriteAllBytes(partial, new byte[64]);
                main.Show();
                main.CancelIncomingOffer(peer, closed, true);
                Check(closed.Transfers.All(item => item.Status == "本机文件已删除" && item.Percent == 0) &&
                    closed.State == "已保存" && !File.Exists(partial), "失效邀请把已接收历史改成对方取消或残留断点");
                Check(Field<Label>(main, "status").Text.Contains("原邀请已失效"), "失效邀请缺少准确提示：" + Field<Label>(main, "status").Text);
                ChatRecord saved = new LocalStore(store.Root).History(peer.Id, 10).Single(record => record.Packet == 201);
                Check(saved.Transfers[0].Status == "本机文件已删除" && saved.Transfers[0].SavedBefore && saved.State == "已保存", "恢复的删除态或标记未持久化");
                main.CancelIncomingOffer(peer, mixed, true);
                Check(mixed.Transfers[0].Status == "本机文件已删除" && mixed.Transfers[1].Status == "对方已取消发送" &&
                    mixed.State == "已接收 1 / 2 · 本机已删除 1 · 对方已取消发送 1" &&
                    Field<Label>(main, "status").Text.Contains("对方已取消发送"), "混合批次的取消摘要与逐项状态不一致");
                main.OpenChat(peer);
                ChatForm chat = main.ActiveChat;
                int pending = chat.PendingFileCount;
                chat.QueueTask(opened, 0);
                chat.PauseTask(opened, 0);
                attachment.Name = opened.Transfers[0].Name;
                attachment.RelativePath = attachment.Name;
                string retryPart = LanService.PartialPath(peer, opened.Packet, attachment,
                    SendBatch.Destination(settings.ReceiveFolder, attachment));
                File.WriteAllBytes(retryPart, new byte[128]);
                Check(opened.Transfers[0].Status == "已暂停", "重收未暂停");
                bool writeFailed = false;
                string historyPath = Directory.GetFiles(store.Root, "history-*.jsonl").Single();
                using (File.Open(historyPath, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    try { main.CancelReceiveTask(opened, 0).GetAwaiter().GetResult(); }
                    catch (IOException) { writeFailed = true; }
                }
                Check(writeFailed && File.Exists(retryPart) && opened.Transfers[0].Status == "已暂停",
                    "取消重收写入失败后丢失断点或提前发布终态");
                main.CancelReceiveTask(opened, 0).GetAwaiter().GetResult();
                ChatRecord canceled = new LocalStore(store.Root).History(peer.Id, 10).Single(row => row.Packet == opened.Packet);
                Check(!File.Exists(retryPart) && chat.PendingFileCount == pending && !chat.HasPendingMessages(new[] { opened })
                    && opened.Transfers[0].Status == IncomingBatchState.Deleted
                    && canceled.Transfers[0].Status == IncomingBatchState.Deleted
                    && canceled.Transfers[0].RetryPolicy == ReceiveRetry.Stopped && canceled.State == "已保存",
                    "取消暂停的重收未恢复删除态或仍占待接收名额：" + canceled.Transfers[0].Status + " / " + chat.PendingFileCount);
                // 取消后立即重新接收，再由对方撤销邀请。
                chat.QueueTask(opened, 0);
                Check(opened.Transfers[0].SavedBefore && opened.Transfers[0].Status != "本机文件已删除", "重新接收未登记曾保存标记");
                chat.OfferCanceled(203);
                PumpFor(400);
                Check(opened.Transfers[0].Status == "本机文件已删除" && opened.State == "已保存" && Field<Label>(chat,
                    "fileStatus").Text.Contains("原邀请已失效"), "会话内重新接收失效后状态错误：" + opened.Transfers[0].Status + " / " + opened.State);
                Check(new LocalStore(store.Root).History(peer.Id, 10).Single(record =>
                    record.Packet == 203).Transfers[0].Status == "本机文件已删除", "会话内恢复未落盘");
                main.ExitApplication();
            }
        }
    }
}
