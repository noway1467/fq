using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;

namespace FeiqLight
{
    public sealed partial class MainForm
    {
        private sealed class AutoRetryAttempt
        {
            internal string Token;
            internal int Count;
            internal long Next;
        }

        private long networkRecoveryEpoch;
        private readonly Dictionary<string, long> peerOnlineGeneration = new Dictionary<string, long>();
        private HashSet<string> lastOnlinePeers = new HashSet<string>();
        private readonly Dictionary<string, AutoRetryAttempt> autoRetriedReceives =
            new Dictionary<string, AutoRetryAttempt>();
        private readonly Dictionary<string, AutoRetryAttempt> autoRetriedSends =
            new Dictionary<string, AutoRetryAttempt>();
        private readonly Dictionary<string, LocalStore.RetryPageCursor> peerReceiveCursors =
            new Dictionary<string, LocalStore.RetryPageCursor>();
        private readonly Dictionary<string, LocalStore.RetryPageCursor> peerSendCursors =
            new Dictionary<string, LocalStore.RetryPageCursor>();
        private const int AutoRetryPageSize = 64;
        private long retryAttemptEpoch;
        private bool autoRetryScanning;
        private bool autoRetryAgain;
        private readonly SemaphoreSlim retryPreparationSlots = new SemaphoreSlim(2, 2);
        private readonly System.Windows.Forms.Timer autoRetryTimer = new System.Windows.Forms.Timer { Interval = 2000 };
        private long retryDeadline;
        private readonly Dictionary<string, ChatRecord> retrySnapshots = new Dictionary<string, ChatRecord>();

        internal void RestoreCompletedOutgoingHistory()
        {
            foreach (var group in network.CompletedOutgoingRecords().GroupBy(record => record.PeerId))
            {
                Dictionary<long, ChatRecord> saved = store.AttachmentHistory(group.Key)
                    .Where(record => record.Outgoing && !record.Deleted)
                    .ToDictionary(record => record.Packet);
                foreach (ChatRecord completed in group)
                {
                    ChatRecord current;
                    if (!saved.TryGetValue(completed.Packet, out current)) continue;
                    bool changed = false;
                    foreach (FileTransferState restored in completed.Transfers ?? new FileTransferState[0])
                    {
                        if (restored.Status != "对方已校验保存" || restored.Percent != 100) continue;
                        FileTransferState file = current.Transfers.FirstOrDefault(
                            value => value.Id == restored.Id &&
                                value.Size == restored.Size &&
                                value.Sha256 == restored.Sha256);
                        if (file == null || (file.Status == restored.Status && file.Percent == 100)) continue;
                        file.Status = restored.Status;
                        file.Percent = 100;
                        file.BytesPerSecond = 0;
                        file.Error = null;
                        file.MarkCurrent();
                        changed = true;
                    }
                    if (changed) TrySave(current);
                }
            }
        }

        private void UpdateAutoRetryPresence()
        {
            var online = new HashSet<string>(network.Peers.Where(p => p.Online).Select(p => p.Id));
            bool newOnline = false;
            foreach (string id in online.Except(lastOnlinePeers))
            {
                long generation;
                peerOnlineGeneration.TryGetValue(id, out generation);
                peerOnlineGeneration[id] = generation + 1;
                newOnline = true;
            }
            lastOnlinePeers = online;
            if (newOnline) TriggerAutoRetry();
        }

        private bool AutoRetryReady(Dictionary<string, AutoRetryAttempt> tried, string key, string token)
        {
            AutoRetryAttempt previous;
            if (!tried.TryGetValue(key, out previous) || previous.Token != token) return true;
            if (previous.Count >= ReceiveRetryPolicy.MaxAttempts) return false;
            long remaining = previous.Next - RetryMilliseconds();
            if (remaining <= 0) return true;
            ScheduleRetryAfter((int)remaining);
            return false;
        }

        private static void MarkAutoRetry(Dictionary<string, AutoRetryAttempt> tried, string key, string token)
        {
            AutoRetryAttempt previous;
            if (!tried.TryGetValue(key, out previous) || previous.Token != token)
            {
                previous = new AutoRetryAttempt { Token = token };
            }
            previous.Count++;
            previous.Next = RetryMilliseconds() + ReceiveRetryPolicy.DelayMilliseconds(previous.Count);
            tried[key] = previous;
        }

