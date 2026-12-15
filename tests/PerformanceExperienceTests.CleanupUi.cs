using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

namespace FeiqLight
{
    internal static partial class PerformanceExperienceTests
    {
        private delegate bool WindowVisitor(IntPtr window, IntPtr state);

        [DllImport("user32.dll")]
        private static extern bool EnumThreadWindows(uint thread, WindowVisitor visit, IntPtr state);

        [DllImport("kernel32.dll")]
        private static extern uint GetCurrentThreadId();

        private static IEnumerable<Control> Descendants(Control root)
        {
            foreach (Control child in root.Controls)
            {
                yield return child;
                foreach (Control nested in Descendants(child)) yield return nested;
            }
        }

        private static ContextMenuStrip OpenCleanupMenu(Control picker)
        {
            picker.Focus();
            typeof(Control).GetMethod("OnClick", BindingFlags.Instance | BindingFlags.NonPublic)
                .Invoke(picker, new object[] { EventArgs.Empty });
            ContextMenuStrip menu = null;
            EnumThreadWindows(GetCurrentThreadId(), (window, state) =>
            {
                var candidate = Control.FromHandle(window) as ContextMenuStrip;
                if (candidate != null && candidate.Visible && candidate.SourceControl == picker) menu = candidate;
                return menu == null;
            }, IntPtr.Zero);
            Check(menu != null, "未打开筛选菜单：" + picker.AccessibleName);
            return menu;
        }

        private static void ExerciseCleanupPickers(HistoryCleanupDialog cleanup, bool dark)
        {
            Check(WaitUntil(() => cleanup.CurrentPreview != null), "UI: 清理弹窗未生成预览");
            Check(cleanup.ClientSize.Width >= 500 && cleanup.ClientSize.Height >= 400, "UI: 清理弹窗尺寸异常");
            foreach (string name in new[] { "peerPicker", "datePicker", "sizePicker" })
            {
                Control picker = GetField<Control>(cleanup, name);
                Console.WriteLine("打开并关闭 " + name);
                OpenCleanupMenu(picker).Close(ToolStripDropDownCloseReason.Keyboard);
                Pump(30);
                var menu = OpenCleanupMenu(picker);
                var before = cleanup.CurrentPreview;
                menu.Items[1].PerformClick();
                if (menu.Visible) menu.Close(ToolStripDropDownCloseReason.ItemClicked);
                Check(WaitUntil(() => cleanup.CurrentPreview != null && cleanup.CurrentPreview != before),
                    "切换筛选后预览未刷新：" + name);
                var reopened = OpenCleanupMenu(picker);
                Check(((ToolStripMenuItem)reopened.Items[1]).Checked, "重开后没有标记选中项：" + name);
                if (name == "peerPicker")
                {
                    var profile = reopened.Items[1] as ProfileMenuItem;
                    Check(profile != null && profile.Identity == cleanup.CurrentPreview.Filter.PeerId &&
                        !String.IsNullOrEmpty(profile.Detail), "头像、地址和实际清理对象应一致");
                    CaptureCleanup(reopened, "contacts", dark);
                }
                reopened.Close(ToolStripDropDownCloseReason.AppClicked);
            }
            Check(cleanup.CurrentPreview.Filter.BeforeLocal == DateTime.Today.AddDays(-7) &&
                cleanup.CurrentPreview.Filter.MinAttachmentBytes == 1, "筛选条件没有正确应用");
            CaptureCleanup(cleanup, "cleanup", dark);
        }

        private static void CaptureCleanup(Control control, string name, bool dark)
        {
            string captureDir = Environment.GetEnvironmentVariable("FEIQ_UI_CAPTURE_DIR");
            if (String.IsNullOrEmpty(captureDir)) return;
            Directory.CreateDirectory(captureDir);
            using (var bmp = new Bitmap(control.Width, control.Height))
            {
                control.DrawToBitmap(bmp, new Rectangle(0, 0, bmp.Width, bmp.Height));
                bmp.Save(Path.Combine(captureDir, "windows-" + name + "-" + (dark ? "dark" : "light") + ".png"),
                    System.Drawing.Imaging.ImageFormat.Png);
            }
        }

        private static void CheckCleanupEntry(MainForm main, bool dark)
        {
            Exception failure = null;
            ThreadExceptionEventHandler capture = (sender, args) => failure = failure ?? args.Exception;
            Application.ThreadException += capture;
            try
            {
                using (var timer = new System.Windows.Forms.Timer { Interval = 50 })
                {
                    int opened = 0;
                    timer.Tick += delegate
                    {
                        Form form = Application.OpenForms.Cast<Form>().Last(f => f.Modal && f.Visible);
                        try
                        {
                            if (form is SettingsDialog)
                            {
                                Descendants(form).OfType<Button>().Single(b => b.Text == "聊天记录保存、导入与导出").PerformClick();
                            }
                            else if (form is HistoryStorageDialog)
                            {
                                Button open = Descendants(form).OfType<Button>().Single(b => b.Text == "按条件清理…");
                                open.PerformClick();
                                if (failure == null) open.PerformClick();
                            }
                            else if (form is HistoryCleanupDialog)
                            {
                                timer.Stop();
                                ExerciseCleanupPickers((HistoryCleanupDialog)form, dark);
                                opened++;
                                timer.Start();
                            }
                        }
                        catch (Exception error) { failure = failure ?? error; }
                        finally { form.Close(); }
                    };
                    timer.Start();
                    main.OpenSettings(SettingsPage.Files);
                    timer.Stop();
                    if (failure != null) throw new Exception("从聊天记录管理操作清理弹窗失败", failure);
                    Check(opened == 2, "未能从聊天记录管理连续两次打开清理弹窗");
                }
            }
            finally { Application.ThreadException -= capture; }
        }
    }
}
