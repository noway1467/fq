using System;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Forms;

namespace FeiqLight
{
    internal interface IWheelScrollRail
    {
        Control ScrollHost { get; }
    }

    internal interface IWheelScrollTarget
    {
        bool CanWheelScroll { get; }
    }

    // Win7 或关闭系统「悬停滚动非活动窗口」时，WM_MOUSEWHEEL 仅送往焦点控件。
    // 线程级过滤器在不抢焦点的前提下，将跨区滚轮转发到指针下方最近的可滚动容器。
    internal sealed class MouseWheelHoverRouter : IMessageFilter
    {
        private const int WmMouseWheel = 0x020A;
        private const uint GaRoot = 2;

        [StructLayout(LayoutKind.Sequential)]
        private struct NativePoint { internal int X, Y; }

        private delegate bool EnumThreadProc(IntPtr handle, IntPtr lParam);

        [ThreadStatic]
        private static MouseWheelHoverRouter installed;
        private bool routing;

        internal static void EnsureInstalled()
        {
            if (installed != null) return;
            installed = new MouseWheelHoverRouter();
            Application.AddMessageFilter(installed);
        }

        public bool PreFilterMessage(ref Message m)
        {
            if (m.Msg != WmMouseWheel || routing) return false;
            if (GetCapture() != IntPtr.Zero) return false;
            long lp = m.LParam.ToInt64();
            var point = new NativePoint
            {
                X = unchecked((short)(lp & 0xFFFF)),
                Y = unchecked((short)((lp >> 16) & 0xFFFF))
            };
            IntPtr hoveredHandle = WindowFromPoint(point);
            if (hoveredHandle == IntPtr.Zero || hoveredHandle == m.HWnd) return false;
            if (GetWindowThreadProcessId(hoveredHandle, IntPtr.Zero) != GetCurrentThreadId()) return false;
            if (!IsWindowVisible(hoveredHandle)) return false;
            IntPtr rootHandle = GetAncestor(hoveredHandle, GaRoot);
            if (rootHandle == IntPtr.Zero || !IsWindowVisible(rootHandle) || !IsWindowEnabled(rootHandle)) return false;
            Control hovered = Control.FromChildHandle(hoveredHandle);
            if (hovered == null || hovered.IsDisposed || !hovered.Visible) return false;
            Form topForm = hovered.FindForm();
            if (topForm != null &&
                (topForm.IsDisposed || !topForm.IsHandleCreated || !topForm.Visible ||
                    !topForm.Enabled || !IsWindowEnabled(topForm.Handle)))
            {
                return false;
            }
            if (HasOpenPopupOrDropDown(m.HWnd)) return false;
            if (IsFocusedNativeWheelControl(hovered, GetFocus())) return false;
            Control target = FindScrollTarget(hovered);
            if (target == null || target.IsDisposed || !target.IsHandleCreated || !IsWindowEnabled(target.Handle))
            {
                return false;
            }
            if (IsWithinTarget(target, m.HWnd)) return false;
            routing = true;
            try { SendMessage(target.Handle, m.Msg, m.WParam, m.LParam); }
            finally { routing = false; }
            return true;
        }

        private static bool HasOpenPopupOrDropDown(IntPtr messageHandle)
        {
            if (IsDroppedCombo(messageHandle) || IsDroppedCombo(GetFocus())) return true;
            bool open = false;
            EnumThreadWindows(GetCurrentThreadId(), delegate(IntPtr handle, IntPtr lParam)
            {
                if (!IsWindowVisible(handle)) return true;
                if (Control.FromHandle(handle) is ToolStripDropDown || IsNativePopupClass(handle))
                {
                    open = true;
                    return false;
                }
                return true;
            }, IntPtr.Zero);
            return open;
        }

        private static bool IsDroppedCombo(IntPtr handle)
        {
            ComboBox combo = handle == IntPtr.Zero ? null : Control.FromChildHandle(handle) as ComboBox;
            return combo != null && combo.DroppedDown;
        }

        private static bool IsNativePopupClass(IntPtr handle)
        {
            var buffer = new StringBuilder(32);
            int count = GetClassName(handle, buffer, buffer.Capacity);
            if (count <= 0) return false;
            string name = buffer.ToString(0, count);
            return String.Equals(name, "ComboLBox", StringComparison.OrdinalIgnoreCase) || name == "#32768";
        }

