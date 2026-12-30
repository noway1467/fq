using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;

namespace FeiqLight
{
    public sealed partial class LocalStore
    {
        private sealed class AttachmentIndex
        {
            internal readonly Dictionary<string, ChatRecord> Rows = new Dictionary<string, ChatRecord>();
            internal readonly HashSet<string> Deleted = new HashSet<string>();
            internal bool AllOutgoing;
            internal FileStamp Stamp;
            internal long Changed, LastUse;

            internal void Apply(ChatRecord row)
            {
                string key = RecordKey(row);
                if (row.Deleted) Deleted.Add(key);
                bool keep = row.Transfers != null && row.Transfers.Length != 0 || row.Outgoing &&
                    (AllOutgoing || row.DeliveryPolicy == SendRetry.AwaitingAck || row.CanAutoRetrySend(true) ||
                        row.State == ChatRecord.SourceChanged || row.HasAttachments && row.State == "已取消发送");
                if (keep && !Deleted.Contains(key)) Rows[key] = row;
                else Rows.Remove(key);
            }
        }

        private readonly Dictionary<string, AttachmentIndex> attachmentIndexes = new Dictionary<string, AttachmentIndex>();
        private long indexUse;

        private AttachmentIndex GetAttachmentIndex(string peer, bool allOutgoing)
        {
            var info = new FileInfo(HistoryPath(peer));
            if (!info.Exists) { attachmentIndexes.Remove(peer); return null; }
            using (var stream = new FileStream(info.FullName, FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                FileStamp stamp;
                long change;
                bool reusable = FileStamp.Read(stream, out stamp, out change) && change > 0;
                AttachmentIndex index;
                if (reusable && attachmentIndexes.TryGetValue(peer, out index) && (!allOutgoing || index.AllOutgoing) &&
                    index.Changed == change && index.Stamp.Same(stamp))
                {
                    index.LastUse = ++indexUse;
                    return index;
                }
                index = new AttachmentIndex { AllOutgoing = allOutgoing, Stamp = stamp, Changed = change, LastUse = ++indexUse };
                using (var reader = new StreamReader(stream, Encoding.UTF8))
                {
                    string line;
                    while ((line = reader.ReadLine()) != null)
                    {
                        ChatRecord row;
                        try { row = json.Deserialize<ChatRecord>(line); }
                        catch (ArgumentException) { continue; }
                        catch (InvalidOperationException) { continue; }
                        if (row != null && row.PeerId == peer) index.Apply(row);
                    }
                }
                if (!reusable) { attachmentIndexes.Remove(peer); return index; }
                if (attachmentIndexes.Count >= 128 && !attachmentIndexes.ContainsKey(peer))
                    attachmentIndexes.Remove(attachmentIndexes.OrderBy(pair => pair.Value.LastUse).First().Key);
                attachmentIndexes[peer] = index;
                return index;
            }
        }

        // 新写入的快照只在流关闭成功后进入索引；其他实例的追加和外部替换由下一次读取重建。
        private long AppendHistorySnapshot(ChatRecord row)
        {
            string path = HistoryPath(row.PeerId);
            byte[] bytes = new UTF8Encoding(false).GetBytes(json.Serialize(row) + "\n");
            AttachmentIndex index;
            attachmentIndexes.TryGetValue(row.PeerId, out index);
            long before, after;
            using (var stream = new FileStream(path, FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.Read))
            {
                before = stream.Length;
                FileStamp stamp;
                long change;
                if (index != null && (!FileStamp.Read(stream, out stamp, out change)
                    || index.Changed != change || !index.Stamp.Same(stamp)))
                {
                    attachmentIndexes.Remove(row.PeerId);
                    index = null;
                }
                if (before > 0)
                {
                    stream.Position = before - 1;
                    if (stream.ReadByte() != '\n') stream.WriteByte((byte)'\n');
                }
                stream.Write(bytes, 0, bytes.Length);
                after = stream.Length;
            }
            if (index != null)
            {
                // 主记录已提交。复核缓存时文件若已被替换或重新占用，只淘汰派生索引。
                attachmentIndexes.Remove(row.PeerId);
                try {
                    using (var committed = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read)) {
                        FileStamp stamp;
                        long change;
                        if (committed.Length == after && FileStamp.Read(committed, out stamp, out change) && change > 0 &&
                            index.Stamp.SameFile(stamp)) {
                            index.Apply(row.Snapshot());
                            index.Stamp = stamp;
                            index.Changed = change;
                            attachmentIndexes[row.PeerId] = index;
                        }
                    }
                } catch (IOException) { }
                catch (UnauthorizedAccessException) { }
            }
            return after;
        }

        internal sealed class RetryPageCursor
        {
            internal long TimeTicks;
            internal long Packet;
            internal bool Outgoing;

            internal static long UtcTicks(DateTime time)
            {
                if (time == default(DateTime)) return 0;
                return time.Kind == DateTimeKind.Utc ? time.Ticks : time.ToUniversalTime().Ticks;
            }

            internal static RetryPageCursor From(ChatRecord row)
            {
                return new RetryPageCursor
                {
                    TimeTicks = UtcTicks(row.Time),
                    Packet = row.Packet,
                    Outgoing = row.Outgoing
                };
            }

