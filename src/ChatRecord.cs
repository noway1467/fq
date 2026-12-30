using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;

namespace FeiqLight
{
    internal enum ReceiveRetry { Stopped = 0, Invitation = 1, Interrupted = 2, Active = 3 }
    internal enum SendRetry { Stopped = 0, Retryable = 1, AwaitingAck = 2, LegacyIdentity = 3, Manual = 4 }

    internal static class ReceiveRetryPolicy
    {
        internal const int MaxAttempts = 4;
        internal static int DelayMilliseconds(int attempt)
        {
            if (attempt == 1) return 2000;
            if (attempt == 2) return 5000;
            return 15000;
        }

        internal static ReceiveRetry Legacy(string text)
        {
            text = text ?? "";
            if (text.StartsWith("待接收", StringComparison.Ordinal) || text == "等待接收") return ReceiveRetry.Invitation;
            if (text.StartsWith("已恢复", StringComparison.Ordinal) || text.StartsWith("接收失败", StringComparison.Ordinal) ||
                text == "连接已断开" || text == "连接中断 · 点击重试" ||
                text == "上次退出，未完成" || text == "上次退出 · 点击续传") return ReceiveRetry.Interrupted;
            return FileTransferState.ActiveStage(text) ? ReceiveRetry.Active : ReceiveRetry.Stopped;
        }

        internal static bool Eligible(ReceiveRetry code, bool automatic)
        {
            return code == ReceiveRetry.Interrupted || automatic && code == ReceiveRetry.Invitation;
        }
    }

    public sealed class TransferProgress
    {
        public readonly int Percent;
        public readonly double BytesPerSecond;
        public readonly string Stage;

        public TransferProgress(int percent, double bytesPerSecond, string stage = null)
        {
            Percent = percent;
            BytesPerSecond = bytesPerSecond;
            Stage = stage;
        }
    }

    internal sealed class TransferRate
    {
        private long previousBytes;
        private double previousTime;
        public double BytesPerSecond { get; private set; }

        internal TransferRate(long offset)
        {
            previousBytes = offset;
        }

        internal bool Update(long bytes, double milliseconds)
        {
            double elapsed = milliseconds - previousTime;
            if (elapsed < 250) return false;
            BytesPerSecond = (bytes - previousBytes) * 1000.0 / elapsed;
            previousBytes = bytes;
            previousTime = milliseconds;
            return true;
        }
    }

    public sealed class ChatRecord
    {
        internal const string WaitingText = "等待上线自动发送";
        internal const string StoppedText = "已停止自动发送，未确认送达";
        internal const string SourceChanged = "原附件已改变，请作为新附件发送";
        public string TextRecipient { get; set; }
        internal bool WaitingForTextDelivery
        {
            get { return TextRecipient != null && (DeliveryPolicy == SendRetry.AwaitingAck || CanAutoRetrySend(false)); }
        }
        public int? SendRetryCode { get; set; }
        internal SendRetry DeliveryPolicy
        {
            get
            {
                if (!SendRetryCode.HasValue) return AppSettings.LegacySendRetry(State);
                var policy = (SendRetry)SendRetryCode.Value;
                // 旧版将手动重试和真正的终态都保存为 0。
                if (policy == SendRetry.Stopped && AppSettings.LegacyManualRetry(State)) return SendRetry.Manual;
                return policy;
            }
        }
        internal bool CanAutoRetrySend(bool trustedLegacy)
        {
            var policy = DeliveryPolicy;
            return policy == SendRetry.Retryable || trustedLegacy && policy == SendRetry.LegacyIdentity;
        }
        internal void SetDelivery(string label, SendRetry policy)
        {
            State = label;
            SendRetryCode = (int)policy;
        }
        internal bool StoppedOutgoingRetry
        {
            get
            {
                return Outgoing && (State == SourceChanged || State == "已取消发送" ||
                    Transfers != null && Transfers.Any(file => file.Status == "原附件已改变"));
            }
        }