        private static bool IsFocusedNativeWheelControl(Control hovered, IntPtr focusHandle)
        {
            if (focusHandle == IntPtr.Zero) return false;
            for (Control current = hovered; current != null; current = current.Parent)
            {
                if (!current.IsHandleCreated) continue;
                if (current.Handle != focusHandle && !IsChild(current.Handle, focusHandle)) continue;
                if (current is ComboBox || current is RichTextBox || current is TrackBar || current is UpDownBase)
                {
                    return true;
                }
                TextBox textBox = current as TextBox;
                if (textBox != null && textBox.Multiline) return true;
            }
            return false;
        }

        private static Control FindScrollTarget(Control hovered)
        {
            for (Control current = hovered; current != null; current = current.Parent)
            {
                IWheelScrollRail rail = current as IWheelScrollRail;
                if (rail != null)
                {
                    if (IsScrollTarget(rail.ScrollHost)) return rail.ScrollHost;
                    continue;
                }
                if (IsScrollTarget(current)) return current;
            }
            return null;
        }

        private static bool IsScrollTarget(Control control)
        {
            if (control == null || control.IsDisposed || !control.Visible ||
                !control.Enabled || !control.IsHandleCreated || !IsWindowEnabled(control.Handle))
            {
                return false;
            }
            IWheelScrollTarget wheelTarget = control as IWheelScrollTarget;
            if (wheelTarget != null) return wheelTarget.CanWheelScroll;
            RichTextBox rich = control as RichTextBox;
            if (rich != null) return HasVerticalScrollBar(rich.ScrollBars);
            TextBox textBox = control as TextBox;
            if (textBox != null)
            {
                return textBox.Multiline &&
                    (textBox.ScrollBars == ScrollBars.Vertical || textBox.ScrollBars == ScrollBars.Both);
            }
            ScrollableControl scrollable = control as ScrollableControl;
            return scrollable != null && scrollable.AutoScroll && scrollable.VerticalScroll.Visible;
        }

        private static bool HasVerticalScrollBar(RichTextBoxScrollBars bars)
        {
            return bars == RichTextBoxScrollBars.Vertical ||
                bars == RichTextBoxScrollBars.ForcedVertical ||
                bars == RichTextBoxScrollBars.Both ||
                bars == RichTextBoxScrollBars.ForcedBoth;
        }

        private static bool ConsumesOwnWheel(Control control)
        {
            if (control is TrackBar || control is ComboBox || control is UpDownBase ||
                control is IWheelScrollTarget || control is RichTextBox)
            {
                return true;
            }
            TextBox textBox = control as TextBox;
            return textBox != null && textBox.Multiline &&
                (textBox.ScrollBars == ScrollBars.Vertical || textBox.ScrollBars == ScrollBars.Both);
        }

        private static bool IsWithinTarget(Control target, IntPtr messageHandle)
        {
            if (messageHandle == IntPtr.Zero) return false;
            IWheelScrollRail rail = Control.FromChildHandle(messageHandle) as IWheelScrollRail;
            if (rail != null && rail.ScrollHost == target) return true;
            IntPtr targetHandle = target.Handle;
            if (messageHandle == targetHandle) return true;
            if (!IsChild(targetHandle, messageHandle)) return false;
            for (Control current = Control.FromChildHandle(messageHandle);
                current != null && current != target;
                current = current.Parent)
            {
                if (ConsumesOwnWheel(current)) return false;
            }
            return true;
        }

        [DllImport("kernel32.dll")] private static extern uint GetCurrentThreadId();
        [DllImport("user32.dll")] private static extern IntPtr WindowFromPoint(NativePoint point);
        [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(IntPtr handle, IntPtr processId);
        [DllImport("user32.dll")] private static extern bool IsWindowVisible(IntPtr handle);
        [DllImport("user32.dll")] private static extern bool IsWindowEnabled(IntPtr handle);
        [DllImport("user32.dll")] private static extern IntPtr GetAncestor(IntPtr handle, uint flags);
        [DllImport("user32.dll")] private static extern bool IsChild(IntPtr parent, IntPtr child);
        [DllImport("user32.dll")] private static extern IntPtr GetFocus();
        [DllImport("user32.dll")] private static extern IntPtr GetCapture();
        [DllImport("user32.dll")]
        private static extern bool EnumThreadWindows(uint threadId, EnumThreadProc callback, IntPtr lParam);
        [DllImport("user32.dll", EntryPoint = "GetClassNameW", CharSet = CharSet.Unicode)]
        private static extern int GetClassName(IntPtr handle, StringBuilder className, int maxCount);
        [DllImport("user32.dll", EntryPoint = "SendMessageW")]
        private static extern IntPtr SendMessage(IntPtr handle, int message, IntPtr wParam, IntPtr lParam);
    }
}