        private void ForgetFinishedAttempts(ChatRecord record)
        {
            string key = record.PeerId + "/" + record.Packet;
            if (record.Outgoing)
            {
                if (record.DeliveryPolicy == SendRetry.Stopped || record.DeliveryPolicy == SendRetry.Manual)
                    autoRetriedSends.Remove(key);
                return;
            }
            if (record.Transfers == null || autoRetriedReceives.Count == 0) return;
            foreach (FileTransferState file in record.Transfers)
                if (file.RetryPolicy == ReceiveRetry.Stopped) autoRetriedReceives.Remove(key + "/" + file.Id);
        }

        internal void ScheduleAutoRetry()
        {
            ScheduleRetryAfter(ReceiveRetryPolicy.DelayMilliseconds(1));
        }

        private static long RetryMilliseconds()
        {
            return (long)(System.Diagnostics.Stopwatch.GetTimestamp() * 1000.0 / System.Diagnostics.Stopwatch.Frequency);
        }

        private void ScheduleRetryAfter(int delay)
        {
            if (IsDisposed || exiting || !started || !network.Settings.AutoRetryTransfers) return;
            long deadline = RetryMilliseconds() + delay;
            if (autoRetryTimer.Enabled && retryDeadline <= deadline) return;
            retryDeadline = deadline;
            autoRetryTimer.Interval = Math.Max(1, delay);
            autoRetryTimer.Start();
        }

        internal async void TriggerAutoRetry()
        {
            if (exiting || !started) return;
            foreach (ChatForm chat in chats.Values.ToArray()) chat.ResumeSendPreparations();
            if (!network.Settings.AutoRetryTransfers || !network.NetworkAvailable) return;
            if (autoRetryScanning)
            {
                autoRetryAgain = true;
                return;
            }
            autoRetryScanning = true;
            int epoch = network.TransportEpoch;
            long recovery = networkRecoveryEpoch;
            Peer[] peers = network.Peers
                .Where(p => p.Online && SecureIdentity.ValidFingerprint(p.Fingerprint))
                .ToArray();
            Dictionary<string, string> tokens = peers.ToDictionary(
                p => p.Id,
                p => recovery + ":" + (peerOnlineGeneration.ContainsKey(p.Id) ? peerOnlineGeneration[p.Id] : 0));
            // 单批可超过 4096 项，不能在同一轮内因其他任务入队而丢失计数。
            if (retryAttemptEpoch != recovery)
            {
                autoRetriedReceives.Clear();
                autoRetriedSends.Clear();
                peerReceiveCursors.Clear();
                peerSendCursors.Clear();
                retryAttemptEpoch = recovery;
            }
            int receiveBudget = Math.Min(
                Math.Max(0, network.Settings.PendingFileLimit - Receives.ScheduledCount),
                Math.Max(8, network.Settings.ConcurrentReceiveLimit * 4));
            int sendBudget = Math.Max(0, 64 - (network.PendingMessageCount + retrySnapshots.Count));
            bool deferredCapacity = false;
            try
            {
                foreach (Peer snapshot in peers)
                {
                    if (!AutoRetryValid(epoch, recovery)) break;
                    Peer peer = TransferPeer(snapshot.Id);
                    if (peer == null || !peer.Online || peer.Fingerprint != snapshot.Fingerprint) continue;
                    // 静默恢复只沿用已核对的身份，不在后台打开配对确认框。
                    if (!network.Security.IsTrusted(peer.DeviceId, peer.Fingerprint)) continue;
                    if (receiveBudget > 0)
                    {
                        var rState = await ScanReceiveRetryPagesAsync(
                            peer, tokens[peer.Id], epoch, recovery, receiveBudget);
                        receiveBudget = rState.Item1;
                        if (rState.Item2) deferredCapacity = true;
                    }
                    else
                    {
                        deferredCapacity = true;
                    }
                    if (!AutoRetryValid(epoch, recovery) || !peer.Online) continue;
                    if (sendBudget > 0)
                    {
                        var sState = await ScanSendRetryPagesAsync(
                            peer, tokens[peer.Id], epoch, recovery, sendBudget);
                        sendBudget = sState.Item1;
                        if (sState.Item2) deferredCapacity = true;
                    }
                    else
                    {
                        deferredCapacity = true;
                    }
                }
                if (deferredCapacity) ScheduleAutoRetry();
                ReceiveAutomatically();
            }
            catch (Exception)
            {
                diagnostics.Record(DiagnosticEvent.NetworkError);
            }
            finally
            {
                autoRetryScanning = false;
                if (autoRetryAgain && !IsDisposed)
                {
                    autoRetryAgain = false;
                    ScheduleAutoRetry();
                }
            }
        }

