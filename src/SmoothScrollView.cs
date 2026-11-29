using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Windows.Forms;

namespace FeiqLight
{
    // 自绘列表的平滑滚动与覆盖式细滚动条。
    // AutoScrollPosition 返回逻辑落点（滚动动画的终点），绘制与命中测试使用正在过渡的视觉偏移；
    // 因而“发送后到最新 / 收到消息不抢位置”等判断不受动画进度影响。
    // 不用 ScrollWindowEx 位块搬移，固定壁纸、入场动画与悬浮按钮每帧完整重绘，不会出现拼接错位。
    public abstract class SmoothScrollView : Control
    {
        private Size content;
        private double offset, target, lastFrame;
        private readonly Func<bool> scrollStep, barStep;
        private double barActivity = -100000;
        private bool barHover, barDrag;
        private int dragOrigin;
        private double dragOffset;
        protected SmoothScrollView()
        {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw | ControlStyles.Selectable, true);
            scrollStep = ScrollFrame; barStep = BarFrame;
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
            if (!Motion.Enabled || !IsHandleCreated || !Visible) { JumpTo(next); return; }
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
        }
        protected override void OnResize(EventArgs e) { base.OnResize(e); offset = Clamp(offset); target = Clamp(target); }
        // 覆盖式滚动条：滚动时出现、静止约一秒后淡出；悬停变粗，可拖动或点击轨道翻页。
        protected void ShowScrollbar() { barActivity = Motion.Now; if (MaxScroll > 0) Motion.Run(barStep); }
        private bool BarFrame() { if (IsDisposed) return false; Invalidate(new Rectangle(ClientSize.Width - Dp(16), 0, Dp(16), ClientSize.Height)); return barDrag || barHover || Motion.Now - barActivity < 1500; }
        private float BarAlpha()
        {
            if (MaxScroll <= 0) return 0;
            if (barDrag || barHover) return 1;
            double idle = Motion.Now - barActivity;
            return idle < 1000 ? 1 : idle > 1400 ? 0 : (float)(1 - (idle - 1000) / 400);
        }
        private Rectangle Track() { int margin = Dp(4); return new Rectangle(ClientSize.Width - Dp(14), margin, Dp(14), Math.Max(1, ClientSize.Height - margin * 2)); }
        private Rectangle Thumb()
        {
            Rectangle track = Track(); int height = Math.Max(Dp(36), (int)((double)track.Height * ClientSize.Height / Math.Max(1, content.Height)));
            height = Math.Min(track.Height, height);
            int y = track.Top + (int)Math.Round((track.Height - height) * (MaxScroll == 0 ? 0 : offset / MaxScroll));
            return new Rectangle(track.Left, y, track.Width, height);
        }
        protected bool InScrollbar(Point point) { return MaxScroll > 0 && point.X >= ClientSize.Width - Dp(14); }
        protected void DrawScrollbar(Graphics g)
        {
            float alpha = BarAlpha(); if (alpha <= 0) return;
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
            if (hover != barHover) { barHover = hover; ShowScrollbar(); Invalidate(); }
            if (!barDrag) return hover;
            Rectangle track = Track(), thumb = Thumb(); double room = Math.Max(1, track.Height - thumb.Height);
            JumpTo(dragOffset + (e.Y - dragOrigin) * MaxScroll / room); ShowScrollbar(); return true;
        }
        protected bool ScrollbarMouseUp(MouseEventArgs e)
        {
            if (!barDrag) return false;
            barDrag = false; Capture = false; barHover = InScrollbar(e.Location); ShowScrollbar(); return true;
        }
        protected override void OnMouseLeave(EventArgs e) { if (barHover && !barDrag) { barHover = false; ShowScrollbar(); } base.OnMouseLeave(e); }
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
    // 保留 ListBox 语义与反射兼容性，同时隐藏丑陋的系统原生滚动条并绘制与聊天主界面一致的细圆角覆盖滚动条。
    public class ModernListBox : ListBox
    {
        private bool barHover, barDrag;
        private double barActivity = -100000;
        private int dragOriginY, dragOriginTop;
        private readonly Func<bool> barStep;
        private bool suppressErase;

        [System.Runtime.InteropServices.DllImport("user32.dll")]
        private static extern bool ShowScrollBar(IntPtr hWnd, int wBar, bool bShow);