            internal static int Compare(ChatRecord row, RetryPageCursor cursor)
            {
                int cmp = UtcTicks(row.Time).CompareTo(cursor.TimeTicks);
                if (cmp != 0) return cmp;
                cmp = row.Packet.CompareTo(cursor.Packet);
                if (cmp != 0) return cmp;
                return (row.Outgoing ? 1 : 0).CompareTo(cursor.Outgoing ? 1 : 0);
            }
        }

        internal sealed class RetryPageResult
        {
            internal readonly List<ChatRecord> Records = new List<ChatRecord>();
            internal RetryPageCursor NextCursor;
            internal bool HasMore;
        }

        // 旧记录可能只有消息级终态。按本次邀请取最新行，避免把整段文字历史保留在附件索引里。
        internal IEnumerable<ChatRecord> OutgoingOfferHistory(string peer, IEnumerable<ChatRecord> offers)
        {
            lock (gate)
            {
                var result = new List<ChatRecord>();
                AttachmentIndex index = GetAttachmentIndex(peer, false);
                if (index == null) return result;
                foreach (ChatRecord offer in offers)
                {
                    ChatRecord row;
                    if (index.Rows.TryGetValue(RecordKey(offer), out row) && row.Outgoing) result.Add(row.Snapshot());
                }
                return result;
            }
        }

        internal List<ChatRecord> RetryHistory(string peer)
        {
            return IndexedAttachments(peer, null, false, false, true);
        }

        internal RetryPageResult RetryHistoryPage(
            string peer,
            bool autoReceive,
            RetryPageCursor after,
            int pageSize,
            bool includeReceive = true,
            bool includeSend = true)
        {
            if (pageSize < 1) throw new ArgumentOutOfRangeException("pageSize");
            var page = new RetryPageResult();
            if (!includeReceive && !includeSend) return page;
            lock (gate)
            {
                RecoverReceivedDeletion(peer);
                AttachmentIndex index = GetAttachmentIndex(peer, false);
                if (index == null) return page;
                var candidates = new List<ChatRecord>();
                foreach (ChatRecord row in index.Rows.Values)
                {
                    if (!IsRetryCandidate(row, autoReceive, includeReceive, includeSend)) continue;
                    if (after != null && RetryPageCursor.Compare(row, after) <= 0) continue;
                    candidates.Add(row);
                }
                candidates.Sort((a, b) =>
                {
                    int cmp = RetryPageCursor.UtcTicks(a.Time).CompareTo(RetryPageCursor.UtcTicks(b.Time));
                    if (cmp != 0) return cmp;
                    cmp = a.Packet.CompareTo(b.Packet);
                    if (cmp != 0) return cmp;
                    return (a.Outgoing ? 1 : 0).CompareTo(b.Outgoing ? 1 : 0);
                });
                int indexPos = 0;
                while (indexPos < candidates.Count && page.Records.Count < pageSize)
                {
                    ChatRecord row = candidates[indexPos++];
                    ChatRecord copy = row.Snapshot();
                    HydrateRecord(copy);
                    if (!IsRetryCandidate(copy, autoReceive, includeReceive, includeSend)) continue;
                    page.Records.Add(copy);
                    page.NextCursor = RetryPageCursor.From(copy);
                }
                page.HasMore = indexPos < candidates.Count;
                return page;
            }
        }

        private static bool IsRetryCandidate(
            ChatRecord row,
            bool autoReceive,
            bool includeReceive,
            bool includeSend)
        {
            if (row == null || row.Deleted) return false;
            if (row.Outgoing)
            {
                return includeSend &&
                    (row.DeliveryPolicy == SendRetry.AwaitingAck || row.CanAutoRetrySend(true));
            }
            if (!includeReceive || row.Transfers == null || row.Transfers.Length == 0) return false;
            for (int i = 0; i < row.Transfers.Length; i++)
            {
                FileTransferState file = row.Transfers[i];
                if (!String.IsNullOrEmpty(file.LocalPath)) continue;
                if (!SecureIdentity.ValidFingerprint(file.Sha256)) continue;
                if (file.RetryPolicy == ReceiveRetry.Active ||
                    ReceiveRetryPolicy.Eligible(file.RetryPolicy, autoReceive))
                {
                    return true;
                }
            }
            return false;
        }

        private List<ChatRecord> IndexedAttachments(string peer, long? packet, bool incomingOnly, bool allOutgoing, bool retry)
        {
            lock (gate)
            {
                RecoverReceivedDeletion(peer);
                var result = new List<ChatRecord>();
                AttachmentIndex index = GetAttachmentIndex(peer, allOutgoing);
                if (index == null) return result;
                foreach (var row in index.Rows.Values)
                {
                    if (incomingOnly && row.Outgoing || packet.HasValue && row.Packet != packet.Value) continue;
                    bool keepText = row.Outgoing && (allOutgoing || retry &&
                        (row.DeliveryPolicy == SendRetry.AwaitingAck || row.CanAutoRetrySend(true)));
                    if (!keepText && (row.Transfers == null || row.Transfers.Length == 0)) continue;
                    var copy = row.Snapshot();
                    HydrateRecord(copy);
                    if (keepText || copy.Transfers != null && copy.Transfers.Length != 0) result.Add(copy);
                }
                return result;
            }
        }
    }
}
