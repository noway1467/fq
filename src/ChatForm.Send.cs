using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading.Tasks;
using System.Threading;

namespace FeiqLight
{
    public sealed partial class ChatForm
    {
        private sealed class QueuedSend
        {
            internal Peer Target;
            internal int Epoch, Submitted, Total;
            internal bool WasTrusted, FromEditor, WorkFinished, Abandoned, DetachedDraft;
            internal bool Waiting;
            internal int Attempts;
            internal string AttemptToken;
            internal DateTime NextAttempt;
            internal string Text, Title, BadgeName, FailureLabel;
            internal string PreparationStatus;
            internal string DraftId;
            internal string[] Paths;
            internal string[] FileDetails;
            internal List<SendBatch.Item> Expanded;
            internal bool AwaitingContinue;
            internal string[] OrphanedPaste;
            internal ChatRecord Retry;
            internal ChatRecord RetrySource;
            internal ChatRecord Reply;
            internal readonly CancellationTokenSource Cancellation = new CancellationTokenSource();
        }
        private const int MaxQueuedSends = 100;
        private readonly Queue<QueuedSend> sendQueue = new Queue<QueuedSend>();
        private QueuedSend activeSend;
        private readonly List<string> sendErrors = new List<string>();
        private readonly List<QueuedSend> failedPreparations=new List<QueuedSend>();
        private QueuedSend editorPreparationDraft;
        private bool textSending;
        private int failedSendCount;
        internal bool HasPreparingSends { get { return sendQueue.Count != 0; } }

