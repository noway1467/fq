using System;
using System.Drawing;
using System.Windows.Forms;

namespace FeiqLight
{
    internal static class WindowGeometry
    {
        internal static void Restore(Form window, WindowPlacement saved)
        {
            // 限制参与屏幕相交运算的数值，兼容拔掉显示器和旧配置中的异常坐标。
            var requested = new Rectangle(
                Math.Max(-100000, Math.Min(100000, saved.X)),
                Math.Max(-100000, Math.Min(100000, saved.Y)),
                Math.Min(100000, saved.Width),
                Math.Min(100000, saved.Height));
            Rectangle area = Screen.FromRectangle(requested).WorkingArea;
            window.MinimumSize = new Size(
                Math.Min(window.MinimumSize.Width, area.Width), Math.Min(window.MinimumSize.Height, area.Height));
            int width = Math.Min(area.Width, Math.Max(window.MinimumSize.Width, requested.Width));
            int height = Math.Min(area.Height, Math.Max(window.MinimumSize.Height, requested.Height));
            window.StartPosition = FormStartPosition.Manual;
            window.Bounds = new Rectangle(
                Math.Max(area.Left, Math.Min(requested.X, area.Right - width)),
                Math.Max(area.Top, Math.Min(requested.Y, area.Bottom - height)), width, height);
            if (saved.Maximized) window.WindowState = FormWindowState.Maximized;
        }

        internal static bool Track(Form window, ref WindowPlacement previous)
        {
            if (!window.Visible || window.WindowState == FormWindowState.Minimized) return false;
            bool maximized = window.WindowState == FormWindowState.Maximized;
            Rectangle normal = maximized ? window.RestoreBounds : window.Bounds;
            if (normal.Width <= 0 || normal.Height <= 0) return false;
            if (previous != null && previous.X == normal.X && previous.Y == normal.Y &&
                previous.Width == normal.Width && previous.Height == normal.Height && previous.Maximized == maximized)
                return false;

            previous = new WindowPlacement
            {
                X = normal.X, Y = normal.Y, Width = normal.Width, Height = normal.Height,
                Maximized = maximized, HasPosition = true
            };
            return true;
        }
    }
}
