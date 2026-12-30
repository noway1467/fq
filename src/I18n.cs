using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Reflection;
using System.Text;
using System.Text.RegularExpressions;

namespace FeiqLight
{
    public static class I18n
    {
        public const string Zh = "zh";
        public const string En = "en";

        private static readonly object Gate = new object();
        private static readonly Regex BatchFilesPattern = new Regex(@"^(.+) 等 (\d+) 个文件$", RegexOptions.Compiled);
        private static readonly Regex RemainingDaysPattern =
            new Regex(@"^(\d+) 天(?: (\d+) 小时)?$", RegexOptions.Compiled);
        private static readonly Regex RemainingHoursPattern =
            new Regex(@"^(\d+) 小时(?: (\d+) 分钟)?$", RegexOptions.Compiled);
        private static readonly Regex DeletedHistoryPattern =
            new Regex(@"^已删除 (\d+) 条聊天记录，已接收文件与原件保留。?$", RegexOptions.Compiled);
        private static readonly Regex WinErrorPattern =
            new Regex(@"^(.+?)（Windows 错误 (\d+)）$", RegexOptions.Compiled);
        private static volatile string language = Zh;
        private static volatile Dictionary<string, string> english;

        public static event Action Changed;

        public static string Language { get { return language; } }
        public static bool IsEnglish { get { return language == En; } }

        public static string Normalize(string value)
        {
            if (!String.IsNullOrEmpty(value) &&
                String.Equals(value.Trim(), En, StringComparison.OrdinalIgnoreCase))
            {
                return En;
            }
            return Zh;
        }

        public static void Configure(string value)
        {
            string next = Normalize(value);
            if (next == language) return;
            language = next;
            if (next == En) EnsureLoaded();
            Action handler = Changed;
            if (handler != null) handler();
        }

        public static string T(string zh)
        {
            if (!IsEnglish || String.IsNullOrEmpty(zh)) return zh;
            string translated;
            if (EnsureLoaded().TryGetValue(zh, out translated)) return translated;
            return zh;
        }

        public static string Tf(string zhTemplate, params object[] args)
        {
            string template = T(zhTemplate);
            if (args == null || args.Length == 0 || String.IsNullOrEmpty(template)) return template;
            return FormatSafe(template, args);
        }

        public static string Preview(string text)
        {
            if (!IsEnglish || String.IsNullOrEmpty(text)) return text;
            if (text.StartsWith("[文件] ", StringComparison.Ordinal))
                return "[File] " + text.Substring(5);
            if (text.StartsWith("你：[文件] ", StringComparison.Ordinal))
                return "You: [File] " + text.Substring(7);
            return text;
        }

        public static string Dynamic(string text)
        {
            if (!IsEnglish || String.IsNullOrEmpty(text)) return text;
            string exact;
            if (EnsureLoaded().TryGetValue(text, out exact)) return exact;
            if (text.IndexOf('\n') >= 0)
            {
                string[] lines = text.Split('\n');
                for (int i = 0; i < lines.Length; i++) lines[i] = TranslateLine(lines[i]);
                return String.Join("\n", lines);
            }
            return TranslateLine(text);
        }

        private static string TranslateLine(string line)
        {
            if (String.IsNullOrEmpty(line)) return line;
            string exact;
            Dictionary<string, string> map = EnsureLoaded();
            if (map.TryGetValue(line, out exact)) return exact;

            if (line.IndexOf(" · ", StringComparison.Ordinal) >= 0)
            {
                string[] parts = line.Split(new[] { " · " }, StringSplitOptions.None);
                bool changed = false;
                for (int i = 0; i < parts.Length; i++)
                {
                    string part = parts[i];
                    string trimmed = part.Trim();
                    if (trimmed.Length == 0) continue;
                    string next = TranslateSegment(trimmed, map);
                    if (!String.Equals(next, trimmed, StringComparison.Ordinal))
                    {
                        int lead = part.Length - part.TrimStart().Length;
                        int trail = part.Length - part.TrimEnd().Length;
                        parts[i] = part.Substring(0, lead) + next + part.Substring(part.Length - trail);
                        changed = true;
                    }
                }
                if (changed) return String.Join(" · ", parts);
            }
            return TranslateSegment(line, map);
        }

