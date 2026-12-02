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
            internal bool WasTrusted, FromEditor, WorkFinished, Abandoned;
            internal string Text, Title, BadgeName;
            internal string PreparationStatus;
            internal string[] Paths;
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
        private int failedSendCount;
        internal bool HasPreparingSends { get { return sendQueue.Count != 0; } }

        private void SendMessage()
        {
            if (HasPreparingSends || editor.IsComposing || String.IsNullOrWhiteSpace(editor.Text) && attachments.Count == 0) return;
            EnqueueSend(editor.Text, attachments.ToArray(), true, null);
        }
        internal bool ForwardContent(string text, string[] paths) { return EnqueueSend(text, paths, false, null); }
        private void RetryMessage(ChatRecord previous)
        {
            if (!HasPreparingSends && previous.CanRetryManually) EnqueueSend("", previous.GetLocalFiles(), false, previous);
        }
        private bool EnqueueSend(string text, string[] paths, bool fromEditor, ChatRecord retry)
        {
            string rejection = null;
            if (sendQueue.Count >= MaxQueuedSends) rejection = "此会话正在准备或排队的批次已达 " + MaxQueuedSends + " 批，请稍后再拖入。";
            else if (paths.Length > network.Settings.BatchFileLimit) rejection = "单批最多选择 " + network.Settings.BatchFileLimit + " 项，请分批选择。";
            else if (sendQueue.Sum(entry => entry.Paths.Length) + (long)paths.Length > network.Settings.PendingFileLimit) rejection = "本地准备队列将超过待处理上限 " + network.Settings.PendingFileLimit + " 项，请稍后再发送。";
            if (rejection != null)
            {
                Error("未加入发送队列", rejection);
                return false;
            }
            bool start = !HasPreparingSends;
            string name = paths.Length == 0 ? null : Path.GetFileName(paths[0].TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar));
            bool longText = MessageText.AsFile(text);
            string title = longText ? "长文本.txt" : "转发消息";
            if (paths.Length > 0) title = String.IsNullOrEmpty(name) ? paths[0] : name;
            var target = new Peer { ConversationId = peer.Id, DeviceId = peer.DeviceId, Fingerprint = peer.Fingerprint, Login = peer.Login, Nickname = peer.DisplayName, Endpoint = peer.Endpoint };
            var request = new QueuedSend { Target = target, Epoch = network.TransportEpoch, WasTrusted = network.Security != null && network.Security.IsTrusted(target.DeviceId, target.Fingerprint),
                Text = text, Paths = paths, FromEditor = fromEditor, Retry = retry==null?null:main.BeginRetry(retry), RetrySource=retry,BadgeName = name ?? title,
                Title = paths.Length > 1 ? title + " 等 " + paths.Length + " 项" : title };
            request.Reply=fromEditor?replyTarget:null;
            if (retry != null || start && paths.Length == 0 && !longText) request.Title = null;
            if (showingArchive && request.Title != null) LoadLatest();
            sendQueue.Enqueue(request); UpdatePreparations(true);
            StartNextSend();
            return true;
        }
        private void UpdatePreparations(bool reveal)
        {
            sendHint.Text = HasPreparingSends ? "准备中…" : "Enter 发送";
            var rows = new List<BubbleHistory.Preparation>();
            if (!showingArchive) foreach (QueuedSend entry in sendQueue)
            {
                if (entry.Title == null) continue;
                string status = "本地准备中 · 尚未发送";
                if (entry != sendQueue.Peek()) status = "已排队 · 尚未发送";
                else if (entry.Submitted > 0) status = "已提交 " + entry.Submitted + " / " + entry.Total + " 个文件，继续准备";
                if(entry==activeSend&&entry.PreparationStatus!=null)status=entry.PreparationStatus;
                rows.Add(new BubbleHistory.Preparation { Name = entry.BadgeName, Title = entry.Title, Status = status, Cancel = () => CancelPreparingSend(entry) });
            }
            history.SetPreparations(rows.ToArray(), reveal);
        }
        private void CancelPreparingSend(QueuedSend request)
        {
            if (!sendQueue.Contains(request) || request.Cancellation.IsCancellationRequested) return;
            request.Cancellation.Cancel();
            if(request.Retry!=null){request.Retry.RetryInvalidated=true;main.EndRetry(request.Retry);}
            request.Title = null;
            if (request != activeSend)
            {
                QueuedSend[] remaining = sendQueue.Where(entry => entry != request).ToArray();
                sendQueue.Clear();foreach (QueuedSend entry in remaining) sendQueue.Enqueue(entry);
                request.Cancellation.Dispose();
            }
            UpdatePreparations(false);
            main.FileReceiveStatus(request.Submitted > 0 ? "已取消继续准备，已提交的文件邀请保留。" : "已取消发送准备，原文件和草稿保留。");
        }
        private void PublishSend(QueuedSend request, ChatRecord record, int submitted, int total)
        {
            if (main.IsDisposed || main.Disposing) return;
            main.Sent(peer, record);
            if (IsDisposed || Disposing) return;
            request.Submitted = submitted; request.Total = total;
            pastedImages.ExceptWith(record.GetLocalFiles());
            if (submitted == total) request.Title = null;
            UpdatePreparations(false);
            Append(record); history.ScrollToLatest();
        }
        private void PrepareSend(QueuedSend request)
        {
            network.CheckSendTarget(request.Epoch, request.Target.DeviceId, request.Target.Fingerprint, request.WasTrusted);
            request.Cancellation.Token.ThrowIfCancellationRequested();
            if (request.Retry != null)
            {
                if (request.Paths.Any(path => !File.Exists(path))) throw new IOException("原附件已移动或删除，请重新选择文件发送。");
                network.RetryMessage(request.Target, request.Retry, request.Epoch, request.WasTrusted);
                return;
            }
            Action<ChatRecord,int,int> published = (record, submitted, total) => main.Invoke((Action)(() => PublishSend(request, record, submitted, total)));
            var preparation=new UiProgress(main,value=>{
                if(IsDisposed||request!=activeSend||request.Cancellation.IsCancellationRequested)return;
                request.PreparationStatus=value.Stage+" "+value.Percent+"%"+(value.BytesPerSecond>0?" · "+Theme.SizeText((long)value.BytesPerSecond)+"/s":"");UpdatePreparations(false);
            });
            if (request.Paths.Length > Protocol.MaxAttachmentsPerMessage || MessageText.AsFile(request.Text) && request.Paths.Length >= Protocol.MaxAttachmentsPerMessage || request.Paths.Any(Directory.Exists))
                network.SendBatchContent(request.Target, request.Text, request.Paths, store.Root, published, request.Epoch, request.WasTrusted,request.Cancellation.Token,preparation,request.Reply);
            else
                published(network.SendContent(request.Target, request.Text, request.Paths, store.Root, null, request.Epoch, request.WasTrusted,request.Cancellation.Token,preparation,request.Reply), request.Paths.Length, request.Paths.Length);
        }
        private void StartNextSend()
        {
            if (activeSend != null || !HasPreparingSends) return;
            QueuedSend request = sendQueue.Peek(); activeSend = request;
            sendButton.Enabled = false;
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
            if (error == null && !canceled)
            {
                try
                {
                    if (request.Retry != null) { main.MergeRetry(request.RetrySource,request.Retry); history.ScrollToLatest(); }
                    if (request.FromEditor)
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
            if (error != null && !canceled)
            {
                string reason = (request.Title ?? "消息") + "：" + error.Message;
                if (request.Submitted > 0) reason += "（已提交 " + request.Submitted + " / " + request.Total + " 个文件，请勿整批重发）";
                failedSendCount++;
                if (sendErrors.Count < 4) sendErrors.Add(reason);
                main.FileReceiveStatus("发送未完成：" + reason);
            }
            if(request.Retry!=null)main.EndRetry(request.Retry);
            sendQueue.Dequeue(); UpdatePreparations(false);
            request.Cancellation.Dispose();
            if (pastedImages.Count != 0) ClearPastedImages(true);
            activeSend = null;
            if (HasPreparingSends) { StartNextSend(); return; }
            string description = String.Join("\n", sendErrors) + (failedSendCount > 4 ? "\n共 " + failedSendCount + " 批未完成。" : "");
            sendErrors.Clear(); failedSendCount = 0;
            sendButton.Enabled = true;
            if (description.Length != 0)
            {
                if (main.ActiveChat == this && Visible) Error("发送失败", description); else main.FileReceiveStatus("发送未完成：" + description);
            }
        }
        private void StopSendQueue() {
            while(sendQueue.Count>0) {
                QueuedSend request=sendQueue.Dequeue();
                if(request.Retry!=null){request.Retry.RetryInvalidated=true;main.EndRetry(request.Retry);}
                lock(request){
                    request.Abandoned=true;request.Cancellation.Cancel();
                    if(request==activeSend){request.OrphanedPaste=request.Paths.Where(pastedImages.Contains).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();pastedImages.ExceptWith(request.OrphanedPaste);}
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