        internal void StopOutgoingRetry(string reason, HashSet<int> changed = null)
        {
            SetDelivery(reason, SendRetry.Stopped);
            foreach (FileTransferState file in Transfers ?? new FileTransferState[0])
            {
                if (IncomingBatchState.OutgoingTerminal(file.Status)) continue;
                bool sourceChanged = changed != null && changed.Contains(file.Id);
                file.SetOutgoingProgress(0, sourceChanged ? "原附件已改变" : "已取消发送", 0);
                file.Error = null;
            }
        }

        internal volatile bool RetryInvalidated = false;
        internal bool RetrySubmitted;
        internal bool CanRetryManually
        {
            get
            {
                SendRetry policy = DeliveryPolicy;
                return Outgoing && (policy == SendRetry.Retryable || policy == SendRetry.Manual ||
                    policy == SendRetry.LegacyIdentity);
            }
        }
        public long Packet { get; set; }
        public string PeerId { get; set; }
        public string Sender { get; set; }
        public string Text { get; set; }
        public DateTime Time { get; set; }

        private static readonly DateTime LocalUnixEpoch = DateTimeOffset.FromUnixTimeMilliseconds(0).LocalDateTime;

        internal static DateTime LocalTime(DateTime time)
        {
            // 旧历史可能已给 MinValue 加过时区偏移，跨端备份则以 Unix 毫秒 0 表示缺失。
            if (time.Year == 1) return DateTime.MinValue;
            DateTime local = time.Kind == DateTimeKind.Utc ? time.ToLocalTime() : time;
            return local == LocalUnixEpoch ? DateTime.MinValue : local;
        }

        internal string FormatLocalTime(string format)
        {
            DateTime local = LocalTime(Time);
            return local == DateTime.MinValue ? null : local.ToString(format);
        }

        internal void RestoreLocalTime()
        {
            Time = LocalTime(Time);
        }
        public bool Outgoing { get; set; }
        private string messageState;
        public string State {
            get { return messageState; }
            set { if (messageState != null && value != messageState) SendRetryCode = null; messageState = value; }
        }
        // 只由本机发送/接收流程写入，不从对方的消息正文推导可打开的路径。
        public string[] LocalFiles { get; set; }
        public bool HasAttachments { get; set; }
        public string[] AttachmentNames { get; set; }
        public FileTransferState[] Transfers { get; set; }
        public int[] DeletedAttachmentIds { get; set; }
        public bool Deleted { get; set; }
        public long ReplyPacket { get; set; }
        public bool ReplyOutgoing { get; set; }
        public string ReplySender { get; set; }
        public string ReplyPreview { get; set; }

        internal bool CancelIncomingFiles(int? fileId)
        {
            bool expired;
            return ApplyIncomingBatchAction(IncomingBatchState.Canceled, fileId, out expired);
        }

        internal bool CancelIncomingFiles(int? fileId, out bool expiredNotice)
        {
            return ApplyIncomingBatchAction(IncomingBatchState.Canceled, fileId, out expiredNotice);
        }

        internal bool RejectIncomingFiles(int? fileId)
        {
            bool expired;
            return ApplyIncomingBatchAction(IncomingBatchState.Refused, fileId, out expired);
        }