        private bool AutoRetryValid(int epoch, long recovery)
        {
            return !IsDisposed && !exiting &&
                epoch == network.TransportEpoch &&
                recovery == networkRecoveryEpoch &&
                network.Settings.AutoRetryTransfers;
        }

        private async Task<Tuple<int, bool>> ScanReceiveRetryPagesAsync(
            Peer peer, string token, int epoch, long recovery, int budget)
        {
            LocalStore.RetryPageCursor startCursor;
            peerReceiveCursors.TryGetValue(peer.Id, out startCursor);
            LocalStore.RetryPageCursor cursor = startCursor;
            bool wrapped = cursor == null;
            bool deferred = false;
            while (budget > 0 && AutoRetryValid(epoch, recovery) && peer.Online)
            {
                LocalStore.RetryPageCursor queryCursor = cursor;
                bool autoReceive = network.Settings.AutoReceiveFiles;
                LocalStore.RetryPageResult page = await Task.Run(
                    () => store.RetryHistoryPage(peer.Id, autoReceive, queryCursor, AutoRetryPageSize, true, false));
                if (!AutoRetryValid(epoch, recovery) || !peer.Online) break;
                if (page.Records.Count == 0)
                {
                    if (!wrapped)
                    {
                        cursor = null;
                        wrapped = true;
                        peerReceiveCursors.Remove(peer.Id);
                        continue;
                    }
                    peerReceiveCursors.Remove(peer.Id);
                    break;
                }
                bool hitStart = false;
                bool stoppedForBudget = false;
                foreach (ChatRecord saved in page.Records)
                {
                    if (!AutoRetryValid(epoch, recovery) || !peer.Online) break;
                    if (wrapped && startCursor != null &&
                        LocalStore.RetryPageCursor.Compare(saved, startCursor) > 0)
                    {
                        hitStart = true;
                        break;
                    }
                    ChatRecord record;
                    if (!transferRecords.TryGetValue(TransferKey(saved), out record)) record = saved;
                    bool recordCompleted = true;
                    foreach (FileTransferState file in record.Transfers ?? new FileTransferState[0])
                    {
                        ChatForm chat;
                        if (chats.TryGetValue(peer.Id, out chat) && !chat.IsDisposed &&
                            chat.ReceiveScheduled(record.Packet, file.Id))
                        {
                            continue;
                        }
                        if (file.RetryPolicy == ReceiveRetry.Active)
                        {
                            file.SetReceiveStatus("已恢复 · 点击续传", ReceiveRetry.Interrupted);
                        }
                        if (!String.IsNullOrEmpty(file.LocalPath) ||
                            !SecureIdentity.ValidFingerprint(file.Sha256) ||
                            !ReceiveRetryPolicy.Eligible(file.RetryPolicy, network.Settings.AutoReceiveFiles))
                        {
                            continue;
                        }
                        if (budget <= 0)
                        {
                            deferred = true;
                            recordCompleted = false;
                            stoppedForBudget = true;
                            break;
                        }
                        string key = peer.Id + "/" + record.Packet + "/" + file.Id;
                        if (AutoRetryReady(autoRetriedReceives, key, token))
                        {
                            if (GetOrCreateChat(peer).QueueAutoRetryTask(record, file.Id))
                            {
                                MarkAutoRetry(autoRetriedReceives, key, token);
                                budget--;
                            }
                            else
                            {
                                budget = 0;
                                deferred = true;
                                recordCompleted = false;
                                stoppedForBudget = true;
                                break;
                            }
                        }
                    }
                    if (recordCompleted) cursor = LocalStore.RetryPageCursor.From(saved);
                    if (stoppedForBudget) break;
                }
                if (stoppedForBudget)
                {
                    if (cursor != null) peerReceiveCursors[peer.Id] = cursor;
                    break;
                }
                if (hitStart)
                {
                    peerReceiveCursors.Remove(peer.Id);
                    break;
                }
                if (page.HasMore)
                {
                    cursor = page.NextCursor;
                    peerReceiveCursors[peer.Id] = cursor;
                    continue;
                }
                if (!wrapped)
                {
                    cursor = null;
                    wrapped = true;
                    peerReceiveCursors.Remove(peer.Id);
                    continue;
                }
                peerReceiveCursors.Remove(peer.Id);
                break;
            }
            return Tuple.Create(budget, deferred);
        }

