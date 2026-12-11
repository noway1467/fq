using System;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading;
using FeiqLight;

internal static partial class SendPreparationRecoveryTests
{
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
}