        private static string TranslateSegment(string text, Dictionary<string, string> map)
        {
            if (String.IsNullOrEmpty(text)) return text;
            string exact;
            if (map.TryGetValue(text, out exact)) return exact;

            int colon = text.IndexOf('：');
            if (colon > 0)
            {
                string head = text.Substring(0, colon);
                string tail = text.Substring(colon + 1);
                string mappedHead = TranslatePrefix(head, map);
                string mappedTail = tail.Length == 0 ? "" : TranslateSegment(tail, map);
                if (!String.Equals(mappedHead, head, StringComparison.Ordinal) ||
                    !String.Equals(mappedTail, tail, StringComparison.Ordinal))
                {
                    return mappedTail.Length == 0 ? mappedHead + ":" : mappedHead + ": " + mappedTail;
                }
            }

            string remaining = TranslateRemaining(text);
            if (remaining != null) return remaining;
            Match batchFiles = BatchFilesPattern.Match(text);
            int batchCount;
            if (batchFiles.Success && Int32.TryParse(batchFiles.Groups[2].Value, out batchCount) && batchCount >= 2)
            {
                return Tf("{0} 等 {1} 个文件", batchFiles.Groups[1].Value, batchCount);
            }
            if (text.StartsWith("正在校验 ", StringComparison.Ordinal) && text.EndsWith("%", StringComparison.Ordinal))
            {
                string percent = SliceBetween(text, "正在校验 ", "%");
                if (IsAsciiDigits(percent)) return Tf("正在校验 {0}%", percent);
            }
            Match deletedHistory = DeletedHistoryPattern.Match(text);
            if (deletedHistory.Success)
            {
                return "Deleted " + deletedHistory.Groups[1].Value
                    + " messages; saved files and originals kept.";
            }
            if (text.StartsWith("对方已保存 ", StringComparison.Ordinal))
                return "Peer saved " + text.Substring(6);
            if (text.StartsWith("已接收 ", StringComparison.Ordinal))
                return "Received " + text.Substring(4);
            if (text.StartsWith("总进度 ", StringComparison.Ordinal))
                return "Total " + text.Substring(4);
            if (text.StartsWith("本机保留 ", StringComparison.Ordinal))
                return "Kept " + text.Substring(5);
            if (text.StartsWith("暂不可用 ", StringComparison.Ordinal))
                return "Unavailable " + text.Substring(5);
            if (text.StartsWith("拒绝 ", StringComparison.Ordinal))
                return "Declined " + text.Substring(3);
            if (text.StartsWith("取消 ", StringComparison.Ordinal))
                return "Canceled " + text.Substring(3);
            if (text.StartsWith("接收中 ", StringComparison.Ordinal))
                return "Receiving " + text.Substring(4);
            if (text.StartsWith("发送中 ", StringComparison.Ordinal))
                return "Sending " + text.Substring(4);
            if (text.StartsWith("传输中 ", StringComparison.Ordinal))
                return "Transferring " + text.Substring(4);
            if (text.StartsWith("发送给 ", StringComparison.Ordinal))
                return "To " + text.Substring(4);
            if (text.StartsWith("来自 ", StringComparison.Ordinal))
                return "From " + text.Substring(3);
            if (text.StartsWith("端口 ", StringComparison.Ordinal))
                return "Port " + text.Substring(3);
            if (text.StartsWith("共享中", StringComparison.Ordinal))
                return "Sharing" + text.Substring(3);
            if (text.StartsWith("已停止", StringComparison.Ordinal))
                return "Stopped" + text.Substring(3);
            if (text.Length > 5 && text.StartsWith("已选 ", StringComparison.Ordinal) &&
                text.EndsWith(" 条", StringComparison.Ordinal))
                return text.Substring(3, text.Length - 5) + " selected";
            if (text.Length > 4 && text.StartsWith("第 ", StringComparison.Ordinal) &&
                text.EndsWith(" 页", StringComparison.Ordinal))
                return "Page " + text.Substring(2, text.Length - 4);
            if (text.EndsWith(" 人在线", StringComparison.Ordinal))
                return text.Substring(0, text.Length - 4) + " online";
            if (text.EndsWith(" 个会话", StringComparison.Ordinal))
                return text.Substring(0, text.Length - 4) + " chats";
            if (text.EndsWith(" 个文件", StringComparison.Ordinal))
                return text.Substring(0, text.Length - 4) + " files";
            if (text.EndsWith(" 个已完成", StringComparison.Ordinal))
                return text.Substring(0, text.Length - 5) + " done";
            if (text.EndsWith(" 条记录", StringComparison.Ordinal))
                return text.Substring(0, text.Length - 4) + " messages";
            if (text.EndsWith(" 条匹配", StringComparison.Ordinal))
                return text.Substring(0, text.Length - 4) + " matches";
            if (text.EndsWith(" 项", StringComparison.Ordinal))
                return text.Substring(0, text.Length - 2) + " items";
            if (text.EndsWith(" 分钟", StringComparison.Ordinal))
            {
                string value = text.Substring(0, text.Length - 3);
                if (IsAsciiDigits(value)) return value + " min";
            }
            if (text.EndsWith(" 秒", StringComparison.Ordinal))
            {
                string value = text.Substring(0, text.Length - 2);
                if (IsAsciiDigits(value)) return value + "s";
            }
            if (text.EndsWith(" 已监听", StringComparison.Ordinal))
                return text.Substring(0, text.Length - 4) + " listening";
            if (text.StartsWith("当前已是最新版本 ", StringComparison.Ordinal))
                return "Up to date (" + text.Substring(9) + ")";
            if (text.StartsWith("已是最新版 ", StringComparison.Ordinal))
                return "Up to date (" + text.Substring(6) + ")";
            if (text.StartsWith("发现新版 ", StringComparison.Ordinal))
                return "Update available: " + text.Substring(5);
            if (text.StartsWith("检查失败（", StringComparison.Ordinal) && text.EndsWith("）", StringComparison.Ordinal))
                return "Check failed (" + TranslateSegment(SliceBetween(text, "检查失败（", "）"), map) + ")";
            if (text.StartsWith("已收到 ", StringComparison.Ordinal) && text.EndsWith(" 推送的剪贴板文本", StringComparison.Ordinal))
                return "Clipboard text received from " + SliceBetween(text, "已收到 ", " 推送的剪贴板文本");
            if (text.StartsWith("已收到 ", StringComparison.Ordinal) && text.EndsWith(" 推送的剪贴板图片", StringComparison.Ordinal))
                return "Clipboard image received from " + SliceBetween(text, "已收到 ", " 推送的剪贴板图片");
            if (text.EndsWith(" 推送了剪贴板文本", StringComparison.Ordinal))
                return "Clipboard text from " + SliceBetween(text, "", " 推送了剪贴板文本");
            if (text.EndsWith(" 推送了剪贴板图片", StringComparison.Ordinal))
                return "Clipboard image from " + SliceBetween(text, "", " 推送了剪贴板图片");
            if (text.EndsWith("，保留断点", StringComparison.Ordinal))
                return TranslateSegment(SliceBetween(text, "", "，保留断点"), map) + ", checkpoint kept";
            if (text.StartsWith("待接收文件已达设置上限 ", StringComparison.Ordinal) &&
                text.EndsWith("，可调大上限后从传输任务继续。", StringComparison.Ordinal))
            {
                return "Pending file limit (" + SliceBetween(text, "待接收文件已达设置上限 ", "，可调大上限后从传输任务继续。") +
                    ") reached; raise limit and resume in Transfers.";
            }
            if (text.StartsWith("已重新发起当前范围 ", StringComparison.Ordinal) &&
                text.EndsWith(" 项失败任务。", StringComparison.Ordinal))
            {
                return "Retried " + SliceBetween(text, "已重新发起当前范围 ", " 项失败任务。") + " failed tasks.";
            }
            if (text.StartsWith("已取消当前范围 ", StringComparison.Ordinal) &&
                text.EndsWith(" 项未完成任务。", StringComparison.Ordinal))
            {
                return "Canceled " + SliceBetween(text, "已取消当前范围 ", " 项未完成任务。") + " active tasks.";
            }
            if (text.StartsWith("重新发送给“", StringComparison.Ordinal) && text.EndsWith("”？", StringComparison.Ordinal))
                return "Resend to \"" + SliceBetween(text, "重新发送给“", "”？") + "\"?";
            if (text.StartsWith("已删除 ", StringComparison.Ordinal) &&
                text.EndsWith(" 项附件记录。", StringComparison.Ordinal))
            {
                return "Deleted " + SliceBetween(text, "已删除 ", " 项附件记录。") + " file records.";
            }
            if (text.StartsWith("[文件] ", StringComparison.Ordinal))
                return "[File] " + text.Substring(5);

            Match m = WinErrorPattern.Match(text);
            if (m.Success)
            {
                string prefix = TranslatePrefix(m.Groups[1].Value, map);
                return prefix + " (Windows error " + m.Groups[2].Value + ")";
            }
            return text;
        }