        private bool ApplyIncomingBatchAction(string actionState, int? fileId, out bool expiredNotice)
        {
            expiredNotice = false;
            if (Outgoing || State == IncomingBatchState.Imported || Transfers == null || Transfers.Length == 0)
            {
                return false;
            }
            var files = Transfers.GroupBy(file => file.Id).Select(group => group.First()).ToArray();
            var inputs = files.Select(file => new IncomingBatchState.ItemInput(
                file.Id,
                file.Status,
                !String.IsNullOrEmpty(file.LocalPath),
                file.SavedBefore && String.IsNullOrEmpty(file.LocalPath),
                false,
                false)).ToArray();
            IncomingBatchState.BatchOutcome batch = IncomingBatchState.Apply(State, actionState, fileId, inputs);
            expiredNotice = batch.ExpiredNotice;
            bool changed = false;
            for (int i = 0; i < files.Length; i++)
            {
                FileTransferState file = files[i];
                IncomingBatchState.ItemOutcome outcome = batch.Items[i];
                if (!outcome.ShouldWrite || !outcome.Changed) continue;
                if (outcome.NextState != IncomingBatchState.Saved) file.LocalPath = null;
                file.Percent = outcome.NextState == IncomingBatchState.Saved ? 100 : 0;
                file.BytesPerSecond = 0;
                file.Error = null;
                file.SetReceiveStatus(outcome.NextState, ReceiveRetry.Stopped);
                file.MarkCurrent();
                changed = true;
            }
            if (State != batch.SummaryState)
            {
                State = batch.SummaryState;
                changed = true;
            }
            return changed;
        }

        internal static string ReceivedBatchStatus(FileTransferState[] transfers)
        {
            var files = transfers.GroupBy(file => file.Id).Select(group => group.First()).ToArray();
            int saved = files.Count(file => file.Status == IncomingBatchState.Saved && !String.IsNullOrEmpty(file.LocalPath));
            int deleted = files.Count(file => file.Status == IncomingBatchState.Deleted
                || (file.SavedBefore && String.IsNullOrEmpty(file.LocalPath)));
            int refused = files.Count(file => file.Status == IncomingBatchState.Refused);
            int canceled = files.Count(file => file.Status == IncomingBatchState.Canceled);
            return IncomingBatchState.FormatBatchSummary(files.Length, saved, deleted, refused, canceled);
        }

        public string ReplySummary()
        {
            string text = DisplayText();
            if (String.IsNullOrWhiteSpace(text))
            {
                text = String.Join("、", (Transfers ?? new FileTransferState[0]).Select(file => file.Name));
            }
            return Protocol.Prefix(MessageText.NormalizeLineBreaks(text).Replace('\n', ' '), 120);
        }

        internal ChatRecord Snapshot()
        {
            var copy = (ChatRecord)MemberwiseClone();
            if (Transfers != null) copy.Transfers = Transfers.Select(file => file.Copy()).ToArray();
            if (LocalFiles != null) copy.LocalFiles = (string[])LocalFiles.Clone();
            if (AttachmentNames != null) copy.AttachmentNames = (string[])AttachmentNames.Clone();
            if (DeletedAttachmentIds != null) copy.DeletedAttachmentIds = (int[])DeletedAttachmentIds.Clone();
            return copy;
        }

        internal void RemoveAttachments(HashSet<int> removed)
        {
            string body = DisplayText();
            FileTransferState[] previous = Transfers ?? new FileTransferState[0];
            Transfers = previous.Where(file => !removed.Contains(file.Id)).ToArray();
            LocalFiles = Transfers
                .Where(file => !String.IsNullOrEmpty(file.LocalPath))
                .Select(file => file.LocalPath)
                .ToArray();
            AttachmentNames = Transfers.Select(file => file.Name).ToArray();
            HasAttachments = Transfers.Length > 0;
            Text = body + (HasAttachments
                ? (body.Length > 0 ? "\n" : "") + "[文件] " + String.Join("、", AttachmentNames)
                : "");
            DeletedAttachmentIds = removed.OrderBy(id => id).ToArray();
        }

        [ScriptIgnore]
        internal bool HasReceivedAttachments
        {
            get
            {
                return !Outgoing &&
                    ((Transfers != null && Transfers.Length > 0) || HasAttachments || GetLocalFiles().Length > 0);
            }
        }

        internal bool HasWaitingInvitation()
        {
            return !Outgoing && Transfers != null && Transfers.Any(file =>
                SecureIdentity.ValidFingerprint(file.Sha256) &&
                String.IsNullOrEmpty(file.LocalPath) &&
                file.RetryPolicy == ReceiveRetry.Invitation);
        }

