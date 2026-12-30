using System;
using System.Collections.Concurrent;
using System.IO;
using System.Linq;
using System.Net;
using System.Threading;
using System.Threading.Tasks;

namespace FeiqLight.Tests
{
    public static class WholeOfferCancelTests
    {
        private static void Check(bool value, string reason)
        {
            if (!value) throw new Exception(reason);
        }

        private static void Wait(Func<bool> ready)
        {
            DateTime deadline = DateTime.UtcNow.AddSeconds(10);
            while (!ready())
            {
                if (DateTime.UtcNow >= deadline) throw new TimeoutException("等待回环节点超时");
                Thread.Sleep(10);
            }
        }

        private static LanService Node(string root, string id)
        {
            var node = new LanService(new AppSettings { DeviceId = id, ReceiveFolder = root },
                LoopbackPorts.Chat(), true, "cancel-test");
            node.ConfigureSecurity(root, (name, code) => true);
            node.Start();
            return node;
        }

        public static int Main(string[] args)
        {
            Console.OutputEncoding = new System.Text.UTF8Encoding(false);
            string root = Path.GetFullPath(args[0]);
            Directory.CreateDirectory(root);
            string source = Path.Combine(root, "待发送.txt");
            File.WriteAllText(source, "取消后不能重新建立文件邀请");
            ChatRecord stale;
            Peer target;
            try
            {
                using (var receiver = Node(Path.Combine(root, "receiver"), new string('b', 32)))
                {
                    var inbox = new LocalStore(Path.Combine(root, "receiver-history"));
                    var canceled = new ConcurrentQueue<long>();
                    receiver.MessageReceived += message => inbox.AppendIncoming(message.Record);
                    receiver.OfferCanceled += (peer, packet) =>
                    {
                        inbox.CommitIncomingCancellation(peer.Id, packet, null);
                        canceled.Enqueue(packet);
                    };
                    using (var sender = Node(Path.Combine(root, "sender"), new string('a', 32)))
                    using (var hashing = new ManualResetEventSlim())
                    using (var resume = new ManualResetEventSlim())
                    {
                        sender.Probe(new IPEndPoint(IPAddress.Loopback, receiver.Port));
                        Wait(() => sender.Peers.Any(peer => peer.DeviceId == receiver.Settings.DeviceId));
                        target = sender.Peers.Single(peer => peer.DeviceId == receiver.Settings.DeviceId);
                        sender.VerifyPeer(target);
                        var history = new LocalStore(Path.Combine(root, "sender-history"));
                        var delivered = sender.SendMessage(target, "配文", new[] { source });
                        Wait(() => delivered.State == "已送达");
                        var stopped = delivered.Snapshot();
                        stopped.StopOutgoingRetry(ChatRecord.SourceChanged, new System.Collections.Generic.HashSet<int> { 0 });
                        Check(sender.CommitStoppedRetry(stopped, () =>
                        {
                            history.Append(stopped);
                            return true;
                        }), "原件变化未能撤销已送达的邀请");
                        Wait(() => canceled.Contains(stopped.Packet));
                        Check(!sender.CanCancelOutgoing(target.Id, stopped.Packet) &&
                            new LocalStore(history.Root).History(target.Id, 1).Single().Transfers[0].Status == "原附件已改变",
                            "取消通知覆盖了已提交的原件改变原因");
                        Console.WriteLine("PASS 终止重试后回环对端收到整批取消，发送方保留原件改变原因");
                        ChatRecord original = sender.SendMessage(target, "", new[] { source });
                        Wait(() => original.State == "已送达");
                        stale = original.Snapshot();
                        stale.State = "发送失败";
                        File.SetLastWriteTimeUtc(source, File.GetLastWriteTimeUtc(source).AddSeconds(2));
                        sender.HashOutgoingFile = path =>
                        {
                            hashing.Set();
                            if (!resume.Wait(10000)) throw new IOException("测试哈希等待超时");
                            return SecureIdentity.HashFile(path);
                        };
                        Task retry = Task.Run(() => sender.RetryMessage(target, stale));
                        try
                        {
                            Check(hashing.Wait(10000), "未进入重发准备");
                            Check(sender.CancelOutgoing(target.Id, original.Packet), "整批取消失败");
                        }
                        finally { resume.Set(); }
                        bool rejected = false;
                        try { retry.GetAwaiter().GetResult(); }
                        catch (InvalidOperationException) { rejected = true; }
                        catch (IOException) { rejected = true; }
                        Check(rejected, "整批取消后，正在准备的重发重新建立了文件邀请");
                        Check(!sender.CanCancelOutgoingFile(target.Id, original.Packet, 0), "取消授权复活");
                        Check(File.Exists(source), "取消删除了发送原文件");
                        Console.WriteLine("PASS 整批取消阻止在途重发，保留原文件");
                    }
                    using (var reopened = Node(Path.Combine(root, "sender"), new string('a', 32)))
                    {
                        stale.State = "发送失败";
                        bool rejected = false;
                        try { reopened.RetryMessage(target, stale); }
                        catch (InvalidOperationException) { rejected = true; }
                        catch (IOException) { rejected = true; }
                        Check(rejected, "重启后旧快照恢复了整批取消的文件");
                        Check(!reopened.CanCancelOutgoingFile(target.Id, stale.Packet, 0), "重启取消状态丢失");
                        Console.WriteLine("PASS 重启后旧快照不能复活整批取消邀请");
                    }
                }
                return 0;
            }
            catch (Exception failure)
            {
                Console.WriteLine("FAIL " + failure);
                return 1;
            }
        }
    }
}
