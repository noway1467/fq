using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using FeiqLight.Tests;

namespace FeiqLight
{
    internal static partial class PerformanceExperienceTests
    {
        private static void CheckUpdateNotesDpi(string root)
        {
            string output = NewDir(root, "update-render");
            string notes = string.Join("\n", Enumerable.Range(1, 24)
                .Select(index => "• 功能 " + index + "：中文 English，检查窗口缩放后末尾内容是否可见。"));
            FieldInfo controlDpi = typeof(Control).GetField("deviceDpi", BindingFlags.Instance | BindingFlags.NonPublic);
            FieldInfo systemDpi = typeof(Control).Assembly.GetType("System.Windows.Forms.DpiHelper")
                .GetField("deviceDpi", BindingFlags.Static | BindingFlags.NonPublic);
            object originalDpi = systemDpi.GetValue(null);
            try
            {
                foreach (bool dark in new[] { false, true })
                {
                    Theme.Configure(dark, "blue");
                    foreach (int dpi in new[] { 96, 144, 192 })
                    {
                        using (var view = new UpdateDialog.NotesScrollView(UpdateDialog.ParseEntries(notes), notes))
                        {
                            systemDpi.SetValue(null, (double)dpi);
                            controlDpi.SetValue(view, dpi);
                            view.BackColor = Theme.Ice;
                            view.Size = new Size(420, 5000);
                            view.CreateControl();
                            view.RevealScrollbar();
                            using (var image = new Bitmap(view.Width, view.Height))
                            {
                                view.DrawToBitmap(image, view.ClientRectangle);
                                int bottom = 0;
                                for (int y = image.Height - 1; y >= 0 && bottom == 0; y--)
                                {
                                    for (int x = 0; x < image.Width - 40; x++)
                                    {
                                        if (image.GetPixel(x, y).ToArgb() == view.BackColor.ToArgb()) continue;
                                        bottom = y + 1;
                                        break;
                                    }
                                }
                                Check(bottom > 0 && bottom <= view.AutoScrollMinSize.Height,
                                    "更新日志滚动范围未覆盖实际绘制末尾：DPI=" + dpi
                                    + "，范围=" + view.AutoScrollMinSize.Height + "，绘制底部=" + bottom);
                            }
                            view.Size = new Size(420, 220);
                            view.AutoScrollPosition = new Point(0, Int32.MaxValue);
                            using (var tail = new Bitmap(view.Width, view.Height))
                            {
                                view.DrawToBitmap(tail, view.ClientRectangle);
                                tail.Save(Path.Combine(output, "update-tail-" + dpi + "-" + dark + ".png"));
                            }
                        }
                    }
                    systemDpi.SetValue(null, originalDpi);
                    using (UpdateDialog dialog = UpdatePrompt.CreateNewVersionDialog(new UpdateChecker
                    {
                        Version = new Version(9, 0, 0), Notes = notes, Page = AboutDialog.RepositoryUrl
                    }))
                    {
                        dialog.Show();
                        Pump(40);
                        dialog.NotesView.AutoScrollPosition = new Point(0, Int32.MaxValue);
                        int offset = dialog.NotesView.AutoScrollPosition.Y;
                        Theme.Change(!dark, "blue");
                        Pump(20);
                        Check(dialog.NotesView.BackColor == Theme.Ice
                            && dialog.NotesView.AutoScrollPosition.Y == offset, "切换主题丢失日志底色或阅读位置");
                        Theme.Change(dark, "blue");
                        Check(Descendants(dialog).OfType<Button>().Where(button =>
                            button.Text == "取消" || button.Text == "打开下载页").All(button =>
                                button.Visible && button.Enabled && button.Parent.ClientRectangle.Contains(button.Bounds)),
                            "主题切换后更新操作按钮被裁切");
                        using (var image = new Bitmap(dialog.Width, dialog.Height))
                        {
                            dialog.DrawToBitmap(image, new Rectangle(Point.Empty, dialog.Size));
                            image.Save(Path.Combine(output, "update-dialog-" + dark + ".png"));
                        }
                    }
                }
            }
            finally
            {
                systemDpi.SetValue(null, originalDpi);
                Theme.Configure(false, "blue");
            }
            Console.WriteLine("UPDATE_RENDER " + output);
        }