        private static string TranslateRemaining(string text)
        {
            bool approx = text.StartsWith("剩余约 ", StringComparison.Ordinal);
            if (!approx && !text.StartsWith("剩余 ", StringComparison.Ordinal)) return null;
            string rest = text.Substring(approx ? 4 : 3);
            string lead = approx ? "~" : "";
            Match m = RemainingDaysPattern.Match(rest);
            if (m.Success)
            {
                string hours = m.Groups[2].Success ? " " + m.Groups[2].Value + " hr" : "";
                return lead + m.Groups[1].Value + "d" + hours + " left";
            }
            m = RemainingHoursPattern.Match(rest);
            if (m.Success)
            {
                string mins = m.Groups[2].Success ? " " + m.Groups[2].Value + " min" : "";
                return lead + m.Groups[1].Value + " hr" + mins + " left";
            }
            if (rest.EndsWith(" 分钟", StringComparison.Ordinal))
            {
                string value = rest.Substring(0, rest.Length - 3);
                if (IsAsciiDigits(value)) return lead + value + " min left";
            }
            if (rest.EndsWith(" 秒", StringComparison.Ordinal))
            {
                string value = rest.Substring(0, rest.Length - 2);
                if (IsAsciiDigits(value)) return lead + value + "s left";
            }
            if (rest.EndsWith(" 个", StringComparison.Ordinal))
            {
                string value = rest.Substring(0, rest.Length - 2);
                if (IsAsciiDigits(value)) return lead + value + " left";
            }
            return null;
        }

