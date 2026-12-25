using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed class ScrollbarFade : IDisposable
    {
        private readonly Timer timer = new Timer();
        private readonly Action repaint;
        private double fadeAt;
        internal float Opacity { get; private set; }

        internal ScrollbarFade(Action repaint)
        {
            this.repaint = repaint;
            timer.Tick += Tick;
        }
        internal void Show(bool pinned)
        {
            timer.Stop();
            SetOpacity(1);
            if (pinned) return;
            timer.Interval = 1000;
            fadeAt = Motion.Now + timer.Interval;
            timer.Start();
        }
        internal void Hide()
        {
            timer.Stop();
            SetOpacity(0);
        }
        private void Tick(object sender, EventArgs args)
        {
            float next = Motion.Enabled ? (float)Math.Max(0, Math.Min(1, 1 - (Motion.Now - fadeAt) / 400)) : 0;
            if (next == 0) timer.Stop(); else timer.Interval = 30;
            SetOpacity(next);
        }
        private void SetOpacity(float value)
        {
            if (Opacity == value) return;
            Opacity = value;
            repaint();
        }
        public void Dispose() { timer.Dispose(); }
    }

    // 自绘列表的平滑滚动与覆盖式细滚动条。
    // AutoScrollPosition 返回逻辑落点（滚动动画的终点），绘制与命中测试使用正在过渡的视觉偏移；
    // 因而“发送后到最新 / 收到消息不抢位置”等判断不受动画进度影响。
    // 不用 ScrollWindowEx 位块搬移，固定壁纸、入场动画与悬浮按钮每帧完整重绘，不会出现拼接错位。
    public abstract class SmoothScrollView : Control, IWheelScrollTarget
    {
        private Size content;
        private double offset, target, lastFrame;
        private readonly Func<bool> scrollStep;
        private readonly ScrollbarFade barFade;
        private bool barHover, barDrag;
        private int dragOrigin;
        private double dragOffset;
        protected SmoothScrollView()
        {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw | ControlStyles.Selectable, true);
            scrollStep = ScrollFrame;
            barFade = new ScrollbarFade(() => Invalidate(Track()));
        }
        protected float DpiScale { get { return DeviceDpi / 96F; } }
        protected int Dp(double value) { return (int)Math.Round(value * DpiScale); }
        public Size AutoScrollMinSize { get { return content; } set { content = value; offset = Clamp(offset); target = Clamp(target); Invalidate(); } }
        // 读取为负偏移（与 ScrollableControl 相同），写入使用正坐标并立即生效，会打断正在进行的平滑滚动。
        public Point AutoScrollPosition
        {
            get { return new Point(0, -(int)Math.Round(target)); }
            set { JumpTo(value.Y); }
        }
        // 当前绘制所用的视觉偏移。
        protected int ScrollOffset { get { return (int)Math.Round(offset); } }
        protected int MaxScroll { get { return Math.Max(0, content.Height - ClientSize.Height); } }
        internal bool CanWheelScroll { get { return MaxScroll > 0; } }
        bool IWheelScrollTarget.CanWheelScroll { get { return CanWheelScroll; } }
        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            MouseWheelHoverRouter.EnsureInstalled();
        }
        // 滚动动画是否仍在进行；测试与预览截图据此等待落位。
        public bool ScrollAnimating { get { return target != offset; } }
        // 滚动之外仍有过渡动画（如新消息浮现）时由子类扩展，截图与断言据此等待最终画面。
        public virtual bool Busy { get { return ScrollAnimating; } }
        protected virtual void OnScrollChanged() { }
        private double Clamp(double value) { return Math.Max(0, Math.Min(MaxScroll, value)); }
        protected void JumpTo(double y)
        {
            double next = Clamp(y); bool changed = Math.Round(next) != Math.Round(offset);
            offset = target = next; if (changed) OnScrollChanged();
            Invalidate();
        }
        protected void SmoothTo(double y)
        {
            double next = Clamp(y);
            if (!Motion.Enabled || !IsHandleCreated || !Visible) { JumpTo(next); ShowScrollbar(); return; }
            target = next;
            // 远距离跳转先贴近目标再滑行，长列表不会滚动数秒。
            double far = ClientSize.Height * 1.5;
            if (Math.Abs(target - offset) > far) { offset = target - Math.Sign(target - offset) * far; OnScrollChanged(); }
            lastFrame = Motion.Now; Motion.Run(scrollStep); ShowScrollbar();
        }
        protected void SmoothBy(double delta) { SmoothTo(target + delta); }
        // 内容在视口上方增减时同步平移逻辑与视觉位置，进行中的滚动动画不被打断。
        protected void OffsetScroll(double delta)
        {
            if (delta == 0) return;
            offset = Clamp(offset + delta); target = Clamp(target + delta); OnScrollChanged(); Invalidate();
        }
        private bool ScrollFrame()
        {
            if (IsDisposed) return false;
            double now = Motion.Now, elapsed = Math.Min(50, Math.Max(1, now - lastFrame)); lastFrame = now;
            target = Clamp(target);
            double before = offset;
            offset += (target - offset) * (1 - Math.Exp(-elapsed / 70.0));
            if (Math.Abs(target - offset) < .5) offset = target;
            if (Math.Round(before) != Math.Round(offset)) OnScrollChanged();
            Invalidate(); return offset != target;
        }
        protected override void OnMouseWheel(MouseEventArgs e)
        {
            base.OnMouseWheel(e);
            if (MaxScroll <= 0) return;
            int lines = SystemInformation.MouseWheelScrollLines;
            double notch = lines < 0 ? ClientSize.Height * .85 : Dp(34) * Math.Max(1, Math.Min(6, lines));
            SmoothBy(-e.Delta / 120.0 * notch);
            HandledMouseEventArgs handled = e as HandledMouseEventArgs;
            if (handled != null) handled.Handled = true;
        }
        protected override void OnResize(EventArgs e) { base.OnResize(e); offset = Clamp(offset); target = Clamp(target); }
        // 覆盖式滚动条：滚动时出现、静止约一秒后淡出；悬停变粗，可拖动或点击轨道翻页。
        protected void ShowScrollbar() { if (MaxScroll > 0 && Visible && IsHandleCreated) barFade.Show(barDrag || barHover); }
        private Rectangle Track() { int margin = Dp(4); return new Rectangle(ClientSize.Width - Dp(14), margin, Dp(14), Math.Max(1, ClientSize.Height - margin * 2)); }
        private Rectangle Thumb()
        {
            Rectangle track = Track(); int height = Math.Max(Dp(36), (int)((double)track.Height * ClientSize.Height / Math.Max(1, content.Height)));
            height = Math.Min(track.Height, height);
            int y = track.Top + (int)Math.Round((track.Height - height) * (MaxScroll == 0 ? 0 : offset / MaxScroll));
            return new Rectangle(track.Left, y, track.Width, height);
        }
        protected bool InScrollbar(Point point) { return MaxScroll > 0 && ClientRectangle.Contains(point) && point.X >= ClientSize.Width - Dp(14); }
        protected void DrawScrollbar(Graphics g)
        {
            float alpha = barFade.Opacity; if (alpha <= 0 || MaxScroll <= 0) return;
            Rectangle thumb = Thumb(); bool wide = barHover || barDrag; int width = Dp(wide ? 8 : 5);
            Rectangle bar = new Rectangle(ClientSize.Width - Dp(4) - width, thumb.Top, width, thumb.Height);
            SmoothingMode old = g.SmoothingMode; g.SmoothingMode = SmoothingMode.AntiAlias;
            using (GraphicsPath path = Theme.Rounded(bar, width / 2))
            using (SolidBrush brush = new SolidBrush(Color.FromArgb((int)(alpha * (wide ? 150 : 100)), Theme.ScrollThumb))) g.FillPath(brush, path);
            g.SmoothingMode = old;
        }
        // 子类在各自鼠标处理开始处调用；返回 true 表示事件已由滚动条处理。
        protected bool ScrollbarMouseDown(MouseEventArgs e)
        {
            if (e.Button != MouseButtons.Left || !InScrollbar(e.Location)) return false;
            Rectangle thumb = Thumb();
            if (e.Y >= thumb.Top && e.Y < thumb.Bottom) { barDrag = true; dragOrigin = e.Y; dragOffset = offset; JumpTo(offset); Capture = true; }
            else SmoothBy((e.Y < thumb.Top ? -1 : 1) * ClientSize.Height * .9);
            ShowScrollbar(); Invalidate(); return true;
        }
        protected bool ScrollbarMouseMove(MouseEventArgs e)
        {
            bool hover = InScrollbar(e.Location) || barDrag;
            if (hover != barHover) { barHover = hover; ShowScrollbar(); Invalidate(Track()); }
            if (!barDrag) return hover;
            Rectangle track = Track(), thumb = Thumb(); double room = Math.Max(1, track.Height - thumb.Height);
            JumpTo(dragOffset + (e.Y - dragOrigin) * MaxScroll / room); ShowScrollbar(); return true;
        }
        protected bool ScrollbarMouseUp(MouseEventArgs e)
        {
            if (!barDrag) return false;
            barDrag = false; Capture = false; barHover = InScrollbar(e.Location); ShowScrollbar(); Invalidate(Track()); return true;
        }
        protected override void OnMouseLeave(EventArgs e) { if (barHover && !barDrag) { barHover = false; ShowScrollbar(); Invalidate(Track()); } base.OnMouseLeave(e); }
        protected override void OnMouseCaptureChanged(EventArgs e)
        {
            if (barDrag && !Capture) { barDrag = barHover = false; ShowScrollbar(); Invalidate(Track()); }
            base.OnMouseCaptureChanged(e);
        }
        protected override void Dispose(bool disposing) { if (disposing) barFade.Dispose(); base.Dispose(disposing); }
        protected override bool IsInputKey(Keys keyData)
        {
            Keys key = keyData & Keys.KeyCode;
            return key == Keys.Up || key == Keys.Down || key == Keys.PageUp || key == Keys.PageDown || key == Keys.Home || key == Keys.End || base.IsInputKey(keyData);
        }
        // 键盘滚动：子类可在调用 base 前先处理自己的按键。
        protected override void OnKeyDown(KeyEventArgs e)
        {
            if (!e.Handled)
            {
                if (e.KeyCode == Keys.PageDown) { SmoothBy(ClientSize.Height * .9); e.Handled = true; }
                else if (e.KeyCode == Keys.PageUp) { SmoothBy(-ClientSize.Height * .9); e.Handled = true; }
            }
            base.OnKeyDown(e);
        }
    }
    public class ModernListBox : ListBox, IWheelScrollTarget
    {
        private readonly bool suppressErase;
        private ScrollRail rail;
        private int wheelRemainder;

        public ModernListBox() : this(false) { }
        protected ModernListBox(bool suppressItemErase)
        {
            suppressErase = suppressItemErase;
        }
        internal void AttachTo(Control host)
        {
            rail = new ScrollRail(this);
            host.Controls.Add(this);
            host.Controls.Add(rail);
            SyncRail();
        }
        protected override CreateParams CreateParams
        {
            get
            {
                CreateParams cp = base.CreateParams;
                cp.Style &= ~0x00200000; // 移除 WS_VSCROLL
                return cp;
            }
        }
        private int Dp(int value) { return (int)Math.Round(value * DeviceDpi / 96.0); }
        private int VisibleRows { get { return Math.Max(1, ClientSize.Height / Math.Max(1, ItemHeight)); } }
        private int MaxTop { get { return Math.Max(0, Items.Count - VisibleRows); } }
        internal bool CanWheelScroll { get { return MaxTop > 0; } }
        bool IWheelScrollTarget.CanWheelScroll { get { return CanWheelScroll; } }
        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            MouseWheelHoverRouter.EnsureInstalled();
        }
        private void SyncRail()
        {
            if (rail == null || rail.IsDisposed || !IsHandleCreated) return;
            bool needed = Visible && MaxTop > 0 && ClientSize.Height > Dp(16);
            if (rail.Width != Dp(14)) rail.Width = Dp(14);
            if (rail.Visible != needed) rail.Visible = needed;
            if (needed) rail.Sync(); else wheelRemainder = 0;
        }
        private void ScrollWheel(int delta)
        {
            if (MaxTop == 0) return;
            int lines = SystemInformation.MouseWheelScrollLines;
            if (lines == 0) return;
            wheelRemainder += delta;
            int notches = wheelRemainder / SystemInformation.MouseWheelScrollDelta;
            wheelRemainder %= SystemInformation.MouseWheelScrollDelta;
            if (notches == 0) return;
            int step = lines < 0 ? Math.Max(1, VisibleRows - 1) : lines;
            ScrollTo((long)TopIndex - (long)notches * step);
        }
        private void ScrollTo(long top)
        {
            int next = (int)Math.Max(0, Math.Min(MaxTop, top));
            if (next != TopIndex) TopIndex = next;
            if (rail != null && rail.Visible) rail.ShowThumb();
        }
        protected override void OnVisibleChanged(EventArgs e)
        {
            base.OnVisibleChanged(e);
            SyncRail();
        }
        protected override void OnBackColorChanged(EventArgs e)
        {
            base.OnBackColorChanged(e);
            if (rail != null) rail.Invalidate();
        }
        protected override void OnSelectedIndexChanged(EventArgs e)
        {
            base.OnSelectedIndexChanged(e);
            if (rail != null && rail.Visible) rail.ShowThumb();
        }

        private sealed class ScrollRail : Control, IWheelScrollRail
        {
            private readonly ModernListBox list;
            Control IWheelScrollRail.ScrollHost { get { return list; } }
            private readonly ScrollbarFade fade;
            private bool hover, dragging;
            private int dragY, dragTop;
            private int top = -1, count, rows;

            internal ScrollRail(ModernListBox list)
            {
                this.list = list;
                fade = new ScrollbarFade(Invalidate);
                SetStyle(ControlStyles.UserPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.AllPaintingInWmPaint | ControlStyles.Opaque | ControlStyles.ResizeRedraw, true);
                SetStyle(ControlStyles.Selectable, false);
                Dock = DockStyle.Right; Width = list.Dp(14); Visible = false; TabStop = false;
                AccessibleRole = AccessibleRole.ScrollBar; AccessibleName = "垂直滚动条";
            }
            internal void Sync()
            {
                int next = Math.Max(0, list.TopIndex), nextCount = list.Items.Count, nextRows = list.VisibleRows;
                if (next == top && nextCount == count && nextRows == rows) return;
                top = next; count = nextCount; rows = nextRows;
                ShowThumb();
                Invalidate();
            }
            internal void ShowThumb() { fade.Show(hover || dragging); }
            private int TrackHeight { get { return Math.Max(1, Height - 2 * list.Dp(4)); } }
            private Rectangle Thumb()
            {
                int height = Math.Min(TrackHeight, Math.Max(list.Dp(34), (int)((double)TrackHeight * rows / Math.Max(1, count))));
                int maxTop = Math.Max(1, count - rows);
                int position = Math.Max(0, Math.Min(maxTop, top));
                int y = list.Dp(4) + (int)Math.Round((TrackHeight - height) * ((double)position / maxTop));
                int width = list.Dp(hover || dragging ? 7 : 5);
                return new Rectangle(Width - list.Dp(4) - width, y, width, height);
            }
            protected override void OnPaint(PaintEventArgs e)
            {
                e.Graphics.Clear(list.BackColor);
                if (fade.Opacity > 0)
                {
                    Rectangle thumb = Thumb();
                    e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                    using (GraphicsPath path = Theme.Rounded(thumb, thumb.Width / 2))
                    using (SolidBrush brush = new SolidBrush(Color.FromArgb((int)(fade.Opacity * (hover || dragging ? 155 : 105)), Theme.ScrollThumb)))
                        e.Graphics.FillPath(brush, path);
                }
                base.OnPaint(e);
            }
            private void SetHover(bool value)
            {
                if (hover == value) return;
                hover = value; ShowThumb(); Invalidate();
            }
            protected override void OnMouseEnter(EventArgs e) { base.OnMouseEnter(e); SetHover(true); }
            protected override void OnMouseLeave(EventArgs e) { base.OnMouseLeave(e); SetHover(false); }
            protected override void OnMouseDown(MouseEventArgs e)
            {
                base.OnMouseDown(e);
                if (e.Button != MouseButtons.Left) return;
                list.Focus();
                Rectangle thumb = Thumb();
                if (e.Y >= thumb.Top && e.Y < thumb.Bottom)
                {
                    dragTop = list.TopIndex; dragY = e.Y; dragging = true; Capture = true; ShowThumb(); Invalidate();
                }
                else list.ScrollTo(list.TopIndex + (e.Y < thumb.Top ? -1 : 1) * Math.Max(1, rows - 1));
            }
            protected override void OnMouseMove(MouseEventArgs e)
            {
                base.OnMouseMove(e);
                if (!dragging) return;
                int travel = TrackHeight - Thumb().Height;
                if (travel > 0) list.ScrollTo(dragTop + (long)Math.Round((e.Y - dragY) * ((double)list.MaxTop / travel)));
            }
            protected override void OnMouseUp(MouseEventArgs e)
            {
                base.OnMouseUp(e);
                if (e.Button != MouseButtons.Left || !dragging) return;
                dragging = false; Capture = false; hover = ClientRectangle.Contains(e.Location); ShowThumb(); Invalidate();
            }
            protected override void OnMouseCaptureChanged(EventArgs e)
            {
                if (!Capture && dragging) { dragging = hover = false; ShowThumb(); Invalidate(); }
                base.OnMouseCaptureChanged(e);
            }
            protected override void OnMouseWheel(MouseEventArgs e)
            {
                list.ScrollWheel(e.Delta);
                var handled = e as HandledMouseEventArgs;
                if (handled != null) handled.Handled = true;
            }
            protected override void OnVisibleChanged(EventArgs e)
            {
                base.OnVisibleChanged(e);
                if (Visible) return;
                dragging = hover = false; top = -1;
                if (Capture) Capture = false;
                fade.Hide();
            }
            protected override void Dispose(bool disposing) { if (disposing) fade.Dispose(); base.Dispose(disposing); }
        }
        protected override void WndProc(ref Message message)
        {
            if (message.Msg == 0x0014 && suppressErase)
            {
                // DrawItem 不透明地覆盖整行；仅擦除末行下方空白，避免进度更新时整行闪烁。
                Rectangle blank = ClientRectangle;
                if (Items.Count > 0)
                {
                    int top = Math.Max(0, TopIndex);
                    int step = Math.Max(1, ItemHeight);
                    int lastVisible = Math.Min(Items.Count - 1, top + ClientSize.Height / step);
                    if (lastVisible >= 0)
                    {
                        int bottom = Math.Max(blank.Top, Math.Min(blank.Bottom, GetItemRectangle(lastVisible).Bottom));
                        blank = Rectangle.FromLTRB(blank.Left, bottom, blank.Right, blank.Bottom);
                    }
                }
                if (blank.Height > 0 && message.WParam != IntPtr.Zero)
                    using (Graphics graphics = Graphics.FromHdc(message.WParam))
                    using (SolidBrush brush = new SolidBrush(BackColor)) graphics.FillRectangle(brush, blank);
                message.Result = (IntPtr)1;
                return;
            }
            if (message.Msg == 0x020A)
            {
                ScrollWheel((short)(message.WParam.ToInt64() >> 16));
                message.Result = IntPtr.Zero;
                return;
            }
            base.WndProc(ref message);
            const int wmPaint = 0x000F, wmSize = 0x0005, lbSetTopIndex = 0x0197;
            if (message.Msg == wmPaint || message.Msg == wmSize || message.Msg == lbSetTopIndex) SyncRail();
        }
    }

    // 承载普通子控件的自动滚动面板：布局、AutoScrollPosition 与 ScrollControlIntoView 仍由 ScrollableControl 负责，
    // 只是不画系统滚动条，改在右缘叠加与列表相同的细滚动条（滚动时出现、静止约一秒淡出，悬停变粗，可拖动或点击翻页）。
    // 滚动条画在同级的覆盖层上，随面板移动缩放；页面内容右侧需自留约 14dp 空白，避免被覆盖层遮挡。
    public class OverlayScrollPanel : Panel, IWheelScrollTarget
    {
        private const int WsVScroll = 0x00200000, WsHScroll = 0x00100000, GwlStyle = -16;
        private Rail rail;

        [DllImport("user32.dll", EntryPoint = "GetWindowLongW")] private static extern int GetWindowLong(IntPtr window, int index);
        [DllImport("user32.dll", EntryPoint = "SetWindowLongW")] private static extern int SetWindowLong(IntPtr window, int index, int value);

        protected override CreateParams CreateParams
        {
            get
            {
                CreateParams cp = base.CreateParams;
                cp.Style &= ~(WsVScroll | WsHScroll);
                return cp;
            }
        }
        private int Dp(int value) { return (int)Math.Round(value * DeviceDpi / 96.0); }
        private int Content { get { return VerticalScroll.Visible ? DisplayRectangle.Height + Padding.Vertical : ClientSize.Height; } }
        private int MaxScroll { get { return Math.Max(0, Content - ClientSize.Height); } }
        internal bool CanWheelScroll { get { return AutoScroll && VerticalScroll.Visible && MaxScroll > 0; } }
        bool IWheelScrollTarget.CanWheelScroll { get { return CanWheelScroll; } }
        private int Offset { get { return Math.Max(0, Math.Min(MaxScroll, -AutoScrollPosition.Y)); } }
        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            MouseWheelHoverRouter.EnsureInstalled();
        }
        // 加入父容器后调用一次；覆盖层是面板的同级控件并置于最上层。
        internal void AttachRail()
        {
            if (Parent == null) return;
            if (rail == null) rail = new Rail(this);
            if (rail.Parent != Parent) Parent.Controls.Add(rail);
            rail.BringToFront();
            PlaceRail();
        }
        private void PlaceRail()
        {
            if (rail == null || rail.IsDisposed || rail.Parent != Parent) return;
            int width = Dp(14);
            rail.Bounds = new Rectangle(Right - width, Top, width, Height);
            SyncRail();
        }
        private void SyncRail()
        {
            if (rail == null || rail.IsDisposed || !IsHandleCreated) return;
            bool needed = Visible && MaxScroll > 0 && ClientSize.Height > Dp(16);
            if (rail.Visible != needed) rail.Visible = needed;
            if (needed) rail.Sync();
        }
        private void ScrollTo(double y)
        {
            int next = (int)Math.Round(Math.Max(0, Math.Min(MaxScroll, y)));
            if (next != Offset) AutoScrollPosition = new Point(-AutoScrollPosition.X, next);
            SyncRail();
        }
        protected override void OnLocationChanged(EventArgs e) { base.OnLocationChanged(e); PlaceRail(); }
        protected override void OnSizeChanged(EventArgs e) { base.OnSizeChanged(e); PlaceRail(); }
        protected override void OnVisibleChanged(EventArgs e) { base.OnVisibleChanged(e); SyncRail(); }
        protected override void OnLayout(LayoutEventArgs e) { base.OnLayout(e); SyncRail(); }
        protected override void OnBackColorChanged(EventArgs e) { base.OnBackColorChanged(e); if (rail != null) rail.Invalidate(); }
        protected override void OnMouseWheel(MouseEventArgs e) { base.OnMouseWheel(e); SyncRail(); }
        protected override void Dispose(bool disposing)
        {
            // 父容器整体释放时由其逐个释放覆盖层；此处只处理面板单独释放，避免在父容器遍历子控件期间改动集合。
            if (disposing && rail != null && !rail.IsDisposed)
            {
                Control host = rail.Parent;
                if (host == null || (!host.Disposing && !host.IsDisposed)) rail.Dispose();
            }
            base.Dispose(disposing);
        }
        protected override void WndProc(ref Message message)
        {
            const int wmNcCalcSize = 0x0083, wmPaint = 0x000F, wmSize = 0x0005, wmVScroll = 0x0115;
            // ScrollableControl 设置滚动范围时系统会重新加上滚动条样式；在计算非客户区前移除，系统滚动条不占宽度也不绘制。
            if (message.Msg == wmNcCalcSize)
            {
                int style = GetWindowLong(message.HWnd, GwlStyle);
                if ((style & (WsVScroll | WsHScroll)) != 0) SetWindowLong(message.HWnd, GwlStyle, style & ~(WsVScroll | WsHScroll));
            }
            base.WndProc(ref message);
            if (message.Msg == wmPaint || message.Msg == wmSize || message.Msg == wmVScroll) SyncRail();
        }

        private sealed class Rail : Control, IWheelScrollRail
        {
            private readonly OverlayScrollPanel panel;
            Control IWheelScrollRail.ScrollHost { get { return panel; } }
            private readonly ScrollbarFade fade;
            private bool hover, dragging;
            private int dragY, dragOffset;
            private int offset = -1, content, viewport;

            internal Rail(OverlayScrollPanel panel)
            {
                this.panel = panel;
                fade = new ScrollbarFade(Invalidate);
                SetStyle(ControlStyles.UserPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.AllPaintingInWmPaint | ControlStyles.Opaque | ControlStyles.ResizeRedraw, true);
                SetStyle(ControlStyles.Selectable, false);
                Visible = false; TabStop = false;
                AccessibleRole = AccessibleRole.ScrollBar; AccessibleName = "垂直滚动条";
            }
            internal void Sync()
            {
                int nextOffset = panel.Offset, nextContent = panel.Content, nextViewport = panel.ClientSize.Height;
                if (nextOffset == offset && nextContent == content && nextViewport == viewport) return;
                offset = nextOffset; content = nextContent; viewport = nextViewport;
                ShowThumb();
                Invalidate();
            }
            private void ShowThumb() { fade.Show(hover || dragging); }
            private int TrackHeight { get { return Math.Max(1, Height - 2 * panel.Dp(4)); } }
            private int MaxOffset { get { return Math.Max(1, content - viewport); } }
            private Rectangle Thumb()
            {
                int height = Math.Min(TrackHeight, Math.Max(panel.Dp(36), (int)((double)TrackHeight * viewport / Math.Max(1, content))));
                int position = Math.Max(0, Math.Min(MaxOffset, offset));
                int y = panel.Dp(4) + (int)Math.Round((TrackHeight - height) * ((double)position / MaxOffset));
                int width = panel.Dp(hover || dragging ? 8 : 5);
                return new Rectangle(Width - panel.Dp(4) - width, y, width, height);
            }
            protected override void OnPaint(PaintEventArgs e)
            {
                e.Graphics.Clear(panel.BackColor);
                if (fade.Opacity > 0)
                {
                    Rectangle thumb = Thumb();
                    e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                    using (GraphicsPath path = Theme.Rounded(thumb, thumb.Width / 2))
                    using (SolidBrush brush = new SolidBrush(Color.FromArgb((int)(fade.Opacity * (hover || dragging ? 150 : 100)), Theme.ScrollThumb)))
                        e.Graphics.FillPath(brush, path);
                }
                base.OnPaint(e);
            }
            private void SetHover(bool value)
            {
                if (hover == value) return;
                hover = value; ShowThumb(); Invalidate();
            }
            protected override void OnMouseEnter(EventArgs e) { base.OnMouseEnter(e); SetHover(true); }
            protected override void OnMouseLeave(EventArgs e) { base.OnMouseLeave(e); SetHover(false); }
            protected override void OnMouseDown(MouseEventArgs e)
            {
                base.OnMouseDown(e);
                if (e.Button != MouseButtons.Left) return;
                Rectangle thumb = Thumb();
                if (e.Y >= thumb.Top && e.Y < thumb.Bottom) { dragOffset = offset; dragY = e.Y; dragging = true; Capture = true; ShowThumb(); Invalidate(); }
                else panel.ScrollTo(offset + (e.Y < thumb.Top ? -1 : 1) * viewport * .9);
            }
            protected override void OnMouseMove(MouseEventArgs e)
            {
                base.OnMouseMove(e);
                if (!dragging) return;
                int travel = TrackHeight - Thumb().Height;
                if (travel > 0) panel.ScrollTo(dragOffset + (e.Y - dragY) * ((double)MaxOffset / travel));
            }
            protected override void OnMouseUp(MouseEventArgs e)
            {
                base.OnMouseUp(e);
                if (e.Button != MouseButtons.Left || !dragging) return;
                dragging = false; Capture = false; hover = ClientRectangle.Contains(e.Location); ShowThumb(); Invalidate();
            }
            protected override void OnMouseCaptureChanged(EventArgs e)
            {
                if (!Capture && dragging) { dragging = hover = false; ShowThumb(); Invalidate(); }
                base.OnMouseCaptureChanged(e);
            }
            protected override void OnMouseWheel(MouseEventArgs e)
            {
                panel.OnMouseWheel(e);
                var handled = e as HandledMouseEventArgs;
                if (handled != null) handled.Handled = true;
            }
            protected override void OnVisibleChanged(EventArgs e)
            {
                base.OnVisibleChanged(e);
                if (Visible) return;
                dragging = hover = false; offset = -1;
                if (Capture) Capture = false;
                fade.Hide();
            }
            protected override void Dispose(bool disposing) { if (disposing) fade.Dispose(); base.Dispose(disposing); }
        }
    }
}
