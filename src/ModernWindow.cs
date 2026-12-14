using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Text;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed class ModernMenuRenderer : ToolStripProfessionalRenderer
    {
        public ModernMenuRenderer()
        {
            RoundedEdges = false;
        }

        private static Color ItemColor(ToolStripItem item)
        {
            if (!item.Enabled) return Theme.Blend(Theme.Muted, Theme.Surface, .6F);
            return Theme.DestructiveMenu(item.Text) ? Theme.Danger : Theme.Ink;
        }

        private static float Scale(Graphics g)
        {
            return g.DpiX / 96F;
        }

        protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs e)
        {
            ToolStripMenuItem menuItem = e.Item as ToolStripMenuItem;
            float scale = Scale(e.Graphics);
            bool shortcut = menuItem != null &&
                !String.IsNullOrEmpty(menuItem.ShortcutKeyDisplayString) &&
                e.Text == menuItem.ShortcutKeyDisplayString &&
                e.Text != e.Item.Text;
            e.TextColor = shortcut ? Theme.Blend(Theme.Muted, Theme.Surface, .85F) : ItemColor(e.Item);
            // 原生文字区是各项共用、按最长文字量出的窄框；正文移到固定图标栏后时不能再从它扣宽度，
            // 改为按本项实际宽度排布：正文左对齐到右侧留白前，快捷键右对齐到同一位置，不再截掉末字。
            int left = shortcut
                ? e.TextRectangle.Left
                : Math.Max(e.TextRectangle.Left, Theme.MenuTextLeft(e.ToolStrip, scale));
            int right = e.Item.Width - Theme.MenuTrailing(e.Item, scale);
            e.TextRectangle = new Rectangle(left, 0, Math.Max(1, right - left), e.Item.Height);
            e.TextFormat |= TextFormatFlags.VerticalCenter;
            if (!shortcut) e.TextFormat |= TextFormatFlags.EndEllipsis;
            base.OnRenderItemText(e);
        }

        protected override void OnRenderImageMargin(ToolStripRenderEventArgs e) { }

        protected override void OnRenderItemCheck(ToolStripItemImageRenderEventArgs e)
        {
            if (e.Item.Tag as string == "switch") return;
            float scale = Scale(e.Graphics);
            int size = (int)(18 * scale);
            var area = new Rectangle((int)(14 * scale), (e.Item.Height - size) / 2, size, size);
            Theme.Glyph(e.Graphics, "check", area, Theme.Blue);
        }

        protected override void OnRenderArrow(ToolStripArrowRenderEventArgs e)
        {
            float scale = Scale(e.Graphics);
            int size = (int)(14 * scale);
            Rectangle area = e.ArrowRectangle;
            // 子菜单箭头贴本项右缘，与正文为它让出的位置一致；原生箭头区跟随共享文字区，会落在菜单中间。
            if (e.Item is ToolStripMenuItem && e.Item.IsOnDropDown)
            {
                area = new Rectangle(e.Item.Width - (int)(16 * scale) - size, 0, size, e.Item.Height);
            }
            var glyphRect = new Rectangle(
                area.Left + (area.Width - size) / 2,
                area.Top + (area.Height - size) / 2,
                size,
                size);
            Theme.Glyph(e.Graphics, "chevron-right", glyphRect, Theme.Blend(Theme.Muted, Theme.Surface, .9F));
        }

        protected override void OnRenderSeparator(ToolStripSeparatorRenderEventArgs e)
        {
            float scale = Scale(e.Graphics);
            using (var p = new Pen(Theme.Line))
            {
                e.Graphics.DrawLine(
                    p,
                    (int)(12 * scale),
                    e.Item.Height / 2,
                    e.Item.Width - (int)(12 * scale),
                    e.Item.Height / 2);
            }
        }

        protected override void OnRenderToolStripBackground(ToolStripRenderEventArgs e)
        {
            e.Graphics.Clear(Theme.Surface);
        }

        protected override void OnRenderToolStripBorder(ToolStripRenderEventArgs e)
        {
            // Windows 11 由 DWM 绘制圆角与描边；旧系统窗口为直角，只画贴边细线，不画会露出方角的圆角框。
            if (Theme.Windows11) return;
            Color edge = Theme.Dark
                ? Theme.Blend(Color.White, Theme.Surface, .12F)
                : Theme.Blend(Color.Black, Theme.Surface, .12F);
            using (var pen = new Pen(edge))
            {
                e.Graphics.DrawRectangle(pen, 0, 0, e.ToolStrip.Width - 1, e.ToolStrip.Height - 1);
            }
        }

        protected override void OnRenderMenuItemBackground(ToolStripItemRenderEventArgs e)
        {
            float scale = Scale(e.Graphics);
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            if (e.Item.Selected && e.Item.Enabled)
            {
                var r = new RectangleF(1, 1, e.Item.Width - 2, e.Item.Height - 2);
                Color fill = Theme.DestructiveMenu(e.Item.Text)
                    ? Theme.Blend(Theme.Danger, Theme.Surface, .10F)
                    : Theme.Hover;
                using (GraphicsPath path = Theme.RoundedF(r, 7 * scale))
                using (var b = new SolidBrush(fill))
                {
                    e.Graphics.FillPath(b, path);
                }
            }
            ToolStripMenuItem item = e.Item as ToolStripMenuItem;
            if (item != null && (!item.Checked || item.Tag as string == "switch") && item.Image == null)
            {
                int size = (int)(19 * scale);
                Color iconColor = item.Enabled && !Theme.DestructiveMenu(item.Text)
                    ? Theme.Blend(Theme.Muted, Theme.Ink, .35F)
                    : ItemColor(item);
                var iconRect = new Rectangle((int)(14 * scale), (item.Height - size) / 2, size, size);
                Theme.Glyph(e.Graphics, Theme.MenuGlyph(item.Text), iconRect, iconColor);
            }
            // 带开关的菜单项（如夜间模式）在右侧绘制状态，避免用勾选冒充开关。
            if (item != null && item.Tag as string == "switch")
            {
                var track = new RectangleF(
                    item.Width - (16 + 30) * scale,
                    (item.Height - 17 * scale) / 2,
                    30 * scale,
                    17 * scale);
                Color trackColor = item.Checked
                    ? Theme.Blue
                    : Theme.Blend(Theme.Muted, Theme.Surface, .4F);
                using (GraphicsPath path = Theme.RoundedF(track, track.Height / 2))
                using (var b = new SolidBrush(trackColor))
                {
                    e.Graphics.FillPath(b, path);
                }
                float dot = track.Height - 5 * scale;
                float dotX = item.Checked ? track.Right - dot - 2.5F * scale : track.Left + 2.5F * scale;
                using (var b = new SolidBrush(Color.White))
                {
                    e.Graphics.FillEllipse(b, dotX, track.Top + 2.5F * scale, dot, dot);
                }
            }
        }
    }

    public class ModernWindow : Form
    {
        internal static void ShowOrActivate(Form window, IWin32Window owner = null,
            FormWindowState restoreState = FormWindowState.Normal)
        {
            if (!window.Visible)
            {
                if (owner == null) window.Show();
                else window.Show(owner);
            }
            if (window.WindowState == FormWindowState.Minimized) window.WindowState = restoreState;
            window.Activate();
        }

        [Flags]
        private enum ResizeEdges { None = 0, Left = 1, Right = 2, Top = 4, Bottom = 8 }

        private sealed class BufferedPanel : Panel
        {
            public BufferedPanel()
            {
                DoubleBuffered = true;
                ResizeRedraw = true;
            }
        }

        private sealed class BufferedTable : TableLayoutPanel
        {
            public BufferedTable()
            {
                DoubleBuffered = true;
                ResizeRedraw = true;
            }
        }

        public readonly Panel Surface = new BufferedPanel { Dock = DockStyle.Fill, BackColor = Theme.Surface };
        private readonly TableLayoutPanel chrome = new BufferedTable
        {
            Dock = DockStyle.Top,
            Height = 36,
            BackColor = Theme.Surface,
            ColumnCount = 2,
            RowCount = 1,
            Margin = Padding.Empty
        };
        private readonly Label caption = Theme.Label("", Theme.Small, Theme.Muted);
        private readonly Button minimize;
        private readonly Button maximize;
        private readonly Button closeButton;
        private bool secondaryWindow;
        private ResizeEdges manualResize;
        private Point manualResizeOrigin;
        private Rectangle manualResizeBounds;
        private Timer resizeTimer;
        private Point pendingResizePoint;
        private bool resizePending;
        private double resizeFrameAt;
        private bool resizeWindow = true;
        private bool composedResize;

        internal static bool IsResizing(Control control)
        {
            for (Control parent = control; parent != null; parent = parent.Parent)
            {
                ModernWindow window = parent as ModernWindow;
                if (window != null) return window.manualResize != ResizeEdges.None;
            }
            return false;
        }

        protected void UseSecondaryChrome()
        {
            secondaryWindow = true;
            UpdateResizePadding();
            chrome.Height = 56;
            caption.Font = Theme.Section;
            caption.ForeColor = Theme.Ink;
            chrome.Padding = new Padding(0, 0, 0, 1);
            Control actions = chrome.GetControlFromPosition(1, 0);
            if (actions != null) actions.Padding = new Padding(0, 10, 0, 0);
            chrome.Paint += delegate(object sender, PaintEventArgs e)
            {
                using (var line = new Pen(Theme.Line))
                {
                    e.Graphics.DrawLine(line, 0, chrome.Height - 1, chrome.Width, chrome.Height - 1);
                }
            };
            Invalidate();
        }

        // 一体化标题栏：供设置窗口等与画布同底色的对话框使用，消除顶栏与侧栏/内容底色割裂；其他窗口不受影响。
        protected void UseUnifiedChrome(Color back)
        {
            chrome.Height = 40;
            chrome.BackColor = back;
            caption.Font = Theme.Small;
            caption.ForeColor = Theme.Muted;
            caption.Padding = new Padding(18, 0, 0, 0);
            Control actions = chrome.GetControlFromPosition(1, 0);
            if (actions != null)
            {
                actions.BackColor = back;
                actions.Padding = new Padding(10, 4, 8, 4);
            }
            if (closeButton != null)
            {
                var close = (RoundedButton)closeButton;
                close.BackColor = back;
                close.Size = new Size(32, 32);
                close.Radius = 8;
                close.HoverBack = Theme.Hover;
                close.HoverFore = Theme.Ink;
            }
            Invalidate();
        }

        public bool ResizeWindow
        {
            get { return resizeWindow; }
            set
            {
                resizeWindow = value;
                UpdateResizePadding();
                if (minimize != null)
                {
                    minimize.Visible = value;
                    maximize.Visible = value;
                    chrome.ColumnStyles[1].Width = value ? 138 : 54;
                    chrome.Height = value ? 36 : 52;
                    caption.Font = value ? Theme.Small : Theme.Title;
                    caption.ForeColor = value ? Theme.Muted : Theme.Ink;
                    caption.Padding = new Padding(value ? 15 : 24, value ? 0 : 4, 0, 0);
                    Control actions = chrome.GetControlFromPosition(1, 0);
                    if (actions != null)
                    {
                        actions.Padding = new Padding(value ? 0 : 10, value ? 0 : 10, value ? 0 : 12, 0);
                    }
                    if (closeButton != null)
                    {
                        var close = (RoundedButton)closeButton;
                        close.Size = value ? new Size(46, 32) : new Size(32, 32);
                        close.Radius = value ? 0 : 8;
                        close.HoverBack = value ? Color.FromArgb(232, 17, 35) : Theme.Hover;
                        close.HoverFore = value ? Color.White : Theme.Ink;
                    }
                }
                if (IsHandleCreated) UpdateStyles();
            }
        }

        private float windowScale;
        internal float WindowScale
        {
            get
            {
                if (windowScale == 0)
                {
                    using (Graphics graphics = Graphics.FromHwnd(IsHandleCreated ? Handle : IntPtr.Zero))
                        windowScale = graphics.DpiX / 96F;
                }
                return windowScale;
            }
        }

        private int ResizeBorder { get { return Math.Max(6, (int)Math.Ceiling(6 * WindowScale)); } }

        private void UpdateResizePadding()
        {
            // 子控件会先收到命中测试；让四边属于顶层窗口，系统才能显示缩放光标并开始拖拽。
            int border = ResizeWindow && WindowState == FormWindowState.Normal
                ? ResizeBorder
                : secondaryWindow ? 3 : 1;
            Padding = new Padding(border);
        }

        protected override CreateParams CreateParams
        {
            get
            {
                CreateParams value = base.CreateParams;
                value.ClassStyle |= 0x00020000;
                // 无边框只负责外观；保留 Shell 所需的系统菜单与最小化能力，任务栏再次点击才能收起。
                if (ResizeWindow) value.Style |= 0x00080000 | 0x00020000 | 0x00010000;
                return value;
            }
        }

        public ModernWindow()
        {
            Theme.Apply(this);
            DoubleBuffered = true;
            SetStyle(ControlStyles.ResizeRedraw, true);
            FormBorderStyle = FormBorderStyle.None;
            UpdateResizePadding();
            StartPosition = FormStartPosition.CenterScreen;
            MinimumSize = new Size(400, 300);
            Controls.Add(Surface);
            Controls.Add(chrome);
            chrome.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            chrome.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 138));
            chrome.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            caption.Dock = DockStyle.Fill;
            caption.Padding = new Padding(15, 0, 0, 0);
            caption.Margin = Padding.Empty;
            chrome.Controls.Add(caption, 0, 0);
            var actions = new FlowLayoutPanel
            {
                Dock = DockStyle.Right,
                Width = 138,
                FlowDirection = FlowDirection.LeftToRight,
                WrapContents = false,
                Margin = Padding.Empty
            };
            minimize = Theme.IconButton("min", "最小化", delegate { WindowState = FormWindowState.Minimized; }, false);
            maximize = Theme.IconButton("max", "最大化", delegate
            {
                if (ResizeWindow)
                {
                    WindowState = WindowState == FormWindowState.Maximized
                        ? FormWindowState.Normal
                        : FormWindowState.Maximized;
                }
            }, false);
            var close = (RoundedButton)Theme.IconButton("close", "关闭窗口", delegate { Close(); }, false);
            closeButton = close;
            // 标题栏按钮沿用系统惯例：直角、关闭键悬停为红底白字。
            close.HoverBack = Color.FromArgb(232, 17, 35);
            close.HoverFore = Color.White;
            foreach (Button button in new[] { minimize, maximize, close })
            {
                button.Margin = Padding.Empty;
                button.Size = new Size(46, 32);
                ((RoundedButton)button).Radius = 0;
                actions.Controls.Add(button);
            }
            actions.Dock = DockStyle.Fill;
            actions.Margin = Padding.Empty;
            chrome.Controls.Add(actions, 1, 0);
            caption.MouseDown += Drag;
            chrome.MouseDown += Drag;
            caption.DoubleClick += delegate
            {
                if (ResizeWindow)
                {
                    WindowState = WindowState == FormWindowState.Maximized
                        ? FormWindowState.Normal
                        : FormWindowState.Maximized;
                }
            };
            TextChanged += delegate { caption.Text = Text; };
            LocationChanged += delegate { MaximizedBounds = Screen.FromControl(this).WorkingArea; };
            MaximizedBounds = Screen.FromControl(this).WorkingArea;
        }

        // 各自绘控件与容器独立双缓冲；不强制整棵原生子窗口 WS_EX_COMPOSITED，
        // 避免遮挡/恢复时原生编辑器与滚动控件的呈现被同一合成周期牵制。
        protected override void OnHandleCreated(EventArgs e)
        {
            windowScale = 0;
            base.OnHandleCreated(e);
            UpdateResizePadding();
            Theme.WindowShadow(Handle);
        }

        protected override void OnHandleDestroyed(EventArgs e)
        {
            CancelPendingResize();
            manualResize = ResizeEdges.None;
            composedResize = false;
            base.OnHandleDestroyed(e);
        }

        protected override void SetVisibleCore(bool value)
        {
            // 模态窗在 WinForms 重新 EnableWindow(Owner) 前就会先隐藏，系统会把焦点和 Z 序切到桌面或其他程序；
            // 提前恢复可见 Owner 的可用状态并激活它，避免点击保存/关闭后主窗口整体落到底部。
            if (!value && Modal && IsHandleCreated &&
                Owner != null && !Owner.IsDisposed && Owner.IsHandleCreated && Owner.Visible)
            {
                EnableWindow(Owner.Handle, true);
                SetActiveWindow(Owner.Handle);
            }
            base.SetVisibleCore(value);
        }

        private void Drag(object sender, MouseEventArgs e)
        {
            if (e.Button == MouseButtons.Left)
            {
                ReleaseCapture();
                SendMessage(Handle, 0xA1, new IntPtr(2), IntPtr.Zero);
            }
        }

        private ResizeEdges ResizeEdgeAt(Point point)
        {
            if (!ResizeWindow || WindowState != FormWindowState.Normal || !ClientRectangle.Contains(point))
            {
                return ResizeEdges.None;
            }
            int edge = ResizeBorder;
            ResizeEdges result = ResizeEdges.None;
            if (point.X < edge) result |= ResizeEdges.Left;
            else if (point.X >= ClientSize.Width - edge) result |= ResizeEdges.Right;
            if (point.Y < edge) result |= ResizeEdges.Top;
            else if (point.Y >= ClientSize.Height - edge) result |= ResizeEdges.Bottom;
            return result;
        }

        private static Cursor ResizeCursor(ResizeEdges edge)
        {
            bool horizontal = (edge & (ResizeEdges.Left | ResizeEdges.Right)) != 0;
            bool vertical = (edge & (ResizeEdges.Top | ResizeEdges.Bottom)) != 0;
            bool sameDiagonal = ((edge & ResizeEdges.Left) != 0) == ((edge & ResizeEdges.Top) != 0);
            if (horizontal && vertical) return sameDiagonal ? Cursors.SizeNWSE : Cursors.SizeNESW;
            if (horizontal) return Cursors.SizeWE;
            return vertical ? Cursors.SizeNS : Cursors.Default;
        }

        private void ResizeTo(Point cursor)
        {
            int dx = cursor.X - manualResizeOrigin.X;
            int dy = cursor.Y - manualResizeOrigin.Y;
            int left = manualResizeBounds.Left;
            int top = manualResizeBounds.Top;
            int right = manualResizeBounds.Right;
            int bottom = manualResizeBounds.Bottom;
            if ((manualResize & ResizeEdges.Left) != 0) left += dx;
            else if ((manualResize & ResizeEdges.Right) != 0) right += dx;
            if ((manualResize & ResizeEdges.Top) != 0) top += dy;
            else if ((manualResize & ResizeEdges.Bottom) != 0) bottom += dy;
            int minimumWidth = Math.Max(1, MinimumSize.Width);
            int minimumHeight = Math.Max(1, MinimumSize.Height);
            if (right - left < minimumWidth)
            {
                if ((manualResize & ResizeEdges.Left) != 0) left = right - minimumWidth;
                else right = left + minimumWidth;
            }
            if (bottom - top < minimumHeight)
            {
                if ((manualResize & ResizeEdges.Top) != 0) top = bottom - minimumHeight;
                else bottom = top + minimumHeight;
            }
            Rectangle next = Rectangle.FromLTRB(left, top, right, bottom);
            if (Bounds == next) return;
            Bounds = next;
            RedrawLayout(this);
        }

        private void QueueResize(Point point)
        {
            pendingResizePoint = point;
            resizePending = true;
            double remaining = 16 - (Motion.Now - resizeFrameAt);
            if (remaining <= 0)
            {
                ApplyPendingResize();
                return;
            }
            if (resizeTimer == null)
            {
                resizeTimer = new Timer();
                resizeTimer.Tick += delegate { ApplyPendingResize(); };
            }
            // 已排定的帧只更新目标坐标，避免连续输入不断重启计时器。
            if (resizeTimer.Enabled) return;
            resizeTimer.Interval = Math.Max(1, Math.Min(16, (int)Math.Ceiling(remaining)));
            resizeTimer.Start();
        }

        private void ApplyPendingResize()
        {
            if (resizeTimer != null) resizeTimer.Stop();
            if (!resizePending || manualResize == ResizeEdges.None) return;
            resizePending = false;
            // 布局与绘制本身也占用一帧的时间，慢帧结束后只留出合并后续鼠标消息的间隔。
            double start = Motion.Now;
            ResizeTo(pendingResizePoint);
            resizeFrameAt = Math.Max(start, Motion.Now - 14);
        }

        private void CancelPendingResize()
        {
            resizePending = false;
            if (resizeTimer != null) resizeTimer.Stop();
        }

        internal static void RedrawLayout(Control control)
        {
            // 同步处理布局实际弄脏的区域，避免连续鼠标消息推迟 WM_PAINT；不再强制擦除整棵控件树。
            if (control.IsHandleCreated && control.Visible)
            {
                RedrawWindow(control.Handle, IntPtr.Zero, IntPtr.Zero, 0x0080 | 0x0100);
            }
        }

        protected override void OnMouseDown(MouseEventArgs e)
        {
            ResizeEdges edge = e.Button == MouseButtons.Left ? ResizeEdgeAt(e.Location) : ResizeEdges.None;
            if (edge != ResizeEdges.None)
            {
                manualResize = edge;
                manualResizeOrigin = PointToScreen(e.Location);
                manualResizeBounds = Bounds;
                CancelPendingResize();
                resizeFrameAt = Motion.Now - 16;
                Capture = true;
                if (!Capture)
                {
                    manualResize = ResizeEdges.None;
                    return;
                }
                ComposeWhileResizing(true);
                Cursor.Current = ResizeCursor(edge);
                return;
            }
            base.OnMouseDown(e);
        }

        // 首次显示与拖动期间临时使用 WS_EX_COMPOSITED，避免子控件逐个露出；常态保留原生编辑器的绘制方式。
        protected void ShowComposed()
        {
            int style = GetWindowLong(Handle, -20);
            bool added = (style & 0x02000000) == 0;
            if (added) SetWindowLong(Handle, -20, style | 0x02000000);
            try
            {
                base.SetVisibleCore(true);
                RedrawLayout(this);
            }
            finally
            {
                if (added && IsHandleCreated && !composedResize) RemoveComposition();
            }
        }

        private void RemoveComposition()
        {
            SetWindowLong(Handle, -20, GetWindowLong(Handle, -20) & ~0x02000000);
            SetWindowPos(Handle, IntPtr.Zero, 0, 0, 0, 0, 0x0001 | 0x0002 | 0x0004 | 0x0010 | 0x0020);
        }

        private void ComposeWhileResizing(bool enable)
        {
            if (!IsHandleCreated || composedResize == enable) return;
            int style = GetWindowLong(Handle, -20);
            // 已有的合成位不归本次缩放所有，收尾时不能撤销它。
            if (enable && (style & 0x02000000) != 0) return;
            composedResize = enable;
            if (enable) SetWindowLong(Handle, -20, style | 0x02000000);
            else RemoveComposition();
        }

        protected override void OnMouseMove(MouseEventArgs e)
        {
            if (manualResize != ResizeEdges.None)
            {
                QueueResize(PointToScreen(e.Location));
                Cursor.Current = ResizeCursor(manualResize);
                return;
            }
            Cursor.Current = ResizeCursor(ResizeEdgeAt(e.Location));
            base.OnMouseMove(e);
        }

        protected override void OnMouseLeave(EventArgs e)
        {
            if (manualResize == ResizeEdges.None) Cursor.Current = Cursors.Default;
            base.OnMouseLeave(e);
        }

        protected override void OnMouseUp(MouseEventArgs e)
        {
            if (manualResize == ResizeEdges.None)
            {
                base.OnMouseUp(e);
                return;
            }
            CancelPendingResize();
            ResizeTo(PointToScreen(e.Location));
            manualResize = ResizeEdges.None;
            ComposeWhileResizing(false);
            Capture = false;
            Invalidate(true);
            RedrawLayout(this);
            Cursor.Current = ResizeCursor(ResizeEdgeAt(PointToClient(Cursor.Position)));
        }

        protected override void OnMouseCaptureChanged(EventArgs e)
        {
            if (!Capture)
            {
                bool wasResizing = manualResize != ResizeEdges.None;
                CancelPendingResize();
                manualResize = ResizeEdges.None;
                Cursor.Current = Cursors.Default;
                if (wasResizing || composedResize)
                {
                    ComposeWhileResizing(false);
                    Invalidate(true);
                    RedrawLayout(this);
                }
            }
            base.OnMouseCaptureChanged(e);
        }

        protected override void OnDeactivate(EventArgs e)
        {
            if (manualResize != ResizeEdges.None || composedResize)
            {
                CancelPendingResize();
                manualResize = ResizeEdges.None;
                ComposeWhileResizing(false);
                Capture = false;
                Cursor.Current = Cursors.Default;
                Invalidate(true);
                RedrawLayout(this);
            }
            base.OnDeactivate(e);
        }

        protected override void WndProc(ref Message m)
        {
            if (m.Msg == 0x02e0 || m.Msg == 0x007e) windowScale = 0;
            if (m.Msg == 0x031e) Theme.WindowShadow(Handle);
            // Cursor 属性会被子控件继承；缩放光标只设置当前指针，且只接管本窗口自己的客户区。
            if (m.Msg == 0x0020 && m.WParam == Handle && (m.LParam.ToInt64() & 0xFFFF) == 1)
            {
                ResizeEdges edge = manualResize != ResizeEdges.None
                    ? manualResize
                    : ResizeEdgeAt(PointToClient(Cursor.Position));
                Cursor.Current = ResizeCursor(edge);
                m.Result = new IntPtr(1);
                return;
            }
            base.WndProc(ref m);
        }

        protected override void OnResize(EventArgs e)
        {
            if (WindowState != FormWindowState.Normal && manualResize != ResizeEdges.None)
            {
                CancelPendingResize();
                manualResize = ResizeEdges.None;
                Capture = false;
            }
            if (manualResize == ResizeEdges.None) ComposeWhileResizing(false);
            UpdateResizePadding();
            base.OnResize(e);
        }

        protected override void OnVisibleChanged(EventArgs e)
        {
            if (!Visible)
            {
                CancelPendingResize();
                manualResize = ResizeEdges.None;
                ComposeWhileResizing(false);
            }
            base.OnVisibleChanged(e);
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing && resizeTimer != null) resizeTimer.Dispose();
            base.Dispose(disposing);
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            base.OnPaint(e);
            using (var p = new Pen(Color.Black, 1))
            {
                e.Graphics.DrawRectangle(p, 0, 0, ClientSize.Width - 1, ClientSize.Height - 1);
            }
        }

        [DllImport("user32.dll")]
        private static extern bool ReleaseCapture();
        [DllImport("user32.dll")]
        private static extern IntPtr SendMessage(IntPtr h, int msg, IntPtr w, IntPtr l);
        [DllImport("user32.dll")]
        private static extern bool EnableWindow(IntPtr hWnd, bool bEnable);
        [DllImport("user32.dll")]
        private static extern IntPtr SetActiveWindow(IntPtr hWnd);
        [DllImport("user32.dll")]
        private static extern bool RedrawWindow(IntPtr window, IntPtr rect, IntPtr region, uint flags);
        [DllImport("user32.dll")]
        private static extern int GetWindowLong(IntPtr window, int index);
        [DllImport("user32.dll")]
        private static extern int SetWindowLong(IntPtr window, int index, int value);
        [DllImport("user32.dll")]
        private static extern bool SetWindowPos(
            IntPtr window, IntPtr insertAfter, int x, int y, int width, int height, uint flags);
    }

    public sealed class SkyPanel : Panel
    {
        public SkyPanel()
        {
            DoubleBuffered = true;
        }

        protected override void OnPaintBackground(PaintEventArgs e)
        {
            if (Width < 1 || Height < 1) return;
            e.Graphics.Clear(Theme.Surface);
            using (var p = new Pen(Theme.Line))
            {
                e.Graphics.DrawLine(p, 0, Height - 1, Width, Height - 1);
            }
        }
    }
}