        public ModernListBox() : this(false) { }
        protected ModernListBox(bool suppressItemErase)
        {
            suppressErase = suppressItemErase;
            barStep = BarFrame;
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
        private float DpiScale { get { return DeviceDpi / 96F; } }
        private int Dp(double value) { return (int)Math.Round(value * DpiScale); }
        private int VisibleRows { get { return Math.Max(1, ClientSize.Height / Math.Max(1, ItemHeight)); } }
        private int MaxTop { get { return Math.Max(0, Items.Count - VisibleRows); } }
        private bool HasOverflow { get { return Items.Count > VisibleRows && ClientSize.Height > Dp(16); } }
        private Rectangle ScrollTrack()
        {
            int margin = Dp(4);
            return new Rectangle(ClientSize.Width - Dp(14), margin, Dp(14), Math.Max(1, ClientSize.Height - margin * 2));
        }
        private Rectangle ScrollThumb()
        {
            Rectangle track = ScrollTrack();
            int count = Math.Max(1, Items.Count);
            int height = Math.Max(Dp(34), (int)((double)track.Height * VisibleRows / count));
            height = Math.Min(track.Height, height);
            int maxTop = MaxTop;
            int top = Math.Max(0, Math.Min(maxTop, TopIndex));
            int y = track.Top + (int)Math.Round((track.Height - height) * (maxTop == 0 ? 0.0 : (double)top / maxTop));
            return new Rectangle(track.Left, y, track.Width, height);
        }
        private bool InScrollbar(Point point) { return HasOverflow && point.X >= ClientSize.Width - Dp(14); }
        private void ShowOverlayBar()
        {
            barActivity = Motion.Now;
            if (HasOverflow) Motion.Run(barStep);
        }
        private bool BarFrame()
        {
            if (IsDisposed || !IsHandleCreated) return false;
            Invalidate(new Rectangle(Math.Max(0, ClientSize.Width - Dp(16)), 0, Dp(16), ClientSize.Height));
            return barDrag || barHover || Motion.Now - barActivity < 1500;
        }
        private float BarAlpha()
        {
            if (!HasOverflow) return 0;
            if (barDrag || barHover) return 1;
            double idle = Motion.Now - barActivity;
            return idle < 1000 ? 1 : idle > 1400 ? 0 : (float)(1 - (idle - 1000) / 400);
        }
        private void DrawOverlayBar(Graphics g)
        {
            float alpha = BarAlpha();
            if (alpha <= 0) return;
            Rectangle thumb = ScrollThumb();
            bool wide = barHover || barDrag;
            int width = Dp(wide ? 7 : 5);
            Rectangle bar = new Rectangle(ClientSize.Width - Dp(4) - width, thumb.Top, width, thumb.Height);
            if (bar.Width <= 0 || bar.Height <= 0) return;
            SmoothingMode old = g.SmoothingMode;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            using (GraphicsPath path = Theme.Rounded(bar, width / 2))
            using (SolidBrush brush = new SolidBrush(Color.FromArgb((int)(alpha * (wide ? 155 : 105)), Theme.ScrollThumb)))
                g.FillPath(brush, path);
            g.SmoothingMode = old;
        }
        private void ScrollByRows(int deltaRows)
        {
            if (!HasOverflow || deltaRows == 0) return;
            int maxTop = MaxTop;
            int current = Math.Max(0, TopIndex);
            int next = Math.Max(0, Math.Min(maxTop, current + deltaRows));
            if (next != current) TopIndex = next;
            ShowOverlayBar();
            Invalidate();
        }
        protected override void OnMouseDown(MouseEventArgs e)
        {
            if (e.Button == MouseButtons.Left && InScrollbar(e.Location))
            {
                Focus();
                Rectangle thumb = ScrollThumb();
                if (e.Y >= thumb.Top && e.Y < thumb.Bottom)
                {
                    barDrag = true; dragOriginY = e.Y; dragOriginTop = Math.Max(0, TopIndex); Capture = true;
                }
                else
                {
                    int page = Math.Max(1, VisibleRows - 1);
                    ScrollByRows(e.Y < thumb.Top ? -page : page);
                }
                ShowOverlayBar();
                Invalidate();
                return;
            }
            base.OnMouseDown(e);
        }
        protected override void OnMouseMove(MouseEventArgs e)
        {
            bool hover = InScrollbar(e.Location) || barDrag;
            if (hover != barHover) { barHover = hover; ShowOverlayBar(); Invalidate(); }
            if (barDrag)
            {
                Rectangle track = ScrollTrack(), thumb = ScrollThumb();
                double room = Math.Max(1, track.Height - thumb.Height);
                int maxTop = MaxTop;
                int next = Math.Max(0, Math.Min(maxTop, dragOriginTop + (int)Math.Round((e.Y - dragOriginY) * maxTop / room)));
                if (next != TopIndex) TopIndex = next;
                ShowOverlayBar();
                return;
            }
            base.OnMouseMove(e);
        }
        protected override void OnMouseUp(MouseEventArgs e)
        {
            if (barDrag)
            {
                barDrag = false; Capture = false; barHover = InScrollbar(e.Location); ShowOverlayBar(); Invalidate();
                return;
            }
            base.OnMouseUp(e);
        }
        protected override void OnMouseLeave(EventArgs e)
        {
            if (barHover && !barDrag) { barHover = false; ShowOverlayBar(); }
            base.OnMouseLeave(e);
        }
        protected override void OnSelectedIndexChanged(EventArgs e)
        {
            base.OnSelectedIndexChanged(e);
            if (HasOverflow) ShowOverlayBar();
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
                int delta = (short)((message.WParam.ToInt64() >> 16) & 0xFFFF);
                int lines = SystemInformation.MouseWheelScrollLines;
                int step = lines < 0 ? Math.Max(1, VisibleRows - 1) : Math.Max(1, Math.Min(3, lines));
                ScrollByRows(delta > 0 ? -step : step);
                message.Result = IntPtr.Zero;
                return;
            }
            if (message.Msg == 0x000F)
            {
                base.WndProc(ref message);
                if (HasOverflow && BarAlpha() > 0 && IsHandleCreated && !IsDisposed)
                {
                    using (Graphics g = CreateGraphics()) DrawOverlayBar(g);
                }
                return;
            }
            if (message.Msg == 0x0318 && message.WParam != IntPtr.Zero)
            {
                base.WndProc(ref message);
                if (HasOverflow && BarAlpha() > 0)
                {
                    using (Graphics g = Graphics.FromHdc(message.WParam)) DrawOverlayBar(g);
                }
                return;
            }
            base.WndProc(ref message);
            // 防止 Win32 ListBox 在增删项、缩放或改变行高时重新显示系统原生垂直滚动条。
            if (IsHandleCreated && (message.Msg == 0x0180 || message.Msg == 0x0181 || message.Msg == 0x0182 || message.Msg == 0x0184 || message.Msg == 0x0185 || message.Msg == 0x01A0 || message.Msg == 0x0005 || message.Msg == 0x0197))
            {
                ShowScrollBar(Handle, 1, false);
            }
        }
    }
}
