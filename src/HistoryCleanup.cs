using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;

namespace FeiqLight
{
    internal sealed class HistoryCleanupFilter
    {
        internal string PeerId;
        internal DateTime? BeforeLocal;
        internal DateTime? AfterLocal;
        internal long MinAttachmentBytes;

        internal bool Matches(ChatRecord record)
        {
            if (record == null || record.Deleted) return false;
            if (!String.IsNullOrEmpty(PeerId) && !String.Equals(record.PeerId, PeerId, StringComparison.Ordinal))
            {
                return false;
            }
            DateTime local = ChatRecord.LocalTime(record.Time);
            if (local == DateTime.MinValue && (BeforeLocal.HasValue || AfterLocal.HasValue)) return false;
            if (BeforeLocal.HasValue && local >= BeforeLocal.Value) return false;
            if (AfterLocal.HasValue && local < AfterLocal.Value) return false;
            if (MinAttachmentBytes > 0)
            {
                long size = MaxAttachmentSize(record);
                bool hasAttachments = record.HasAttachments ||
                    (record.Transfers != null && record.Transfers.Length > 0) ||
                    record.GetLocalFiles().Length > 0;
                if (!hasAttachments) return false;
                if (MinAttachmentBytes > 1 && size < MinAttachmentBytes) return false;
            }
            return true;
        }

        internal static long MaxAttachmentSize(ChatRecord record)
        {
            long max = 0;
            if (record.Transfers != null)
            {
                foreach (FileTransferState file in record.Transfers)
                {
                    if (file.Size > max) max = file.Size;
                }
            }
            if (max == 0)
            {
                foreach (string path in record.GetLocalFiles())
                {
                    try
                    {
                        if (!String.IsNullOrEmpty(path) && File.Exists(path))
                        {
                            long len = new FileInfo(path).Length;
                            if (len > max) max = len;
                        }
                    }
                    catch (IOException) { }
                    catch (UnauthorizedAccessException) { }
                }
            }
            return max;
        }

        internal string ScopeDescription(string peerLabel)
        {
            string who = String.IsNullOrEmpty(PeerId) ? "全部联系人" : (peerLabel ?? PeerId);
            string date = !BeforeLocal.HasValue && !AfterLocal.HasValue
                ? "全部日期"
                : BeforeLocal.HasValue && AfterLocal.HasValue
                    ? AfterLocal.Value.ToString("yyyy-MM-dd") + " 至 " + BeforeLocal.Value.ToString("yyyy-MM-dd")
                    : BeforeLocal.HasValue
                        ? BeforeLocal.Value.ToString("yyyy-MM-dd") + " 之前"
                        : AfterLocal.Value.ToString("yyyy-MM-dd") + " 之后";
            string size = MinAttachmentBytes <= 0 ? "不限大小"
                : MinAttachmentBytes == 1 ? "仅含附件"
                : "附件 ≥ " + Theme.SizeText(MinAttachmentBytes);
            return who + " · " + date + " · " + size;
        }
    }

    internal sealed class HistoryCleanupPreview
    {
        internal HistoryCleanupFilter Filter;
        internal string ScopeText;
        internal readonly List<ChatRecord> DeletableRecords = new List<ChatRecord>();
        internal readonly List<ChatRecord> ProtectedBusyRecords = new List<ChatRecord>();
        internal readonly List<ChatRecord> ReceivedFileRecords = new List<ChatRecord>();
        internal readonly Dictionary<string, bool> ReviewedReceivedPaths =
            new Dictionary<string, bool>(StringComparer.OrdinalIgnoreCase);
        internal readonly Dictionary<string, string> ReviewedFileStamps =
            new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        internal int DeletableReceivedFileCount;
        internal long DeletableReceivedBytes;
        internal int ProtectedUnauthorizedFiles;
        internal int ProtectedOriginalFiles;

        internal string ProtectedSummary()
        {
            var items = new List<string>();
            if (ProtectedBusyRecords.Count > 0) items.Add("待处理记录 " + ProtectedBusyRecords.Count + " 条");
            if (ProtectedOriginalFiles > 0) items.Add("发送原件 " + ProtectedOriginalFiles + " 个");
            if (ProtectedUnauthorizedFiles > 0) items.Add("未授权或已变更文件 " + ProtectedUnauthorizedFiles + " 个");
            return items.Count == 0 ? "" : "已保护  " + String.Join(" · ", items);
        }
    }

