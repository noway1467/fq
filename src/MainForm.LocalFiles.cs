using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading.Tasks;

namespace FeiqLight
{
    public sealed partial class MainForm
    {
        private readonly object localFilesGate = new object();
        private readonly HashSet<string> missingLocalPaths = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        private readonly Dictionary<string, long> localFileRevisions =
            new Dictionary<string, long>(StringComparer.OrdinalIgnoreCase);
        private readonly HashSet<ChatRecord> pendingLocalFileRecords = new HashSet<ChatRecord>();
        private bool checkingLocalFiles;
        private bool automaticReceiving;
        private bool receivesPosted;

        internal event Action<string[]> LocalFilesChanged;

        private sealed class LocalFileCheck
        {
            internal string Path;
            internal long Revision;
            internal readonly List<Tuple<ChatRecord, FileTransferState, string>> Sources =
                new List<Tuple<ChatRecord, FileTransferState, string>>();
        }

        internal static string NormalizeLocalPath(string path)
        {
            try { return !String.IsNullOrEmpty(path) && Path.IsPathRooted(path) ? Path.GetFullPath(path) : null; }
            catch (ArgumentException) { return null; }
            catch (NotSupportedException) { return null; }
            catch (PathTooLongException) { return null; }
            catch (System.Security.SecurityException) { return null; }
        }

        internal bool IsLocalFileMissing(string path)
        {
            string full = NormalizeLocalPath(path);
            if (full == null) return false;
            lock (localFilesGate) return missingLocalPaths.Contains(full);
        }

        internal void InvalidateLocalFileCheck(string path)
        {
            string full = NormalizeLocalPath(path);
            if (full == null) return;
            lock (localFilesGate)
            {
                long revision;
                localFileRevisions.TryGetValue(full, out revision);
                localFileRevisions[full] = revision + 1;
            }
        }

        private bool UpdateLocalFileMissing(string full, bool missing)
        {
            lock (localFilesGate)
            {
                long revision;
                localFileRevisions.TryGetValue(full, out revision);
                localFileRevisions[full] = revision + 1;
                return missing ? missingLocalPaths.Add(full) : missingLocalPaths.Remove(full);
            }
        }

        private void NotifyLocalFilesChanged(string[] paths)
        {
            foreach (ChatForm chat in chats.Values) if (!chat.IsDisposed) chat.NotifyLocalFilesChanged(paths);
            if (LocalFilesChanged != null) LocalFilesChanged(paths);
        }

        internal bool SetLocalFileMissing(string path, bool missing)
        {
            string full = NormalizeLocalPath(path);
            if (full == null) return false;
            bool changed = UpdateLocalFileMissing(full, missing);
            if (changed)
            {
                if (!InvokeRequired && !IsDisposed && !Disposing) NotifyLocalFilesChanged(new[] { full });
                else Ui(() => NotifyLocalFilesChanged(new[] { full }));
            }
            return changed;
        }

        internal void ReportMissingLocalFile(ChatRecord record, string path)
        {
            string full = NormalizeLocalPath(path);
            if (full != null) SetLocalFileMissing(full, !File.Exists(full));
        }

        internal ChatRecord CurrentTransferRecord(ChatRecord record)
        {
            ChatRecord current;
            return transferRecords.TryGetValue(TransferKey(record), out current) ? current : record;
        }

