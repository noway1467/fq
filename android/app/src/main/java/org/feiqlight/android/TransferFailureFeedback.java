package org.feiqlight.android;

import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import javax.net.ssl.SSLException;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.TransferStage;

/** 统一分类常见失败原因并给出下一步操作；连接详情只记录脱敏分类摘要，不记录正文、路径或凭据。 */
final class TransferFailureFeedback {
    enum Kind {
        NONE,
        NETWORK_DISCONNECTED,
        PEER_OFFLINE,
        SOURCE_CHANGED,
        INSUFFICIENT_SPACE,
        PERMISSION_REVOKED,
        OTHER
    }

    static final class Advice {
        final Kind kind;
        final String reason;
        final String nextStep;

        Advice(Kind kind, String reason, String nextStep) {
            this.kind = kind;
            this.reason = reason;
            this.nextStep = nextStep;
        }

        String sanitizedSummary() {
            return reason + "（" + nextStep + "）";
        }
    }

    private TransferFailureFeedback() {}

    static Advice classify(Throwable error, String rawMessage) {
        Throwable cause = rootCause(error);
        String text = rawMessage != null ? rawMessage : (cause != null && cause.getMessage() != null ? cause.getMessage() : "");
        String lower = text.toLowerCase(Locale.ROOT);

        if (error instanceof LanNode.SourceChangedException
                || cause instanceof LanNode.SourceChangedException) {
            return new Advice(
                    Kind.SOURCE_CHANGED,
                    "源文件已移动、删除或内容变化",
                    "请确认原文件位置后重新选择并发送。");
        }
        if (cause instanceof SecurityException
                || containsAny(text, "授权", "权限", "拒绝访问", "不可访问", "只读", ReceivedStorage.UNAVAILABLE)
                || containsAny(lower, "permission denied", "eacces", "security")) {
            return new Advice(
                    Kind.PERMISSION_REVOKED,
                    "目录或文件访问权限已失效",
                    "请在设置中重新选择接收目录，或重新选取源文件。");
        }
        if (containsAny(text, "空间不足", "磁盘已满", "可用空间", "暂存空间不足")
                || containsAny(lower, "no space", "enospc", "disk full")) {
            return new Advice(
                    Kind.INSUFFICIENT_SPACE,
                    "本地存储空间不足",
                    "请释放存储空间或更改接收目录后重试。");
        }
        if (cause instanceof FileNotFoundException
                || containsAny(text, "已改变", "已不存在", "不存在", "已移动", "已修改", "已变更", "文件变化", "已替换", "摘要", "校验")
                || containsAny(lower, "no such file", "file not found", "checksum", "digest")) {
            return new Advice(
                    Kind.SOURCE_CHANGED,
                    "源文件已移动、删除或内容变化",
                    "请确认原文件位置后重新选择并发送。");
        }
        if (cause instanceof ConnectException
                || cause instanceof SocketTimeoutException
                || cause instanceof NoRouteToHostException
                || containsAny(text, "联系人离线", "对方离线", "未上线", "对方未响应", "已离线", "连接被拒绝", "无响应")) {
            return new Advice(
                    Kind.PEER_OFFLINE,
                    "对方当前离线或未响应",
                    "请确认对方已打开飞Q且在同一局域网，上线后再重试。");
        }
        if (cause instanceof LanNode.TransportUnavailableException
                || cause instanceof SocketException
                || cause instanceof SSLException
                || cause instanceof EOFException
                || containsAny(text, "网络", "断网", "连接已断开", "断开", "等待 Wi-Fi", "未连接", "切网", "广播受限")
                || containsAny(lower, "network", "unreachable", "connection reset", "broken pipe")) {
            return new Advice(
                    Kind.NETWORK_DISCONNECTED,
                    "网络已断开或已切换",
                    "请检查 Wi-Fi、热点或以太网连接后刷新重试。");
        }
        return new Advice(
                Kind.OTHER,
                "传输或连接操作未完成",
                "请检查连接状态与目标文件后重试。");
    }

    static String formatUserMessage(Throwable error, String rawMessage) {
        Advice advice = classify(error, rawMessage);
        String detail = (rawMessage != null ? rawMessage
                : (error != null && error.getMessage() != null ? error.getMessage() : "")).trim();
        if (advice.kind == Kind.OTHER) {
            return detail.isEmpty()
                    ? advice.reason + "\n下一步：" + advice.nextStep
                    : detail;
        }
        String header = detail.isEmpty() || detail.contains(advice.reason)
                ? "失败原因：" + advice.reason
                : "失败原因：" + advice.reason + "（" + detail + "）";
        return header + "\n下一步：" + advice.nextStep;
    }

    static boolean sameDisplayedRate(double a, double b) {
        if (a <= 0 && b <= 0) return true;
        if (a <= 0 || b <= 0) return false;
        return MainActivity.size((long) a).equals(MainActivity.size((long) b));
    }

    static boolean isTerminalProgressState(String state) {
        if (state == null) return false;
        return IncomingOfferCompletion.ended(state)
                || TransferTasksUi.taskComplete(state)
                || "已保存".equals(state)
                || "对方已校验保存".equals(state)
                || "已暂停".equals(state)
                || state.contains("失败")
                || state.contains("已取消")
                || state.contains("已拒绝")
                || state.contains("改变")
                || "本机文件已删除".equals(state);
    }

    private static Throwable rootCause(Throwable error) {
        Throwable current = error;
        while (current != null && current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private static boolean containsAny(String text, String... words) {
        if (text == null || text.isEmpty()) return false;
        for (String word : words) {
            if (word != null && !word.isEmpty() && text.contains(word)) return true;
        }
        return false;
    }

    static final class Tracker {
        private Kind lastKind = Kind.NONE;
        private String lastSummary;
        private long lastTimeMillis;

        synchronized Advice record(Throwable error, String rawMessage, boolean onlyClassified) {
            Advice advice = classify(error, rawMessage);
            if (onlyClassified && advice.kind == Kind.OTHER) return advice;
            lastKind = advice.kind;
            // 只记录分类后的通用原因与下一步，不记录聊天正文、真实路径或安全凭据。
            lastSummary = advice.sanitizedSummary();
            lastTimeMillis = System.currentTimeMillis();
            return advice;
        }

        synchronized void clear() {
            lastKind = Kind.NONE;
            lastSummary = null;
            lastTimeMillis = 0;
        }

        synchronized Kind lastKind() {
            return lastKind;
        }

        synchronized String summary() {
            if (lastSummary == null || lastSummary.isEmpty()) return "无";
            String clock = new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date(lastTimeMillis));
            return "[" + clock + "] " + lastSummary;
        }
    }
}
