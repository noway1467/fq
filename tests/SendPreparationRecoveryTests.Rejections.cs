using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using FeiqLight;

internal static partial class SendPreparationRecoveryTests
{
    private static void LateReleaseAck(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "late-release")))
        {
            f.Remote.Start();
            f.Target.Endpoint = new IPEndPoint(IPAddress.Loopback, f.Remote.Port);
            int epoch = f.Local.TransportEpoch;
            object notice = null;
            var pending = (System.Collections.IDictionary)Field(f.Local, "pendingReleases");
            f.Local.RejectFiles(f.Target, 814, 0, () => {
                // 对方已确认，旧连接尚未刷新联系人。切网后等这次投递完整退出再断言。
                lock (Field(f.Local, "gate")) notice = pending.Values.Cast<object>().Single();
                typeof(LanService).GetMethod("ResetNetwork", BindingFlags.Instance | BindingFlags.NonPublic)
                    .Invoke(f.Local, null);
            });
            Pump(() => f.Local.TransportEpoch > epoch && (int)Field(notice, "Sending") == 0, "拒收确认未完成");
            lock (Field(f.Local, "gate")) Check(pending.Count == 0, "已确认的通知仍在队列");
            Check(!f.Local.Peers.Any(p => p.Online), "切网后旧 TLS 回执恢复了在线状态");
            f.Local.VerifyPeer(f.Target);
            Check(f.Local.Peers.Single(p => p.DeviceId == f.Target.DeviceId).Online, "新网络认证未恢复在线");
        }
    }

    private static void RejectionCommitBoundary(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "rejection-commit")))
        {
            var record = new ChatRecord
            {
                PeerId = f.Target.Id, Packet = 9071, Time = DateTime.Now, Sender = "拒收测试",
                Text = "拒收写失败保留邀请", State = "已收到", HasAttachments = true,
                Transfers = new[]
                {
                    new FileTransferState { Id = 0, Name = "中文 English.txt", Status = "待接收 · 点击接收" },
                    new FileTransferState { Id = 1, Name = "second.txt", Status = "待接收 · 点击接收" }
                }
            };
            f.Store.AppendIncoming(record);
            f.Main.TrackTransfer(record);
            Directory.CreateDirectory(f.Local.Settings.ReceiveFolder);
            string partial = LanService.PartialPath(f.Target, record.Packet,
                new Attachment { Id = 0, Name = record.Transfers[0].Name },
                Path.Combine(f.Local.Settings.ReceiveFolder, record.Transfers[0].Name));
            File.WriteAllBytes(partial, new byte[] { 4, 2 });
            string notices = Path.Combine(f.Store.Root, "pending-rejections.json");
            File.WriteAllText(notices, "[]");
            string history = (string)typeof(LocalStore).GetMethod("HistoryPath", BindingFlags.Instance | BindingFlags.NonPublic)
                .Invoke(f.Store, new object[] { record.PeerId });
            foreach (string locked in new[] { notices, history })
            {
                bool failed = false;
                using (File.Open(locked, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    try { f.Chat.RejectTransfer(record, 0).GetAwaiter().GetResult(); }
                    catch (IOException) { failed = true; }
                    Check(failed, "写入占用时拒收没有失败");
                    Check(record.Transfers[0].Status == "待接收 · 点击接收", "拒收写失败修改了共享任务");
                    Check(new LocalStore(f.Store.Root).IncomingAttachments(record.PeerId, record.Packet)
                        .Single().Transfers[0].Status == "待接收 · 点击接收", "拒收写失败修改了磁盘任务");
                    Check(File.ReadAllBytes(partial).SequenceEqual(new byte[] { 4, 2 }), "拒收写失败删除了断点");
                    Check(((System.Collections.IDictionary)Field(f.Local, "pendingReleases")).Count == 0,
                        "拒收写失败仍发布了网络通知");
                }
            }
            Task rejected = f.Chat.RejectTransfer(record, 0);
            Pump(() => rejected.IsCompleted, "恢复写入后拒收未结束");
            rejected.GetAwaiter().GetResult();
            var first = f.Store.PendingRejections().Single();
            Check(first.FileIds.SequenceEqual(new[] { 0 }), "恢复后没有保留原号待发拒收");
            Check(!File.Exists(partial), "拒收提交后没有清理断点");
            Check(f.Store.CommitIncomingRejection(record, 1, f.Target), "第二项拒收没有提交");
            var latest = f.Store.PendingRejections().Single();
            f.Store.ConfirmPendingRejection(first.Id, 0);
            Check(f.Store.PendingRejections().Single().FileIds.SequenceEqual(new[] { 0, 1 }),
                "旧通知确认删除了新操作的待发项");
            bool cleanupFailed = false;
            using (File.Open(notices, FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                try { f.Store.ConfirmPendingRejection(latest.Id, 0); }
                catch (IOException) { cleanupFailed = true; }
                Check(cleanupFailed && f.Store.PendingRejections().Single().FileIds.Length == 2,
                    "确认清理写失败污染了待发缓存");
            }
            f.Store.ConfirmPendingRejection(latest.Id, 0);
            f.Store.ConfirmPendingRejection(latest.Id, 1);
            Check(f.Store.PendingRejections().Length == 0, "确认后待发通知没有清理");
            var other = new ChatRecord
            {
                PeerId = f.Target.Id, Packet = record.Packet + 1, Time = DateTime.Now, Text = "撤信不补发",
                State = "已收到", HasAttachments = true,
                Transfers = new[] { new FileTransferState { Id = 0, Name = "revoked.txt", Status = "待接收 · 点击接收" } }
            };
            f.Store.AppendIncoming(other);
            Check(f.Store.CommitIncomingRejection(other, null, f.Target), "撤信场景未创建待发项");
            f.Local.ForgetSecurity(f.Target);
            Check(f.Store.PendingRejections().Length == 0, "撤信没有删除待发拒收");
            f.Local.Security.EnsureTrusted(f.Target.DeviceId, f.Target.Fingerprint, f.Target.DisplayName);
            Check(new LocalStore(f.Store.Root).PendingRejections().Length == 0, "重新配对复活了旧拒收");
        }
    }

    private static void RejectionRestart(string root, bool clearHistory = false)
    {
        string data = Path.Combine(root, clearHistory ? "rejection-cleared-restart" : "rejection-restart");
        string kept;
        byte[] original;
        long packet;
        using (var f = new Fixture(data))
        {
            f.Online();
            string remaining = Path.Combine(data, "未保存 中文 English.txt");
            File.WriteAllText(remaining, "重启后只拒收这一件");
            original = File.ReadAllBytes(f.Source);
            var recipient = new Peer
            {
                DeviceId = f.Local.Settings.DeviceId, Fingerprint = f.Local.Security.Fingerprint,
                Login = "local", Endpoint = new IPEndPoint(IPAddress.Loopback, f.Local.Port)
            };
            var sent = f.Remote.SendMessage(recipient, "部分保存后离线拒收", new[] { f.Source, remaining });
            packet = sent.Packet;
            Pump(() => f.Store.IncomingAttachments(f.Target.Id, packet).Count == 1, "真实附件邀请没有提交");
            var record = f.Store.IncomingAttachments(f.Target.Id, packet).Single();
            var file = record.Transfers[0];
            var target = f.Local.Peers.Single(peer => peer.DeviceId == f.Target.DeviceId);
            Directory.CreateDirectory(f.Local.Settings.ReceiveFolder);
            var receive = f.Local.ReceiveFileAsync(target, packet,
                new Attachment { Id = file.Id, Name = file.Name, Size = file.Size, Sha256 = file.Sha256 },
                Path.Combine(f.Local.Settings.ReceiveFolder, "saved-real.txt"), null, CancellationToken.None);
            Pump(() => receive.IsCompleted, "第一件真实文件接收未结束");
            kept = receive.GetAwaiter().GetResult();
            Check(File.ReadAllBytes(kept).SequenceEqual(original), "第一件真实文件字节不一致");
            Check(f.Store.IncomingAttachments(f.Target.Id, packet).Single().Transfers[0].Status == "已保存",
                "文件保存事实没有在界面回调前落盘");
            f.Local.HeartbeatIdle = TimeSpan.FromMilliseconds(100);
            f.Local.HeartbeatRetry = TimeSpan.FromMilliseconds(200);
            f.Remote.Dispose();
            Pump(() => !f.Local.Peers.Any(peer => peer.DeviceId == f.Target.DeviceId && peer.Online), "发送方没有进入离线状态");
            Task rejected = f.Chat.RejectTransfer(record);
            Pump(() => rejected.IsCompleted, "离线拒收没有完成本地提交");
            rejected.GetAwaiter().GetResult();
            Check(f.Store.PendingRejections().Single().FileIds.SequenceEqual(new[] { 1 }), "已保存项进入了待发拒收");
            if (clearHistory)
            {
                f.Store.ClearHistory(f.Target.Id);
                Check(f.Store.PendingRejections().Single().Items.All(item => item.Phase == LocalStore.RejectionPhase.Ready),
                    "清空历史前没有保留已提交拒收的通知依据");
            }
        }
        using (var f = new Fixture(data))
        {
            Check(f.Store.PendingRejections().Single().FileIds.SequenceEqual(new[] { 1 }), "冷启动丢失了待发拒收");
            f.Online();
            Pump(() => f.Store.PendingRejections().Length == 0, "重启上线后拒收没有确认并清理");
            var sender = new System.Web.Script.Serialization.JavaScriptSerializer { MaxJsonLength = 64 * 1024 * 1024 }
                .Deserialize<LanService.StoredOffer[]>(File.ReadAllText(Path.Combine(data, "b", "transfer-offers.json")));
            string completed = sender.Single(item => item.Key == packet + ":0").TransferState;
            string refused = sender.Single(item => item.Key == packet + ":1").TransferState;
            Console.WriteLine("OBSERVED 发送方落盘结果=" + completed + " / " + refused);
            Check(completed == "对方已校验保存" && refused == "对方已拒绝", "发送方混合结果没有保留校验保存事实");
            var history = f.Store.IncomingAttachments(f.Target.Id, packet);
            if (clearHistory) Check(history.Count == 0, "补发拒收复活了已删除聊天记录");
            else
            {
                var saved = history.Single();
                Check(saved.Transfers[0].Status == "已保存" && saved.Transfers[1].Status == "已拒绝", "接收方重启后的逐项状态错误");
            }
            Check(File.ReadAllBytes(kept).SequenceEqual(original), "拒收或重启改变了已保存文件字节");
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

}