        private async Task<Tuple<int, bool>> ScanSendRetryPagesAsync(
            Peer peer, string token, int epoch, long recovery, int budget)
        {
            LocalStore.RetryPageCursor startCursor;
            peerSendCursors.TryGetValue(peer.Id, out startCursor);
            LocalStore.RetryPageCursor cursor = startCursor;
            bool wrapped = cursor == null;
            bool deferred = false;
            while (budget > 0 && AutoRetryValid(epoch, recovery) && peer.Online)
            {
                LocalStore.RetryPageCursor queryCursor = cursor;
                LocalStore.RetryPageResult page = await Task.Run(
                    () => store.RetryHistoryPage(peer.Id, false, queryCursor, AutoRetryPageSize, false, true));
                if (!AutoRetryValid(epoch, recovery) || !peer.Online) break;
                if (page.Records.Count == 0)
                {
                    if (!wrapped)
                    {
                        cursor = null;
                        wrapped = true;
                        peerSendCursors.Remove(peer.Id);
                        continue;
                    }
                    peerSendCursors.Remove(peer.Id);
                    break;
                }
                bool hitStart = false;
                bool stoppedForBudget = false;
                foreach (ChatRecord saved in page.Records)
                {
                    if (!AutoRetryValid(epoch, recovery) || !peer.Online) break;
                    if (wrapped && startCursor != null &&
                        LocalStore.RetryPageCursor.Compare(saved, startCursor) > 0)
                    {
                        hitStart = true;
                        break;
                    }
                    ChatRecord record;
                    if (!transferRecords.TryGetValue(TransferKey(saved), out record)) record = saved;
                    bool recordCompleted = true;
                    if (record.CanAutoRetrySend(true) &&
                        AutoRetryReady(autoRetriedSends, peer.Id + "/" + record.Packet, token))
                    {
                        if (budget <= 0 || network.PendingMessageCount >= 64)
                        {
                            budget = 0;
                            deferred = true;
                            recordCompleted = false;
                            stoppedForBudget = true;
                        }
                        else if (!retrySnapshots.ContainsKey(TransferKey(record)))
                        {
                            if (!record.HasAttachments)
                            {
                                if (!network.HasPendingText(peer.Id) && RetryText(peer, record, true))
                                {
                                    MarkAutoRetry(autoRetriedSends, peer.Id + "/" + record.Packet, token);
                                    budget--;
                                }
                            }
                            else if (network.PendingMessageCount + retrySnapshots.Count >= 64 ||
                                retryPreparationSlots.CurrentCount == 0)
                            {
                                deferred = true;
                                recordCompleted = false;
                            }
                            else
                            {
                                MarkAutoRetry(autoRetriedSends, peer.Id + "/" + record.Packet, token);
                                budget--;
                                RetryAutomatically(peer, record, epoch, recovery);
                            }
                        }
                    }
                    if (recordCompleted) cursor = LocalStore.RetryPageCursor.From(saved);
                    if (stoppedForBudget) break;
                }
                if (stoppedForBudget)
                {
                    if (cursor != null) peerSendCursors[peer.Id] = cursor;
                    break;
                }
                if (hitStart)
                {
                    peerSendCursors.Remove(peer.Id);
                    break;
                }
                if (page.HasMore)
                {
                    cursor = page.NextCursor;
                    peerSendCursors[peer.Id] = cursor;
                    continue;
                }
                if (!wrapped)
                {
                    cursor = null;
                    wrapped = true;
                    peerSendCursors.Remove(peer.Id);
                    continue;
                }
                peerSendCursors.Remove(peer.Id);
                break;
            }
            return Tuple.Create(budget, deferred);
        }

