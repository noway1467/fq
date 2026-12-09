using System;
using System.IO;
using System.Linq;

namespace FeiqLight
{
    public sealed partial class MainForm
    {
        private bool ApplyIncomingCancellations(ChatRecord record)
        {
            if (record.Transfers.Length == 0) return false;
            bool whole = IncomingOfferCanceled(record.PeerId, record.Packet);
            bool changed = false;
            foreach (FileTransferState file in record.Transfers)
            {
                if (file.Status == "对方已取消发送" || !(whole || IncomingOfferCanceled(record.PeerId, record.Packet, file.Id)))
                    continue;
                file.Status = "对方已取消发送";
                changed = true;
            }
            if (whole && record.State != "对方已取消发送")
            {
                record.State = "对方已取消发送";
                changed = true;
            }
            return changed;
        }

        private void OnMessage(IncomingMessage message)
        {
            if (message.Record.ReplyPacket > 0)
            {
                ChatRecord original = null;
                try { original = store.FindReplyTarget(message.Peer.Id, message.Record.ReplyPacket, message.Record.ReplyOutgoing); }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
                message.Record.ReplySender = original == null
                    ? (message.Record.ReplyOutgoing ? network.Settings.Nickname : message.Peer.DisplayName)
                    : original.Sender;
                message.Record.ReplyPreview = original == null ? "原消息未在本机历史中" : original.ReplySummary();
            }
            message.Record.Transfers = message.Files.Select(file => new FileTransferState
            {
                Id = file.Id,
                Name = file.Name,
                Size = file.Size,
                Modified = file.Modified,
                Sha256 = file.Sha256,
                RelativePath = file.RelativePath,
                Status = "待接收 · 点击接收"
            }).ToArray();
            if (message.Files.Count > 0)
            {
                message.Record.HasAttachments = true;
                message.Record.AttachmentNames = message.Files.Select(file => file.Name).ToArray();
                message.Record.Text += (String.IsNullOrEmpty(message.Record.Text) ? "" : "\n") +
                    "[文件] " + String.Join("、", message.Files.Select(file => file.Name));
                ApplyIncomingCancellations(message.Record);
            }
            // 网络层在回调成功返回后才确认送达；界面调度不能代替历史提交。
            try
            {
                if (!store.AppendIncoming(message.Record)) return;
            }
            catch (Exception error)
            {
                if (!(error is IOException || error is UnauthorizedAccessException)) throw;
                Ui(() => status.Text = "聊天记录保存失败：" + error.Message);
                throw new IOException("聊天记录保存失败", error);
            }
            Ui(() =>
            {
                TrackTransfer(message.Record);
                if (message.Record.Deleted) return;
                if (message.Record.DeletedAttachmentIds != null && message.Record.DeletedAttachmentIds.Length > 0)
                    message.Files.RemoveAll(file => message.Record.DeletedAttachmentIds.Contains(file.Id));
                if (ApplyIncomingCancellations(message.Record))
                {
                    try { store.Append(message.Record); }
                    catch (IOException error) { FileReceiveStatus("取消状态保存失败：" + error.Message); }
                    catch (UnauthorizedAccessException error) { FileReceiveStatus("取消状态保存失败：" + error.Message); }
                }
                bool canceled = message.Record.State == "对方已取消发送";
                if (canceled)
                {
                    try { DeleteIncomingPartials(message.Peer, message.Record); }
                    catch (Exception error) { FileReceiveStatus("对方已取消发送；断点清理未完成：" + error.Message); }
                }
                message.Peer.Hidden = false;
                Remember(message.Peer, message.Record);
                ChatForm chat;
                chats.TryGetValue(message.Peer.Id, out chat);
                bool visible = chat != null && chat == ActiveChat && ContainsFocus;
                if (!visible)
                {
                    if (!unread.ContainsKey(message.Peer.Id)) unread[message.Peer.Id] = 0;
                    unread[message.Peer.Id]++;
                }
                bool loaded = false;
                if ((chat == null || chat.IsDisposed) && message.Files.Count > 0)
                {
                    chat = GetOrCreateChat(message.Peer);
                    loaded = true;
                }
                if (chat != null && !chat.IsDisposed)
                {
                    if (!loaded) chat.Append(message.Record);
                    if (!canceled)
                    {
                        int pendingTotal = chats.Values.Sum(item => item.PendingFileCount) +
                            (loaded ? 0 : message.Files.Count);
                        if (pendingTotal <= network.Settings.PendingFileLimit) chat.AddAttachments(message);
                        else status.Text = "待接收文件已达设置上限 " + network.Settings.PendingFileLimit +
                            "，可调大上限后从传输任务继续。";
                    }
                }
                latestSender = message.Peer;
                RefreshPeers();
                if (!visible && network.Settings.Notifications)
                {
                    tray.BalloonTipTitle = message.Peer.DisplayName;
                    tray.BalloonTipText = message.Files.Count > 0 ? "收到文件" : "收到新消息";
                    tray.ShowBalloonTip(3000);
                }
            });
        }
    }
}
