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
            transferWindow.Text = summary.Length == 0 ? "传输任务" : "传输任务 · " + summary;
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
            return "本次接收 " + saved + " / " + items.Count + (failed > 0 ? " · 失败 " + failed : "")
                + (stopped > 0 ? " · 已停止 " + stopped : "");
        }

        internal bool CanCancelTransfer(ChatRecord record, int fileId)
        {
            return record.Outgoing && network.CanCancelOutgoingFile(record.PeerId, record.Packet, fileId);
        }

        internal Task<bool> CancelOutgoingTransferSilentAsync(ChatRecord record, int fileId)
        {
            return Task.Run(() => network.CancelOutgoingFile(record.PeerId, record.Packet, fileId, record.State, true));
        }

        internal int PendingPreparationCount(string peerId)
        {
            return chats.Values
                .Where(chat => !chat.IsDisposed && (String.IsNullOrEmpty(peerId) || chat.PeerId == peerId))
                .Sum(chat => chat.PreparingSendCount);
        }

        internal int CancelPreparingSendsForScope(string peerId)
        {
            int canceled = 0;
            foreach (ChatForm chat in chats.Values.ToArray())
            {
                if (chat.IsDisposed) continue;
                if (!String.IsNullOrEmpty(peerId) && chat.PeerId != peerId) continue;
                canceled += chat.CancelPreparingSends();
            }
            return canceled;
        }

        internal bool RetryOutgoingRecordFromTasks(ChatRecord record)
        {
            if (record == null || !record.Outgoing || !record.CanRetryManually) return false;
            Peer peer = TransferPeer(record.PeerId);
            if (peer == null) return false;
            GetOrCreateChat(peer).RetryRecord(CurrentTransferRecord(record));
            return true;
        }

        internal async void CancelTransfer(ChatRecord record, int fileId)
        {
            using (var confirm = new ConfirmDialog(
                "取消发送此文件？", "同批其他文件不受影响，本机原文件保留。", "取消此文件", true))
            {
                if (confirm.ShowDialog(this) != DialogResult.OK) return;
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
                    using (var notice = new NoticeDialog("取消发送未完成", error.Message)) notice.ShowDialog(this);
                },
                Ui);
        }
    }
}
