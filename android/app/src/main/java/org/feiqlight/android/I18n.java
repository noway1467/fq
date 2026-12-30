package org.feiqlight.android;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.feiqlight.android.core.TransferStage;

/** 轻量双语界面文案转换（简体中文 / English），共享 assets/i18n/en.txt 词表。 */
final class I18n {
    static final String ZH = "zh";
    static final String EN = "en";
    static final String KEY = "language";

    private static final Object GATE = new Object();
    private static volatile String current = ZH;
    private static volatile Map<String, String> english;
    private static volatile Context appContext;

    private I18n() { }

    static String normalize(String value) {
        if (value != null && EN.equalsIgnoreCase(value.trim())) return EN;
        return ZH;
    }

    static String language() {
        return current;
    }

    static boolean isEnglish() {
        return EN.equals(current);
    }

    static void load(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        appContext = app != null ? app : context;
        SharedPreferences prefs = appContext.getSharedPreferences("settings", Context.MODE_PRIVATE);
        setLanguage(prefs.getString(KEY, ZH));
    }

    static void setLanguage(String value) {
        String next = normalize(value);
        current = next;
        if (EN.equals(next)) ensureLoaded();
    }

    static String t(String zh) {
        if (!isEnglish() || zh == null || zh.isEmpty()) return zh;
        String mapped = ensureLoaded().get(zh);
        return mapped != null ? mapped : zh;
    }