        public string DisplayText()
        {
            string text = Text ?? "";
            if (Transfers == null || Transfers.Length == 0) return text;
            string suffix = "[文件] " + String.Join("、", Transfers.Select(f => f.Name));
            return text.EndsWith(suffix, StringComparison.Ordinal)
                ? text.Substring(0, text.Length - suffix.Length).TrimEnd('\r', '\n')
                : text;
        }

        public string ForwardText()
        {
            string[] paths = GetLocalFiles();
            if (HasAttachments && (AttachmentNames == null || paths.Length != AttachmentNames.Length))
            {
                throw new InvalidOperationException("请先接收全部附件，或从单个已保存记录转发文件。");
            }
            if (paths.Any(p => !File.Exists(p)))
            {
                throw new IOException("附件已移动或删除，请重新选择文件。");
            }
            string text = Text ?? "";
            if (paths.Length > 0)
            {
                if (!Outgoing && Sender == "文件") return "";
                string suffix = "[文件] " +
                    String.Join("、", AttachmentNames ?? paths.Select(Path.GetFileName).ToArray());
                if (text.EndsWith(suffix, StringComparison.Ordinal))
                {
                    text = text.Substring(0, text.Length - suffix.Length);
                    if (text.EndsWith("\n", StringComparison.Ordinal))
                    {
                        text = text.Substring(0, text.Length - 1);
                    }
                }
            }
            if (String.IsNullOrWhiteSpace(text) && paths.Length == 0)
            {
                throw new InvalidOperationException("此记录没有可转发内容。");
            }
            return text;
        }

        internal bool IsLegacySavedNotice()
        {
            return !Outgoing && Sender == "文件" && State == "已保存" &&
                (Text ?? "").StartsWith("已保存：", StringComparison.Ordinal);
        }

        internal IEnumerable<string> HistoryAttachmentNames()
        {
            if (Transfers != null && Transfers.Length > 0) return Transfers.Select(file => file.Name);
            if (AttachmentNames != null && AttachmentNames.Length > 0) return AttachmentNames;
            // 旧版有些完成记录只登记本机路径，检索和备份都只使用文件名。
            return GetLocalFiles().Select(Path.GetFileName);
        }

        public string[] GetLocalFiles()
        {
            if (LocalFiles != null) return LocalFiles.Where(p => !String.IsNullOrWhiteSpace(p)).ToArray();
            // 兼容旧版由本机生成的接收完成记录；普通聊天中的路径不当作附件。
            if (IsLegacySavedNotice())
            {
                return new[] { Text.Substring(4) };
            }
            return new string[0];
        }
    }

    /// <summary>双端共用的入站附件批次状态与传输终态迁移纯函数，零界面及磁盘依赖。</summary>
    internal static class IncomingBatchState
    {
        internal const string Canceled = "对方已取消发送";
        internal const string Refused = "已拒绝";
        internal const string Saved = "已保存";
        internal const string Deleted = "本机文件已删除";
        internal const string Imported = "已导入记录";
        internal const string CanceledMarker = "[对方已取消发送]";
        internal const string RefusedMarker = "[附件已拒绝]";
        private static readonly Regex CompleteSummary = new Regex(@"\A已接收 ([1-9][0-9]*) / \1(?: · 本机已删除 [0-9]+)?\z");

        internal sealed class ItemInput
        {
            internal readonly int Id;
            internal readonly string PriorState;
            internal readonly bool SavedOnDisk;
            internal readonly bool SavedBefore;
            internal readonly bool Receiving;
            internal readonly bool Derived;

            internal ItemInput(
                int id,
                string priorState,
                bool savedOnDisk,
                bool savedBefore,
                bool receiving,
                bool derived)
            {
                Id = id;
                PriorState = priorState;
                SavedOnDisk = savedOnDisk;
                SavedBefore = savedBefore;
                Receiving = receiving;
                Derived = derived;
            }
        }