        private static void TestU4UpdateStatusAndDisplayNotify(string root)
        {
            string dir = NewDir(root, "u4");
            string sampleJson = "{\"tag_name\":\"v9.0.0\",\"html_url\":\"" + AboutDialog.RepositoryUrl
                + "/releases/tag/v9.0.0\",\"draft\":false,\"prerelease\":false,"
                + "\"body\":\"### 更新内容\\r\\n- **修复连接**：兼容 `TLS 1.2` 与 [说明](https://example.com/a)\\r\\n\\r\\n\\r\\n- **状态保护**：切网不恢复旧在线\"}";
            UpdateChecker parsed = UpdateChecker.Parse(sampleJson);
            Check(parsed.Notes == "更新内容\n• 修复连接：兼容 TLS 1.2 与 说明\n\n• 状态保护：切网不恢复旧在线",
                "U4: 更新日志解析异常: " + parsed.Notes);
            string nullBodyJson = "{\"tag_name\":\"v9.0.0\",\"html_url\":\"" + AboutDialog.RepositoryUrl
                + "/releases/tag/v9.0.0\",\"draft\":false,\"prerelease\":false,\"body\":null}";
            Check(UpdateChecker.Parse(nullBodyJson).Notes == "", "U4: null 更新日志应为空");
            Check(UpdateChecker.NormalizeNotes(new string('A', 4050)).Length == 4000, "U4: 超长更新日志未截断");

            DateTime now = new DateTime(2026, 12, 15, 10, 0, 0, DateTimeKind.Utc);
            int step = 0;
            var checks = new UpdateChecks(dir, () =>
            {
                step++;
                if (step == 1) return parsed;
                throw new IOException("网络已断开");
            }, () => now);

            // 1) 首次打开
            Check(checks.StatusSummary(UpdatePrompt.CurrentVersion) == "最近检查：尚未检查", "U4: 首次状态应为尚未检查");

            // 2) 成功检查（手动检查但假设提前关窗未调用 Notified）
            UpdateChecker first = checks.Check(true).GetAwaiter().GetResult();
            Check(checks.Unseen(UpdatePrompt.CurrentVersion) != null, "U4: 提前关窗未展示时不应记为已提醒");
            string okSummary = checks.StatusSummary(UpdatePrompt.CurrentVersion);
            Check(okSummary.Contains("发现新版 9.0.0") && okSummary.Contains("2026-12-15"), "U4: 成功状态缺少时间或版本: " + okSummary);
            Check(!checks.Due, "U4: 成功后 24 小时内不应重复自动检查");

            // 3) 断网失败 -> 显示失败时间与原因，且不覆盖上次成功版本 9.0.0 与更新日志，未展示的 9.0.0 仍可提醒
            now = now.AddMinutes(20);
            bool threw = false;
            try { checks.Check(true).GetAwaiter().GetResult(); }
            catch (IOException) { threw = true; }
            Check(threw, "U4: 模拟断网失败未抛异常");
            string failSummary = checks.StatusSummary(UpdatePrompt.CurrentVersion);
            Check(failSummary.Contains("检查失败") && failSummary.Contains("上次成功") && failSummary.Contains("9.0.0"),
                "U4: 失败后覆盖了上次成功版本或缺少失败提示: " + failSummary);
            UpdateChecker unseenAfterFail = checks.Unseen(UpdatePrompt.CurrentVersion);
            Check(unseenAfterFail != null && unseenAfterFail.Version.ToString() == "9.0.0"
                && unseenAfterFail.Notes == parsed.Notes,
                "U4: 失败后未展示的新版或更新日志丢失");

            // 4) 重启恢复状态 + 弹窗展示更新日志 + 展示后同版去重
            var reloaded = new UpdateChecks(dir, () => first, () => now);
            UpdateChecker restored = reloaded.Unseen(UpdatePrompt.CurrentVersion);
            Check(restored != null && restored.Notes == parsed.Notes, "U4: 重启后未展示的新版或更新日志丢失");
            Check(reloaded.StatusSummary(UpdatePrompt.CurrentVersion).Contains("9.0.0"), "U4: 重启后丢失上次成功版本显示");
            string newBody = UpdatePrompt.FormatDetails("当前版本 " + UpdatePrompt.CurrentVersion, restored, true);
            Check(newBody.Contains("更新日志") && newBody.Contains("• 修复连接：兼容 TLS 1.2 与 说明"),
                "U4: 新版弹窗文案缺少更新日志");
            Check(UpdatePrompt.FormatDetails("当前已是最新版本 " + UpdatePrompt.CurrentVersion,
                new UpdateChecker { Version = UpdatePrompt.CurrentVersion, Notes = "" }, true)
                == "当前已是最新版本 " + UpdatePrompt.CurrentVersion, "U4: 空日志不应显示更新日志标题");
            Check(UpdatePrompt.FormatDetails("当前已是最新版本 " + UpdatePrompt.CurrentVersion, restored, false)
                == "当前已是最新版本 " + UpdatePrompt.CurrentVersion, "U4: 不展示日志时不应拼接更新日志");
            using (UpdateDialog confirm = UpdatePrompt.CreateNewVersionDialog(restored))
            {
                Check(confirm.NotesView != null && confirm.NotesView is SmoothScrollView,
                    "U4: UpdateDialog 应使用无原生滚动条的 SmoothScrollView 展示更新日志");
                Check(!Descendants(confirm).OfType<RichTextBox>().Any(),
                    "U4: 更新日志不应使用带原生滚动条的 RichTextBox");
                Check(confirm.NotesText.Contains("切网不恢复旧在线"),
                    "U4: UpdateDialog 未载入更新日志");
            }
            UpdateChecker sameRelease = new UpdateChecker
            {
                Version = UpdatePrompt.CurrentVersion,
                Page = restored.Page,
                Notes = restored.Notes
            };
            using (UpdateDialog latest = UpdatePrompt.CreateLatestDialog(sameRelease))
            {
                Check(latest.NotesView != null && latest.NotesText.Contains("• 修复连接：兼容 TLS 1.2 与 说明"),
                    "U4: 当前最新版弹窗未展示更新日志");
            }
            using (UpdateDialog empty = UpdatePrompt.CreateLatestDialog(
                new UpdateChecker { Version = UpdatePrompt.CurrentVersion, Page = restored.Page, Notes = "" }))
            {
                Check(empty.NotesView == null, "U4: 无更新日志时不应展示日志卡片");
            }
            CheckUpdateNotesDpi(root);
            reloaded.Notified(first);
            Check(reloaded.Unseen(UpdatePrompt.CurrentVersion) == null, "U4: 展示后同版未去重");
            Pass("U4 Windows 最近检查时间/结果、更新日志解析持久化与弹窗、失败保留上次成功、未展示不记已提醒与同版去重");
        }

    }
}