        internal string PreparationRecoveryToken(string peerId)
        {
            long generation;
            peerOnlineGeneration.TryGetValue(peerId, out generation);
            return network.TransportEpoch + ":" + networkRecoveryEpoch + ":" + generation;
        }

        private async void RetryAutomatically(Peer peer, ChatRecord record, int epoch, long recovery)
        {
            ChatRecord snapshot = BeginRetry(record);
            bool fileSlot = record.HasAttachments;
            if (fileSlot) await retryPreparationSlots.WaitAsync();
            try
            {
                if (IsDisposed || exiting ||
                    epoch != network.TransportEpoch ||
                    recovery != networkRecoveryEpoch ||
                    !network.Settings.AutoRetryTransfers ||
                    !peer.Online)
                {
                    return;
                }
                await Task.Run(() => network.RetryMessage(peer, snapshot, epoch, true));
                if (!IsDisposed && !exiting) MergeRetry(record, snapshot);
            }
            catch (LanService.SourceChangedException changed)
            {
                if (!IsDisposed && !exiting)
                    MarkRetrySourceChanged(record, snapshot, changed.FileIds);
            }
            catch (Exception)
            {
                diagnostics.Record(DiagnosticEvent.NetworkError);
                ScheduleAutoRetry();
            }
            finally
            {
                EndRetry(snapshot);
                if (fileSlot) retryPreparationSlots.Release();
            }
        }

        internal bool RetryText(Peer peer, ChatRecord record, bool automatic)
        {
            peer = TransferPeer(peer.Id) ?? peer;
            ChatRecord latest = store.FindReplyTarget(peer.Id, record.Packet, true);
            if (latest == null)
            {
                // 旧版也允许手动重发尚未写入历史的失败气泡，删除墓碑仍然优先。
                store.FilterDeletedAttachments(record);
                if (automatic || record.Deleted || record.TextRecipient != null) return false;
            }
            else
            {
                record.TextRecipient = latest.TextRecipient;
                if (latest.State != record.State && !(latest.State == "等待确认" && record.State == "上次退出，未确认送达"))
                {
                    if (automatic || !latest.CanRetryManually) return false;
                    record.SetDelivery(latest.State, latest.DeliveryPolicy);
                }
            }
            if (automatic && (!network.CanQueueText(peer) || !peer.Online || !network.NetworkAvailable)) return false;
            if (record.TextRecipient != null && record.TextRecipient != peer.DeviceId + "/" + peer.Fingerprint) return false;
            if (!automatic && network.CanQueueText(peer) && (!network.NetworkAvailable || !peer.Online))
            {
                record.TextRecipient = peer.DeviceId + "/" + peer.Fingerprint;
                record.SetDelivery(ChatRecord.WaitingText, SendRetry.Retryable);
                SaveTextState(record);
                AutoRetryAttempt previous;
                if (autoRetriedSends.TryGetValue(peer.Id + "/" + record.Packet, out previous))
                {
                    previous.Count = 0;
                    previous.Next = 0;
                }
                ScheduleAutoRetry();
                return true;
            }
            ChatRecord snapshot = BeginRetry(record);
            try
            {
                network.RetryMessage(peer, snapshot, network.TransportEpoch, automatic || record.TextRecipient != null);
                MergeRetry(record, snapshot);
                return true;
            }
            finally { EndRetry(snapshot); }
        }