    internal static class HistoryCleanupEngine
    {
        internal sealed class RemovedBatch
        {
            internal ChatRecord[] Records;
            internal ChatRecord LastRemaining;
        }

        internal static HistoryCleanupPreview Preview(
            LocalStore store,
            IEnumerable<string> peerIds,
            HistoryCleanupFilter filter,
            string peerLabel,
            Func<ChatRecord, bool> isRecordBusy,
            Func<ChatRecord, FileTransferState, bool> isFileBusy)
        {
            var preview = new HistoryCleanupPreview
            {
                Filter = filter ?? new HistoryCleanupFilter(),
                ScopeText = (filter ?? new HistoryCleanupFilter()).ScopeDescription(peerLabel)
            };
            string[] targets = String.IsNullOrEmpty(preview.Filter.PeerId)
                ? peerIds.Where(id => !String.IsNullOrEmpty(id)).Distinct(StringComparer.Ordinal).ToArray()
                : new[] { preview.Filter.PeerId };

            foreach (string peerId in targets)
            {
                List<ChatRecord> history = store.ReadPeerHistory(peerId);
                foreach (ChatRecord record in history)
                {
                    if (!preview.Filter.Matches(record)) continue;
                    if (IsRecordBusyCore(record, isRecordBusy))
                    {
                        preview.ProtectedBusyRecords.Add(record);
                        continue;
                    }
                    preview.DeletableRecords.Add(record);
                    if (record.Outgoing)
                    {
                        preview.ProtectedOriginalFiles += CountOutgoingOriginals(record);
                    }
                    else if (record.HasReceivedAttachments)
                    {
                        preview.ReceivedFileRecords.Add(record);
                    }
                }
            }
            if (preview.ReceivedFileRecords.Count > 0)
            {
                ReceivedFilesDeletionResult dryRun = store.DeleteReceivedFiles(
                    preview.ReceivedFileRecords,
                    apply: false,
                    inUse: isFileBusy,
                    registeredOnly: true,
                    reviewedPaths: preview.ReviewedReceivedPaths,
                    minimumBytes: preview.Filter.MinAttachmentBytes);
                preview.DeletableReceivedFileCount = dryRun.DeletedCount;
                preview.ProtectedUnauthorizedFiles = dryRun.FailedCount;
                long totalBytes = 0;
                foreach (KeyValuePair<string, bool> entry in preview.ReviewedReceivedPaths)
                {
                    if (!entry.Value) continue;
                    string stamp = ReadFileStamp(entry.Key);
                    if (stamp == null) continue;
                    preview.ReviewedFileStamps[entry.Key] = stamp;
                    try
                    {
                        totalBytes += new FileInfo(entry.Key).Length;
                    }
                    catch (IOException) { }
                    catch (UnauthorizedAccessException) { }
                }
                preview.DeletableReceivedBytes = totalBytes;
            }
            return preview;
        }

        private static bool IsRecordBusyCore(ChatRecord record, Func<ChatRecord, bool> isRecordBusy)
        {
            if (record == null) return false;
            if (isRecordBusy != null && isRecordBusy(record)) return true;
            if (record.Outgoing && (record.WaitingForTextDelivery || record.DeliveryPolicy == SendRetry.AwaitingAck))
            {
                return true;
            }
            if (!record.Outgoing && record.HasWaitingInvitation()) return true;
            return (record.Transfers ?? new FileTransferState[0])
                .Any(f => FileTransferState.ActiveStage(f.DisplayStatus()));
        }

        private static string ReadFileStamp(string path)
        {
            try
            {
                if (String.IsNullOrEmpty(path) || !File.Exists(path)) return null;
                var info = new FileInfo(path);
                return info.Length + "|" + info.LastWriteTimeUtc.Ticks;
            }
            catch (IOException) { return null; }
            catch (UnauthorizedAccessException) { return null; }
        }

        private static string RecordKey(ChatRecord record)
        {
            return (record.Outgoing ? "1:" : "0:") + record.Packet;
        }

        private static int CountOutgoingOriginals(ChatRecord record)
        {
            var paths = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (string p in record.GetLocalFiles()) if (!String.IsNullOrEmpty(p)) paths.Add(p);
            foreach (FileTransferState f in record.Transfers ?? new FileTransferState[0])
            {
                if (!String.IsNullOrEmpty(f.LocalPath)) paths.Add(f.LocalPath);
            }
            return paths.Count;
        }

