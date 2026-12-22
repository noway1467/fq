using System;
using System.Drawing;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static partial class TransferFeatureTests
    {
        [DllImport("user32.dll")] private static extern IntPtr SendMessage(IntPtr window, int message, IntPtr param, IntPtr location);
        [DllImport("user32.dll")] private static extern int GetWindowLong(IntPtr window, int index);

        private static void MouseMessage(Control target, int message, int buttons, int x, int y)
        {
            SendMessage(target.Handle, message, (IntPtr)buttons, (IntPtr)((y << 16) | (x & 0xffff)));
        }
        private static int SamplePixel(Control control, Point point)
        {
            using (var image = new Bitmap(control.Width, control.Height))
            {
                control.DrawToBitmap(image, control.ClientRectangle);
                return image.GetPixel(point.X, point.Y).ToArgb();
            }
        }
        private static void TaskScrollbar(bool dark)
        {
            Theme.Configure(dark, "blue");
            string theme = dark ? "dark" : "light";
            var store = new LocalStore(Path.Combine(root, "scrollbar-" + theme));
            using (var network = new LanService(new AppSettings { CloseToTray = false, Notifications = false, ReceiveFolder = Path.Combine(store.Root, "received") }, FreePort(), true, "scrollbar"))
            using (var main = new MainForm(network, store))
            using (var window = new TransferWindow(main))
            {
                var files = new FileTransferState[48];
                for (int index = 0; index < files.Length; index++)
                    files[index] = new FileTransferState { Id = index, Name = "进度 English " + new string('长', 30) + index + ".zip", Size = 4096, Status = "接收中" };
                main.TrackTransfer(new ChatRecord { PeerId = "scroll-peer", Packet = 1, Sender = "测试设备", Time = DateTime.Now, Transfers = files });
                main.Show(); window.Show(); PumpFor(120);
                ListBox list = Field<ListBox>(window, "list");
                Control host = list.Parent;
                Control edge = host.GetChildAtPoint(new Point(host.ClientSize.Width - 2, host.ClientSize.Height / 2), GetChildAtPointSkip.Invisible);
                Check(edge != null && list.Items.Count == files.Length, "未命中长任务列表的右边缘");
                int scale = list.DeviceDpi;
                Point thumb = new Point(edge.Width - (int)Math.Round(7 * scale / 96.0), (int)Math.Round(16 * scale / 96.0));
                // DrawToBitmap 会重新画全表，掩盖原生控件切换选择时留在屏上的旧底色。
                var painted = new System.Collections.Generic.HashSet<int>();
                list.DrawItem += (sender, e) =>
                {
                    if (e.Index < 0 || e.Index > 2) return;
                    IntPtr dc = e.Graphics.GetHdc();
                    int color;
                    try { color = GetPixel(dc, e.Bounds.Width / 2, e.Bounds.Top + e.Bounds.Height / 2); }
                    finally { e.Graphics.ReleaseHdc(dc); }
                    if (color == ColorTranslator.ToWin32(list.BackColor)) painted.Remove(e.Index);
                    else if (color == ColorTranslator.ToWin32(Theme.Blend(Theme.Sky, Theme.Surface, .68F)))
                        painted.Add(e.Index);
                };
                list.Refresh();
                foreach (int row in new[] { 1, 2, 0 })
                {
                    PressRow(window, row, false);
                    Check(painted.SetEquals(new[] { row }), "连续点击后底色残留，目标 " + row + "，高亮 " + String.Join(",", painted));
                }
                MouseMessage(list, 0x0201, 1, 18, list.ItemHeight + 15);
                MouseMessage(list, 0x0202, 0, 18, list.ItemHeight + 15);
                Check(list.SelectedIndex == 1, "点行没有保留原生选择行为");
                MouseMessage(edge, 0x0200, 0, thumb.X, thumb.Y);
                PumpFor(60);
                typeof(Control).GetMethod("OnMouseEnter", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(edge, new object[] { EventArgs.Empty });
                typeof(Control).GetMethod("OnMouseMove", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(edge, new object[] { new MouseEventArgs(MouseButtons.None, 0, thumb.X, thumb.Y, 0) });
                edge.Update();
                int invalidations = 0, drawnRows = 0;
                list.Invalidated += delegate { invalidations++; };
                list.DrawItem += delegate { drawnRows++; };
                if (edge != list) edge.Invalidated += delegate { invalidations++; };
                var elapsed = System.Diagnostics.Stopwatch.StartNew(); PumpFor(480);
                Console.WriteLine("HOVER " + theme + " " + elapsed.ElapsedMilliseconds + "ms: invalidations=" + invalidations + ", drawnRows=" + drawnRows);
                Check(invalidations == 0 && drawnRows == 0, "悬停静止时持续刷列表或滚动条");
                int visibleColor = SamplePixel(edge, thumb);
                Check(visibleColor != list.BackColor.ToArgb(), "悬停时滑块不可见");
                files[0].Percent = 50; Tick(Field<Timer>(window, "timer")); list.Update();
                Check(SamplePixel(edge, thumb) == visibleColor, "进度刷新擦掉滑块或叠深了颜色");
                SaveSnapshot(window, "task-scrollbar-" + theme);
                Check((GetWindowLong(list.Handle, -16) & 0x00200000) == 0, "另有原生滚动条挤占宽度");

                int selected = list.SelectedIndex, opened = 0;
                list.DoubleClick += delegate { opened++; };
                var sample = new Point(list.Width / 2, list.ItemHeight + list.ItemHeight / 2);
                int selectedColor = SamplePixel(list, sample);
                Check(selectedColor != list.BackColor.ToArgb(), "选中行没有底色");
                MouseMessage(list, 0x0200, 0, sample.X, sample.Y);
                list.TopIndex = 1;
                list.Update();
                Check(SamplePixel(list, new Point(sample.X, sample.Y - list.ItemHeight)) == selectedColor &&
                    SamplePixel(list, sample) == list.BackColor.ToArgb(), "滚动后选中底色丢失或残留在鼠标下");
                list.TopIndex = 0;
                list.Update();
                Check(SamplePixel(list, sample) == selectedColor, "滚回后选中底色变化");
                MouseMessage(edge, 0x0201, 1, thumb.X, thumb.Y);
                Check(edge.Capture, "按住滑块没有捕获鼠标");
                MouseMessage(edge, 0x0200, 1, thumb.X, edge.Height - 1);
                int last = list.TopIndex;
                Check(last > 0 && list.GetItemRectangle(files.Length - 1).Bottom <= list.ClientSize.Height, "拖动未到末行");
                edge.Capture = false;
                MouseMessage(edge, 0x0200, 0, thumb.X, thumb.Y);
                Check(list.TopIndex == last, "丢失捕获后滑块仍跟随鼠标");
                MouseMessage(edge, 0x0201, 1, thumb.X, thumb.Y);
                MouseMessage(edge, 0x0202, 0, thumb.X, thumb.Y);
                Check(list.TopIndex < last, "点击轨道没有往上翻页");
                MouseMessage(edge, 0x0203, 1, thumb.X, thumb.Y);
                MouseMessage(edge, 0x0202, 0, thumb.X, thumb.Y);
                Check(list.SelectedIndex == selected && opened == 0, "轨道操作改变选中任务或触发了打开");

                list.TopIndex = 0;
                int notch = SystemInformation.MouseWheelScrollDelta, lines = SystemInformation.MouseWheelScrollLines;
                int step = lines < 0 ? Math.Max(1, list.ClientSize.Height / list.ItemHeight - 1) : lines;
                MouseMessage(list, 0x020A, -notch / 2 << 16, 0, 0);
                Check(list.TopIndex == 0, "半格滚轮被当作整格");
                MouseMessage(edge, 0x020A, -notch / 2 << 16, 0, 0);
                Check(list.TopIndex == Math.Min(last, step), "高精度滚轮跨轨道丢失余量");
                MouseMessage(list, 0x020A, -2 * notch << 16, 0, 0);
                Check(list.TopIndex == Math.Min(last, 3L * step), "合并的多格滚轮丢失距离");
                SendMessage(list.Handle, 0x0100, (IntPtr)Keys.End, IntPtr.Zero);
                Check(list.SelectedIndex == files.Length - 1 && list.TopIndex == last, "键盘 End 未滚动并选中末项");
                list.TopIndex = 0;
                SendMessage(edge.Handle, 0x02A3, IntPtr.Zero, IntPtr.Zero);
                PumpFor(1600);
                Check(SamplePixel(edge, thumb) == list.BackColor.ToArgb(), "移出后滚动条没有完全淡出");
                Check(list.SelectedIndex == files.Length - 1, "淡出改变了任务选择");
                Field<TextBox>(window, "query").Text = "missing-only"; PumpFor(80);
                Check(list.Items.Count == 0 && !edge.Visible, "过滤为空后仍有活动滚动条");
                Field<TextBox>(window, "query").Clear(); PumpFor(80);
                Check(edge.Visible && list.Items.Count == files.Length, "恢复列表后滚动条消失");
                window.Close(); main.ExitApplication();
            }
        }
        [DllImport("gdi32.dll")]
        private static extern int GetPixel(IntPtr dc, int x, int y);

        private static void ScrollbarRegressions()
        {
            Run("传输滚动条：浅色悬停零重绘、进度、拖动、翻页、键鼠与空态", () => TaskScrollbar(false));
            Run("传输滚动条：深色悬停零重绘、进度、拖动、翻页、键鼠与空态", () => TaskScrollbar(true));
            Run("会话滚动条：悬停不重画、失去捕获不粘住", () => {
                using (var host = new Form())
                using (var list = new ConversationList { Dock = DockStyle.Fill })
                {
                    host.Controls.Add(list); host.Show(); list.AutoScrollMinSize = new Size(0, 3000);
                    int right = list.Width - 6;
                    MouseMessage(list, 0x0200, 0, right, 16); PumpFor(60);
                    int redraws = 0; list.Invalidated += delegate { redraws++; }; PumpFor(320);
                    Check(redraws == 0, "自绘滚动条在悬停时一直重画");
                    MouseMessage(list, 0x0201, 1, right, 16); MouseMessage(list, 0x0200, 1, right, 120);
                    Point position = list.AutoScrollPosition; Check(position.Y < 0, "拖动未生效");
                    list.Capture = false; MouseMessage(list, 0x0200, 0, right, 180);
                    Check(list.AutoScrollPosition == position, "失去捕获后仍在拖动");
                }
            });
            Theme.Configure(false, "blue");
        }
    }
}