        private static bool IsAsciiDigits(string value)
        {
            if (String.IsNullOrEmpty(value)) return false;
            for (int i = 0; i < value.Length; i++)
            {
                if (value[i] < '0' || value[i] > '9') return false;
            }
            return true;
        }

        private static string SliceBetween(string text, string prefix, string suffix)
        {
            int len = text.Length - prefix.Length - suffix.Length;
            return len <= 0 ? "" : text.Substring(prefix.Length, len);
        }

        private static string TranslatePrefix(string head, Dictionary<string, string> map)
        {
            string exact;
            if (map.TryGetValue(head, out exact)) return exact;
            switch (head)
            {
                case "当前网络": return "Network";
                case "监听端口": return "Listening";
                case "最近失败": return "Last error";
                case "最近检查": return "Last check";
                case "上次成功": return "Last success";
                case "资料目录": return "Data folder";
                case "设置保存失败": return "Save failed";
                case "主题保存失败": return "Theme save failed";
                case "字号保存失败": return "Font size save failed";
                case "刷新失败": return "Refresh failed";
                case "保存目录不可用": return "Folder unavailable";
                case "文件已保存": return "Saved";
                case "已删除文件": return "Deleted";
                case "接收文件未完成": return "Receive failed";
                case "接收失败": return "Receive failed";
                case "接收未完成": return "Receive failed";
                case "拒绝文件未完成": return "Decline failed";
                case "取消发送未完成": return "Cancel failed";
                case "自动接收失败": return "Auto-receive failed";
                case "聊天记录保存失败": return "History save failed";
                case "记录保存失败": return "History save failed";
                case "草稿保存失败": return "Draft save failed";
                case "会话资料保存失败": return "Contact save failed";
                case "窗口状态保存失败": return "Window save failed";
                case "传输窗口状态保存失败": return "Transfer window save failed";
                case "临时传输窗口状态保存失败": return "Web Drop window save failed";
                case "临时传输未开启": return "Web Drop failed";
                case "临时传输配置保存失败": return "Web Drop config save failed";
                case "无法打开浏览器显示二维码": return "Cannot open browser for QR code";
                case "无法选择文件夹": return "Cannot select folder";
                case "文件夹不存在或已被移动": return "Folder does not exist or was moved";
                case "本机文件已移动或删除": return "Local file moved or deleted";
                case "本机原文件已移动或删除": return "Original file moved or deleted";
                case "文件已删除或不可用": return "File deleted or unavailable";
                case "共享与远控未恢复": return "Share & Remote restore failed";
                case "开机自启动更新失败": return "Startup update failed";
                case "启动项读取失败，其他设置仍可保存": return "Startup read failed; other settings still save";
                case "系统分享未完成": return "System share failed";
                case "发送到入口更新失败": return "Send To update failed";
                case "自动检查更新未完成": return "Auto update check failed";
                case "操作未完成": return "Action failed";
                case "读取失败": return "Read failed";
                case "搜索失败": return "Search failed";
                case "预览失败": return "Preview failed";
                case "转发未完成": return "Forward failed";
                case "发送未完成": return "Send failed";
                case "文字未发送，草稿保留": return "Text not sent; draft kept";
                case "任务未完成": return "Task failed";
                case "无法定位": return "Cannot locate";
                case "批量取消未完成": return "Batch cancel failed";
                case "控制端": return "Controller";
                case "失败原因": return "Reason";
                case "下一步": return "Next";
                case "快捷键注册失败": return "Hotkey register failed";
                case "原快捷键释放失败": return "Previous hotkey release failed";
                case "未知参数": return "Unknown argument";
                case "附件草稿未保存，原副本保留": return "Attachment draft not saved; original kept";
                case "对方已取消发送；断点清理未完成": return "Sender canceled; checkpoint cleanup failed";
                case "对方已取消发送；本地处理未完成": return "Sender canceled; local cleanup failed";
                case "记录已删除，部分断点未能清理": return "Record deleted; some checkpoints remain";
                case "已本地拒收；断点清理未完成": return "Declined locally; checkpoint cleanup failed";
                case "设备身份核对未通过": return "Device identity mismatch";
                case "保存目录不可访问，请检查权限": return "Save folder inaccessible; check permissions";
                case "已迁移并切换保存位置。原副本保留在": return "History migrated; original kept at";
                default: return head;
            }
        }

