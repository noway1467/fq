using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class MainForm
    {
        private readonly Dictionary<string, FileTransferState> resumeItems =
            new Dictionary<string, FileTransferState>();
        private bool collectingResumes;
        private bool resumeRefreshPosted;

        internal sealed class SelectedTransfer
        {
            internal readonly string RecordKey, Path;
            internal readonly int FileId;
            internal readonly LocalStore.TransferFileVersion Version;

            internal SelectedTransfer(ChatRecord record, FileTransferState file)
            {
                RecordKey = TransferKey(record);
                FileId = file.Id;
                Path = NormalizeLocalPath(file.LocalPath);
                Version = LocalStore.ReviewTransferFile(Path);
            }
        }

        private HashSet<string> BusyTransferPaths()
        {
            // 已接收文件可能又被用作正在发送的原件。先按最新快照排除两种方向的占用。
            return new HashSet<string>(TransferRecords
                .SelectMany(record => record.Transfers.Where(file => record.Outgoing
                    ? FileTransferState.ActiveStage(file.DisplayStatus()) || CanCancelTransfer(record, file.Id)
                    : ReceivingAttachment(record, file)))
                .Select(file => NormalizeLocalPath(file.LocalPath)), StringComparer.OrdinalIgnoreCase);
        }

        internal ReceivedFilesDeletionResult DeleteSelectedTransferFiles(SelectedTransfer[] targets)
        {
            var result = new ReceivedFilesDeletionResult();
            var changed = new Dictionary<ChatRecord, List<string>>();
            var busy = BusyTransferPaths();
            try
            {
                foreach (var target in targets)
                {
                    ChatRecord current;
                    if (!transferRecords.TryGetValue(target.RecordKey, out current) || current.Outgoing || current.Deleted)
                    {
                        result.SkippedDeletedCount++;
                        continue;
                    }
                    FileTransferState file = current.Transfers.FirstOrDefault(f => f.Id == target.FileId);
                    string path = target.Path;
                    if (file == null || file.DisplayStatus() == IncomingBatchState.Deleted)
                    {
                        result.SkippedDeletedCount++;
                        continue;
                    }
                    if (path == null || !String.Equals(NormalizeLocalPath(file.LocalPath), path, StringComparison.OrdinalIgnoreCase))
                    {
                        result.FailedCount++;
                        if (result.FirstError == null) result.FirstError = file.Name + " — 保存路径已变更，请重新选择。";
                        continue;
                    }
                    if (!IncomingBatchState.WasStored(file.DisplayStatus()) || busy.Contains(path))
                    {
                        result.SkippedBusyCount++;
                        continue;
                    }
                    try
                    {
                        if (store.DeleteRegisteredTransfer(current, path, target.Version)) result.DeletedCount++;
                        else result.SkippedDeletedCount++;
                        List<string> paths;
                        if (!changed.TryGetValue(current, out paths)) changed.Add(current, paths = new List<string>());
                        paths.Add(path);
                    }
                    catch (Exception error)
                    {
                        if (!(error is System.IO.IOException || error is UnauthorizedAccessException)) throw;
                        result.FailedCount++;
                        if (result.FirstError == null) result.FirstError = file.Name + " — " + error.Message;
                    }
                }
            }
            finally
            {
                NotifyCleanupFilesChanged(changed);
            }
            return result;
        }

        internal bool HasActiveOutgoingFile(ChatRecord record, int fileId)
        {
            return network.HasActiveOutgoingTransfer(record.PeerId, record.Packet, fileId);
        }

        internal bool NeedsTransferWithdrawal(ChatRecord record, int fileId)
        {
            if (CanCancelTransfer(record, fileId)) return true;
            // 整条待投递信封可能还有正文或同批其他附件，不能为删除一件而撤销其他内容。
            return record.Transfers.Length == 1 && String.IsNullOrWhiteSpace(record.DisplayText())
                && network.HasUndeliveredOutgoing(record.PeerId, record.Packet, record.State);
        }

        internal Task<bool> WithdrawTransferForDeletionAsync(ChatRecord record, int fileId)
        {
            InvalidateRetry(record);
            if (CanCancelTransfer(record, fileId)) return CancelOutgoingTransferSilentAsync(record, fileId, true);
            return Task.Run(() => network.CancelUndeliveredOutgoing(record.PeerId, record.Packet, record.State));
        }

        internal int DeleteTransferRecords(Dictionary<ChatRecord, List<int>> targets)
        {
            int deleted = 0;
            foreach (var group in targets.GroupBy(entry => entry.Key.PeerId))
            {
                var committed = new HashSet<ChatRecord>();
                try
                {
                    Action commit = () => deleted += DeletePeerTransferRecords(group, committed);
                    if (group.Any(entry => entry.Key.Outgoing)) network.CommitTransferRecordDeletion(commit);
                    else commit();
                }
                finally
                {
                    if (committed.Count > 0) PublishAttachmentChanges(group.Key, committed);
                }
            }
            return deleted;
        }

        private int DeletePeerTransferRecords(IGrouping<string, KeyValuePair<ChatRecord, List<int>>> group,
            HashSet<ChatRecord> committed)
        {
            int deleted = 0;
            var whole = new List<ChatRecord>();
            foreach (var entry in group)
            {
                ChatRecord record;
                if (!transferRecords.TryGetValue(TransferKey(entry.Key), out record) || record.Deleted) continue;
                var ids = new List<int>();
                foreach (var file in record.Transfers.Where(file => entry.Value.Contains(file.Id)))
                {
                    if (record.Outgoing)
                    {
                        if (FileTransferState.ActiveStage(file.DisplayStatus()) || HasActiveOutgoingFile(record, file.Id)
                            || NeedsTransferWithdrawal(record, file.Id)) continue;
                        InvalidateRetry(record);
                    }
                    else if (ReceivingTask(record, file.Id) || record.PeerId != "browser-guests"
                        && !FileTransferState.TaskEnded(file.DisplayStatus())) continue;
                    ids.Add(file.Id);
                }
                if (ids.Count == 0) continue;
                if (ids.Count == record.Transfers.Length && String.IsNullOrWhiteSpace(record.DisplayText()))
                {
                    whole.Add(record);
                    continue;
                }
                int removed = store.DeleteAttachmentRecords(record, ids);
                if (removed > 0) committed.Add(record);
                deleted += removed;
            }
            // 整条删除需重写历史文件，同一会话合并为一次提交。
            if (whole.Count == 0) return deleted;
            store.DeleteRecords(group.Key, whole);
            foreach (ChatRecord record in whole)
            {
                record.Deleted = true;
                committed.Add(record);
                deleted += record.Transfers.Length;
            }
            return deleted;
        }

        private void PublishAttachmentChanges(string peerId, ICollection<ChatRecord> records)
        {
            transferArchiveRevision++;
            foreach (ChatRecord record in records)
            {
                InvalidateRetry(record);
                TrackTransfer(record);
            }
            ChatForm chat;
            if (chats.TryGetValue(peerId, out chat) && !chat.IsDisposed)
            {
                var deleted = records.Where(r => r.Deleted).ToArray();
                if (deleted.Length > 0) chat.RemoveMessages(deleted);
                foreach (ChatRecord record in records.Where(r => !r.Deleted)) chat.Delivery(record);
            }
            RefreshHistoryWindow(peerId);
            ChatRecord last = store.History(peerId, 1).LastOrDefault();
            if (last == null)
            {
                previews.Remove(peerId);
                times.Remove(peerId);
                recent.Remove(peerId);
            }
            else
            {
                previews[peerId] = (last.Outgoing ? "你：" : "") + last.Text;
                times[peerId] = last.Time;
            }
            fingerprint = null;
            RefreshPeers();
        }

        // 任务窗口在同一菜单事件内逐项调用 TransferAction，下一条 UI 消息到达时批次已经完整。
        private void CollectResume(ChatRecord record, int fileId, bool scheduled)
        {
            if (transferWindow == null || transferWindow.IsDisposed) return;
            if (!collectingResumes)
            {
                resumeItems.Clear();
                collectingResumes = true;
                Ui(() => {
                    collectingResumes = false;
                    RefreshResumeSummary();
                });
            }
            string key = ReceiveCoordinator.Key(record.PeerId, record.Packet, fileId);
            resumeItems[key] = scheduled && record.Transfers != null
                ? record.Transfers.FirstOrDefault(file => file.Id == fileId) : null;
        }

        private void UpdateResumeProgress(ChatRecord record)
        {
            if (resumeItems.Count < 2 || record.Outgoing) return;
            foreach (var file in record.Transfers ?? new FileTransferState[0])
            {
                string key = ReceiveCoordinator.Key(record.PeerId, record.Packet, file.Id);
                if (!resumeItems.ContainsKey(key)) continue;
                resumeItems[key] = file;
                if (collectingResumes || resumeRefreshPosted) continue;
                resumeRefreshPosted = true;
                Ui(() => {
                    resumeRefreshPosted = false;
                    RefreshResumeSummary();
                });
            }
        }

        private void RefreshResumeSummary()
        {
            if (transferWindow == null || transferWindow.IsDisposed || collectingResumes) return;
            string summary = ResumeSummary(resumeItems.Values);
            transferWindow.Text = summary.Length == 0 ? I18n.T("传输任务") : I18n.Tf("传输任务 · {0}", summary);
        }

        internal static string ResumeSummary(ICollection<FileTransferState> items)
        {
            if (items.Count < 2) return "";
            int saved = 0, failed = 0, stopped = 0;
            foreach (var file in items)
            {
                if (file == null) failed++;
                else if (file.Status == IncomingBatchState.Saved) saved++;
                else if (file.RetryPolicy == ReceiveRetry.Active || file.Status == "排队中") continue;
                else if (file.RetryPolicy == ReceiveRetry.Interrupted || file.Error != null) failed++;
                else stopped++;
            }
            return I18n.Tf("本次接收 {0} / {1}", saved, items.Count)
                + (failed > 0 ? " · " + I18n.Tf("失败 {0}", failed) : "")
                + (stopped > 0 ? " · " + I18n.Tf("已停止 {0}", stopped) : "");
        }

        internal bool CanCancelTransfer(ChatRecord record, int fileId)
        {
            return record.Outgoing && network.CanCancelOutgoingFile(record.PeerId, record.Packet, fileId);
        }

        internal Task<bool> CancelOutgoingTransferSilentAsync(ChatRecord record, int fileId, bool onlyIfIdle = false)
        {
            return Task.Run(() => network.CancelOutgoingFile(record.PeerId, record.Packet, fileId, record.State,
                true, onlyIfIdle));
        }

        internal bool RetryOutgoingRecordFromTasks(ChatRecord record)
        {
            if (record == null || !record.Outgoing || !record.CanRetryManually) return false;
            Peer peer = TransferPeer(record.PeerId);
            if (peer == null)
            {
                FileReceiveStatus("联系人已移除，请重新添加后操作");
                return false;
            }
            GetOrCreateChat(peer).RetryRecord(CurrentTransferRecord(record));
            return true;
        }

        internal async void CancelTransfer(ChatRecord record, int fileId, Form owner = null)
        {
            owner = owner ?? this;
            using (var confirm = new ConfirmDialog(
                "取消发送此文件？", "同批其他文件不受影响，本机原文件保留。", "取消此文件", true))
            {
                if (confirm.ShowDialog(owner) != DialogResult.OK) return;
            }
            // 模态窗在 UI 线程立即释放；保存授权的异步等待不持有窗体，收尾统一回到宿主线程。
            FileReceiveStatus("正在取消发送…");
            await CommitPublish.RunAsync(
                () => network.CancelOutgoingFile(record.PeerId, record.Packet, fileId, record.State, true),
                canceled => FileReceiveStatus(canceled
                    ? "已取消发送此文件，同批其他文件保留。"
                    : "此文件已完成或已取消。"),
                error =>
                {
                    FileReceiveStatus("取消发送未完成：" + error.Message);
                    if (!owner.IsDisposed && !owner.Disposing)
                        using (var notice = new NoticeDialog("取消发送未完成", error.Message)) notice.ShowDialog(owner);
                },
                Ui);
        }
    }
}
