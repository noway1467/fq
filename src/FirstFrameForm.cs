using System;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight
{
    public abstract class FirstFrameForm : Form
    {
        private const int DwmCloak = 13;
        protected const int ExtendedStyle = -20;
        protected const int Composited = 0x02000000;
        private IntPtr cloakedWindow;
        private FormWindowState presentedState;

        protected override void SetVisibleCore(bool value)
        {
            if (!value || Visible || !TopLevel)
            {
                base.SetVisibleCore(value);
                return;
            }

            // 让 WinForms 按正常顺序创建控件、完成 Load 和激活，合成器等子窗口画完才呈现。
            if (!IsHandleCreated) CreateHandle();
            IntPtr window = Handle;
            bool added;
            bool cloaked = PrepareFrame(window, out added);
            try
            {
                base.SetVisibleCore(true);
                RedrawLayout(this);
            }
            finally
            {
                ReleaseFrame(window, cloaked, added);
            }
        }

        protected override void WndProc(ref Message message)
        {
            // 任务栏和代码恢复都经过 WM_SIZE，但不会再次调用 SetVisibleCore。
            bool restoring = message.Msg == 0x0005 && message.WParam.ToInt32() != 1 &&
                presentedState == FormWindowState.Minimized && TopLevel && cloakedWindow == IntPtr.Zero;
            if (message.Msg == 0x0005) presentedState = (FormWindowState)message.WParam.ToInt32();
            if (!restoring)
            {
                base.WndProc(ref message);
                return;
            }
            IntPtr window = message.HWnd;
            bool added;
            bool cloaked = PrepareFrame(window, out added);
            try
            {
                base.WndProc(ref message);
                Invalidate(true);
                RedrawLayout(this);
            }
            finally
            {
                ReleaseFrame(window, cloaked, added);
            }
        }

        private bool PrepareFrame(IntPtr window, out bool added)
        {
            bool cloaked = SetCloak(window, 1);
            if (cloaked) cloakedWindow = window;
            added = false;
            if (!cloaked)
            {
                // Windows 7 等不支持 DWM 隐藏的环境临时启用整树双缓冲。
                int style = GetWindowLong(window, ExtendedStyle);
                added = (style & Composited) == 0;
                if (added) SetWindowLong(window, ExtendedStyle, style | Composited);
            }
            return cloaked;
        }

        private void ReleaseFrame(IntPtr window, bool cloaked, bool added)
        {
            // Load 或 Resize 可以关闭并销毁窗口，收尾不能重建句柄。
            if (IsHandleCreated && Handle == window)
            {
                if (cloaked) SetCloak(window, 0);
                if (added) RemoveComposition();
            }
            if (cloakedWindow == window) cloakedWindow = IntPtr.Zero;
        }

        protected override void OnLoad(EventArgs e)
        {
            // Load 发生在原生显示之前；此时不能隐藏拥有者，否则 Load 内的模态子窗也会被 DWM 隐藏。
            IntPtr window = cloakedWindow;
            if (window != IntPtr.Zero) SetCloak(window, 0);
            try { base.OnLoad(e); }
            finally
            {
                if (window != IntPtr.Zero && IsHandleCreated && Handle == window) SetCloak(window, 1);
            }
        }

        private static bool SetCloak(IntPtr window, int value)
        {
            try { return DwmSetWindowAttribute(window, DwmCloak, ref value, sizeof(int)) == 0; }
            catch (DllNotFoundException) { return false; }
            catch (EntryPointNotFoundException) { return false; }
        }

        internal static void RedrawLayout(Control control)
        {
            // 只同步提交布局实际弄脏的区域，避免首帧和连续拖动都多画一遍整棵控件树。
            if (control.IsHandleCreated && control.Visible)
            {
                RedrawWindow(control.Handle, IntPtr.Zero, IntPtr.Zero, 0x0080 | 0x0100);
            }
        }

        protected void RemoveComposition()
        {
            SetWindowLong(Handle, ExtendedStyle, GetWindowLong(Handle, ExtendedStyle) & ~Composited);
            SetWindowPos(Handle, IntPtr.Zero, 0, 0, 0, 0, 0x0001 | 0x0002 | 0x0004 | 0x0010 | 0x0020);
        }

        [DllImport("dwmapi.dll")]
        private static extern int DwmSetWindowAttribute(IntPtr window, int attribute, ref int value, int size);
        [DllImport("user32.dll")]
        private static extern bool RedrawWindow(IntPtr window, IntPtr rect, IntPtr region, uint flags);
        [DllImport("user32.dll")]
        protected static extern int GetWindowLong(IntPtr window, int index);
        [DllImport("user32.dll")]
        protected static extern int SetWindowLong(IntPtr window, int index, int value);
        [DllImport("user32.dll")]
        private static extern bool SetWindowPos(
            IntPtr window, IntPtr insertAfter, int x, int y, int width, int height, uint flags);
    }
}