        private static string FormatSafe(string template, object[] args)
        {
            var sb = new StringBuilder(template.Length + 16);
            for (int i = 0; i < template.Length; i++)
            {
                if (template[i] == '{' && i + 2 < template.Length &&
                    template[i + 1] >= '0' && template[i + 1] <= '9' && template[i + 2] == '}')
                {
                    int index = template[i + 1] - '0';
                    if (index < args.Length)
                    {
                        sb.Append(Convert.ToString(args[index], CultureInfo.InvariantCulture));
                        i += 2;
                        continue;
                    }
                }
                sb.Append(template[i]);
            }
            return sb.ToString();
        }

        private static Dictionary<string, string> EnsureLoaded()
        {
            Dictionary<string, string> current = english;
            if (current != null) return current;
            lock (Gate)
            {
                if (english != null) return english;
                var loaded = new Dictionary<string, string>(StringComparer.Ordinal);
                using (Stream stream = OpenEnglishStream())
                {
                    if (stream != null) ParseStream(stream, loaded);
                }
                english = loaded;
                return loaded;
            }
        }

        private static Stream OpenEnglishStream()
        {
            Stream embedded = typeof(I18n).Assembly.GetManifestResourceStream("FeiqLight.I18n.en.txt");
            if (embedded != null) return embedded;
            string[] roots = { AppDomain.CurrentDomain.BaseDirectory, Environment.CurrentDirectory };
            foreach (string start in roots)
            {
                string dir = start;
                for (int depth = 0; depth < 6 && !String.IsNullOrEmpty(dir); depth++)
                {
                    string candidate = Path.Combine(dir, "assets", "i18n", "en.txt");
                    if (File.Exists(candidate)) return File.OpenRead(candidate);
                    dir = Path.GetDirectoryName(dir);
                }
            }
            return null;
        }

        private static void ParseStream(Stream stream, Dictionary<string, string> target)
        {
            using (var reader = new StreamReader(stream, Encoding.UTF8))
            {
                string line;
                while ((line = reader.ReadLine()) != null)
                {
                    if (line.Length == 0 || line[0] == '#') continue;
                    int tab = line.IndexOf('\t');
                    if (tab <= 0) continue;
                    string key = Unescape(line.Substring(0, tab));
                    string val = Unescape(line.Substring(tab + 1));
                    target[key] = val;
                }
            }
        }

        public static bool DestructiveMenu(string text)
        {
            if (String.IsNullOrEmpty(text)) return false;
            return text == "Quit" || text == "Disconnect" || text == "Del Files" ||
                text.StartsWith("Delete", StringComparison.Ordinal) ||
                text.StartsWith("Clear Chat", StringComparison.Ordinal) ||
                text.StartsWith("Decline", StringComparison.Ordinal) ||
                text.StartsWith("Remove Contact", StringComparison.Ordinal) ||
                text.StartsWith("Revoke", StringComparison.Ordinal);
        }

