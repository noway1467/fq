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
                    (AllOutgoing || row.DeliveryPolicy == SendRetry.AwaitingAck || row.CanAutoRetrySend(true));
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

        internal List<ChatRecord> RetryHistory(string peer)
        {
            return IndexedAttachments(peer, null, false, false, true);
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
