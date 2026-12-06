using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class MainForm
    {
        private readonly Dictionary<string, ChatRecord> transferRecords = new Dictionary<string, ChatRecord>();
        private readonly HashSet<string> canceledIncomingOffers = new HashSet<string>();
        private readonly Queue<string> canceledIncomingOrder = new Queue<string>();
        private int transferArchiveRevision;

        private static string TransferKey(ChatRecord record)
        {
            return record.PeerId + "/" + record.Packet + "/" + record.Outgoing;
        }

        private void NotifyTransfersChanged()
        {
            if (transferWindow != null && !transferWindow.IsDisposed) transferWindow.NotifyRecordsChanged();
        }

        internal void TrackTransfer(ChatRecord record)
        {
            store.FilterDeletedAttachments(record);
            if (!record.Deleted && record.Transfers != null && record.Transfers.Length > 0)
            {
                transferRecords[TransferKey(record)] = record;
            }
            else
            {
                transferRecords.Remove(TransferKey(record));
            }
            NotifyTransfersChanged();
        }

        internal ChatRecord[] TransferRecords { get { return transferRecords.Values.ToArray(); } }
        internal Peer TransferPeer(string id) { return network.Peers.FirstOrDefault(p => p.Id == id); }

        internal async Task LoadTransfers()
        {
            int revision = transferArchiveRevision;
            string[] peers = network.Peers.Select(p => p.Id).Concat(new[] { "browser-guests" }).ToArray();
            ChatRecord[] records = await Task.Run(() => peers.SelectMany(p => store.AttachmentHistory(p)).ToArray());
            if (IsDisposed) return;
            if (revision != transferArchiveRevision)
            {
                await LoadTransfers();
                return;
            }
            foreach (ChatRecord record in records)
            {
                if (!transferRecords.ContainsKey(TransferKey(record)))
                {
                    TrackTransfer(record.Outgoing
                        ? network.OutgoingRecord(record.PeerId, record.Packet) ?? record
                        : record);
                }
            }
        }

        internal bool ReceivingTask(ChatRecord record, int fileId)
        {
            ChatForm chat;
            return chats.TryGetValue(record.PeerId, out chat) &&
                !chat.IsDisposed &&
                chat.TaskReceiving(record.Packet, fileId);
        }

        internal void TransferAction(ChatRecord record, int fileId, bool pause)
        {
            ChatForm chat;
            if (!chats.TryGetValue(record.PeerId, out chat) || chat.IsDisposed)
            {
                Peer peer = TransferPeer(record.PeerId);
                if (peer == null) throw new IOException("联系人已移除，请重新添加后继续。");
                chat = GetOrCreateChat(peer);
            }
            if (pause) chat.PauseTask(record, fileId);
            else chat.QueueTask(record, fileId);
        }

        internal Task CancelReceiveTask(ChatRecord record, int fileId)
        {
            if (record.Outgoing) return Task.FromResult(false);
            ChatForm chat;
            if (!chats.TryGetValue(record.PeerId, out chat) || chat.IsDisposed)
            {
                Peer peer = TransferPeer(record.PeerId);
                if (peer == null) throw new IOException("联系人已移除，请重新添加后处理断点。");
                chat = GetOrCreateChat(peer);
            }
            return chat.CancelReceiveTask(record, fileId);
        }

        internal Task RejectTransfer(ChatRecord record, int? fileId = null)
        {
            if (record.Outgoing) return Task.FromResult(false);
            ChatForm chat;
            if (!chats.TryGetValue(record.PeerId, out chat) || chat.IsDisposed)
            {
                Peer peer = TransferPeer(record.PeerId);
                if (peer == null) throw new IOException("联系人已移除，请重新添加后处理文件邀请。");
                chat = GetOrCreateChat(peer);
            }
            return chat.RejectTransfer(record, fileId);
        }

        internal bool CanCancelTransfer(ChatRecord record, int fileId)
        {
            return record.Outgoing && network.CanCancelOutgoingFile(record.PeerId, record.Packet, fileId);
        }

        internal void CancelTransfer(ChatRecord record, int fileId)
        {
            using (var confirm = new ConfirmDialog(
                "取消发送此文件？", "同批其他文件不受影响，本机原文件保留。", "取消此文件", true))
            {
                if (confirm.ShowDialog(this) == DialogResult.OK)
                {
                    network.CancelOutgoingFile(record.PeerId, record.Packet, fileId, record.State, true);
                }
            }
        }

        internal void OpenTransfers(string sourceId = null)
        {
            if (transferWindow == null || transferWindow.IsDisposed) transferWindow = new TransferWindow(this);
            if (sourceId != null) transferWindow.SelectSource(sourceId);
            if (transferWindow.WindowState == FormWindowState.Minimized)
            {
                transferWindow.WindowState = transferWindow.RestoreMaximized
                    ? FormWindowState.Maximized
                    : FormWindowState.Normal;
            }
            transferWindow.Show();
            transferWindow.Activate();
        }

        private void OnMessage(IncomingMessage message)
        {
            if (message.Record.ReplyPacket > 0)
            {
                var reference = new ChatRecord
                {
                    PeerId = message.Peer.Id,
                    Packet = message.Record.ReplyPacket,
                    Outgoing = message.Record.ReplyOutgoing
                };
                ChatRecord original = null;
                try { original = store.FindReplyTarget(message.Peer.Id, reference.Packet, reference.Outgoing); }
                catch (IOException) { }
                message.Record.ReplySender = original == null
                    ? (reference.Outgoing ? network.Settings.Nickname : message.Peer.DisplayName)
                    : original.Sender;
                message.Record.ReplyPreview = original == null ? "原消息未在本机历史中" : original.ReplySummary();
            }
            Ui(() =>
            {
                message.Record.Transfers = message.Files.Select(f => new FileTransferState
                {
                    Id = f.Id,
                    Name = f.Name,
                    Size = f.Size,
                    Modified = f.Modified,
                    Sha256 = f.Sha256,
                    RelativePath = f.RelativePath,
                    Status = "待接收 · 点击接收"
                }).ToArray();
                bool canceled = IncomingOfferCanceled(message.Peer.Id, message.Record.Packet);
                if (canceled && message.Files.Count > 0)
                {
                    message.Record.State = "对方已取消发送";
                    foreach (FileTransferState file in message.Record.Transfers) file.Status = "对方已取消发送";
                }
                else
                {
                    foreach (FileTransferState file in message.Record.Transfers)
                    {
                        if (IncomingOfferCanceled(message.Peer.Id, message.Record.Packet, file.Id))
                        {
                            file.Status = "对方已取消发送";
                        }
                    }
                }
                if (message.Files.Count > 0)
                {
                    message.Record.HasAttachments = true;
                    message.Record.AttachmentNames = message.Files.Select(f => f.Name).ToArray();
                    message.Record.Text += (String.IsNullOrEmpty(message.Record.Text) ? "" : "\n") +
                        "[文件] " + String.Join("、", message.Files.Select(f => f.Name));
                }
                // ACK 已由网络层返回；重复邀请不能回退本机状态、增加未读或再次触发自动接收。
                try
                {
                    if (!store.AppendIncoming(message.Record)) return;
                }
                catch (Exception e)
                {
                    status.Text = "记录保存失败：" + e.Message;
                }
                if (canceled)
                {
                    try { DeleteIncomingPartials(message.Peer, message.Record); }
                    catch (Exception error) { FileReceiveStatus("对方已取消发送；断点清理未完成：" + error.Message); }
                }
                TrackTransfer(message.Record);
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
                        int pendingTotal = chats.Values.Sum(c => c.PendingFileCount) + (loaded ? 0 : message.Files.Count);
                        if (pendingTotal <= network.Settings.PendingFileLimit)
                        {
                            chat.AddAttachments(message);
                        }
                        else
                        {
                            status.Text = "待接收文件已达设置上限 " + network.Settings.PendingFileLimit +
                                "，可调大上限后从传输任务继续。";
                        }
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

        private void OnDelivery(ChatRecord record)
        {
            diagnostics.Record(DiagnosticEvent.DeliveryChanged);
            Ui(() =>
            {
                ChatRecord current = CurrentTransferRecord(record);
                if (record.RetrySubmitted && !Object.ReferenceEquals(current, record))
                {
                    MergeRetry(current, record);
                    record = current;
                }
                else
                {
                    TrySave(record);
                }
                ChatForm chat;
                if (chats.TryGetValue(record.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(record);
                if (AppSettings.AutoRetrySendState(record.State)) ScheduleAutoRetry();
            });
        }

        internal bool IncomingOfferCanceled(string peerId, long packet, int? fileId = null)
        {
            return canceledIncomingOffers.Contains(peerId + ":" + packet) ||
                (fileId.HasValue && canceledIncomingOffers.Contains(peerId + ":" + packet + ":" + fileId.Value));
        }

        private void OnOfferCanceled(Peer peer, long packet)
        {
            OnIncomingCanceled(peer, packet, null);
        }

        private void OnOfferFileCanceled(Peer peer, long packet, int fileId)
        {
            OnIncomingCanceled(peer, packet, fileId);
        }

        private void OnIncomingCanceled(Peer peer, long packet, int? fileId)
        {
            Ui(() =>
            {
                string key = peer.Id + ":" + packet + (fileId.HasValue ? ":" + fileId.Value : "");
                if (canceledIncomingOffers.Add(key))
                {
                    canceledIncomingOrder.Enqueue(key);
                    while (canceledIncomingOrder.Count > 2048)
                    {
                        canceledIncomingOffers.Remove(canceledIncomingOrder.Dequeue());
                    }
                }
                try
                {
                    ChatForm chat;
                    store.SaveIncomingCancellations(canceledIncomingOrder.ToArray());
                    if (chats.TryGetValue(peer.Id, out chat) && !chat.IsDisposed)
                    {
                        chat.OfferCanceled(packet, fileId);
                    }
                    else
                    {
                        foreach (ChatRecord record in store.IncomingAttachments(peer.Id, packet))
                        {
                            CancelIncomingOffer(peer, record, true, fileId);
                        }
                    }
                }
                catch (Exception e)
                {
                    FileReceiveStatus("对方已取消发送；本地处理未完成：" + e.Message);
                }
            });
        }

        internal void DeleteIncomingPartials(Peer peer, ChatRecord record, int? fileId = null)
        {
            if (record.Outgoing || record.PeerId != peer.Id) return;
            foreach (FileTransferState state in record.Transfers ?? new FileTransferState[0])
            {
                if (fileId.HasValue && state.Id != fileId.Value) continue;
                if (!String.IsNullOrEmpty(state.LocalPath) ||
                    state.Status == "已保存" ||
                    state.Status == "本机文件已删除")
                {
                    continue;
                }
                var file = new Attachment
                {
                    Id = state.Id,
                    Name = state.Name,
                    Size = state.Size,
                    Modified = state.Modified,
                    Sha256 = state.Sha256,
                    RelativePath = state.RelativePath
                };
                LanService.DiscardPartial(peer, record.Packet, file, network.Settings.ReceiveFolder);
            }
        }

        internal void CancelIncomingOffer(Peer peer, ChatRecord record, bool cleanup, int? fileId = null)
        {
            FileTransferState[] transfers = (record.Transfers ?? new FileTransferState[0])
                .Where(f => !fileId.HasValue || f.Id == fileId.Value)
                .ToArray();
            // 重新接收「本机文件已删除」的附件时邀请失效，只恢复删除态，不把已接收历史改写成对方取消。
            bool expiredOnly = transfers.Any(f => String.IsNullOrEmpty(f.LocalPath) && f.SavedBefore) &&
                !transfers.Any(f => String.IsNullOrEmpty(f.LocalPath) &&
                    !f.SavedBefore &&
                    f.Status != "本机文件已删除" &&
                    f.Status != "已拒绝");
            FileReceiveStatus(expiredOnly ? "原邀请已失效，请让对方重新发送。" : "对方已取消发送；未完成附件不再接收。");
            if (cleanup)
            {
                try { DeleteIncomingPartials(peer, record, fileId); }
                catch (Exception e) { FileReceiveStatus("对方已取消发送；断点清理未完成：" + e.Message); }
            }
            bool changed = false;
            bool restored = false;
            foreach (FileTransferState file in transfers)
            {
                if (!String.IsNullOrEmpty(file.LocalPath) ||
                    file.Status == "已保存" ||
                    file.Status == "本机文件已删除" ||
                    file.Status == "已拒绝")
                {
                    continue;
                }
                if (file.SavedBefore)
                {
                    file.Percent = 0;
                    file.Status = "本机文件已删除";
                    file.BytesPerSecond = 0;
                    file.Error = null;
                    file.MarkCurrent();
                    restored = true;
                    continue;
                }
                file.Percent = 0;
                file.Status = "对方已取消发送";
                file.BytesPerSecond = 0;
                changed = true;
            }
            if (changed)
            {
                record.State = fileId.HasValue ? ChatForm.ReceivedBatchStatus(record.Transfers) : "对方已取消发送";
                TrySave(record);
            }
            else if (restored)
            {
                TrySave(record);
            }
        }

        private void OnTransfer(ChatRecord record, int id, int percent, string statusText, double bytesPerSecond)
        {
            Ui(() =>
            {
                record = CurrentTransferRecord(record);
                FileTransferState file = record.Transfers == null
                    ? null
                    : record.Transfers.FirstOrDefault(f => f.Id == id);
                if (file == null) return;
                if (file.Status == "对方已校验保存" &&
                    statusText != "对方已校验保存" &&
                    statusText != FileTransferState.ReplaySending &&
                    statusText != FileTransferState.ReplayInterrupted &&
                    statusText != FileTransferState.ReplayAwaitingSave)
                {
                    return;
                }
                int previousPercent = file.Percent;
                if (file.DisplayStatus() != statusText) InvalidateLocalFileCheck(file.LocalPath);
                bool persistent = file.SetOutgoingProgress(percent, statusText, bytesPerSecond);
                TrackTransfer(record);
                if (persistent && (statusText != "发送中" || percent / 10 != previousPercent / 10)) TrySave(record);
                ChatForm chat;
                if (chats.TryGetValue(record.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(record);
            });
        }

        internal bool DeleteMessages(Peer peer, ChatRecord[] records)
        {
            ChatForm chat;
            chats.TryGetValue(peer.Id, out chat);
            Func<bool> busy = () => chat != null
                ? chat.HasPendingMessages(records)
                : records.Any(record =>
                    (record.Outgoing && network.HasActiveOutgoingTransfer(peer.Id, record.Packet)) ||
                    (record.Transfers ?? new FileTransferState[0])
                        .Any(file => FileTransferState.ActiveStage(file.DisplayStatus())));
            if (busy())
            {
                using (var notice = new NoticeDialog(
                    "请先处理文件", "选中的消息含有待接收或传输中的文件，请完成、拒绝或取消发送后再删除。"))
                {
                    notice.ShowDialog(this);
                }
                return false;
            }
            string title = records.Length == 1 ? "删除这条消息？" : "删除选中的 " + records.Length + " 条消息？";
            bool hasUndelivered = records.Any(r => r.Outgoing && network.HasUndeliveredOutgoing(peer.Id, r.Packet, r.State));
            string detail = hasUndelivered
                ? "将停止发送尚未送达的消息并撤销对应文件邀请；仅删除这台电脑上的消息记录，对方已收到的记录和本机附件文件会保留。"
                : "仅删除这台电脑上的消息记录，对方的记录和已保存的附件文件会保留。";
            using (var confirm = new ConfirmDialog(title, detail, "删除", true))
            {
                if (confirm.ShowDialog(this) != DialogResult.OK) return false;
            }
            try
            {
                if (busy())
                {
                    using (var notice = new NoticeDialog("删除未完成", "传输已开始，请等待、拒绝或取消发送后再删除。"))
                    {
                        notice.ShowDialog(this);
                    }
                    return false;
                }
                var incomingPackets = new HashSet<long>(records.Where(record => !record.Outgoing).Select(record => record.Packet));
                List<ChatRecord> incoming = incomingPackets.Count == 0
                    ? new List<ChatRecord>()
                    : store.IncomingAttachments(peer.Id)
                        .Where(record => incomingPackets.Contains(record.Packet))
                        .ToList();
                if (incoming.Any(record => record.HasWaitingInvitation()))
                {
                    using (var notice = new NoticeDialog("请先处理文件", "选中的消息含有待接收文件，请先接收或拒绝。"))
                    {
                        notice.ShowDialog(this);
                    }
                    return false;
                }
                foreach (ChatRecord record in records)
                {
                    if (record.Outgoing)
                    {
                        InvalidateRetry(record);
                        network.CancelUndeliveredOutgoing(peer.Id, record.Packet, record.State, false);
                    }
                }
                foreach (ChatRecord record in incoming) DeleteIncomingPartials(peer, record);
                // 持久化成功后再更新界面，写入失败时仍保留原选区和消息。
                store.DeleteRecords(peer.Id, records);
                foreach (ChatRecord record in records) transferRecords.Remove(TransferKey(record));
                transferArchiveRevision++;
                NotifyTransfersChanged();
                if (chat != null) chat.RemoveMessages(records);
                ChatRecord last = store.History(peer.Id, 1).LastOrDefault();
                if (last == null)
                {
                    previews.Remove(peer.Id);
                    times.Remove(peer.Id);
                    recent.Remove(peer.Id);
                }
                else
                {
                    previews[peer.Id] = (last.Outgoing ? "你：" : "") + last.Text;
                    times[peer.Id] = last.Time;
                }
                fingerprint = null;
                RefreshPeers();
                return true;
            }
            catch (Exception error)
            {
                using (var notice = new NoticeDialog("删除未完成", error.Message)) notice.ShowDialog(this);
                return false;
            }
        }

        internal async void DeleteAttachmentRecord(Peer peer, ChatRecord record, int fileId)
        {
            record = CurrentTransferRecord(record);
            FileTransferState file = (record.Transfers ?? new FileTransferState[0])
                .FirstOrDefault(item => item.Id == fileId);
            if (record.PeerId != peer.Id || file == null || record.Deleted) return;
            using (var confirm = new ConfirmDialog(
                "删除此附件记录？",
                file.Name + "\n将停止此附件尚未完成的传输并移除记录。同批其他附件、正文和本机文件保留。",
                "删除记录",
                true))
            {
                if (confirm.ShowDialog(this) != DialogResult.OK) return;
            }
            try
            {
                if (!InvokeRequired && SynchronizationContext.Current == null)
                {
                    SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
                }
                if (record.Outgoing)
                {
                    network.CancelOutgoingFile(peer.Id, record.Packet, fileId, record.State, true);
                }
                else
                {
                    ChatForm receiving = GetOrCreateChat(peer);
                    if (receiving.CanRejectFiles(record, fileId)) await receiving.RejectTransfer(record, fileId);
                }
                if (IsDisposed) return;
                record = CurrentTransferRecord(record);
                InvalidateRetry(record);
                store.DeleteAttachmentRecord(record, fileId);
                TrackTransfer(record);
                transferArchiveRevision++;
                ChatForm chat;
                if (chats.TryGetValue(peer.Id, out chat) && !chat.IsDisposed)
                {
                    if (record.Deleted) chat.RemoveMessages(new[] { record });
                    else chat.Delivery(record);
                }
                ChatRecord last = store.History(peer.Id, 1).LastOrDefault();
                if (last == null)
                {
                    previews.Remove(peer.Id);
                    times.Remove(peer.Id);
                    recent.Remove(peer.Id);
                }
                else
                {
                    previews[peer.Id] = (last.Outgoing ? "你：" : "") + last.Text;
                    times[peer.Id] = last.Time;
                }
                fingerprint = null;
                RefreshPeers();
                FileReceiveStatus("已删除此附件记录，本机文件保留。");
            }
            catch (Exception error)
            {
                if (!IsDisposed) using (var notice = new NoticeDialog("删除未完成", error.Message)) notice.ShowDialog(this);
            }
        }

        internal void DeleteReceivedFile(Peer peer, ChatRecord record, string path)
        {
            if (record.PeerId != peer.Id || record.Outgoing) return;
            DeleteTransferFile(record, path);
        }

        internal void DeleteTransferFile(ChatRecord record, string path)
        {
            if (record.Outgoing) return;
            ChatRecord current;
            if (transferRecords.TryGetValue(TransferKey(record), out current)) record = current;
            ChatForm chat;
            chats.TryGetValue(record.PeerId, out chat);
            Func<bool> fileReceiving = () => (record.Transfers ?? new FileTransferState[0]).Any(
                f => String.Equals(f.LocalPath, path, StringComparison.OrdinalIgnoreCase) &&
                    ReceivingAttachment(record, f));
            if (fileReceiving())
            {
                using (var notice = new NoticeDialog("请先处理文件", "此文件仍在接收，请等待完成或取消后再删除。"))
                {
                    notice.ShowDialog(this);
                }
                return;
            }
            using (var confirm = new ConfirmDialog(
                "删除这个文件？",
                path + "\n\n仅删除这个本机文件，聊天记录与对方文件保留。此操作无法撤销。",
                "删除文件",
                true))
            {
                if (confirm.ShowDialog(this) != DialogResult.OK) return;
            }
            if (fileReceiving())
            {
                using (var notice = new NoticeDialog("请先处理文件", "此文件仍在接收，请等待完成或取消后再删除。"))
                {
                    notice.ShowDialog(this);
                }
                return;
            }
            try
            {
                store.DeleteReceivedFile(record, path);
                TrackTransfer(record);
                if (chat != null && !chat.IsDisposed) chat.Delivery(record);
                FileReceiveStatus("已删除本机文件：" + Path.GetFileName(path));
            }
            catch (Exception error)
            {
                using (var notice = new NoticeDialog("文件删除未完成", error.Message)) notice.ShowDialog(this);
            }
        }

        private bool ReceivingAttachment(ChatRecord record, FileTransferState file)
        {
            string state = file.DisplayStatus() ?? "";
            return ReceivingTask(record, file.Id) || FileTransferState.ActiveStage(state);
        }

        internal void DeleteReceivedFiles(Peer peer, ChatRecord[] records)
        {
            ChatRecord[] incoming = records
                .Where(record => record.PeerId == peer.Id && record.HasReceivedAttachments)
                .Select(record =>
                {
                    ChatRecord current;
                    return transferRecords.TryGetValue(TransferKey(record), out current) ? current : record;
                })
                .ToArray();
            if (incoming.Length == 0) return;
            try
            {
                ReceivedFilesDeletionResult planned = store.DeleteReceivedFiles(incoming, false, ReceivingAttachment);
                if (planned.DeletedCount == 0 && planned.SkippedDeletedCount == 0 && planned.FailedCount == 0)
                {
                    string detail = planned.SkippedBusyCount > 0
                        ? planned.Text
                        : "所选消息中的附件尚未接收保存；如需处理待接收文件，请前往「传输任务」接收或拒绝。";
                    using (var notice = new NoticeDialog("没有可删除的本机文件", detail)) notice.ShowDialog(this);
                    return;
                }
                using (var confirm = new ConfirmDialog(
                    "删除选中的本机文件？",
                    "将删除所选消息中已保存的本机接收文件；聊天记录保留，正在接收或处理的文件及已删除文件自动跳过。此操作无法撤销。",
                    "删除文件",
                    true))
                {
                    if (confirm.ShowDialog(this) != DialogResult.OK) return;
                }
                ReceivedFilesDeletionResult result;
                ChatForm chat;
                chats.TryGetValue(peer.Id, out chat);
                // 确认弹窗期间可能启动新接收，实际删除时按最新状态逐个跳过。
                try
                {
                    result = store.DeleteReceivedFiles(incoming, true, ReceivingAttachment);
                }
                finally
                {
                    // 中途失败时已删除的文件也已落盘，聊天气泡与传输任务必须同步刷新。
                    if (chat != null && !chat.IsDisposed) foreach (ChatRecord record in incoming) chat.Delivery(record);
                    foreach (ChatRecord record in incoming) TrackTransfer(record);
                }
                // 有失败项时保留多选，便于解除占用后直接重试。
                if (result.FailedCount == 0 && result.SkippedBusyCount == 0 && chat != null && !chat.IsDisposed)
                {
                    chat.EndSelection();
                }
                FileReceiveStatus(result.Text);
                string title = result.FailedCount == 0 ? "文件删除完成" : "部分文件未删除";
                using (var notice = new NoticeDialog(title, result.Text)) notice.ShowDialog(this);
            }
            catch (Exception error)
            {
                using (var notice = new NoticeDialog("文件删除未完成", error.Message)) notice.ShowDialog(this);
            }
        }

        internal async Task CleanReceivedFiles(IWin32Window owner)
        {
            try
            {
                ChatRecord[] records = await Task.Run(() => store.ReceivedFileRecords());
                if (IsDisposed || (owner is Control && ((Control)owner).IsDisposed)) return;
                Action useCurrentRecords = delegate
                {
                    for (int index = 0; index < records.Length; index++)
                    {
                        ChatRecord current;
                        if (!records[index].Deleted &&
                            transferRecords.TryGetValue(TransferKey(records[index]), out current))
                        {
                            records[index] = current;
                        }
                    }
                };
                useCurrentRecords();
                var reviewedPaths = new Dictionary<string, bool>(StringComparer.OrdinalIgnoreCase);
                ReceivedFilesDeletionResult planned =
                    store.DeleteReceivedFiles(records, false, ReceivingAttachment, true, reviewedPaths);
                if (reviewedPaths.Count == 0)
                {
                    string reason = planned.FailedCount > 0 || planned.SkippedBusyCount > 0
                        ? planned.Text
                        : "没有需要删除的文件或需要更新的保存路径。";
                    using (var notice = new NoticeDialog("没有可清理的已接收文件", reason)) notice.ShowDialog(owner);
                    return;
                }
                int missing = reviewedPaths.Count - planned.DeletedCount;
                string detail = planned.DeletedCount > 0
                    ? "将删除 " + planned.DeletedCount + " 个已登记的接收文件，包含当前及以前保存目录中的文件。此操作无法撤销。"
                    : "本次不删除磁盘上的文件。";
                if (missing > 0) detail += "\n有 " + missing + " 个文件已移走或删除，将更新其保存记录。";
                detail += "\n聊天记录保留，正在接收、已修改和新收到的文件不删除。";
                if (planned.FailedCount > 0) detail += "\n无法清理：" + planned.FirstError;
                bool hasGuestFiles = records.Any(
                    r => r.PeerId == "browser-guests" &&
                        r.GetLocalFiles().Any(path => reviewedPaths.ContainsKey(path) && reviewedPaths[path]));
                if (hasGuestFiles) detail += "\n来自临时浏览器传输的文件清理后无法重新接收。";
                using (var confirm = new ConfirmDialog(
                    "清理已接收文件？",
                    detail,
                    planned.DeletedCount > 0 ? "清理文件" : "更新记录",
                    planned.DeletedCount > 0))
                {
                    if (confirm.ShowDialog(owner) != DialogResult.OK) return;
                }
                ReceivedFilesDeletionResult result;
                useCurrentRecords();
                try
                {
                    result = store.DeleteReceivedFiles(records, true, ReceivingAttachment, true, reviewedPaths);
                }
                finally
                {
                    foreach (ChatRecord record in records.Where(r => !r.Deleted))
                    {
                        TrackTransfer(record);
                        ChatForm chat;
                        if (chats.TryGetValue(record.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(record);
                    }
                    transferArchiveRevision++;
                    NotifyTransfersChanged();
                }
                result.FailedCount += planned.FailedCount;
                if (result.FirstError == null) result.FirstError = planned.FirstError;
                FileReceiveStatus(result.Text);
                string title = result.FailedCount == 0 ? "接收文件清理完成" : "部分文件已保留";
                using (var notice = new NoticeDialog(title, result.Text)) notice.ShowDialog(owner);
            }
            catch (Exception error)
            {
                if (!IsDisposed)
                {
                    using (var notice = new NoticeDialog("接收文件清理未完成", error.Message)) notice.ShowDialog(owner);
                }
            }
        }

        internal void Forward(ChatRecord original)
        {
            try
            {
                string[] paths = original.GetLocalFiles();
                string text = original.ForwardText();
                using (var dialog = new ForwardDialog(network.Peers.Where(p => p.Online).ToArray(), paths.Length))
                {
                    if (dialog.ShowDialog(this) != DialogResult.OK) return;
                    ChatForm target = GetOrCreateChat(dialog.Target);
                    target.ForwardContent(text, paths);
                    OpenChat(dialog.Target);
                }
            }
            catch (Exception e)
            {
                using (var dialog = new NoticeDialog("转发失败", e.Message)) dialog.ShowDialog(this);
            }
        }

    }
}