        private void SaveTextState(ChatRecord record)
        {
            store.Append(record);
            ForgetFinishedAttempts(record);
            ChatForm chat;
            if (chats.TryGetValue(record.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(record);
        }

        internal bool StopText(ChatRecord record, string state)
        {
            ChatRecord latest = store.FindReplyTarget(record.PeerId, record.Packet, true);
            if (latest == null || !(latest.DeliveryPolicy == SendRetry.AwaitingAck || latest.CanAutoRetrySend(false))) return false;
            InvalidateRetry(record);
            if (!network.StopTextDelivery(store.ActiveTextRecord(record), state)) return false;
            record.SetDelivery(state, state == ChatRecord.StoppedText ? SendRetry.Manual : SendRetry.Stopped);
            SaveTextState(record);
            return true;
        }

        private void StopWaitingTexts(IEnumerable<string> peerIds, string state)
        {
            foreach (string id in peerIds.Distinct())
                foreach (ChatRecord row in store.RetryHistory(id))
                    if (row.WaitingForTextDelivery) StopText(row, state);
        }

        internal ChatRecord BeginRetry(ChatRecord source)
        {
            string key = TransferKey(source);
            ChatRecord old;
            if (retrySnapshots.TryGetValue(key, out old)) old.RetryInvalidated = true;
            ChatRecord snapshot = source.Snapshot();
            snapshot.RetryInvalidated = false;
            snapshot.RetrySubmitted = false;
            retrySnapshots[key] = snapshot;
            return snapshot;
        }

        internal bool EndRetry(ChatRecord snapshot)
        {
            string key = TransferKey(snapshot);
            ChatRecord current;
            return retrySnapshots.TryGetValue(key, out current) &&
                current == snapshot &&
                retrySnapshots.Remove(key);
        }

        internal void MergeRetry(ChatRecord source, ChatRecord snapshot)
        {
            bool owned = EndRetry(snapshot);
            ChatRecord currentRecord = CurrentTransferRecord(source);
            if (source.Deleted || currentRecord.Deleted || retrySnapshots.ContainsKey(TransferKey(source)) ||
                currentRecord.State == "已取消发送" || currentRecord.State == ChatRecord.SourceChanged ||
                (!snapshot.RetrySubmitted && !owned)) return;
            Dictionary<int, FileTransferState> live = (source.Transfers ?? new FileTransferState[0])
                .ToDictionary(file => file.Id);
            var removed = new HashSet<int>(source.DeletedAttachmentIds ?? new int[0]);
            foreach (FileTransferState incoming in snapshot.Transfers ?? new FileTransferState[0])
            {
                if (removed.Contains(incoming.Id)) continue;
                FileTransferState current;
                if (live.TryGetValue(incoming.Id, out current))
                {
                    bool terminal = FileTransferState.OutgoingEnded(current.Status);
                    bool advanced = current.Session == incoming.Session &&
                        FileTransferState.ActiveStage(current.Status);
                    if (terminal || (advanced && !FileTransferState.OutgoingEnded(incoming.Status))) continue;
                }
                live[incoming.Id] = incoming.Copy();
            }
            source.Transfers = (source.Transfers ?? new FileTransferState[0])
                .Concat(snapshot.Transfers ?? new FileTransferState[0])
                .Select(file => file.Id)
                .Distinct()
                .Where(id => !removed.Contains(id))
                .Select(id => live[id])
                .ToArray();
            source.LocalFiles = source.Transfers
                .Where(file => !String.IsNullOrEmpty(file.LocalPath))
                .Select(file => file.LocalPath)
                .ToArray();
            if (source.State != "已送达") source.SetDelivery(snapshot.State, snapshot.DeliveryPolicy);
            network.RebindRetryRecord(snapshot, source);
            TrySave(source);
            ChatForm chat;
            if (chats.TryGetValue(source.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(source);
        }

        internal bool MarkRetrySourceChanged(ChatRecord source, ChatRecord snapshot, int[] changedFileIds)
        {
            if (source == null || snapshot == null || !EndRetry(snapshot) || snapshot.RetryInvalidated || source.Deleted)
                return false;
            ChatRecord basis = CurrentTransferRecord(source);
            if (basis == null || basis.Deleted || !basis.CanRetryManually) return false;
            if (changedFileIds == null || changedFileIds.Length == 0) return false;
            var changedSet = new HashSet<int>(changedFileIds);
            ChatRecord updated = basis.Snapshot();
            FileTransferState[] transfers = updated.Transfers ?? new FileTransferState[0];
            if (!transfers.Any(file => changedSet.Contains(file.Id))) return false;
            updated.SetDelivery(ChatRecord.SourceChanged, SendRetry.Stopped);
            foreach (FileTransferState file in transfers)
            {
                if (!changedSet.Contains(file.Id) || IncomingBatchState.OutgoingTerminal(file.Status)) continue;
                file.SetOutgoingProgress(0, "原附件已改变", 0);
                file.Error = null;
            }
            try
            {
                CommitRecord(updated);
            }
            catch (Exception error)
            {
                status.Text = I18n.Dynamic("记录保存失败：" + error.Message);
                return false;
            }
            ApplyTerminalOutgoingState(source, updated);
            if (!Object.ReferenceEquals(basis, source)) ApplyTerminalOutgoingState(basis, updated);
            ForgetFinishedAttempts(basis);
            TrackTransfer(basis);
            if (transferWindow != null && !transferWindow.IsDisposed && transferWindow.Visible)
                transferWindow.RefreshLocalFiles();
            ChatForm chat;
            if (chats.TryGetValue(basis.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(basis);
            return true;
        }

        internal async Task<bool> StopOutgoingRetryAsync(ChatRecord source)
        {
            if (source == null || !source.Outgoing || source.Deleted) return false;
            ChatRecord basis = CurrentTransferRecord(source);
            if (basis == null || basis.Deleted || !basis.CanRetryManually) return false;
            if (!basis.HasAttachments && basis.TextRecipient != null)
            {
                return StopText(basis, "已取消发送");
            }
            string previousState = basis.State;
            ChatRecord updated = basis.Snapshot();
            updated.SetDelivery("已取消发送", SendRetry.Stopped);
            foreach (FileTransferState file in updated.Transfers ?? new FileTransferState[0])
            {
                if (IncomingBatchState.OutgoingTerminal(file.Status)) continue;
                file.SetOutgoingProgress(0, "已取消发送", 0);
                file.Error = null;
            }
            try
            {
                CommitRecord(updated);
            }
            catch (Exception error)
            {
                status.Text = I18n.Dynamic("记录保存失败：" + error.Message);
                return false;
            }
            InvalidateRetry(basis);
            ApplyTerminalOutgoingState(source, updated);
            if (!Object.ReferenceEquals(basis, source)) ApplyTerminalOutgoingState(basis, updated);
            ForgetFinishedAttempts(basis);
            TrackTransfer(basis);
            if (transferWindow != null && !transferWindow.IsDisposed && transferWindow.Visible)
                transferWindow.RefreshLocalFiles();
            ChatForm chat;
            if (chats.TryGetValue(basis.PeerId, out chat) && !chat.IsDisposed)
            {
                chat.CancelRetrySend(basis.Packet);
                chat.Delivery(basis);
            }
            await Task.Run(() => network.CancelUndeliveredOutgoing(basis.PeerId, basis.Packet, previousState, true));
            return true;
        }

        private static void ApplyTerminalOutgoingState(ChatRecord target, ChatRecord committed)
        {
            target.SetDelivery(committed.State, committed.DeliveryPolicy);
            if (target.Transfers == null || committed.Transfers == null) return;
            Dictionary<int, FileTransferState> byId = committed.Transfers.ToDictionary(file => file.Id);
            foreach (FileTransferState file in target.Transfers)
            {
                FileTransferState next;
                if (!byId.TryGetValue(file.Id, out next)) continue;
                if (!IncomingBatchState.OutgoingTerminal(next.Status) || IncomingBatchState.OutgoingTerminal(file.Status)) continue;
                file.SetOutgoingProgress(next.Percent, next.Status, 0);
                file.Error = null;
            }
        }

        private void InvalidateRetry(ChatRecord record)
        {
            string key = TransferKey(record);
            ChatRecord snapshot;
            if (retrySnapshots.TryGetValue(key, out snapshot))
            {
                snapshot.RetryInvalidated = true;
                retrySnapshots.Remove(key);
            }
        }
    }
}