        private void SendMessage()
        {
            if (textSending || editor.IsComposing || String.IsNullOrWhiteSpace(editor.Text) && attachments.Count == 0) return;
            if (attachments.Count == 0 && !MessageText.AsFile(editor.Text))
            {
                SendText(editor.Text, true);
                return;
            }
            EnqueueSend(editor.Text, attachments.ToArray(), true, null);
        }
        private async void SendText(string text, bool fromEditor)
        {
            var target = new Peer { ConversationId = peer.Id, DeviceId = peer.DeviceId, Fingerprint = peer.Fingerprint,
                Login = peer.Login, Nickname = peer.DisplayName, Endpoint = peer.Endpoint };
            ChatRecord reply = fromEditor ? replyTarget : null;
            long revision = editorRevision;
            if (fromEditor)
            {
                textSending = true;
                sendButton.Enabled = false;
            }
            try
            {
                int epoch = network.TransportEpoch;
                bool trusted = network.Security != null && network.Security.IsTrusted(target.DeviceId, target.Fingerprint);
                ChatRecord record;
                if (network.CanQueueText(target)) record = network.CreateWaitingText(target, text, reply);
                else
                {
                    if (trusted && !network.RefreshSendTarget(target, epoch)) throw new IOException("联系人离线，请等待对方上线。");
                    record = await Task.Run(() => network.SendContent(target, text, new string[0], store.Root,
                        null, epoch, trusted, CancellationToken.None, null, reply));
                }
                if (main.IsDisposed) return;
                main.Sent(target, record);
                if (IsDisposed) return;
                Append(record);
                history.ScrollToLatest();
                // 改动后恢复同文也是新草稿，旧发送只能清理自己提交时的编辑版本。
                if (fromEditor && editorRevision == revision && editor.Text == text &&
                    replyTarget == reply && !editor.IsComposing)
                {
                    editor.Clear();
                    SetReply(null);
                    SaveDraft();
                }
            }
            catch (Exception error)
            {
                if (!IsDisposed)
                {
                    string feedback = main.RecordAndFormatFailure(error);
                    main.FileReceiveStatus((fromEditor ? "文字未发送，草稿保留：" : "转发未完成：")
                        + feedback.Replace("\n", " · "));
                }
            }
            finally
            {
                if (fromEditor)
                {
                    textSending = false;
                    if (!IsDisposed) sendButton.Enabled = true;
                }
            }
        }
        internal bool ForwardContent(string text, string[] paths)
        {
            if (paths.Length != 0 || MessageText.AsFile(text)) return EnqueueSend(text, paths, false, null);
            SendText(text, false);
            return true;
        }
        private async void CancelSendMessage(ChatRecord record)
        {
            if (record == null || !record.Outgoing || !CanCancelSend(record)) return;
            string detail = record.HasAttachments
                ? "将停止发送并撤销对方尚未接收的文件邀请；本机原文件会保留。"
                : "将停止继续发送这条尚未确认送达的消息。";
            using (var confirm = new ConfirmDialog("取消发送？", detail, "取消发送", true))
                if (confirm.ShowDialog(main) != System.Windows.Forms.DialogResult.OK) return;
            EnsureChatContext();
            main.FileReceiveStatus("正在取消发送…");
            try
            {
                bool canceled = record.TextRecipient != null ? main.StopText(record, "已取消发送") :
                    await Task.Run(() => network.CancelOutgoing(peer.Id, record.Packet, record.State, true));
                if (!main.IsDisposed && !main.Disposing)
                    main.FileReceiveStatus(canceled ? "已取消发送。" : "此消息已发送完成或已结束，无需取消。");
            }
            catch (Exception error) { Error("取消发送失败", error.Message); }
        }
        internal void RetryRecord(ChatRecord previous) { RetryMessage(previous); }
        internal void CancelRetrySend(long packet)
        {
            foreach (QueuedSend entry in sendQueue.Where(item => item.Retry != null && item.Retry.Packet == packet).ToArray())
            {
                CancelPreparingSend(entry);
            }
        }
        private void RetryMessage(ChatRecord previous)
        {
            if (!previous.CanRetryManually) return;
            if (!previous.HasAttachments)
            {
                try
                {
                    if (!main.RetryText(peer, previous, false)) main.FileReceiveStatus("消息状态或目标设备已变化，请查看当前记录。");
                }
                catch (Exception error) { main.FileReceiveStatus("文字重发未完成：" + error.GetBaseException().Message); }
                return;
            }
            if (sendQueue.Any(item => item.Retry != null && item.Retry.Packet == previous.Packet)) return;
            string[] retryPaths = previous.Transfers != null && previous.Transfers.Length > 0
                ? previous.Transfers.Select(file => file.LocalPath ?? "").ToArray()
                : previous.GetLocalFiles();
            EnqueueSend("", retryPaths, false, previous);
        }
        private bool CanCancelSend(ChatRecord record)
        {
            return record.WaitingForTextDelivery || network.CanCancelOutgoing(peer.Id, record.Packet);
        }
        private static string RetryFailureLabel(ChatRecord record, int[] changedFileIds = null)
        {
            if (record == null) return "消息";
            string[] names = null;
            if (record.Transfers != null && record.Transfers.Length > 0)
            {
                if (changedFileIds != null && changedFileIds.Length > 0)
                {
                    var changed = new HashSet<int>(changedFileIds);
                    names = record.Transfers.Where(file => changed.Contains(file.Id))
                        .Select(file => file.Name).Where(n => !String.IsNullOrEmpty(n)).ToArray();
                }
                if (names == null || names.Length == 0)
                    names = record.Transfers.Select(file => file.Name).Where(n => !String.IsNullOrEmpty(n)).ToArray();
            }
            if ((names == null || names.Length == 0) && record.AttachmentNames != null && record.AttachmentNames.Length > 0)
                names = record.AttachmentNames.Where(n => !String.IsNullOrEmpty(n)).ToArray();
            if (names == null || names.Length == 0)
                names = record.GetLocalFiles().Select(Path.GetFileName).Where(n => !String.IsNullOrEmpty(n)).ToArray();
            if (names.Length == 0) return "消息";
            return names.Length == 1 ? names[0] : I18n.Tf("{0} 等 {1} 个文件", names[0], names.Length);
        }
        private static void SetPreparationTitle(QueuedSend request)
        {
            string[] paths = request.Paths;
            string name;
            if (paths.Length == 0) name = MessageText.AsFile(request.Text) ? "长文本.txt" : "转发消息";
            else
            {
                name = Path.GetFileName(paths[0].TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar));
                if (String.IsNullOrEmpty(name)) name = paths[0];
            }
            request.BadgeName = name;
            request.Title = paths.Length > 1 ? name + " 等 " + paths.Length + " 项" : name;
            request.FailureLabel = request.RetrySource != null ? RetryFailureLabel(request.RetrySource) : request.Title;
        }

