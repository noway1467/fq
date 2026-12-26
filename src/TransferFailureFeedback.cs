using System;
using System.IO;
using System.Net.Sockets;
using System.Security;
using System.Security.Authentication;

namespace FeiqLight
{
    internal enum TransferFailureKind
    {
        None = 0,
        NetworkDisconnected = 1,
        PeerOffline = 2,
        SourceChanged = 3,
        InsufficientSpace = 4,
        PermissionRevoked = 5,
        Other = 6
    }

    internal sealed class TransferFailureAdvice
    {
        internal TransferFailureKind Kind;
        internal string Reason;
        internal string NextStep;

        internal string SanitizedSummary
        {
            get { return Reason + "（" + NextStep + "）"; }
        }
    }

    internal static class TransferFailureFeedback
    {
        private const int DiskFullHr = unchecked((int)0x80070070);
        private const int HandleDiskFullHr = unchecked((int)0x80070027);

        internal static TransferFailureAdvice Classify(Exception error, string rawMessage = null)
        {
            Exception cause = error == null ? null : error.GetBaseException();
            string text = rawMessage ?? (cause == null ? "" : cause.Message ?? "");
            string lower = text.ToLowerInvariant();

            if (error is LanService.SourceChangedException || cause is LanService.SourceChangedException)
            {
                return Advice(
                    TransferFailureKind.SourceChanged,
                    "源文件已移动、删除或内容变化",
                    "请确认原文件位置后重新选择并发送。");
            }
            if (cause is UnauthorizedAccessException || cause is SecurityException ||
                ContainsAny(text, "授权", "权限", "拒绝访问", "不可访问", "只读", "受限") ||
                ContainsAny(lower, "access denied", "permission denied", "security"))
            {
                return Advice(
                    TransferFailureKind.PermissionRevoked,
                    "目录或文件访问权限已失效",
                    "请在设置中重新选择接收目录，或重新选取源文件。");
            }
            if ((cause is IOException && (cause.HResult == DiskFullHr || cause.HResult == HandleDiskFullHr)) ||
                ContainsAny(text, "空间不足", "磁盘已满", "可用空间", "暂存空间不足") ||
                ContainsAny(lower, "no space", "disk full", "enospc"))
            {
                return Advice(
                    TransferFailureKind.InsufficientSpace,
                    "本地存储空间不足",
                    "请释放磁盘空间或更改接收目录后重试。");
            }
            if (cause is FileNotFoundException || cause is DirectoryNotFoundException ||
                ContainsAny(text, "已改变", "已不存在", "不存在", "已移动", "已修改", "已变更", "文件变化", "已替换", "摘要", "校验") ||
                ContainsAny(lower, "file not found", "no such file", "checksum", "digest"))
            {
                return Advice(
                    TransferFailureKind.SourceChanged,
                    "源文件已移动、删除或内容变化",
                    "请确认原文件位置后重新选择并发送。");
            }
            if (ContainsAny(text, "联系人离线", "对方离线", "未上线", "对方未响应", "已离线", "连接被拒绝", "无响应") ||
                (cause is SocketException && (((SocketException)cause).SocketErrorCode == SocketError.ConnectionRefused ||
                    ((SocketException)cause).SocketErrorCode == SocketError.TimedOut ||
                    ((SocketException)cause).SocketErrorCode == SocketError.HostUnreachable)))
            {
                return Advice(
                    TransferFailureKind.PeerOffline,
                    "对方当前离线或未响应",
                    "请确认对方已打开飞Q且在同一局域网，上线后再重试。");
            }
            if (cause is LanService.TransportUnavailableException ||
                cause is SocketException ||
                cause is AuthenticationException ||
                cause is EndOfStreamException ||
                ContainsAny(text, "网络", "断网", "连接已断开", "断开", "等待 Wi-Fi", "未连接", "切网", "广播受限") ||
                ContainsAny(lower, "network", "unreachable", "connection reset", "broken pipe", "eof"))
            {
                return Advice(
                    TransferFailureKind.NetworkDisconnected,
                    "网络已断开或已切换",
                    "请检查 Wi-Fi、热点或以太网连接后刷新重试。");
            }
            return Advice(
                TransferFailureKind.Other,
                "传输或连接操作未完成",
                "请检查连接状态与目标文件后重试。");
        }

        internal static string FormatUserMessage(Exception error, string rawMessage = null)
        {
            TransferFailureAdvice advice = Classify(error, rawMessage);
            string detail = (rawMessage ?? (error == null ? "" : error.GetBaseException().Message ?? "")).Trim();
            if (advice.Kind == TransferFailureKind.Other)
            {
                return String.IsNullOrEmpty(detail)
                    ? advice.Reason + "\n下一步：" + advice.NextStep
                    : detail + "\n下一步：" + advice.NextStep;
            }
            string header = String.IsNullOrEmpty(detail) || detail.IndexOf(advice.Reason, StringComparison.Ordinal) >= 0
                ? "失败原因：" + advice.Reason
                : "失败原因：" + advice.Reason + "（" + detail + "）";
            return header + "\n下一步：" + advice.NextStep;
        }

        private static TransferFailureAdvice Advice(TransferFailureKind kind, string reason, string nextStep)
        {
            return new TransferFailureAdvice { Kind = kind, Reason = reason, NextStep = nextStep };
        }

        private static bool ContainsAny(string text, params string[] words)
        {
            if (String.IsNullOrEmpty(text)) return false;
            foreach (string word in words)
            {
                if (text.IndexOf(word, StringComparison.OrdinalIgnoreCase) >= 0) return true;
            }
            return false;
        }

        internal sealed class Tracker
        {
            private readonly object gate = new object();
            private TransferFailureKind lastKind = TransferFailureKind.None;
            private string lastSummary;
            private DateTime lastTime;

            internal TransferFailureAdvice Record(Exception error, string rawMessage = null, bool onlyClassified = false)
            {
                TransferFailureAdvice advice = Classify(error, rawMessage);
                if (onlyClassified && advice.Kind == TransferFailureKind.Other) return advice;
                lock (gate)
                {
                    lastKind = advice.Kind;
                    // 只记录分类后的通用原因与下一步，不记录聊天正文、真实路径或安全凭据。
                    lastSummary = advice.SanitizedSummary;
                    lastTime = DateTime.Now;
                }
                return advice;
            }

            internal void Clear()
            {
                lock (gate)
                {
                    lastKind = TransferFailureKind.None;
                    lastSummary = null;
                    lastTime = default(DateTime);
                }
            }

            internal TransferFailureKind LastKind
            {
                get { lock (gate) return lastKind; }
            }

            internal string SummaryText
            {
                get
                {
                    lock (gate)
                    {
                        if (String.IsNullOrEmpty(lastSummary)) return "无";
                        return "[" + lastTime.ToString("HH:mm:ss") + "] " + lastSummary;
                    }
                }
            }
        }
    }
}
