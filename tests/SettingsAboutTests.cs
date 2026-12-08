using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static class SettingsAboutTests
    {
        private static IEnumerable<Control> All(Control root)
        {
            yield return root;
            foreach (Control child in root.Controls)
                foreach (Control nested in All(child)) yield return nested;
        }
        private static Button Tab(SettingsDialog dialog, string name)
        {
            return All(dialog).OfType<Button>().Single(value => value.AccessibleName == "设置标签：" + name);
        }
        private static void Check(bool value, string message) { if (!value) throw new Exception(message); }
        private static void Pump(Func<bool> condition)
        {
            var watch = System.Diagnostics.Stopwatch.StartNew();
            while (!condition() && watch.ElapsedMilliseconds < 5000)
            {
                Application.DoEvents();
                Thread.Sleep(10);
            }
            Check(condition(), "等待界面异步操作超时");
        }
        [STAThread] private static int Main(string[] args)
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            string output = Path.GetFullPath(args[0]);
            Directory.CreateDirectory(output);
            int passed = 0;
            try
            {
                if (args.Length > 1 && args[1] == "about-window")
                {
                    foreach (bool dark in new[] {false, true})
                    {
                        Theme.Change(dark, "blue");
                        using (var dialog = new AboutDialog())
                        {
                            dialog.Show();
                            Application.DoEvents();
                            Button update = All(dialog).OfType<Button>().Single(button => button.Text == "检查更新");
                            Check(update.Visible && update.Height >= 32, "原关于窗口更新按钮不可用");
                            using (var bitmap = new Bitmap(dialog.Width, dialog.Height))
                            {
                                dialog.DrawToBitmap(bitmap, new Rectangle(Point.Empty, dialog.Size));
                                bitmap.Save(Path.Combine(output, "about-window-" + dark + ".png"));
                            }
                            dialog.Close();
                        }
                        passed++;
                    }
                    Console.WriteLine(passed + " passed, 0 failed");
                    return 0;
                }
                foreach (bool dark in new[] { false, true })
                {
                    Theme.Change(dark, "blue");
                    using (var dialog = new SettingsDialog(new AppSettings(), output, 2425,
                        initialPage:SettingsPage.About))
                    {
                        dialog.Show();
                        Application.DoEvents();
                        Check(All(dialog).OfType<Button>().Count(button =>
                            (button.AccessibleName ?? "").StartsWith("设置标签：")) == 5, "设置未包含五个页面");
                        Check(All(dialog).OfType<Label>().Single(label => label.AccessibleName == "关于版本")
                            .Text.Contains(UpdatePrompt.CurrentVersion.ToString()), "关于页版本不正确");
                        ToggleSwitch automatic = All(dialog).OfType<ToggleSwitch>()
                            .Single(toggle => toggle.AccessibleName == "自动检查更新");
                        Check(automatic.BackColor == Theme.Surface, "自动检查开关仍有单独底色");
                        Button repository = All(dialog).OfType<Button>().Single(button =>
                            button.AccessibleName == "GitHub 仓库：github.com/noway1467/fq");
                        Check(repository.Text == "GitHub 仓库" && repository.AccessibleRole == AccessibleRole.Link,
                            "仓库卡片缺少双端一致的标题、地址或链接语义");
                        Check(repository.TabStop && repository.Cursor == Cursors.Hand, "仓库入口无法键盘聚焦或识别点击");
                        Check(!All(dialog).OfType<Label>().Any(label => label.Text.StartsWith("进入前台后")),
                            "已移除的更新说明仍显示");
                        Tab(dialog, "通用").PerformClick();
                        var name = All(dialog).OfType<TextBox>().Single(field => field.AccessibleName == "昵称");
                        name.Text = "尚未保存的昵称";
                        Tab(dialog, "关于").PerformClick();
                        Tab(dialog, "通用").PerformClick();
                        Check(name.Text == "尚未保存的昵称", "切换关于页丢失未保存设置");
                        object[] command = {new Message(), Keys.Control | Keys.Shift | Keys.Tab};
                        typeof(SettingsDialog).GetMethod("ProcessCmdKey", BindingFlags.Instance | BindingFlags.NonPublic)
                            .Invoke(dialog, command);
                        Check((int)typeof(SettingsDialog).GetField("selectedTab", BindingFlags.Instance | BindingFlags.NonPublic)
                            .GetValue(dialog) == 4, "反向导航没有回到关于页");
                        foreach (int width in new[] {740, 560})
                        {
                            dialog.ClientSize = new Size(width, width == 740 ? 720 : 500);
                            Application.DoEvents();
                            Button update = All(dialog).OfType<Button>().Single(button => button.Text == "检查更新");
                            Check(update.Visible && update.Width >= 180 && update.Height >= 36, "检查更新按钮被挤压");
                            Check(repository.Width >= 180 && repository.Height >= 64, "仓库卡片被普通按钮高度覆盖");
                            repository.Focus();
                            using (var bitmap = new Bitmap(dialog.Width, dialog.Height))
                            {
                                dialog.DrawToBitmap(bitmap, new Rectangle(Point.Empty, dialog.Size));
                                bitmap.Save(Path.Combine(output, "settings-about-" + dark + "-" + width + ".png"));
                            }
                            if (width == 560)
                            {
                                var page = (ScrollableControl)update.Parent;
                                page.ScrollControlIntoView(update);
                                Application.DoEvents();
                                Check(page.ClientRectangle.Contains(update.Bounds), "窄窗滚动后检查更新仍不可见");
                            }
                        }
                        dialog.Close();
                    }
                    passed++;
                }
                Theme.Change(false, "blue");
                using (var dialog = new SettingsDialog(new AppSettings(), output, 2425,
                    initialPage:SettingsPage.About))
                using (var release = new ManualResetEventSlim(false))
                {
                    dialog.FetchUpdate = () => {
                        release.Wait();
                        return new UpdateChecker { Version = new Version("0.9.11"), Page = "" };
                    };
                    dialog.Show();
                    Button update = All(dialog).OfType<Button>().Single(button => button.Text == "检查更新");
                    update.PerformClick();
                    Check(!update.Enabled, "检查期间仍允许重复点击");
                    dialog.Close();
                    release.Set();
                    Pump(() => Application.OpenForms.Count == 0);
                    for (int i=0;i<20;i++) { Application.DoEvents(); Thread.Sleep(10); }
                    Check(Application.OpenForms.Count == 0, "关闭关于页后迟到结果仍弹窗");
                }
                passed++;
                Console.WriteLine(passed + " passed, 0 failed");
                return 0;
            }
            catch (Exception error) { Console.WriteLine(passed + " passed, 1 failed: " + error); return 1; }
        }
    }
}
