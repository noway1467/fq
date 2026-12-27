using System;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight
{
    public abstract class FirstFrameForm : Form
    {
        private const int DwmCloak = 13;
        private const int WmSize = 0x0005;
        private const int WmSetRedraw = 0x000B;
        private const int WmWindowPosChanging = 0x0046;
        private const int WmWindowPosChanged = 0x0047;
        private const int WmSysCommand = 0x0112;
        private const int ScMaximize = 0xF030;
        private const int ScRestore = 0xF120;
        private const uint SwpNoSize = 0x0001;
        private const uint SwpShowWindow = 0x0040;
        private const uint SwpHideWindow = 0x0080;
        private const uint RdwInvalidate = 0x0001;
        private const uint RdwErase = 0x0004;
        private const uint RdwAllChildren = 0x0080;
        private const uint RdwUpdateNow = 0x0100;
        private const uint RdwEraseNow = 0x0200;
        private const uint RdwFrame = 0x0400;
        protected const int ExtendedStyle = -20;
        protected const int Composited = 0x02000000;

        [StructLayout(LayoutKind.Sequential)]
        private struct WindowPos
        {
            internal IntPtr Hwnd;
            internal IntPtr HwndInsertAfter;
            internal int X;
            internal int Y;
            internal int Width;
            internal int Height;
            internal uint Flags;
        }

        private IntPtr cloakedWindow;
        private IntPtr posCloakWindow;
        private bool posCloaked;
        private bool posCloakAdded;
        private int posCloakToken;
        private FormWindowState presentedState;

        protected virtual bool IsManualResizing { get { return false; } }

        protected override void SetVisibleCore(bool value)
        {
            if (!value || Visible || !TopLevel)
            {
                if (!value) ReleasePendingPosFrame(false);
                base.SetVisibleCore(value);
                return;
            }

            // 让 WinForms 按正常顺序创建控件、完成 Load 和激活，合成器等整棵子窗口画完并刷新后才呈现。
            if (!IsHandleCreated) CreateHandle();
            IntPtr window = Handle;
            bool added;
            bool cloaked = PrepareFrame(window, out added);
            try
            {
                base.SetVisibleCore(true);
                CommitFrame(window, cloaked);
            }
            finally
            {
                ReleaseFrame(window, cloaked, added);
            }
        }

        protected void RunWithFrameGuard(Action action)
        {
            if (!TopLevel || !IsHandleCreated || !Visible || cloakedWindow != IntPtr.Zero)
            {
                action();
                return;
            }
            IntPtr window = Handle;
            bool added;
            bool cloaked = PrepareFrame(window, out added);
            try
            {
                action();
                CommitFrame(window, cloaked);
            }
            finally
            {
                ReleaseFrame(window, cloaked, added);
            }
        }

        protected override void OnHandleDestroyed(EventArgs e)
        {
            posCloakWindow = IntPtr.Zero;
            posCloaked = false;
            posCloakAdded = false;
            posCloakToken++;
            cloakedWindow = IntPtr.Zero;
            base.OnHandleDestroyed(e);
        }

        protected override void WndProc(ref Message message)
        {
            if (message.Msg == WmSysCommand && TopLevel && Visible && cloakedWindow == IntPtr.Zero)
            {
                int command = message.WParam.ToInt32() & 0xFFF0;
                IntPtr window = message.HWnd;
                bool shouldGuard =
                    (command == ScRestore && (presentedState != FormWindowState.Normal ||
                        IsIconic(window) || IsZoomed(window))) ||
                    (command == ScMaximize && presentedState != FormWindowState.Maximized &&
                        !IsZoomed(window));
                if (shouldGuard)
                {
                    bool added;
                    bool cloaked = PrepareFrame(window, out added);
                    try
                    {
                        base.WndProc(ref message);
                        CommitFrame(window, cloaked);
                    }
                    finally
                    {
                        ReleaseFrame(window, cloaked, added);
                    }
                    return;
                }
            }

            if (message.Msg == WmWindowPosChanging && TopLevel && cloakedWindow == IntPtr.Zero &&
                !IsManualResizing && message.LParam != IntPtr.Zero)
            {
                // SwitchToThisWindow / ShowWindowAsync 等任务栏恢复路径不经 WM_SYSCOMMAND，
                // 必须在 Win32 清除 WS_MINIMIZE 并暴露空重定向位图之前就先隐藏顶层帧。
                WindowPos pos = (WindowPos)Marshal.PtrToStructure(message.LParam, typeof(WindowPos));
                bool fromMinimized = presentedState == FormWindowState.Minimized || IsIconic(message.HWnd);
                bool movingToDesktop = (pos.Flags & SwpHideWindow) == 0 &&
                    ((pos.Flags & SwpShowWindow) != 0 ||
                        ((pos.Flags & SwpNoSize) == 0 && pos.Width > 0 && pos.Height > 0 && pos.X > -30000));
                if (fromMinimized && movingToDesktop)
                {
                    BeginPosFrame(message.HWnd);
                }
            }

            if (message.Msg == WmWindowPosChanged && posCloakWindow != IntPtr.Zero &&
                posCloakWindow == message.HWnd)
            {
                try
                {
                    base.WndProc(ref message);
                    CommitFrame(posCloakWindow, posCloaked);
                }
                finally
                {
                    ReleasePendingPosFrame(false);
                }
                return;
            }

            if (message.Msg == WmSize)
            {
                int rawState = message.WParam.ToInt32();
                bool knownState = rawState >= 0 && rawState <= 2;
                FormWindowState nextState = knownState ? (FormWindowState)rawState : presentedState;
                // 兜底覆盖未经过 WM_SYSCOMMAND/WM_WINDOWPOSCHANGING 的最小化还原或最大化切换；
                // 忽略 SIZE_MAXSHOW(3)/SIZE_MAXHIDE(4)，避免污染本窗状态记录。
                bool stateTransition = knownState &&
                    nextState != FormWindowState.Minimized &&
                    presentedState != nextState &&
                    (presentedState == FormWindowState.Minimized || !IsManualResizing);
                bool restoring = stateTransition && TopLevel && Visible && cloakedWindow == IntPtr.Zero;
                if (knownState) presentedState = nextState;
                if (restoring)
                {
                    IntPtr window = message.HWnd;
                    bool added;
                    bool cloaked = PrepareFrame(window, out added);
                    try
                    {
                        base.WndProc(ref message);
                        CommitFrame(window, cloaked);
                    }
                    finally
                    {
                        ReleaseFrame(window, cloaked, added);
                    }
                    return;
                }
            }

            base.WndProc(ref message);
        }

        private void BeginPosFrame(IntPtr window)
        {
            bool added;
            bool cloaked = PrepareFrame(window, out added);
            posCloakWindow = window;
            posCloaked = cloaked;
            posCloakAdded = added;
            int token = ++posCloakToken;
            // 若外部拦截或取消了本次 SetWindowPos 导致未派发 WM_WINDOWPOSCHANGED，下一消息轮次兜底释放。
            try
            {
                BeginInvoke((MethodInvoker)delegate
                {
                    if (posCloakToken == token && posCloakWindow == window) ReleasePendingPosFrame(true);
                });
            }
            catch (InvalidOperationException) { }
        }

        private void ReleasePendingPosFrame(bool commitBeforeRelease)
        {
            IntPtr window = posCloakWindow;
            if (window == IntPtr.Zero) return;
            bool cloaked = posCloaked;
            bool added = posCloakAdded;
            posCloakWindow = IntPtr.Zero;
            posCloaked = false;
            posCloakAdded = false;
            posCloakToken++;
            try
            {
                if (commitBeforeRelease) CommitFrame(window, cloaked);
            }
            finally
            {
                ReleaseFrame(window, cloaked, added);
            }
        }

        private void CommitFrame(IntPtr window, bool cloaked)
        {
            if (!IsHandleCreated || Handle != window || !Visible ||
                presentedState == FormWindowState.Minimized || IsIconic(window))
            {
                return;
            }
            PerformLayout();
            RedrawTree(this);
            // 先把用户态批处理的 GDI BitBlt 提交到重定向位图，再等 DWM 采样当前帧后取消隐藏，避免黑块闪现。
            GdiFlush();
            if (cloaked) FlushDwm();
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

        private static void FlushDwm()
        {
            try { DwmFlush(); }
            catch (DllNotFoundException) { }
            catch (EntryPointNotFoundException) { }
        }

        internal static void RedrawLayout(Control control)
        {
            // 连续拖动时只同步提交布局实际弄脏的区域，避免每帧多画一遍整棵控件树。
            if (control.IsHandleCreated && control.Visible)
            {
                RedrawWindow(control.Handle, IntPtr.Zero, IntPtr.Zero, RdwAllChildren | RdwUpdateNow);
            }
        }

        internal static void RedrawTree(Control control)
        {
            // 显隐、恢复或整页切换时同步重绘包含原生子窗口在内的整棵控件树，不留未刷新的黑色重定向块。
            if (control.IsHandleCreated && control.Visible)
            {
                RedrawWindow(
                    control.Handle,
                    IntPtr.Zero,
                    IntPtr.Zero,
                    RdwInvalidate | RdwErase | RdwFrame | RdwAllChildren | RdwUpdateNow | RdwEraseNow);
            }
        }

        internal static void FreezeRedraw(Control control, Action action, Action focusBeforePaint = null)
        {
            if (control == null || !control.IsHandleCreated || !control.Visible)
            {
                action();
                if (focusBeforePaint != null) focusBeforePaint();
                return;
            }
            IntPtr handle = control.Handle;
            int style = GetWindowLong(handle, ExtendedStyle);
            bool compose = focusBeforePaint != null && (style & Composited) == 0;
            if (compose) SetWindowLong(handle, ExtendedStyle, style | Composited);
            SendMessage(handle, WmSetRedraw, IntPtr.Zero, IntPtr.Zero);
            bool completed = false;
            try
            {
                action();
                completed = true;
            }
            finally
            {
                if (!control.IsDisposed && control.IsHandleCreated && control.Handle == handle)
                {
                    SendMessage(handle, WmSetRedraw, new IntPtr(1), IntPtr.Zero);
                    try
                    {
                        // WM_SETREDRAW 恢复可见性后才能聚焦原生编辑器。先确定焦点再一起提交边框和子窗口。
                        if (completed && focusBeforePaint != null) focusBeforePaint();
                        RedrawTree(control);
                    }
                    finally
                    {
                        if (compose && control.IsHandleCreated && control.Handle == handle)
                            SetWindowLong(handle, ExtendedStyle, GetWindowLong(handle, ExtendedStyle) & ~Composited);
                    }
                }
            }
        }

        protected void RemoveComposition()
        {
            SetWindowLong(Handle, ExtendedStyle, GetWindowLong(Handle, ExtendedStyle) & ~Composited);
            SetWindowPos(Handle, IntPtr.Zero, 0, 0, 0, 0, 0x0001 | 0x0002 | 0x0004 | 0x0010 | 0x0020);
        }

        [DllImport("dwmapi.dll")]
        private static extern int DwmSetWindowAttribute(IntPtr window, int attribute, ref int value, int size);
        [DllImport("dwmapi.dll")]
        private static extern int DwmFlush();
        [DllImport("gdi32.dll")]
        private static extern bool GdiFlush();
        [DllImport("user32.dll")]
        private static extern bool IsIconic(IntPtr window);
        [DllImport("user32.dll")]
        private static extern bool IsZoomed(IntPtr window);
        [DllImport("user32.dll")]
        private static extern IntPtr SendMessage(IntPtr window, int message, IntPtr wparam, IntPtr lparam);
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