        private bool EnqueueSend(string text, string[] paths, bool fromEditor, ChatRecord retry, QueuedSend draft = null)
        {
            string rejection = null;
            if (draft == null && sendQueue.Count + failedPreparations.Count >= MaxQueuedSends)
                rejection = "此会话的发送准备和草稿已达 " + MaxQueuedSends + " 批，请先处理已有批次。";
            else if (paths.Length > network.Settings.BatchFileLimit)
                rejection = "单批最多选择 " + network.Settings.BatchFileLimit + " 项，请分批选择。";
            else if (sendQueue.Sum(entry => entry.Paths.Length) + (long)paths.Length > network.Settings.PendingFileLimit)
                rejection = "本地准备队列将超过待处理上限 " + network.Settings.PendingFileLimit + " 项，请稍后再发送。";
            if (rejection != null)
            {
                Error("未加入发送队列", rejection);
                return false;
            }
            bool start = !HasPreparingSends;
            bool longText = MessageText.AsFile(text);
            var target = new Peer
            {
                ConversationId = peer.Id, DeviceId = peer.DeviceId, Fingerprint = peer.Fingerprint,
                Login = peer.Login, Nickname = peer.DisplayName, Endpoint = peer.Endpoint
            };
            var request = new QueuedSend
            {
                Target = target, Epoch = network.TransportEpoch,
                WasTrusted = network.Security != null && network.Security.IsTrusted(target.DeviceId, target.Fingerprint),
                Text = text, Paths = paths, FromEditor = fromEditor, DetachedDraft = draft != null,
                Retry = retry == null ? null : main.BeginRetry(retry), RetrySource = retry,
                Reply = fromEditor ? replyTarget : draft == null ? null : draft.Reply
            };
            SetPreparationTitle(request);
            // 重发卡片交接原草稿，避免生成第二份副本后旧文件删除失败，重启又出现相同批次。
            if (draft != null && draft.DraftId != null) request.DraftId = draft.DraftId;
            else if (retry == null && (paths.Length > 0 || longText))
            {
                request.DraftId = Guid.NewGuid().ToString("N");
                try
                {
                    SavePreparationDraft(request, 0);
                }
                catch (Exception error)
                {
                    request.Cancellation.Dispose();
                    Error("附件草稿未保存", error.Message);
                    return false;
                }
            }
            if (request.DraftId != null) request.DetachedDraft = true;
            if (draft != null) failedPreparations.Remove(draft);
            sendQueue.Enqueue(request);
            LoadPreparationDetails(request);
            if (fromEditor && (paths.Length > 0 || longText))
            {
                request.DetachedDraft = true;
                editor.Clear();
                attachments.Clear();
                SaveDraft();
                UpdateQueued();
                SetReply(null);
            }
            if (retry != null || start && paths.Length == 0 && !longText) request.Title = null;
            if (showingArchive && request.Title != null) LoadLatest();
            UpdatePreparations(true);
            StartNextSend();
            return true;
        }
        private void SavePreparationDraft(QueuedSend request, long packet)
        {
            store.SavePreparationDraft(peer.Id, request.DraftId, new ChatRecord
            {
                PeerId = peer.Id, Packet = packet, Text = request.Text, LocalFiles = request.Paths,
                ReplyPacket = request.Reply == null ? 0 : request.Reply.Packet,
                ReplyOutgoing = request.Reply != null && request.Reply.Outgoing,
                ReplySender = request.Reply == null ? null : request.Reply.Sender,
                ReplyPreview = request.Reply == null ? null : request.Reply.ReplySummary()
            });
        }
        private void UpdatePreparations(bool reveal)
        {
            sendHint.Text = I18n.T("Enter 发送");
            var rows = new List<BubbleHistory.Preparation>();
            if (showingArchive)
            {
                history.SetPreparations(rows.ToArray(), reveal);
                return;
            }
            foreach (QueuedSend entry in sendQueue)
            {
                if (entry.Title == null) continue;
                string status = "本地准备中 · 尚未发送";
                if (entry != activeSend) status = "已排队 · 尚未发送";
                else if (entry.Submitted > 0) status = "已提交 " + entry.Submitted + " / " + entry.Total + " 个文件，继续准备";
                if ((entry.Waiting || entry == activeSend) && entry.PreparationStatus != null) status = entry.PreparationStatus;
                var row = new BubbleHistory.Preparation
                {
                    Name = entry.BadgeName, Title = entry.Title, Status = status,
                    Paths = entry.Paths, Details = entry.FileDetails, Body = entry.Text
                };
                if (entry.AwaitingContinue)
                {
                    row.Status = "已提交 " + entry.Submitted + " / " + entry.Total;
                    row.ActionText = "继续剩余";
                    row.Submit = () => ContinueRemaining(entry);
                    row.CancelText = "取消剩余";
                    row.Cancel = () => DiscardPreparation(entry);
                }
                else row.Cancel = () => CancelPreparingSend(entry);
                rows.Add(row);
            }
            foreach (QueuedSend failed in failedPreparations)
            {
                rows.Add(new BubbleHistory.Preparation
                {
                    Name = failed.BadgeName, Title = failed.Title ?? failed.BadgeName,
                    Paths = failed.Paths, Details = failed.FileDetails, Body = failed.Text,
                    Status = failed.PreparationStatus ?? "未发送 · 草稿已保留",
                    ActionText = "重发此批", CancelText = "丢弃草稿",
                    Submit = () => RetryPreparation(failed), Cancel = () => DiscardPreparation(failed)
                });
            }
            history.SetPreparations(rows.ToArray(), reveal);
        }