    static String tf(String zhTemplate, Object... args) {
        String template = t(zhTemplate);
        if (args == null || args.length == 0 || template == null || template.isEmpty()) return template;
        StringBuilder sb = new StringBuilder(template.length() + 16);
        for (int i = 0; i < template.length(); i++) {
            char c = template.charAt(i);
            if (c == '{' && i + 2 < template.length() && template.charAt(i + 2) == '}') {
                char digit = template.charAt(i + 1);
                if (digit >= '0' && digit <= '9') {
                    int idx = digit - '0';
                    if (idx < args.length) {
                        sb.append(args[idx] == null ? "" : args[idx].toString());
                        i += 2;
                        continue;
                    }
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    static String preview(String text) {
        if (!isEnglish() || text == null || text.isEmpty()) return text;
        if (text.startsWith("[文件] ")) return "[File] " + text.substring(5);
        if (text.startsWith("你：[文件] ")) return "You: [File] " + text.substring(7);
        return text;
    }

    static String shortStage(String state, int percent) {
        if (state == null) return null;
        return switch (state) {
            case "对方已校验保存" -> "对方已保存";
            case "传输中断或保存确认未送达" -> percent >= 100 ? "待对方确认" : "传输中断";
            case TransferStage.AWAITING_SAVE -> "等待对方保存";
            case TransferStage.REPLAY_AWAITING_SAVE -> "重发待确认";
            case TransferStage.REPLAY_INTERRUPTED -> "重发中断";
            default -> state;
        };
    }

    static String dynamic(String text) {
        text = shortStage(text, 0);
        if (!isEnglish() || text == null || text.isEmpty()) return text;
        Map<String, String> map = ensureLoaded();
        String exact = map.get(text);
        if (exact != null) return exact;
        if (text.indexOf('\n') >= 0) {
            String[] lines = text.split("\n", -1);
            for (int i = 0; i < lines.length; i++) lines[i] = translateLine(lines[i], map);
            return String.join("\n", lines);
        }
        return translateLine(text, map);
    }

    private static String translateLine(String line, Map<String, String> map) {
        if (line == null || line.isEmpty()) return line;
        String exact = map.get(line);
        if (exact != null) return exact;
        if (line.contains(" · ")) {
            String[] parts = line.split(" · ", -1);
            boolean changed = false;
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                String trimmed = part.trim();
                if (trimmed.isEmpty()) continue;
                String next = translateSegment(trimmed, map);
                if (!next.equals(trimmed)) {
                    int lead = 0;
                    while (lead < part.length() && Character.isWhitespace(part.charAt(lead))) lead++;
                    int end = part.length();
                    while (end > lead && Character.isWhitespace(part.charAt(end - 1))) end--;
                    parts[i] = part.substring(0, lead) + next + part.substring(end);
                    changed = true;
                }
            }
            if (changed) return String.join(" · ", parts);
        }
        return translateSegment(line, map);
    }

    private static String translateSegment(String text, Map<String, String> map) {
        if (text == null || text.isEmpty()) return text;
        String exact = map.get(text);
        if (exact != null) return exact;

        int colon = text.indexOf('：');
        if (colon > 0) {
            String head = text.substring(0, colon);
            String tail = text.substring(colon + 1);
            String mappedHead = translatePrefix(head, map);
            String mappedTail = tail.isEmpty() ? "" : translateSegment(tail, map);
            if (!mappedHead.equals(head) || !mappedTail.equals(tail)) {
                return mappedTail.isEmpty() ? mappedHead + ":" : mappedHead + ": " + mappedTail;
            }
        }

        String remaining = translateRemaining(text);
        if (remaining != null) return remaining;
        int batchSplit = text.lastIndexOf(" 等 ");
        if (batchSplit > 0 && text.endsWith(" 个文件")) {
            String count = sliceBetween(text.substring(batchSplit), " 等 ", " 个文件");
            if (isAsciiDigits(count)) {
                try {
                    int total = Integer.parseInt(count);
                    if (total >= 2) return tf("{0} 等 {1} 个文件", text.substring(0, batchSplit), total);
                } catch (NumberFormatException ignored) { }
            }
            return text;
        }
        if (text.startsWith("正在校验 ") && text.endsWith("%")) {
            String percent = sliceBetween(text, "正在校验 ", "%");
            if (isAsciiDigits(percent)) return tf("正在校验 {0}%", percent);
        }
        if (text.startsWith("对方已保存 ")) return "Peer saved " + text.substring(6);
        if (text.startsWith("已接收 ")) return "Received " + text.substring(4);
        if (text.startsWith("总进度 ")) return "Total " + text.substring(4);
        if (text.startsWith("本机保留 ")) return "Kept " + text.substring(5);
        if (text.startsWith("暂不可用 ")) return "Unavailable " + text.substring(5);
        if (text.startsWith("拒绝 ")) return "Declined " + text.substring(3);
        if (text.startsWith("取消 ")) return "Canceled " + text.substring(3);
        if (text.startsWith("接收中 ")) return "Receiving " + text.substring(4);
        if (text.startsWith("发送中 ")) return "Sending " + text.substring(4);
        if (text.startsWith("传输中 ")) return "Transferring " + text.substring(4);
        if (text.startsWith("发送给 ")) return "To " + text.substring(4);
        if (text.startsWith("来自 ")) return "From " + text.substring(3);
        if (text.startsWith("端口 ")) return "Port " + text.substring(3);
        if (text.length() > 5 && text.startsWith("已选 ") && text.endsWith(" 条")) {
            return text.substring(3, text.length() - 2) + " selected";
        }
        if (text.length() > 4 && text.startsWith("第 ") && text.endsWith(" 页")) {
            return "Page " + text.substring(2, text.length() - 2);
        }
        if (text.endsWith(" 人在线")) return text.substring(0, text.length() - 4) + " online";
        if (text.endsWith(" 个会话")) return text.substring(0, text.length() - 4) + " chats";
        if (text.endsWith(" 个文件")) return text.substring(0, text.length() - 4) + " files";
        if (text.endsWith(" 个已完成")) return text.substring(0, text.length() - 5) + " done";
        if (text.endsWith(" 条记录")) return text.substring(0, text.length() - 4) + " messages";
        if (text.endsWith(" 条匹配")) return text.substring(0, text.length() - 4) + " matches";
        if (text.endsWith(" 项")) return text.substring(0, text.length() - 2) + " items";
        if (text.endsWith(" 分钟")) {
            String value = text.substring(0, text.length() - 3);
            if (isAsciiDigits(value)) return value + " min";
        }
        if (text.endsWith(" 秒")) {
            String value = text.substring(0, text.length() - 2);
            if (isAsciiDigits(value)) return value + "s";
        }
        if (text.endsWith(" 已监听")) return text.substring(0, text.length() - 4) + " listening";
        if (text.startsWith("当前已是最新版本 ")) return "Up to date (" + text.substring(9) + ")";
        if (text.startsWith("已是最新版 ")) return "Up to date (" + text.substring(6) + ")";
        if (text.startsWith("发现新版 ")) return "Update available: " + text.substring(5);
        if (text.startsWith("检查失败（") && text.endsWith("）")) {
            return "Check failed (" + translateSegment(sliceBetween(text, "检查失败（", "）"), map) + ")";
        }
        if (text.startsWith("已收到 ") && text.endsWith(" 推送的剪贴板文本")) {
            return "Clipboard text received from " + sliceBetween(text, "已收到 ", " 推送的剪贴板文本");
        }
        if (text.startsWith("已收到 ") && text.endsWith(" 推送的剪贴板图片")) {
            return "Clipboard image received from " + sliceBetween(text, "已收到 ", " 推送的剪贴板图片");
        }
        if (text.endsWith(" 推送了剪贴板文本")) {
            return "Clipboard text from " + sliceBetween(text, "", " 推送了剪贴板文本");
        }
        if (text.endsWith(" 推送了剪贴板图片")) {
            return "Clipboard image from " + sliceBetween(text, "", " 推送了剪贴板图片");
        }
        if (text.startsWith("[文件] ")) return "[File] " + text.substring(5);
        if ("等待数据".equals(text)) return "Waiting for data";
        return text;
    }

    private static String translateRemaining(String text) {
        boolean approx = text.startsWith("剩余约 ");
        if (!approx && !text.startsWith("剩余 ")) return null;
        String rest = text.substring(approx ? 4 : 3);
        String lead = approx ? "~" : "";
        int daySep = rest.indexOf(" 天");
        if (daySep > 0) {
            String days = rest.substring(0, daySep);
            String after = rest.substring(daySep + 2);
            if (isAsciiDigits(days)) {
                if (after.isEmpty()) return lead + days + "d left";
                if (after.startsWith(" ") && after.endsWith(" 小时")) {
                    String hours = sliceBetween(after, " ", " 小时");
                    if (isAsciiDigits(hours)) return lead + days + "d " + hours + " hr left";
                }
            }
        }
        int hourSep = rest.indexOf(" 小时");
        if (hourSep > 0) {
            String hours = rest.substring(0, hourSep);
            String after = rest.substring(hourSep + 3);
            if (isAsciiDigits(hours)) {
                if (after.isEmpty()) return lead + hours + " hr left";
                if (after.startsWith(" ") && after.endsWith(" 分钟")) {
                    String mins = sliceBetween(after, " ", " 分钟");
                    if (isAsciiDigits(mins)) return lead + hours + " hr " + mins + " min left";
                }
            }
        }
        if (rest.endsWith(" 分钟")) {
            String value = rest.substring(0, rest.length() - 3);
            if (isAsciiDigits(value)) return lead + value + " min left";
        }
        if (rest.endsWith(" 秒")) {
            String value = rest.substring(0, rest.length() - 2);
            if (isAsciiDigits(value)) return lead + value + "s left";
        }
        if (rest.endsWith(" 个")) {
            String value = rest.substring(0, rest.length() - 2);
            if (isAsciiDigits(value)) return lead + value + " left";
        }
        return null;
    }

    private static boolean isAsciiDigits(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static String sliceBetween(String text, String prefix, String suffix) {
        int end = text.length() - suffix.length();
        return end <= prefix.length() ? "" : text.substring(prefix.length(), end);
    }

    private static String translatePrefix(String head, Map<String, String> map) {
        String exact = map.get(head);
        if (exact != null) return exact;
        switch (head) {
            case "当前网络": return "Network";
            case "监听端口": return "Listening";
            case "最近失败": return "Last error";
            case "最近检查": return "Last check";
            case "上次成功": return "Last success";
            case "无法启动连接": return "Failed to connect";
            case "文件操作未完成": return "File action failed";
            case "分享内容无效": return "Invalid shared content";
            case "诊断读取失败": return "Failed to read logs";
            case "诊断清除失败": return "Failed to clear logs";
            case "预览失败": return "Preview failed";
            case "清理未完成": return "Cleanup failed";
            case "操作未完成": return "Action failed";
            case "关联未完成": return "Merge failed";
            case "导入未完成": return "Import failed";
            case "无法检查已接收文件": return "Cannot check received file";
            case "文件夹授权失败": return "Folder permission failed";
            case "文件授权失败": return "File permission failed";
            case "手机远控未开启": return "Phone remote failed";
            case "失败原因": return "Reason";
            case "下一步": return "Next";
            case "关联旧会话": return "Merge old chat";
            case "选择联系人": return "Select contacts";
            case "内置头像": return "Avatar";
            case "剪贴板未同步": return "Clipboard sync failed";
            case "剪贴板图片未同步": return "Clipboard image sync failed";
            case "图片剪贴板暂存未清理": return "Clipboard image cleanup failed";
            case "目录授权失败": return "Folder permission failed";
            case "头像未更改": return "Avatar not changed";
            default:
                if (head.endsWith(" 的剪贴板未同步")) {
                    return "Clipboard sync failed for " + sliceBetween(head, "", " 的剪贴板未同步");
                }
                return head;
        }
    }

    private static Map<String, String> ensureLoaded() {
        Map<String, String> map = english;
        if (map != null) return map;
        synchronized (GATE) {
            if (english != null) return english;
            Map<String, String> loaded = new HashMap<>();
            try (InputStream stream = openEnglishStream()) {
                if (stream != null) parseStream(stream, loaded);
            } catch (IOException ignored) {
            }
            english = loaded;
            return loaded;
        }
    }

    private static InputStream openEnglishStream() throws IOException {
        Context ctx = appContext;
        if (ctx != null) {
            try {
                return ctx.getAssets().open("en.txt");
            } catch (IOException ignored) {
            }
        }
        String[] paths = {"assets/i18n/en.txt", "../assets/i18n/en.txt", "../../assets/i18n/en.txt"};
        for (String path : paths) {
            File file = new File(path);
            if (file.isFile()) return new FileInputStream(file);
        }
        return null;
    }

    private static void parseStream(InputStream stream, Map<String, String> target) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                int tab = line.indexOf('\t');
                if (tab <= 0) continue;
                String key = unescape(line.substring(0, tab));
                String val = unescape(line.substring(tab + 1));
                target.put(key, val);
            }
        }
    }

    private static String unescape(String text) {
        if (text.indexOf('\\') < 0) return text;
        return text.replace("\\n", "\n").replace("\\t", "\t").replace("\\\\", "\\");
    }
}