        internal static int DeleteMatchedRecords(
            LocalStore store,
            HistoryCleanupPreview preview,
            Func<ChatRecord, bool> isRecordBusy,
            List<RemovedBatch> committed = null,
            LanService network = null)
        {
            if (preview == null || preview.DeletableRecords.Count == 0) return 0;
            int deleted = 0;
            foreach (IGrouping<string, ChatRecord> group in preview.DeletableRecords.GroupBy(r => r.PeerId))
            {
                // 确认执行前重读最新历史，防止预览之后开始发送或变成在途的记录被误删。
                var history = store.ReadPeerHistory(group.Key);
                var latestByKey = history.ToDictionary(RecordKey, StringComparer.Ordinal);
                var safe = new List<ChatRecord>();
                foreach (ChatRecord planned in group)
                {
                    ChatRecord latest;
                    if (!latestByKey.TryGetValue(RecordKey(planned), out latest)) continue;
                    if (!preview.Filter.Matches(latest) || IsRecordBusyCore(latest, isRecordBusy)) continue;
                    safe.Add(latest);
                    latestByKey.Remove(RecordKey(latest));
                }
                if (safe.Count == 0) continue;
                // 撤销授权失败时保留消息，避免删除后留下无法再操作的发送原件授权。
                if (network != null)
                    foreach (ChatRecord record in safe.Where(row => row.Outgoing))
                        network.CancelUndeliveredOutgoing(record.PeerId, record.Packet, record.State, false);
                store.DeleteRecords(group.Key, safe);
                if (committed != null)
                {
                    committed.Add(new RemovedBatch {
                        Records = safe.ToArray(),
                        LastRemaining = history.LastOrDefault(row => latestByKey.ContainsKey(RecordKey(row)))
                    });
                }
                deleted += safe.Count;
            }
            return deleted;
        }

        internal static ReceivedFilesDeletionResult DeleteMatchedReceivedFiles(
            LocalStore store,
            HistoryCleanupPreview preview,
            Func<ChatRecord, FileTransferState, bool> isFileBusy,
            Action<ChatRecord, string> committed = null)
        {
            if (preview == null || preview.ReceivedFileRecords.Count == 0 || preview.DeletableReceivedFileCount == 0)
            {
                return new ReceivedFilesDeletionResult();
            }
            var allowedReviewed = new Dictionary<string, bool>(StringComparer.OrdinalIgnoreCase);
            int changedIdentityCount = 0;
            foreach (KeyValuePair<string, bool> entry in preview.ReviewedReceivedPaths)
            {
                if (!entry.Value)
                {
                    allowedReviewed[entry.Key] = false;
                    continue;
                }
                string expectedStamp;
                if (preview.ReviewedFileStamps.TryGetValue(entry.Key, out expectedStamp))
                {
                    string currentStamp = ReadFileStamp(entry.Key);
                    if (currentStamp != null && !String.Equals(currentStamp, expectedStamp, StringComparison.Ordinal))
                    {
                        changedIdentityCount++;
                        continue;
                    }
                }
                allowedReviewed[entry.Key] = true;
            }
            var latestRecords = new List<ChatRecord>();
            foreach (IGrouping<string, ChatRecord> group in preview.ReceivedFileRecords.GroupBy(r => r.PeerId))
            {
                var latestByKey = store.ReadPeerHistory(group.Key)
                    .Where(r => r != null && !r.Deleted)
                    .GroupBy(RecordKey)
                    .ToDictionary(g => g.Key, g => g.Last(), StringComparer.Ordinal);
                foreach (ChatRecord planned in group)
                {
                    ChatRecord latest;
                    if (latestByKey.TryGetValue(RecordKey(planned), out latest) && latest.HasReceivedAttachments)
                    {
                        latestRecords.Add(latest);
                    }
                }
            }
            ReceivedFilesDeletionResult result = latestRecords.Count == 0 || allowedReviewed.Count == 0
                ? new ReceivedFilesDeletionResult()
                : store.DeleteReceivedFiles(
                    latestRecords,
                    apply: true,
                    inUse: isFileBusy,
                    registeredOnly: true,
                    reviewedPaths: allowedReviewed,
                    minimumBytes: preview.Filter.MinAttachmentBytes,
                    committed: committed);
            result.FailedCount += changedIdentityCount;
            return result;
        }
    }
}