        private void RetryPreparation(QueuedSend draft)
        {
            if (!CanRetryDraft(draft)) return;
            using (var confirm = new ConfirmDialog("重新发送给“" + peer.DisplayName + "”？",
                PreparationSummary(draft), "重新发送", false))
            {
                if (confirm.ShowDialog(main) != System.Windows.Forms.DialogResult.OK) return;
            }
            if (!CanRetryDraft(draft)) return;
            EnqueueSend(draft.Text, draft.Paths, false, null, draft);
        }

        private bool CanRetryDraft(QueuedSend draft)
        {
            return !IsDisposed && !Disposing && main.ActiveChat == this && !showingArchive && failedPreparations.Contains(draft);
        }

        private static string PreparationSummary(QueuedSend request)
        {
            string summary = request.Paths.Length == 0 ? request.BadgeName
                : "共 " + request.Paths.Length + " 项\n" + String.Join("\n", request.Paths.Take(8));
            if (request.Paths.Length > 8) summary += "\n另有 " + (request.Paths.Length - 8) + " 项，将处理整批。";
            if (!String.IsNullOrWhiteSpace(request.Text)) summary += "\n" + Protocol.Prefix(request.Text, 160);
            return summary;
        }

        private async void LoadPreparationDetails(QueuedSend request)
        {
            if (request.Paths.Length == 0) return;
            EnsureChatContext();
            string[] details = await Task.Run(() => request.Paths.Take(BubbleHistory.PreviewLimit).Select(path =>
            {
                try
                {
                    if (Directory.Exists(path)) return "文件夹";
                    return Theme.SizeText(new FileInfo(path).Length);
                }
                catch (IOException) { return "原文件不可用"; }
                catch (UnauthorizedAccessException) { return "读取权限不足"; }
                catch (ArgumentException) { return "文件路径无效"; }
                catch (NotSupportedException) { return "文件路径无效"; }
            }).ToArray());
            if (IsDisposed || Disposing || !(sendQueue.Contains(request) || failedPreparations.Contains(request))) return;
            request.FileDetails = details;
            UpdatePreparations(false);
        }