        private void OnReceivedFileRecovered(ChatRecord recovered, string path)
        {
            Ui(() => {
                var current = CurrentTransferRecord(recovered);
                if (current != recovered && !LocalStore.RestoreReceivedPath(current, recovered, path)) return;
                TrackTransfer(current);
                ChatForm chat;
                if (chats.TryGetValue(current.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(current);
                InvalidateLocalFileCheck(path);
                NotifyLocalFilesChanged(new[] { path });
            });
        }

        internal void CheckLocalFilesAsync(IEnumerable<ChatRecord> records)
        {
            if (IsDisposed || Disposing || !IsHandleCreated) return;
            if (InvokeRequired)
            {
                ChatRecord[] copy = records.ToArray();
                Ui(() => CheckLocalFilesAsync(copy));
                return;
            }
            foreach (ChatRecord record in records) pendingLocalFileRecords.Add(CurrentTransferRecord(record));
            if (checkingLocalFiles) return;
            var checks = new Dictionary<string, LocalFileCheck>(StringComparer.OrdinalIgnoreCase);
            var busyPaths = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (ChatRecord record in pendingLocalFileRecords.Select(CurrentTransferRecord).Distinct())
            {
                bool transfers = record.Transfers != null && record.Transfers.Length > 0;
                foreach (FileTransferState file in transfers ? record.Transfers : new FileTransferState[0])
                {
                    string full = NormalizeLocalPath(file.LocalPath);
                    if (full == null) continue;
                    if (ReceivingAttachment(record, file))
                    {
                        busyPaths.Add(full);
                        continue;
                    }
                    LocalFileCheck check;
                    if (!checks.TryGetValue(full, out check)) checks[full] = check = new LocalFileCheck { Path = full };
                    check.Sources.Add(Tuple.Create(record, file, file.DisplayStatus()));
                }
                if (!transfers)
                {
                    foreach (string path in record.GetLocalFiles())
                    {
                        string full = NormalizeLocalPath(path);
                        if (full == null) continue;
                        LocalFileCheck check;
                        if (!checks.TryGetValue(full, out check))
                        {
                            checks[full] = check = new LocalFileCheck { Path = full };
                        }
                        check.Sources.Add(Tuple.Create(record, (FileTransferState)null, record.State));
                    }
                }
            }
            pendingLocalFileRecords.Clear();
            LocalFileCheck[] snapshot = checks.Values.Where(check => !busyPaths.Contains(check.Path)).ToArray();
            if (snapshot.Length == 0 && !store.HasPendingReceivedDeletion) return;
            lock (localFilesGate)
            {
                foreach (LocalFileCheck check in snapshot) localFileRevisions.TryGetValue(check.Path, out check.Revision);
            }
            checkingLocalFiles = true;
            Task.Run(() => {
                store.RecoverReceivedDeletion();
                return snapshot.Select(check => !File.Exists(check.Path)).ToArray();
            }).ContinueWith(task => Ui(() =>
            {
                try
                {
                    if (task.IsFaulted)
                    {
                        FileReceiveStatus("文件状态核验失败：" + task.Exception.GetBaseException().Message);
                        return;
                    }
                    var changed = new List<string>();
                    var activePaths = new HashSet<string>(
                        TransferRecords
                            .SelectMany(record => (record.Transfers ?? new FileTransferState[0])
                                .Where(file => ReceivingAttachment(record, file))
                                .Select(file => NormalizeLocalPath(file.LocalPath)))
                            .Where(path => path != null),
                        StringComparer.OrdinalIgnoreCase);
                    for (int index = 0; index < snapshot.Length; index++)
                    {
                        LocalFileCheck check = snapshot[index];
                        long revision;
                        lock (localFilesGate) localFileRevisions.TryGetValue(check.Path, out revision);
                        if (revision != check.Revision) continue;
                        // 慢查盘不能覆盖刚开始的传输、新保存结果或前台点击的核验结果。
                        if (activePaths.Contains(check.Path)) continue;
                        bool current = check.Sources.Any(source =>
                        {
                            ChatRecord record = CurrentTransferRecord(source.Item1);
                            FileTransferState file = source.Item2;
                            if (file == null)
                            {
                                return record.State == source.Item3 &&
                                    (record.Transfers == null || record.Transfers.Length == 0) &&
                                    record.GetLocalFiles().Any(
                                        path => String.Equals(
                                            NormalizeLocalPath(path), check.Path, StringComparison.OrdinalIgnoreCase));
                            }
                            return (record.Transfers ?? new FileTransferState[0]).Contains(file) &&
                                file.DisplayStatus() == source.Item3 &&
                                String.Equals(
                                    NormalizeLocalPath(file.LocalPath),
                                    check.Path,
                                    StringComparison.OrdinalIgnoreCase) &&
                                !ReceivingAttachment(record, file);
                        });
                        if (current && UpdateLocalFileMissing(check.Path, task.Result[index])) changed.Add(check.Path);
                    }
                    if (changed.Count > 0) NotifyLocalFilesChanged(changed.ToArray());
                }
                finally
                {
                    checkingLocalFiles = false;
                    if (pendingLocalFileRecords.Count > 0) CheckLocalFilesAsync(new ChatRecord[0]);
                }
            }));
        }

        internal bool CommitMissingReceivedFileForRetry(ChatRecord record, int fileId)
        {
            record = CurrentTransferRecord(record);
            FileTransferState file = (record.Transfers ?? new FileTransferState[0])
                .FirstOrDefault(state => state.Id == fileId);
            if (record.Outgoing || file == null || ReceivingAttachment(record, file)) return false;
            string full = NormalizeLocalPath(file.LocalPath);
            if (full == null || !IsLocalFileMissing(full)) return false;
            if (File.Exists(full))
            {
                SetLocalFileMissing(full, false);
                return false;
            }
            store.DeleteReceivedFile(record, full, false, fileId);
            TrackTransfer(record);
            ChatForm chat;
            if (chats.TryGetValue(record.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(record);
            InvalidateLocalFileCheck(full);
            NotifyLocalFilesChanged(new[] { full });
            return true;
        }


        internal void ScheduleReceives()
        {
            if (receivesPosted || exiting) return;
            receivesPosted = true;
            Ui(() =>
            {
                receivesPosted = false;
                ReceiveAutomatically();
            });
        }

        internal void ReceiveAutomatically()
        {
            if (automaticReceiving || exiting) return;
            automaticReceiving = true;
            try
            {
                foreach (ChatForm chat in chats.Values) if (!chat.IsDisposed) chat.RefreshReceiveEligibility();
                Receives.Drain();
                int startedNow = 0;
                int limit = network.Settings.ConcurrentReceiveLimit;
                while (!exiting && Receives.ActiveCount < limit && startedNow < limit)
                {
                    ChatForm next = chats.Values
                        .Where(c => !c.IsDisposed && c.HasAutomaticFile)
                        .OrderBy(c => c.ManualReceiveOrder)
                        .FirstOrDefault();
                    if (next == null) break;
                    startedNow++;
                    ObserveReceive(next.ReceiveNextAutomaticAsync());
                }
            }
            catch (Exception e)
            {
                FileReceiveStatus("自动接收失败：" + e.GetBaseException().Message);
            }
            finally
            {
                automaticReceiving = false;
            }
        }

        private async void ObserveReceive(Task task)
        {
            try { await task; }
            catch (Exception error)
            {
                if (!IsDisposed) FileReceiveStatus("接收未完成：" + error.GetBaseException().Message);
            }
        }

        internal bool IsCleanupRecordBusy(ChatRecord record)
        {
            if (record == null) return false;
            ChatForm chat;
            if (chats.TryGetValue(record.PeerId, out chat) && !chat.IsDisposed)
            {
                if (chat.HasPendingMessages(new[] { record })) return true;
            }
            if (record.Outgoing && network.HasActiveOutgoingTransfer(record.PeerId, record.Packet)) return true;
            if (!record.Outgoing && record.HasWaitingInvitation()) return true;
            return (record.Transfers ?? new FileTransferState[0])
                .Any(f => FileTransferState.ActiveStage(f.DisplayStatus()));
        }

        internal bool IsCleanupFileBusy(ChatRecord record, FileTransferState file)
        {
            if (record == null || file == null) return false;
            return ReceivingTask(record, file.Id) ||
                FileTransferState.ActiveStage(file.DisplayStatus());
        }

        internal void NotifyCleanupChanged(List<HistoryCleanupEngine.RemovedBatch> removed)
        {
            if (IsDisposed || Disposing || removed.Count == 0) return;
            transferArchiveRevision++;
            foreach (var batch in removed)
            {
                ChatRecord[] records = batch.Records;
                string id = records[0].PeerId;
                foreach (ChatRecord record in records.Where(row => row.Outgoing)) InvalidateRetry(record);
                Peer peer = TransferPeer(id);
                if (peer != null) CleanDeletedHistoryPartials(peer, records.Where(row => !row.Outgoing));
                RefreshHistoryWindow(id);
                foreach (ChatRecord record in records) transferRecords.Remove(TransferKey(record));
                ChatForm chat;
                if (chats.TryGetValue(id, out chat) && !chat.IsDisposed) chat.RemoveMessages(records);
                DateTime previewTime;
                // JSONL 只保留毫秒。清理期间若已收到更新的消息，保留新预览。
                if (times.TryGetValue(id, out previewTime) &&
                    !records.Any(row => row.Time.Ticks / TimeSpan.TicksPerMillisecond ==
                        previewTime.Ticks / TimeSpan.TicksPerMillisecond)) continue;
                ChatRecord last = batch.LastRemaining;
                if (last == null)
                {
                    previews.Remove(id);
                    times.Remove(id);
                    recent.Remove(id);
                }
                else
                {
                    previews[id] = (last.Outgoing ? "你：" : "") + last.Text;
                    times[id] = last.Time;
                }
            }
            fingerprint = null;
            NotifyTransfersChanged();
            RefreshPeers();
        }

        internal void NotifyCleanupFilesChanged(Dictionary<ChatRecord, List<string>> changed)
        {
            if (IsDisposed || Disposing || changed.Count == 0) return;
            transferArchiveRevision++;
            var missing = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (var entry in changed)
            {
                ChatRecord current = CurrentTransferRecord(entry.Key);
                foreach (string path in entry.Value)
                {
                    if (File.Exists(path)) continue;
                    LocalStore.MarkReceivedPathDeleted(current, path);
                    UpdateLocalFileMissing(path, true);
                    missing.Add(path);
                }
                TrackTransfer(current);
                ChatForm chat;
                if (chats.TryGetValue(current.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(current);
            }
            NotifyLocalFilesChanged(missing.ToArray());
        }
    }
}