        internal sealed class ItemOutcome
        {
            internal readonly int Id;
            internal readonly string NextState;
            internal readonly bool Changed;
            internal readonly bool NewlyEnded;
            internal readonly bool RestoredFromDeleted;
            internal readonly bool ShouldDiscardPartial;
            internal readonly bool ShouldWrite;

            internal ItemOutcome(
                int id,
                string nextState,
                bool changed,
                bool newlyEnded,
                bool restoredFromDeleted,
                bool shouldDiscardPartial,
                bool shouldWrite)
            {
                Id = id;
                NextState = nextState;
                Changed = changed;
                NewlyEnded = newlyEnded;
                RestoredFromDeleted = restoredFromDeleted;
                ShouldDiscardPartial = shouldDiscardPartial;
                ShouldWrite = shouldWrite;
            }
        }

        internal sealed class BatchOutcome
        {
            internal readonly ItemOutcome[] Items;
            internal readonly string SummaryState;
            internal readonly bool ClearFiles;
            internal readonly string ClearMarker;
            internal readonly bool ExpiredNotice;
            internal readonly int SavedCount;
            internal readonly int DeletedCount;
            internal readonly int RefusedCount;
            internal readonly int CanceledCount;
            internal readonly int PendingCount;

            internal BatchOutcome(
                ItemOutcome[] items,
                string summaryState,
                bool clearFiles,
                string clearMarker,
                bool expiredNotice,
                int savedCount,
                int deletedCount,
                int refusedCount,
                int canceledCount,
                int pendingCount)
            {
                Items = items;
                SummaryState = summaryState;
                ClearFiles = clearFiles;
                ClearMarker = clearMarker;
                ExpiredNotice = expiredNotice;
                SavedCount = savedCount;
                DeletedCount = deletedCount;
                RefusedCount = refusedCount;
                CanceledCount = canceledCount;
                PendingCount = pendingCount;
            }
        }

        internal static bool WasStored(string state)
        {
            return state == Saved || state == Deleted || state == "已接收"
                || (state != null && CompleteSummary.IsMatch(state));
        }

        internal static bool Ended(string state)
        {
            return WasStored(state) || state == Canceled || state == Refused;
        }

        internal static bool BlockedReceive(string state)
        {
            return state == Refused || state == Canceled || state == Imported;
        }

        internal static bool OutgoingTerminal(string state)
        {
            return state == "对方已校验保存" || state == "已取消发送" || state == "对方已拒绝" || state == "原附件已改变";
        }

        internal static bool CanTransitionTransfer(bool outgoing, string prior, string next)
        {
            if (prior == null || String.Equals(prior, next, StringComparison.Ordinal)) return true;
            if (prior == Imported) return false;
            if (outgoing) return !OutgoingTerminal(prior);
            if (prior == Canceled || prior == Refused) return WasStored(next);
            if (WasStored(prior))
            {
                return WasStored(next)
                    || next == "排队中"
                    || FileTransferState.Connecting(next);
            }
            return true;
        }

        internal static string ResolveIncomingState(string savedState, bool canceled, string messageState)
        {
            if (messageState == Imported) return Imported;
            if (savedState != null && (Ended(savedState) || savedState == Imported)) return savedState;
            if (canceled) return Canceled;
            if (messageState == Canceled || messageState == Refused) return messageState;
            return savedState != null ? savedState : WasStored(messageState) ? messageState : null;
        }

        internal static string FormatBatchSummary(int total, int saved, int deleted, int refused, int canceled)
        {
            if (total > 0 && saved == total) return Saved;
            return "已接收 " + (saved + deleted) + " / " + total
                + (deleted == 0 ? "" : " · 本机已删除 " + deleted)
                + (refused == 0 ? "" : " · 已拒绝 " + refused)
                + (canceled == 0 ? "" : " · 对方已取消发送 " + canceled);
        }