        private void DiscardPreparation(QueuedSend request)
        {
            if (main.ActiveChat != this || showingArchive) return;
            bool partial = request.AwaitingContinue;
            if (partial ? !sendQueue.Contains(request) : !failedPreparations.Contains(request)) return;
            string action = partial ? "取消剩余" : "丢弃草稿";
            string detail = partial
                ? "将停止发送剩余的 " + (request.Total - request.Submitted) + " 个文件。已提交的邀请和原文件保留。\n\n"
                    + request.Title
                : "共 " + Math.Max(1, request.Paths.Length) + " 项";
            using (var confirm = new ConfirmDialog(action + "？", detail, action, true))
            {
                if (confirm.ShowDialog(main) != System.Windows.Forms.DialogResult.OK) return;
            }
            if (IsDisposed || Disposing || main.ActiveChat != this || showingArchive) return;
            if (partial)
            {
                if (!request.AwaitingContinue || !sendQueue.Contains(request)) return;
                CancelPreparingSend(request);
                // 首批消息号已写入正式历史，草稿副本清理失败不能阻止取消剩余文件。
                RemovePreparationDraft(request);
                return;
            }
            if (!failedPreparations.Contains(request) || !RemovePreparationDraft(request)) return;
            failedPreparations.Remove(request);
            ClearPastedImages(true);
            UpdatePreparations(false);
            main.FileReceiveStatus("已丢弃未发送的草稿。");
        }
        private void CancelPreparingSend(QueuedSend request)
        {
            if (!sendQueue.Contains(request) || request.Cancellation.IsCancellationRequested) return;
            request.Cancellation.Cancel();
            if(request.Retry!=null){request.Retry.RetryInvalidated=true;main.EndRetry(request.Retry);}
            request.Title = null;
            if (request != activeSend)
            {
                RemoveQueuedSend(request);
                if (request.Submitted == 0) RestorePreparedDraft(request);
                request.Cancellation.Dispose();
            }
            UpdatePreparations(false);
            main.FileReceiveStatus(request.Submitted > 0 ? "已取消继续准备，已提交的文件邀请保留。" : "已取消发送准备，原文件和草稿保留。");
            StartNextSend();
        }
        private void PublishSend(QueuedSend request, ChatRecord record, int submitted, int total)
        {
            if (main.IsDisposed || main.Disposing) return;
            main.Sent(peer, record);
            if (IsDisposed || Disposing) return;
            request.Submitted = submitted; request.Total = total;
            RemovePreparationDraft(request);
            pastedImages.ExceptWith(record.GetLocalFiles());
            if (submitted == total) request.Title = null;
            UpdatePreparations(false);
            Append(record); history.ScrollToLatest();
        }
        private void PrepareSend(QueuedSend request)
        {
            network.CheckSendTarget(request.Epoch, request.Target.DeviceId, request.Target.Fingerprint, request.WasTrusted);
            request.Cancellation.Token.ThrowIfCancellationRequested();
            if (request.WasTrusted && !network.RefreshSendTarget(request.Target, request.Epoch))
                throw new LanService.TransportUnavailableException("联系人离线，请等待对方重新上线。");
            if (CanRecoverPreparation(request))
            {
                network.VerifyPreparationPeer(request.Target, request.Cancellation.Token, true, request.Epoch);
                network.CheckSendTarget(request.Epoch, request.Target.DeviceId, request.Target.Fingerprint, true);
            }
            if (request.Retry != null)
            {
                network.RetryMessage(request.Target, request.Retry, request.Epoch, request.WasTrusted,request.Cancellation.Token,new UiProgress(main,value=>{
                    if(IsDisposed||request!=activeSend||request.Cancellation.IsCancellationRequested)return;
                    request.PreparationStatus=value.Stage+" "+value.Percent+"%";UpdatePreparations(false);
                }));
                return;
            }
            Action<ChatRecord,int,int> published = (record, submitted, total) => main.Invoke((Action)(() => PublishSend(request, record, submitted, total)));
            Action<long> beforeCommit = request.DraftId == null ? (Action<long>)null
                : packet => SavePreparationDraft(request, packet);
            var preparation=new UiProgress(main,value=>{
                if(IsDisposed||request!=activeSend||request.Cancellation.IsCancellationRequested)return;
                request.PreparationStatus=value.Stage+" "+value.Percent+"%"+(value.BytesPerSecond>0?" · "+Theme.SizeText((long)value.BytesPerSecond)+"/s":"");UpdatePreparations(false);
            });
            if (request.Expanded != null || request.Paths.Length > Protocol.MaxAttachmentsPerMessage ||
                MessageText.AsFile(request.Text) && request.Paths.Length >= Protocol.MaxAttachmentsPerMessage ||
                request.Paths.Any(Directory.Exists))
            {
                if (request.Expanded == null)
                    request.Expanded = SendBatch.Expand(request.Paths, network.Settings.BatchFileLimit, request.Cancellation.Token);
                network.SendBatchContent(request.Target, request.Text, request.Paths, store.Root, published, request.Epoch,
                    request.WasTrusted, request.Cancellation.Token, preparation, request.Reply, request.Expanded,
                    request.Submitted, beforeCommit);
            }
            else
                published(network.SendContent(request.Target, request.Text, request.Paths, store.Root, null,
                    request.Epoch, request.WasTrusted, request.Cancellation.Token, preparation, request.Reply, beforeCommit),
                    request.Paths.Length, request.Paths.Length);
        }
        private void StartNextSend()
        {
            if (activeSend != null || !HasPreparingSends) return;
            if (preparationRetryTimer != null) preparationRetryTimer.Stop();
            QueuedSend request = sendQueue.FirstOrDefault(PreparationReady);
            if (request == null)
            {
                UpdatePreparations(false);
                return;
            }
            activeSend = request;
            request.WorkFinished = false;
            if (request.Waiting && !network.Settings.AutoRetryTransfers)
            {
                FinishSend(request, new IOException("自动重试已关闭，配文和附件已保留。"));
                return;
            }
            request.Waiting = false;
            request.Attempts++;
            UpdatePreparations(false);
            sendButton.Enabled = !textSending;
            Task.Run(() => {
                Exception error = null;
                try { PrepareSend(request); }
                catch (Exception failure) { error = failure.GetBaseException(); }
                lock(request){request.WorkFinished=true;if(request.Abandoned){ReleaseAbandonedSend(request);return;}}
                main.Ui(() => FinishSend(request, error));
            });
        }
        private void FinishSend(QueuedSend request, Exception error)
        {
            if (IsDisposed || Disposing) return;
            bool canceled = request.Cancellation.IsCancellationRequested;
            if (!canceled && DeferPreparation(request, error))
            {
                activeSend = null;
                UpdatePreparations(false);
                StartNextSend();
                return;
            }
            if (!canceled && error != null && request.Submitted > 0 && request.Submitted < request.Total &&
                network.Security.IsTrusted(request.Target.DeviceId, request.Target.Fingerprint))
            {
                request.AwaitingContinue = true;
                request.Waiting = false;
                activeSend = null;
                string feedback = main.RecordAndFormatFailure(error);
                main.FileReceiveStatus("剩余文件未发送：" + feedback.Replace("\n", " · "));
                UpdatePreparations(false);
                StartNextSend();
                return;
            }
            if (error == null && !canceled)
            {
                try
                {
                    if (request.Retry != null) { main.MergeRetry(request.RetrySource,request.Retry); history.ScrollToLatest(); }
                    if (request.FromEditor&&!request.DetachedDraft)
                    {
                        if (editor.Text == request.Text) editor.Clear();
                        var sentPaths = new HashSet<string>(request.Paths, StringComparer.OrdinalIgnoreCase);
                        attachments.RemoveAll(sentPaths.Contains); SaveDraft(); UpdateQueued();
                        if(replyTarget==request.Reply)SetReply(null);
                        if (main.ActiveChat == this) editor.Focus();
                    }
                }
                catch (Exception failure) { error = failure.GetBaseException(); }
            }
            if((error!=null||canceled)&&request.Submitted==0)RestorePreparedDraft(request);
            if (error != null && !canceled)
            {
                var sourceChanged = error as LanService.SourceChangedException;
                if (request.Retry != null && sourceChanged != null)
                {
                    main.MarkRetrySourceChanged(request.RetrySource, request.Retry, sourceChanged.FileIds);
                }
                string feedback = main.RecordAndFormatFailure(error);
                string label = request.RetrySource != null && sourceChanged != null
                    ? RetryFailureLabel(request.RetrySource, sourceChanged.FileIds)
                    : (request.FailureLabel ?? request.Title ?? "消息");
                string reason = label + "：" + feedback;
                if (request.Submitted > 0) reason += "（已提交 " + request.Submitted + " / " + request.Total + " 个文件，请勿整批重发）";
                failedSendCount++;
                if (sendErrors.Count < 4) sendErrors.Add(reason);
                main.FileReceiveStatus("发送未完成：" + reason.Replace("\n", " · "));
            }
            if(request.Retry!=null)main.EndRetry(request.Retry);
            RemoveQueuedSend(request);
            SaveDraft();
            UpdatePreparations(false);
            request.Cancellation.Dispose();
            if (pastedImages.Count != 0) ClearPastedImages(true);
            activeSend = null;
            if (HasPreparingSends) { StartNextSend(); return; }
            string description = String.Join("\n", sendErrors) + (failedSendCount > 4 ? "\n共 " + failedSendCount + " 批未完成。" : "");
            sendErrors.Clear(); failedSendCount = 0;
            sendButton.Enabled = !textSending;
            if (description.Length != 0)
            {
                if (main.ActiveChat == this && Visible) Error("发送失败", description); else main.FileReceiveStatus("发送未完成：" + description);
            }
        }
        private void RemoveQueuedSend(QueuedSend request)
        {
            QueuedSend[] remaining = sendQueue.Where(entry => entry != request).ToArray();
            sendQueue.Clear();
            foreach (QueuedSend entry in remaining) sendQueue.Enqueue(entry);
        }