        public static string MenuGlyph(string text)
        {
            if (String.IsNullOrEmpty(text)) return "";
            if (text.IndexOf("Clipboard", StringComparison.OrdinalIgnoreCase) >= 0) return "paste";
            if (text.IndexOf("Media", StringComparison.OrdinalIgnoreCase) >= 0) return "folder";
            if (text == "Reply") return "quote";
            if (text.StartsWith("Copy Path", StringComparison.Ordinal)) return "link";
            if (text.StartsWith("Copy", StringComparison.Ordinal)) return "copy";
            if (text == "Cut") return "cut";
            if (text == "Paste") return "paste";
            if (text == "Undo") return "undo";
            if (text == "Select" || text == "Select Messages") return "multi-select";
            if (text.StartsWith("Select All", StringComparison.Ordinal)) return "select";
            if (text == "Exit Select") return "close";
            if (text.StartsWith("Pause", StringComparison.Ordinal)) return "pause";
            if (text.StartsWith("Resume", StringComparison.Ordinal)) return "play";
            if (text == "Delete" || text == "Del Files" || text.StartsWith("Delete ", StringComparison.Ordinal)) return "trash";
            if (text.StartsWith("View Full", StringComparison.Ordinal) || text == "Full Text") return "doc";
            if (text.IndexOf("Transfer", StringComparison.OrdinalIgnoreCase) >= 0) return "transfer";
            if (text.IndexOf("Web Drop", StringComparison.OrdinalIgnoreCase) >= 0) return "link";
            if (text.IndexOf("Shared Files", StringComparison.OrdinalIgnoreCase) >= 0) return "folder";
            if (text.IndexOf("Share & Remote", StringComparison.OrdinalIgnoreCase) >= 0 ||
                text.IndexOf("Remote", StringComparison.OrdinalIgnoreCase) >= 0) return "monitor";
            if (text.IndexOf("Folder", StringComparison.OrdinalIgnoreCase) >= 0 ||
                text.IndexOf("Location", StringComparison.OrdinalIgnoreCase) >= 0) return "folder";
            if (text.StartsWith("Open With", StringComparison.Ordinal)) return "apps";
            if (text == "Open File") return "open";
            if (text == "Open" || text == "Open Chat") return "chat";
            if (text.IndexOf("Forward", StringComparison.OrdinalIgnoreCase) >= 0) return "forward";
            if (text.StartsWith("Check Updates", StringComparison.Ordinal) || text == "Refresh" ||
                text.StartsWith("Resend", StringComparison.Ordinal)) return "refresh";
            if (text == "Send File") return "clip";
            if (text.StartsWith("Receive", StringComparison.Ordinal)) return "download";
            if (text.IndexOf("Alias", StringComparison.OrdinalIgnoreCase) >= 0) return "edit";
            if (text.IndexOf("Hidden", StringComparison.OrdinalIgnoreCase) >= 0) return "people";
            if (text.IndexOf("Add Contact", StringComparison.OrdinalIgnoreCase) >= 0) return "user-plus";
            if (text.IndexOf("Manage Chat", StringComparison.OrdinalIgnoreCase) >= 0 ||
                text.IndexOf("Contact", StringComparison.OrdinalIgnoreCase) >= 0)
            {
                return DestructiveMenu(text) ? "trash" : "person";
            }
            if (text.StartsWith("Clear", StringComparison.Ordinal)) return "eraser";
            if (text.IndexOf("Appearance", StringComparison.OrdinalIgnoreCase) >= 0) return "palette";
            if (text.IndexOf("History", StringComparison.OrdinalIgnoreCase) >= 0 ||
                text.IndexOf("Merge Old", StringComparison.OrdinalIgnoreCase) >= 0) return "history";
            if (text.IndexOf("Settings", StringComparison.OrdinalIgnoreCase) >= 0) return "settings";
            if (text.IndexOf("Pin", StringComparison.OrdinalIgnoreCase) >= 0) return "pin";
            if (text == "About") return "info";
            if (text == "Quit") return "power";
            if (text.StartsWith("Add", StringComparison.Ordinal)) return "plus";
            if (text.StartsWith("Cancel", StringComparison.Ordinal) || text.StartsWith("Close", StringComparison.Ordinal) ||
                DestructiveMenu(text)) return "close";
            return "";
        }

        private static string Unescape(string text)
        {
            if (text.IndexOf('\\') < 0) return text;
            return text.Replace("\\n", "\n").Replace("\\t", "\t").Replace("\\\\", "\\");
        }
    }
}