        internal static BatchOutcome Apply(
            string messageState, string actionState, int? selectedFileId, IEnumerable<ItemInput> rawItems)
        {
            var unique = new List<ItemInput>();
            var seen = new HashSet<int>();
            foreach (ItemInput item in rawItems)
            {
                if (seen.Add(item.Id)) unique.Add(item);
            }
            if (messageState == Imported || unique.Count == 0)
            {
                var unchanged = unique
                    .Select(item => new ItemOutcome(item.Id, item.PriorState, false, false, false, false, false))
                    .ToArray();
                return new BatchOutcome(unchanged, messageState, false, null, false, 0, 0, 0, 0, unique.Count);
            }
            bool messageWasStored = WasStored(messageState);
            int saved = 0, deleted = 0, refused = 0, canceled = 0, pending = 0;
            bool active = false, restoredAny = false, newlyEndedAny = false, selectedCanceled = false;
            var outcomes = new List<ItemOutcome>(unique.Count);
            foreach (ItemInput item in unique)
            {
                bool selected = !selectedFileId.HasValue || item.Id == selectedFileId.Value;
                active |= item.Receiving;
                string prior = item.PriorState;
                string next = prior;
                bool itemRestored = false;
                bool itemNewlyEnded = false;
                bool canUpdate = prior != Imported && (selected || item.Derived);
                if (prior != Imported && item.SavedOnDisk)
                {
                    next = Saved;
                }
                else if (canUpdate && item.SavedBefore)
                {
                    next = Deleted;
                    if (selected && !WasStored(prior)) itemRestored = true;
                }
                else if (canUpdate && messageWasStored && (!Ended(prior) || (item.Derived && WasStored(prior))))
                {
                    next = Deleted;
                }
                else if (canUpdate && selected && !Ended(prior))
                {
                    next = actionState;
                    itemNewlyEnded = true;
                }
                if (selected && item.Derived && actionState == next) itemNewlyEnded = true;
                restoredAny |= itemRestored;
                newlyEndedAny |= itemNewlyEnded;
                selectedCanceled |= selected && next == Canceled;
                if (next == Deleted) deleted++;
                else if (WasStored(next)) saved++;
                else if (next == Refused) refused++;
                else if (next == Canceled) canceled++;
                else pending++;
                bool changed = !String.Equals(next, prior, StringComparison.Ordinal);
                bool shouldDiscard = selected && !item.Receiving && (actionState == next || (next == Deleted && item.SavedBefore));
                bool shouldWrite = canUpdate && next != null && (item.Derived || changed);
                outcomes.Add(new ItemOutcome(
                    item.Id, next, changed, itemNewlyEnded, itemRestored, shouldDiscard, shouldWrite));
            }
            int total = unique.Count;
            string summary = messageState;
            bool clearFiles = false;
            string clearMarker = null;
            if (saved + deleted + refused + canceled == total && refused + canceled > 0)
            {
                if (refused == total || canceled == total)
                {
                    summary = refused == total ? Refused : Canceled;
                    if (!selectedFileId.HasValue && !active && newlyEndedAny)
                    {
                        clearFiles = true;
                        clearMarker = refused == total ? RefusedMarker : CanceledMarker;
                    }
                }
                else
                {
                    summary = FormatBatchSummary(total, saved, deleted, refused, canceled);
                }
            }
            if (saved + deleted == total
                && (messageState == Canceled || messageState == Refused
                    || (messageState != null && messageState.StartsWith("已接收 ", StringComparison.Ordinal))))
            {
                summary = FormatBatchSummary(total, saved, deleted, 0, 0);
            }
            bool expiredNotice = restoredAny && actionState != Refused && !selectedCanceled;
            return new BatchOutcome(
                outcomes.ToArray(), summary, clearFiles, clearMarker, expiredNotice,
                saved, deleted, refused, canceled, pending);
        }
    }
}