        private void RestorePreparedDraft(QueuedSend request)
        {
            if (!request.DetachedDraft) return;
            request.DetachedDraft = false;
            request.PreparationStatus = null;
            if (request.FromEditor && String.IsNullOrEmpty(editor.Text) && attachments.Count == 0 && !editor.IsComposing)
            {
                if (editorPreparationDraft != null && !RemovePreparationDraft(editorPreparationDraft))
                {
                    failedPreparations.Add(request);
                    return;
                }
                // 回填期间不属于旧草稿，避免 SetReply 的即时保存串写到上一批。
                editorPreparationDraft = null;
                editor.Text = request.Text;
                attachments.AddRange(request.Paths);
                SetReply(request.Reply);
                UpdateQueued();
                editorPreparationDraft = request;
                SaveDraft();
            }
            else failedPreparations.Add(request);
        }
        private bool RemovePreparationDraft(QueuedSend request)
        {
            if (request.DraftId == null) return true;
            try
            {
                store.SavePreparationDraft(peer.Id, request.DraftId, null);
                request.DraftId = null;
                return true;
            }
            catch (Exception error)
            {
                string status = request.Submitted > 0
                    ? "已提交的附件草稿副本待清理："
                    : "未发送草稿副本未清理，原副本保留：";
                main.FileReceiveStatus(status + error.Message);
                return false;
            }
        }
        private void RestorePreparationDrafts()
        {
            foreach (var item in store.LoadPreparationDrafts(peer.Id))
            {
                ChatRecord saved = item.Value;
                string[] paths = saved.GetLocalFiles();
                var request = new QueuedSend
                {
                    Text = saved.Text, Paths = paths, DraftId = item.Key,
                    PreparationStatus = "未发送 · 重启已中断"
                };
                SetPreparationTitle(request);
                if (saved.ReplyPacket > 0)
                {
                    request.Reply = new ChatRecord
                    {
                        PeerId = peer.Id, Packet = saved.ReplyPacket, Outgoing = saved.ReplyOutgoing,
                        Sender = saved.ReplySender, Text = saved.ReplyPreview
                    };
                }
                request.Cancellation.Dispose();
                failedPreparations.Add(request);
                LoadPreparationDetails(request);
            }
            UpdatePreparations(false);
        }
        private void StopSendQueue() {
            if (preparationRetryTimer != null)
            {
                preparationRetryTimer.Dispose();
                preparationRetryTimer = null;
            }
            if(editorPreparationDraft!=null&&editorPreparationDraft.DraftId!=null)pastedImages.ExceptWith(attachments);
            foreach(QueuedSend saved in failedPreparations.Where(entry=>entry.DraftId!=null))pastedImages.ExceptWith(saved.Paths);
            failedPreparations.Clear();
            while(sendQueue.Count>0) {
                QueuedSend request=sendQueue.Dequeue();
                if(request.Retry!=null){request.Retry.RetryInvalidated=true;main.EndRetry(request.Retry);}
                lock(request){
                    request.Abandoned=true;request.Cancellation.Cancel();
                    if(request.DraftId!=null)pastedImages.ExceptWith(request.Paths);
                    else if(request==activeSend){request.OrphanedPaste=request.Paths.Where(pastedImages.Contains).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();pastedImages.ExceptWith(request.OrphanedPaste);}
                    if(request!=activeSend||request.WorkFinished)ReleaseAbandonedSend(request);
                }
            }
        }
        private void ReleaseAbandonedSend(QueuedSend request){
            request.Cancellation.Dispose();if(request.OrphanedPaste==null)return;
            foreach(string path in request.OrphanedPaste)try{if(!network.HasPublishedPath(path))File.Delete(path);}
            catch(IOException error){main.Ui(()=>main.FileReceiveStatus("粘贴副本未清理："+error.Message));}
            catch(UnauthorizedAccessException error){main.Ui(()=>main.FileReceiveStatus("粘贴副本未清理："+error.Message));}
        }
    }
}
