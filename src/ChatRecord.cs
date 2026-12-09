using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Web.Script.Serialization;

namespace FeiqLight
{
    public sealed class ChatRecord
    {
        internal const string WaitingText = "等待上线自动发送";
        internal const string StoppedText = "已停止自动发送，未确认送达";
        public string TextRecipient { get; set; }
        internal bool WaitingForTextDelivery
        {
            get { return TextRecipient != null && (State == "等待确认" || AppSettings.AutoRetrySendState(State)); }
        }
        internal volatile bool RetryInvalidated = false;
        internal bool RetrySubmitted;
        internal bool CanRetryManually
        {
            get
            {
                string state = State ?? "";
                return Outgoing && !state.Contains("取消") &&
                    (state.Contains("未确认") || state == "发送失败" || state == WaitingText);
            }
        }
        public long Packet { get; set; }
        public string PeerId { get; set; }
        public string Sender { get; set; }
        public string Text { get; set; }
        public DateTime Time { get; set; }
        public bool Outgoing { get; set; }
        public string State { get; set; }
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
            if (Outgoing || State == "已导入记录" || Transfers == null) return false;
            bool changed = false;
            foreach (FileTransferState file in Transfers)
            {
                if (fileId.HasValue && file.Id != fileId.Value) continue;
                if (!String.IsNullOrEmpty(file.LocalPath) || file.Status == "已保存" || file.Status == "本机文件已删除" ||
                    file.Status == "已拒绝" || file.Status == "对方已取消发送") continue;
                file.Percent = 0;
                file.BytesPerSecond = 0;
                file.Error = null;
                file.Status = file.SavedBefore ? "本机文件已删除" : "对方已取消发送";
                file.MarkCurrent();
                changed = true;
            }
            if (Transfers.Any(file => file.Status == "对方已取消发送") &&
                (!fileId.HasValue || changed) && State != "对方已取消发送")
            {
                string next = fileId.HasValue ? ReceivedBatchStatus(Transfers) : "对方已取消发送";
                if (State != next) changed = true;
                State = next;
            }
            return changed;
        }

        internal static string ReceivedBatchStatus(FileTransferState[] transfers)
        {
            var files = transfers.GroupBy(file => file.Id).Select(group => group.First()).ToArray();
            int saved = files.Count(file => file.Status == "已保存" && !String.IsNullOrEmpty(file.LocalPath));
            int deleted = files.Count(file => file.Status == "本机文件已删除"
                || file.SavedBefore && String.IsNullOrEmpty(file.LocalPath));
            int refused = files.Count(file => file.Status == "已拒绝");
            int canceled = files.Count(file => file.Status == "对方已取消发送");
            if (saved == files.Length) return "已保存";
            return "已接收 " + (saved + deleted) + " / " + files.Length
                + (deleted > 0 ? " · 本机已删除 " + deleted : "")
                + (refused > 0 ? " · 已拒绝 " + refused : "")
                + (canceled > 0 ? " · 对方已取消发送 " + canceled : "");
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
                (file.Status == "等待接收" || (file.Status ?? "").StartsWith("待接收", StringComparison.Ordinal)));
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

        public string[] GetLocalFiles()
        {
            if (LocalFiles != null) return LocalFiles.Where(p => !String.IsNullOrWhiteSpace(p)).ToArray();
            // 兼容旧版由本机生成的接收完成记录；普通聊天中的路径不当作附件。
            if (!Outgoing && Sender == "文件" && State == "已保存" && (Text ?? "").StartsWith("已保存："))
            {
                return new[] { Text.Substring(4) };
            }
            return new string[0];
        }
    }
}
