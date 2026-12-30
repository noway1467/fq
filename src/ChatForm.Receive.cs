using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class ChatForm
    {
        private bool CanStartAutomatic(ReceivedFile item)
        {
            if (!item.AutomaticPending || item.Cancellation != null) return false;
            if (item.Origin == ReceiveCoordinator.Source.Manual) return true;
            if (item.AutoRetry && !network.Settings.AutoRetryTransfers) return false;
            if (item.Origin == ReceiveCoordinator.Source.AutoReceive && !network.Settings.AutoReceiveFiles) return false;
            return peer.Online && network.Security != null
                && network.Security.IsTrusted(peer.DeviceId, peer.Fingerprint);
        }
        public bool HasAutomaticFile { get { return receivedFiles.Values.Any(CanStartAutomatic); } }
        internal bool HasQueuedFile
        {
            get { return receivedFiles.Values.Any(item => item.AutomaticPending
                && item.Cancellation == null && item.Status == "排队中"); }
        }
        internal bool ReceiveScheduled(long packet, int fileId)
        {
            ReceivedFile item = FindReceived(packet, fileId);
            return item != null && (item.AutomaticPending || item.Cancellation != null);
        }
        internal long ManualReceiveOrder
        {
            get { return receivedFiles.Values.Where(item => CanStartAutomatic(item)
                && item.Origin == ReceiveCoordinator.Source.Manual)
                .Select(item => item.QueueOrder).DefaultIfEmpty(Int64.MaxValue).Min(); }
        }
        internal void RefreshReceiveEligibility()
        {
            if (network.Settings.AutoRetryTransfers) return;
            foreach (ReceivedFile item in receivedFiles.Values)
            {
                if (item.AutomaticPending && item.AutoRetry && item.Cancellation == null)
                {
                    StopWaitingReceive(item);
                }
            }
        }
        private void StopWaitingReceive(ReceivedFile item)
        {
            item.AutomaticPending = false;
            if (item.Origin == ReceiveCoordinator.Source.AutoReceive)
                QueueState(item, "待接收 · 点击接收", ReceiveRetry.Invitation);
            else
                QueueState(item, "连接已断开", ReceiveRetry.Interrupted);
        }
        public Task ReceiveNextAutomaticAsync()
        {
            ReceivedFile next = receivedFiles.Values.Where(CanStartAutomatic)
                .OrderBy(item => item.Origin == ReceiveCoordinator.Source.Manual ? 0 : 1)
                .ThenBy(item => item.QueueOrder).First();
            return ReceiveAsync(next, true);
        }
        private sealed class UiProgress : IProgress<TransferProgress>
        {
            private readonly MainForm host;
            private readonly Action<TransferProgress> callback;
            public UiProgress(MainForm host, Action<TransferProgress> callback)
            {
                this.host = host;
                this.callback = callback;
            }
            public void Report(TransferProgress value) { host.Ui(() => callback(value)); }
        }
        private async Task ReceiveAsync(ReceivedFile selected, bool automatic)
        {
            if (IsDisposed || selected.OfferCanceled || selected.Rejected || selected.CancelRequested
                || main.IncomingOfferCanceled(peer.Id, selected.Packet, selected.File.Id))
            {
                selected.AutomaticPending = false;
                return;
            }
            if (selected.Cancellation != null)
            {
                if (!automatic)
                {
                    selected.AutoRetry = false;
                    selected.Origin = ReceiveCoordinator.Source.Manual;
                    main.Receives.PromoteWaiting(ReceiveCoordinator.Key(peer.Id, selected.Packet, selected.File.Id));
                }
                return;
            }
            if (!main.InvokeRequired && !(SynchronizationContext.Current is WindowsFormsSynchronizationContext))
                SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            if (!automatic)
            {
                selected.AutoRetry = false;
                selected.Origin = ReceiveCoordinator.Source.Manual;
            }
            selected.AutomaticPending = false;
            selected.Status = "排队中";
            network.CancelPendingPause(peer, selected.Packet, selected.File.Id);
            selected.PauseRequested = false;
            selected.NetworkInterrupted = false;
            selected.NetworkEpoch = network.TransportEpoch;
            CancellationTokenSource cancel = new CancellationTokenSource();
            selected.Cancellation = cancel;
            var finished = new TaskCompletionSource<bool>();
            selected.Finished = finished;
            FileState(selected, null, "排队中", policy: ReceiveRetry.Active);
            int epoch = network.TransportEpoch;
            try
            {
                await main.Receives.Enqueue(ReceiveCoordinator.Key(peer.Id, selected.Packet, selected.File.Id), async () =>
                {
                    if (selected.AutoRetry && !network.Settings.AutoRetryTransfers)
                    {
                        selected.Status = "连接已断开";
                        FileState(selected, null, selected.Status, policy: ReceiveRetry.Interrupted);
                        main.TrySave(selected.Record);
                        return;
                    }
                    if (epoch != network.TransportEpoch)
                    {
                        selected.Status = "连接已断开";
                        FileState(selected, null, selected.Status, policy: ReceiveRetry.Interrupted);
                        main.TrySave(selected.Record);
                        return;
                    }
                    await ReceiveStartedAsync(selected, automatic, cancel);
                }, selected.Origin, () => peer.Online && network.Security != null
                    && network.Security.IsTrusted(peer.DeviceId, peer.Fingerprint),
                    () => QueueState(selected, "连接已断开", ReceiveRetry.Interrupted));
            }
            finally
            {
                selected.Cancellation = null;
                selected.Finished = null;
                cancel.Dispose();
                finished.TrySetResult(true);
                main.ScheduleAutoRetry();
            }
        }
        private async Task ReceiveStartedAsync(ReceivedFile selected, bool automatic, CancellationTokenSource cancel)
        {
            if (IsDisposed || cancel.IsCancellationRequested || selected.OfferCanceled || selected.Rejected) return;
            selected.Status = "接收中";
            files.SelectedItem = selected;
            FileState(selected, null, "连接中 · 点击取消", policy: ReceiveRetry.Active);
            QueueReceiveSnapshot(selected);
            try
            {
                string receiveRoot = network.Settings.ReceiveFolder;
                string destination = SendBatch.Destination(receiveRoot, selected.File);
                string part = LanService.PartialPath(peer, selected.Packet, selected.File, destination);
                selected.PartialPaths.Add(part);
                selected.PartialRoots[part] = receiveRoot;
                fileStatus.Text = I18n.T("连接中");
                string saved = await network.ReceiveFileAsync(peer, selected.Packet, selected.File,
                    destination, null, cancel.Token, true, new UiProgress(main, p => {
                    if (!IsDisposed && selected.Cancellation == cancel && !cancel.IsCancellationRequested
                        && !selected.OfferCanceled && !selected.Rejected && !selected.CancelRequested
                        && selected.Status != "已保存")
                    {
                        FileState(selected, p.Percent, p.Stage ?? "接收中 · 点击取消", null, p.BytesPerSecond, ReceiveRetry.Active);
                        selected.Status = p.Percent + "% · " + (p.Stage ?? (p.BytesPerSecond > 0
                            ? Theme.SizeText((long)p.BytesPerSecond) + "/s" : "接收中"));
                        fileStatus.Text = I18n.Dynamic(selected.Status);
                        files.Invalidate();
                    }
                }), () => (selected.PauseRequested || selected.ShutdownRequested || selected.NetworkInterrupted
                    || selected.NetworkEpoch != network.TransportEpoch || selected.CancelRequested)
                    && !selected.OfferCanceled && !selected.Rejected, selected.AutoRetry);
                if (IsDisposed) return;
                selected.Status = "已保存";
                network.CancelPendingPause(peer, selected.Packet, selected.File.Id);
                selected.Record.LocalFiles = selected.Record.GetLocalFiles().Concat(new[] { saved })
                    .Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
                FileState(selected, 100, "已保存", saved);
                selected.Record.State = ChatRecord.ReceivedBatchStatus(selected.Record.Transfers);
                // 完成状态与本地附件回写原邀请，不另造一条聊天消息或重复媒体卡片。
                main.TrySave(selected.Record);
                history.Delivery(selected.Record);
                files.SelectedIndex = -1;
                RemoveReceived(selected);
                if (files.Items.Count > 0) files.SelectedIndex = 0;
                fileStatus.Text = I18n.T("已保存");
                main.FileReceiveStatus("文件已保存：" + Path.GetFileName(saved));
            }
            catch (OfferRevokedException) { if (!IsDisposed) OfferCanceled(selected.Packet, selected.File.Id); }
            catch (OperationCanceledException)
            {
                // 主动取消由等待句柄释放的调用方统一提交，避免先发布一次可重试状态。
                if (!IsDisposed && !selected.OfferCanceled && !selected.Rejected && !selected.CancelRequested)
                {
                    bool keep = selected.PauseRequested || selected.ShutdownRequested || selected.NetworkInterrupted
                        || selected.NetworkEpoch != network.TransportEpoch;
                    selected.Status = selected.PauseRequested ? "已暂停" : keep ? "连接已断开" : "已取消 · 点击重试";
                    fileStatus.Text = I18n.Dynamic(keep ? selected.Status + "，保留断点" : "已取消，可重新接收");
                    FileState(selected, keep ? (int?)null : 0, selected.Status,
                        policy: keep && !selected.PauseRequested ? ReceiveRetry.Interrupted : ReceiveRetry.Stopped);
                    main.TrySave(selected.Record);
                }
            }
            catch (Exception error)
            {
                if (!IsDisposed && !selected.OfferCanceled && !selected.Rejected && !selected.CancelRequested)
                {
                    if (selected.NetworkInterrupted || selected.NetworkEpoch != network.TransportEpoch)
                    {
                        selected.Status = selected.PauseRequested ? "已暂停" : "连接已断开";
                        FileState(selected, null, selected.Status,
                            policy: selected.PauseRequested ? ReceiveRetry.Stopped : ReceiveRetry.Interrupted);
                        main.TrySave(selected.Record);
                        return;
                    }
                    Exception cause = error.GetBaseException();
                    string feedback = main.RecordAndFormatFailure(cause);
                    if (cause is SecureIdentity.TrustException || cause is UnauthorizedAccessException)
                    {
                        selected.Status = cause is SecureIdentity.TrustException
                            ? "设备身份核对未通过" : "保存目录不可访问，请检查权限";
                        fileStatus.Text = I18n.Dynamic(selected.Status);
                        FileTransferState blocked = selected.Record.Transfers.FirstOrDefault(f => f.Id == selected.File.Id);
                        if (blocked != null) blocked.Error = cause.Message;
                        FileState(selected, null, selected.Status);
                        main.TrySave(selected.Record);
                        main.FileReceiveStatus(selected.Status + "：" + selected.File.Name);
                        if (!automatic) Error("接收未完成", feedback);
                        return;
                    }
                    selected.Status = "失败，可续传";
                    fileStatus.Text = I18n.T("重试时继续已有断点");
                    FileTransferState failed = selected.Record.Transfers.FirstOrDefault(f => f.Id == selected.File.Id);
                    if (failed != null) failed.Error = cause.Message;
                    FileState(selected, null, "接收失败 · 点击续传", policy: ReceiveRetry.Interrupted);
                    main.TrySave(selected.Record);
                    // 更新卡片期间可能派发取消回调，旧失败提示不能覆盖已生效的取消状态。
                    if (selected.OfferCanceled) return;
                    main.FileReceiveStatus("接收失败：" + selected.File.Name + " — " + feedback.Replace("\n", " · "));
                    // 后台自动接收失败不能弹窗抢焦点，也不能无限重试同一个失败任务。
                    bool recoverable = network.Settings.AutoRetryTransfers &&
                        (cause is System.Net.Sockets.SocketException || cause is LanService.TransportUnavailableException ||
                            cause is EndOfStreamException) && network.Security.IsTrusted(peer.DeviceId, peer.Fingerprint);
                    if (!automatic && !recoverable) Error("接收失败", feedback);
                }
            }
            finally
            {
                if (selected.OfferCanceled)
                {
                    // 下载释放独占句柄后清理断点，保留首次取消显示的结果。
                    try { DeletePartials(selected); }
                    catch (Exception e) { main.FileReceiveStatus("对方已取消发送；断点清理未完成：" + e.Message); }
                }
            }
        }
        internal void PauseTask(ChatRecord record, int fileId)
        {
            if (record.Outgoing || record.PeerId != peer.Id) return;
            ReceivedFile item = FindReceived(record.Packet, fileId);
            record = main.CurrentTransferRecord(item != null ? item.Record : record);
            if (item != null) item.Record = record;
            var state = (record.Transfers ?? new FileTransferState[0]).FirstOrDefault(file => file.Id == fileId);
            if (state == null || !String.IsNullOrEmpty(state.LocalPath) || FileTransferState.TaskEnded(state.Status)
                || item != null && (item.Rejected || item.CancelRequested || item.OfferCanceled)) return;
            if (item == null)
            {
                item = new ReceivedFile { Packet = record.Packet, Record = record, File = new Attachment {
                    Id = state.Id, Name = state.Name, Size = state.Size, Modified = state.Modified,
                    Sha256 = state.Sha256, RelativePath = state.RelativePath
                } };
                AddReceived(item);
            }
            item.AutomaticPending = false;
            bool active = TaskReceiving(item.Packet, item.File.Id);
            if (item.Cancellation != null)
            {
                item.PauseRequested = true;
                item.Cancellation.Cancel();
                main.Receives.CancelWaiting(ReceiveCoordinator.Key(peer.Id, item.Packet, item.File.Id));
            }
            if (!active)
            {
                item.Status = "已暂停";
                FileState(item, null, "已暂停");
                main.TrySave(item.Record);
            }
            network.NotifyReceivePaused(peer, record.Packet, fileId);
        }

        private async void CancelReceiveFromCard(ChatRecord record, int fileId)
        {
            ReceivedFile item = FindReceived(record.Packet, fileId);
            if (item == null) return;
            bool queued = item.AutomaticPending && item.Status == "排队中";
            if (!queued && item.Cancellation == null) return;
            try
            {
                await CancelReceiveTask(record, fileId);
            }
            catch (Exception error)
            {
                if (IsDisposed) main.FileReceiveStatus("接收文件未完成：" + error.Message);
                else Error("接收文件未完成", error.Message);
            }
        }

        private void FinishReceiveCancellation(ReceivedFile item)
        {
            // 等待下载退出期间可能已经保存成功，按当前附件复核，不能覆盖正式文件。
            FileTransferState file = item.Record.Transfers.FirstOrDefault(f => f.Id == item.File.Id);
            if (file == null || !String.IsNullOrEmpty(file.LocalPath) || IncomingBatchState.Ended(file.Status)) return;
            string status = file.SavedBefore ? IncomingBatchState.Deleted : "已取消 · 点击重试";
            ChatRecord snapshot = item.Record.Snapshot();
            FileTransferState canceled = snapshot.Transfers.First(f => f.Id == item.File.Id);
            canceled.SetReceiveStatus(status, ReceiveRetry.Stopped);
            canceled.Percent = 0;
            canceled.Error = null;
            canceled.MarkCurrent();
            try { main.CommitRecord(snapshot); }
            catch (Exception)
            {
                // 写盘失败时下载线程已停，保留断点和手动操作入口。
                if (FileTransferState.ActiveStage(file.Status))
                {
                    item.Status = "已暂停";
                    FileState(item, null, item.Status);
                }
                throw;
            }
            file.Error = null;
            item.Status = status;
            if (file.SavedBefore) RemoveReceived(item);
            FileState(item, 0, status);
            fileStatus.Text = I18n.T(file.SavedBefore ? status : "已取消，可重新接收");
            DeletePartials(item);
            main.FileReceiveStatus("已取消接收并清理断点。");
        }
        private void DeletePartials(ReceivedFile item)
        {
            foreach (string root in item.PartialRoots.Values.Concat(new[] {network.Settings.ReceiveFolder})
                .Distinct(StringComparer.OrdinalIgnoreCase))
                LanService.DiscardPartial(peer, item.Packet, item.File, root,
                    item.PartialPaths.Where(part => item.PartialRoots.ContainsKey(part)
                        && String.Equals(root, item.PartialRoots[part], StringComparison.OrdinalIgnoreCase)));
        }
        internal async Task RejectTransfer(ChatRecord record, int? fileId = null)
        {
            if (record.Outgoing || record.PeerId != peer.Id) return;
            var pending = receivedFiles.Values.Where(item => item.Packet == record.Packet
                && (!fileId.HasValue || item.File.Id == fileId.Value)).ToArray();
            record = main.CurrentTransferRecord(pending.Select(item => item.Record).FirstOrDefault() ?? record);
            var refused = new HashSet<int>((record.Transfers ?? new FileTransferState[0])
                .Where(file => (!fileId.HasValue || file.Id == fileId.Value) && file.Status != IncomingBatchState.Refused)
                .Select(file => file.Id));
            if (!store.CommitIncomingRejection(record, fileId, peer)) return;
            network.CancelPendingPause(peer, record.Packet, fileId);
            EnsureChatContext();
            var finished = new List<Task>();
            foreach (ReceivedFile item in pending)
            {
                item.Record = record;
                item.AutomaticPending = false;
                item.Rejected = true;
                if (item.Cancellation == null) continue;
                finished.Add(item.Finished.Task);
                item.PauseRequested = false;
                item.Cancellation.Cancel();
                main.Receives.CancelWaiting(ReceiveCoordinator.Key(peer.Id, item.Packet, item.File.Id));
            }
            main.TrackTransfer(record);
            history.Delivery(record);
            await Task.WhenAll(finished);
            // 正式文件可能已经改名落盘，下载的 UI 回调此时才把同一行推进到「已保存」。
            refused.IntersectWith(record.Transfers.Where(file => file.Status == IncomingBatchState.Refused)
                .Select(file => file.Id));
            bool whole = refused.Count > 0 && !fileId.HasValue && record.Transfers.All(file => refused.Contains(file.Id));
            string status = fileId.HasValue || whole ? IncomingBatchState.Refused
                : ChatRecord.ReceivedBatchStatus(record.Transfers);
            string notice = fileId.HasValue ? "已拒绝此文件，同批其他文件保留。" : whole ? "已拒绝这批尚未保存的附件。" : status;
            main.ReplayPendingRejections();
            // 先清理实际接收线程记录的全部目录，再补清没有加载进聊天列表的历史附件。
            Exception cleanupError = null;
            foreach (ReceivedFile item in pending)
            {
                try { DeletePartials(item); }
                catch (IOException error) { cleanupError = cleanupError ?? error; }
                catch (UnauthorizedAccessException error) { cleanupError = cleanupError ?? error; }
                if (!IsDisposed && FindReceived(item.Packet, item.File.Id) == item) RemoveReceived(item);
            }
            try { main.DeleteIncomingPartials(peer, record, fileId); }
            catch (IOException error) { cleanupError = cleanupError ?? error; }
            catch (UnauthorizedAccessException error) { cleanupError = cleanupError ?? error; }
            if (cleanupError != null) throw new IOException("已本地拒收；断点清理未完成：" + cleanupError.Message, cleanupError);
            if (IsDisposed) return;
            if (files.Items.Count > 0 && files.SelectedIndex < 0) files.SelectedIndex = 0;
            if (refused.Count == 0) return;
            fileStatus.Text = I18n.Dynamic(status);
            main.FileReceiveStatus(notice);
        }
        internal void OfferCanceled(long packet, int? fileId = null)
        {
            network.CancelPendingPause(peer, packet, fileId);
            List<ReceivedFile> pending = files.Items.Cast<ReceivedFile>()
                .Where(f => f.Packet == packet && (!fileId.HasValue || f.File.Id == fileId.Value)).ToList();
            bool active = pending.Any(item => TaskReceiving(item.Packet, item.File.Id));
            ChatRecord record = pending.Select(f => f.Record).FirstOrDefault()
                ?? store.IncomingAttachments(peer.Id, packet).FirstOrDefault();
            if (record == null) return;
            string cleanupFailure = null;
            foreach (ReceivedFile item in pending)
            {
                item.OfferCanceled = true;
                item.AutomaticPending = false;
                item.Status = "对方已取消发送";
                if (item.Cancellation != null)
                {
                    item.Cancellation.Cancel();
                    main.Receives.CancelWaiting(ReceiveCoordinator.Key(peer.Id, item.Packet, item.File.Id));
                }
                if (!TaskReceiving(item.Packet, item.File.Id))
                    try { DeletePartials(item); }
                    catch (IOException e) { cleanupFailure = e.Message; }
                    catch (UnauthorizedAccessException e) { cleanupFailure = e.Message; }
                RemoveReceived(item);
            }
            string notice = main.CancelIncomingOffer(peer, record, !active, fileId, cleanupFailure);
            history.Delivery(record);
            fileStatus.Text = I18n.Dynamic(notice);
        }
        internal void NetworkInterrupted()
        {
            foreach (ReceivedFile item in receivedFiles.Values.ToArray())
            {
                if (item.OfferCanceled || item.Rejected || item.CancelRequested || item.PauseRequested
                    || !item.AutomaticPending && item.Cancellation == null) continue;
                if (item.Cancellation == null)
                {
                    StopWaitingReceive(item);
                    continue;
                }
                item.NetworkInterrupted = true;
                item.AutomaticPending = false;
                QueueState(item, "连接已断开", ReceiveRetry.Interrupted);
                item.Cancellation.Cancel();
                main.Receives.CancelWaiting(ReceiveCoordinator.Key(peer.Id, item.Packet, item.File.Id));
            }
        }
        internal void PrepareForShutdown()
        {
            foreach (ReceivedFile item in files.Items.Cast<ReceivedFile>()) item.ShutdownRequested = true;
            foreach (ChatRecord record in queuedChanges.Values) main.TrySave(record);
            queuedChanges.Clear();
        }
        private void CancelAllReceives()
        {
            PrepareForShutdown();
            foreach (ReceivedFile item in files.Items.Cast<ReceivedFile>().ToArray())
                if (item.Cancellation != null)
                {
                    item.Cancellation.Cancel();
                    main.Receives.CancelWaiting(ReceiveCoordinator.Key(peer.Id, item.Packet, item.File.Id));
                }
        }
        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            if (e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                main.CloseChat(this);
                return;
            }
            CancelAllReceives();
            base.OnFormClosing(e);
        }
        private void FileState(ReceivedFile item, int? percent, string status, string path = null,
            double bytesPerSecond = 0, ReceiveRetry policy = ReceiveRetry.Stopped)
        {
            FileTransferState state = item.Record.Transfers == null ? null
                : item.Record.Transfers.FirstOrDefault(f => f.Id == item.File.Id);
            if (state == null) return;
            if (!String.IsNullOrEmpty(state.LocalPath) && status != "已保存") return;
            // 传输失败/进度可能晚于取消通知派发；终态只能被真实保存完成推进。
            if (!IncomingBatchState.CanTransitionTransfer(false, state.Status, status)) return;
            int nextPercent = percent.HasValue ? percent.Value : state.Percent;
            string nextPath = path != null ? path : state.LocalPath;
            bool terminal = IncomingBatchState.Ended(status) || status == "已保存";
            bool sameSample = !terminal &&
                state.Percent == nextPercent &&
                state.Status == status &&
                state.RetryPolicy == policy &&
                state.ProgressStage(status) == status &&
                String.Equals(state.LocalPath, nextPath, StringComparison.OrdinalIgnoreCase) &&
                ((state.BytesPerSecond <= 0 && bytesPerSecond <= 0) ||
                    (state.BytesPerSecond > 0 && bytesPerSecond > 0 &&
                        Theme.SizeText((long)state.BytesPerSecond) == Theme.SizeText((long)bytesPerSecond)));
            if (sameSample)
            {
                state.MarkCurrent();
                main.WatchTransferRate(item.Record, state);
                return;
            }
            if (state.Status != status || path != null) main.InvalidateLocalFileCheck(state.LocalPath);
            if (percent.HasValue) state.Percent = percent.Value;
            state.SetReceiveStatus(status, policy);
            state.BytesPerSecond = bytesPerSecond;
            if (path != null) state.LocalPath = path;
            if (path != null)
            {
                main.InvalidateLocalFileCheck(path);
                if (status == "已保存") main.SetLocalFileMissing(path, false);
            }
            state.MarkCurrent();
            if (status == "已保存" || FileTransferState.Connecting(status)) state.Error = null;
            main.TrackTransfer(item.Record);
            main.WatchTransferRate(item.Record, state);
            history.Delivery(item.Record);
        }
    }
}
