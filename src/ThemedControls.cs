using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed class RoundedButton : Button
    {
        public string Glyph = "";
        public int Radius = Theme.ControlRadius;
        // 标签样式：无底色，激活时强调色文字与指示条由容器绘制；Badge 为未读计数；
        // PlainHover 仅调整前景色不画悬停底色；ShowLabel 并排绘制图标与文字。
        public bool Tab;
        public bool Active;
        public bool PlainHover;
        public bool ShowLabel;
        public int Badge;
        // 窗口关闭键等特殊悬停色与可选圆角边框；为空时按底色自动加深、不画外框。
        public Color HoverBack = Color.Empty;
        public Color HoverFore = Color.Empty;
        public Color Border = Color.Empty;
        // 设置页色板：Swatch 不为空时在文字左侧画色点并与文字整体居中；
        // SwatchBase 为预设的壁纸底色，SwatchMarked 画选中对勾。
        public Color Swatch = Color.Empty;
        public Color SwatchBase = Color.Empty;
        public bool SwatchMarked;
        // 浮起样式：底缘留出约 1 像素画一道更深的投影，按钮在卡片上有前后层次；默认关闭，其它窗口外观不变。
        public bool Raised;
        private readonly Tween hover;
        private readonly Tween press;
        private Point ripple;
        private double rippleStart = -100000;
        private double rippleEnd = -100000;
        private bool pressed;
        private readonly Func<bool> rippleStep;

        public RoundedButton()
        {
            SetStyle(
                ControlStyles.UserPaint |
                ControlStyles.AllPaintingInWmPaint |
                ControlStyles.OptimizedDoubleBuffer,
                true);
            FlatStyle = FlatStyle.Flat;
            FlatAppearance.BorderSize = 0;
            hover = new Tween(this, 95, 0);
            press = new Tween(this, 80, 0);
            rippleStep = delegate
            {
                if (IsDisposed || !Visible || !Enabled) return false;
                Invalidate();
                // 长按扩散完成后画面不再变化，松开时再启动退场，避免一直占用 UI 线程。
                return pressed ? Motion.Now - rippleStart < 170 : Motion.Now - rippleEnd < 140;
            };
        }

        protected override void OnMouseEnter(EventArgs e)
        {
            hover.Set(1);
            if (pressed) press.Set(1);
            base.OnMouseEnter(e);
        }

        protected override void OnMouseLeave(EventArgs e)
        {
            hover.Set(0);
            if (pressed) press.Set(0);
            base.OnMouseLeave(e);
        }

        private void BeginPress(Point point)
        {
            if (!Enabled || pressed || !Motion.Enabled) return;
            ripple = point;
            rippleStart = Motion.Now;
            rippleEnd = Double.MaxValue;
            pressed = true;
            press.Set(1);
            Motion.Run(rippleStep);
        }

        private void EndPress()
        {
            if (!pressed) return;
            pressed = false;
            rippleEnd = Math.Max(Motion.Now, rippleStart + 45);
            press.Set(0);
            Motion.Run(rippleStep);
        }

        private void ResetFeedback()
        {
            pressed = false;
            rippleStart = -100000;
            rippleEnd = -100000;
            if (hover != null) hover.Set(0, false);
            if (press != null) press.Set(0, false);
            Invalidate();
        }

        protected override void OnMouseDown(MouseEventArgs e)
        {
            if (e.Button == MouseButtons.Left) BeginPress(e.Location);
            base.OnMouseDown(e);
        }

        protected override void OnMouseUp(MouseEventArgs e)
        {
            if (e.Button == MouseButtons.Left) EndPress();
            base.OnMouseUp(e);
        }

        protected override void OnMouseCaptureChanged(EventArgs e)
        {
            if (!Capture) EndPress();
            base.OnMouseCaptureChanged(e);
        }

        protected override void OnKeyDown(KeyEventArgs e)
        {
            if (e.KeyCode == Keys.Space) BeginPress(new Point(Width / 2, Height / 2));
            base.OnKeyDown(e);
        }

        protected override void OnKeyUp(KeyEventArgs e)
        {
            if (e.KeyCode == Keys.Space) EndPress();
            base.OnKeyUp(e);
        }

        protected override void OnLostFocus(EventArgs e)
        {
            EndPress();
            base.OnLostFocus(e);
        }

        protected override void OnEnabledChanged(EventArgs e)
        {
            if (!Enabled) ResetFeedback();
            base.OnEnabledChanged(e);
            Invalidate();
        }

        protected override void OnVisibleChanged(EventArgs e)
        {
            if (!Visible) ResetFeedback();
            base.OnVisibleChanged(e);
        }

        private Color ParentBack()
        {
            Control parent = Parent;
            while (parent != null && parent.BackColor.A < 255) parent = parent.Parent;
            return parent == null ? Theme.Surface : parent.BackColor;
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            Color back = PlainHover && Radius == 0 ? BackColor : ParentBack();
            g.Clear(back);
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.PixelOffsetMode = PixelOffsetMode.HighQuality;
            float scale = g.DpiX / 96F;
            double h = hover.Value;
            bool primary = !Tab &&
                (BackColor.ToArgb() == Theme.Blue.ToArgb() || BackColor.ToArgb() == Theme.Danger.ToArgb());
            Color fill = Tab ? back : BackColor;
            Color hovered = !HoverBack.IsEmpty
                ? HoverBack
                : primary
                    ? Theme.Blend(Color.Black, fill, .12F)
                    : Theme.Blend(Theme.Ink, fill, Theme.Dark ? .10F : .06F);
            // 禁用态与容器底色混合而不是统一刷成灰块，按钮轮廓仍可辨认。
            if (Enabled)
            {
                fill = Motion.Mix(fill, hovered, (Tab || PlainHover) ? 0 : h);
            }
            else if (!Tab)
            {
                fill = Theme.Blend(fill, back, primary ? .45F : .6F);
            }
            float inset = Radius > 0 ? (float)press.Value * scale : 0;
            float drop = Raised && !Tab ? Math.Max(1F, (float)Math.Round(scale)) : 0;
            bool hasBorder = !Tab && !Border.IsEmpty;
            bool accentBorder = hasBorder && Border.ToArgb() == Theme.Blue.ToArgb();
            float borderWidth = !hasBorder ? 0F : (accentBorder ? Math.Max(1.5F, 1.5F * scale) : 1F);
            // 描边居中绘制，按半个笔宽再留 0.5px 抗锯齿余量内缩，确保高 DPI 下四边圆角完整不裁切。
            float edgePad = hasBorder ? borderWidth * 0.5F + 0.5F : 0.5F;
            var area = new RectangleF(
                edgePad + inset,
                edgePad + inset,
                Math.Max(2F, Width - edgePad * 2 - inset * 2),
                Math.Max(2F, Height - edgePad * 2 - inset * 2 - drop));
            float radius = Math.Min(Radius * scale, Math.Min(area.Width, area.Height) / 2);
            using (GraphicsPath path = Theme.RoundedF(area, radius))
            {
                // 投影随按下内缩一起收起，按下时按钮像被压平。
                if (drop > 0 && Enabled)
                {
                    RectangleF under = area;
                    under.Offset(0, drop * (float)(1 - press.Value));
                    Color shade = primary
                        ? Color.FromArgb(Theme.Dark ? 120 : 90, Theme.Blend(Color.Black, fill, .35F))
                        : Color.FromArgb(Theme.Dark ? 70 : 22, Color.Black);
                    using (GraphicsPath shadow = Theme.RoundedF(under, radius))
                    using (var b = new SolidBrush(shade))
                    {
                        g.FillPath(b, shadow);
                    }
                }
                if (fill.ToArgb() != back.ToArgb() || drop > 0)
                {
                    using (var b = new SolidBrush(fill)) g.FillPath(b, path);
                }
                if (hasBorder)
                {
                    Color hoverBorder = Theme.Blend(Theme.Ink, Border, Theme.Dark ? .18F : .12F);
                    Color stroke = Enabled ? Motion.Mix(Border, hoverBorder, h) : Theme.Blend(Border, back, .55F);
                    using (var edge = new Pen(stroke, borderWidth)) g.DrawPath(edge, path);
                }
                double since = Motion.Now - rippleStart;
                if (!PlainHover && since >= 0 && since < 100000 && (pressed || Motion.Now - rippleEnd < 140))
                {
                    double grow = Motion.EaseOut(Math.Min(1, since / 170));
                    double fade = pressed ? 1 : Math.Max(0, 1 - Math.Max(0, Motion.Now - rippleEnd) / 140);
                    float reach = (float)(Math.Sqrt(Width * Width + Height * Height) * grow);
                    GraphicsState clip = g.Save();
                    g.SetClip(path, CombineMode.Intersect);
                    bool lightWave = primary || !HoverBack.IsEmpty;
                    int alpha = (int)(fade * (lightWave ? 46 : Theme.Dark ? 34 : 22));
                    using (var wave = new SolidBrush(Color.FromArgb(alpha, lightWave ? Color.White : Theme.Ink)))
                    {
                        g.FillEllipse(wave, ripple.X - reach, ripple.Y - reach, reach * 2, reach * 2);
                    }
                    g.Restore(clip);
                }
                if (Focused && ShowFocusCues)
                {
                    RectangleF innerRect = RectangleF.Inflate(area, -1.5F * scale, -1.5F * scale);
                    using (var ring = new Pen(Theme.Blend(Theme.Blue, back, .7F), 2 * scale))
                    using (GraphicsPath inner = Theme.RoundedF(innerRect, Math.Max(1, radius - 1.5F * scale)))
                    {
                        g.DrawPath(ring, inner);
                    }
                }
            }
            Color color = Enabled ? ForeColor : Theme.Blend(ForeColor, fill, .45F);
            if (Tab) color = Active ? Theme.Blue : Motion.Mix(Theme.Muted, Theme.Ink, h);
            else if (!HoverFore.IsEmpty && Enabled) color = Motion.Mix(ForeColor, HoverFore, h);
            else if (PlainHover && Enabled) color = Motion.Mix(ForeColor, Theme.Ink, h);
            if (Glyph.Length > 0 && !ShowLabel)
            {
                float icon = Math.Min(22 * scale, Math.Min(Width, Height) - 10 * scale) *
                    (float)(1 - .06 * press.Value);
                Theme.Glyph(g, Glyph, new RectangleF((Width - icon) / 2F, (Height - icon) / 2F, icon, icon), color);
                return;
            }
            if (Glyph.Length > 0 && ShowLabel)
            {
                float icon = Math.Min(16 * scale, Height - 12 * scale);
                Size label = TextRenderer.MeasureText(
                    g, Text, Font, Size.Empty, TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix);
                int gap = (int)Math.Round(6 * scale);
                int totalW = (int)Math.Round(icon) + gap + label.Width;
                int left = Math.Max((int)Math.Round(8 * scale), (Width - totalW) / 2);
                bool trailing = Glyph == "chevron-down";
                Color glyphColor = Enabled ? Theme.Blend(Theme.Muted, color, .8F) : color;
                int labelWidth = Math.Max(1, Width - left - (int)Math.Round(icon + 8 * scale) - gap);
                int iconLeft = trailing ? left + Math.Min(label.Width, labelWidth) + gap : left;
                Theme.Glyph(g, Glyph, new RectangleF(iconLeft, (Height - icon) / 2F, icon, icon), glyphColor);
                int labelLeft = trailing ? left : left + (int)Math.Round(icon) + gap;
                var labelRect = new Rectangle(labelLeft, 0, labelWidth, Height);
                TextRenderer.DrawText(
                    g,
                    Text,
                    Font,
                    labelRect,
                    color,
                    TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.NoPadding |
                    TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
                return;
            }
            var text = new Rectangle(1, 1, Math.Max(2, Width - 2), Math.Max(2, Height - 2 - (int)drop));
            if (!Swatch.IsEmpty)
            {
                TextFormatFlags flags = TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix;
                int dot = (int)Math.Round(16 * scale);
                int gap = (int)Math.Round(8 * scale);
                int margin = (int)Math.Round(8 * scale);
                int measured = TextRenderer.MeasureText(g, Text, Font, Size.Empty, flags).Width;
                int labelWidth = Math.Min(measured, Math.Max(1, Width - margin * 2 - dot - gap));
                int left = Math.Max(margin, (Width - dot - gap - labelWidth) / 2);
                Theme.DrawSwatch(
                    g,
                    new RectangleF(left, (Height - dot) / 2F, dot, dot),
                    Swatch,
                    SwatchBase,
                    SwatchMarked,
                    scale);
                TextRenderer.DrawText(
                    g,
                    Text,
                    Font,
                    new Rectangle(left + dot + gap, 0, labelWidth, Height),
                    color,
                    flags | TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis);
                return;
            }
            if (Tab && Badge > 0)
            {
                string count = Badge > 99 ? "99+" : Badge.ToString();
                Size label = TextRenderer.MeasureText(g, Text, Font, Size.Empty, TextFormatFlags.NoPadding);
                Size badge = TextRenderer.MeasureText(g, count, Theme.Small, Size.Empty, TextFormatFlags.NoPadding);
                int gap = (int)(5 * scale);
                int pill = Math.Max((int)(18 * scale), badge.Width + (int)(10 * scale));
                int total = label.Width + gap + pill;
                int left = (Width - total) / 2;
                TextRenderer.DrawText(
                    g,
                    Text,
                    Font,
                    new Rectangle(left, 0, label.Width + 2, Height),
                    color,
                    TextFormatFlags.VerticalCenter | TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix);
                var bubble = new RectangleF(left + label.Width + gap, (Height - 18 * scale) / 2F, pill, 18 * scale);
                Color badgeBack = Active ? Theme.Blue : Theme.Blend(Theme.Muted, back, .75F);
                using (GraphicsPath shape = Theme.RoundedF(bubble, bubble.Height / 2))
                using (var b = new SolidBrush(badgeBack))
                {
                    g.FillPath(b, shape);
                }
                TextRenderer.DrawText(
                    g,
                    count,
                    Theme.Small,
                    Rectangle.Round(bubble),
                    Color.White,
                    TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.NoPadding);
                return;
            }
            TextRenderer.DrawText(
                g,
                Text,
                Font,
                text,
                color,
                TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter |
                TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
        }
    }

    public sealed class RoundedPanel : Panel
    {
        public int Radius = 14;
        public bool Raised;
        public Color Fill = Theme.Ice;
        public Color Border = Color.Empty;

        public RoundedPanel()
        {
            DoubleBuffered = true;
            BackColor = Theme.Surface;
            ResizeRedraw = true;
        }

        protected override void OnPaintBackground(PaintEventArgs e)
        {
            e.Graphics.Clear(BackColor);
            if (Width < 4 || Height < 4) return;
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            e.Graphics.PixelOffsetMode = PixelOffsetMode.HighQuality;
            float scale = e.Graphics.DpiX / 96F;
            float pad = !Border.IsEmpty ? 1F : .5F;
            var face = new RectangleF(pad, pad, Math.Max(2F, Width - pad * 2), Math.Max(2F, Height - pad * 2));
            if (Raised && Width > 8 * scale && Height > 8 * scale)
            {
                face.Inflate(-2 * scale, -2 * scale);
                face.Offset(0, -scale);
                RectangleF shadow = face;
                shadow.Inflate(scale, scale);
                shadow.Offset(0, 1.5F * scale);
                using (GraphicsPath shade = Theme.RoundedF(shadow, Radius * scale))
                using (var brush = new SolidBrush(Color.FromArgb(Theme.Dark ? 28 : 10, Color.Black)))
                {
                    e.Graphics.FillPath(brush, shade);
                }
            }
            float radius = Math.Min(Radius * scale, Math.Min(face.Width, face.Height) / 2F);
            using (GraphicsPath path = Theme.RoundedF(face, radius))
            {
                using (var b = new SolidBrush(Fill)) e.Graphics.FillPath(b, path);
                if (!Border.IsEmpty)
                {
                    using (var pen = new Pen(Border)) e.Graphics.DrawPath(pen, path);
                }
            }
        }
    }

    public sealed class RoundedInput : RoundedInputBase { }

    public class RoundedInputBase : Panel
    {
        public readonly TextBox Input = new TextBox();
        private readonly Tween focus;
        private readonly Tween hover;
        // 描边样式：常态细边框、悬停加深，聚焦时强调色边框外再加一圈半透明光晕；
        // 四周预留光晕宽度，聚焦前后尺寸不跳。默认关闭，沿用原来的填充底色与细描边。
        public bool Outlined;

        public RoundedInputBase()
        {
            DoubleBuffered = true;
            ResizeRedraw = true;
            BackColor = Theme.Surface;
            Padding = new Padding(15, 11, 15, 9);
            Height = 44;
            Input.BorderStyle = BorderStyle.None;
            Input.BackColor = Theme.Ice;
            Input.ForeColor = Theme.Ink;
            Input.Font = Theme.Body;
            Controls.Add(Input);
            Theme.AttachEditMenu(Input);
            focus = new Tween(this, 160, 0);
            hover = new Tween(this, 140, 0);
            Input.Enter += delegate { focus.Set(1); };
            Input.Leave += delegate { focus.Set(0); };
            Input.MouseEnter += delegate { TrackHover(); };
            Input.MouseLeave += delegate { TrackHover(); };
            Input.FontChanged += delegate { PerformLayout(); };
        }

        // 指针在编辑框与外框之间移动时两边各收到一次进出事件，按指针实际位置判断，避免悬停态闪烁。
        private void TrackHover()
        {
            if (Outlined && IsHandleCreated)
            {
                bool inside = Enabled && ClientRectangle.Contains(PointToClient(Cursor.Position));
                hover.Set(inside ? 1 : 0);
            }
        }

        protected override void OnMouseEnter(EventArgs e)
        {
            TrackHover();
            base.OnMouseEnter(e);
        }

        protected override void OnMouseLeave(EventArgs e)
        {
            TrackHover();
            base.OnMouseLeave(e);
        }

        protected override void OnEnabledChanged(EventArgs e)
        {
            TrackHover();
            base.OnEnabledChanged(e);
            Invalidate();
        }

        protected override void OnLayout(LayoutEventArgs e)
        {
            base.OnLayout(e);
            if (Input == null || Input.Parent != this) return;
            // 原生单行 TextBox 的高度由字体决定；只把外框拉高不会让正文和提示语居中。
            int height = Input.PreferredHeight;
            var bounds = new Rectangle(
                Padding.Left,
                Math.Max(0, (ClientSize.Height - height) / 2),
                Math.Max(0, ClientSize.Width - Padding.Horizontal),
                height);
            if (Input.Bounds != bounds) Input.Bounds = bounds;
        }

        protected override void OnPaintBackground(PaintEventArgs e)
        {
            e.Graphics.Clear(BackColor);
            if (Width < 4 || Height < 4) return;
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            e.Graphics.PixelOffsetMode = PixelOffsetMode.HighQuality;
            float scale = e.Graphics.DpiX / 96F;
            double f = focus.Value;
            if (Outlined)
            {
                PaintOutlined(e.Graphics, scale, f);
                return;
            }
            float stroke = 1F + (1.5F * scale - 1F) * (float)f;
            // HighQuality 像素偏移下画布区间为 [0, Width]×[0, Height]，按半个笔宽内缩使四边与圆角完全对称。
            float inset = stroke / 2F;
            float w = Math.Max(2F, Width - stroke);
            float h = Math.Max(2F, Height - stroke);
            float radius = Math.Min(Theme.ControlRadius * scale, Math.Min(w, h) / 2F);
            using (GraphicsPath path = Theme.RoundedF(new RectangleF(inset, inset, w, h), radius))
            {
                using (var b = new SolidBrush(Input.BackColor)) e.Graphics.FillPath(b, path);
                using (var pen = new Pen(Theme.Blend(Theme.Blue, Theme.Line, (float)f), stroke))
                {
                    e.Graphics.DrawPath(pen, path);
                }
            }
        }

        // 光晕宽度取整像素，外框线落在半像素上保持清晰；光晕先铺满外圈，再用不透明底色盖住内部，只露出外环。
        internal static int HaloWidth(float scale)
        {
            return Math.Max(2, (int)Math.Round(3 * scale));
        }

        private void PaintOutlined(Graphics g, float scale, double f)
        {
            int halo = HaloWidth(scale);
            float stroke = Math.Max(1F, (float)Math.Round(scale)) + (float)(0.4 * scale * f);
            var box = new RectangleF(
                halo + stroke / 2F,
                halo + stroke / 2F,
                Width - halo * 2 - stroke,
                Height - halo * 2 - stroke);
            if (box.Width < 4 || box.Height < 4) return;
            float radius = Math.Min(8 * scale, Math.Min(box.Width, box.Height) / 2F);
            Color rest = Theme.Blend(Theme.Muted, Theme.Line, Theme.Dark ? .4F : .24F);
            Color hovered = Theme.Blend(Theme.Ink, Input.BackColor, Theme.Dark ? .28F : .24F);
            Color edge = Enabled
                ? Motion.Mix(Motion.Mix(rest, hovered, hover.Value), Theme.Blue, f)
                : Theme.Blend(rest, BackColor, .5F);
            if (f > 0 && Enabled)
            {
                RectangleF ring = RectangleF.Inflate(box, halo, halo);
                int alpha = (int)(f * (Theme.Dark ? 84 : 52));
                using (GraphicsPath glow = Theme.RoundedF(ring, radius + halo))
                using (var b = new SolidBrush(Color.FromArgb(alpha, Theme.Blue)))
                {
                    g.FillPath(b, glow);
                }
            }
            using (GraphicsPath path = Theme.RoundedF(box, radius))
            {
                using (var b = new SolidBrush(Input.BackColor)) g.FillPath(b, path);
                using (var pen = new Pen(edge, stroke)) g.DrawPath(pen, path);
            }
        }

        public string Placeholder
        {
            set
            {
                if (!Input.IsHandleCreated) Input.CreateControl();
                SendMessage(Input.Handle, 0x1501, new IntPtr(1), value);
            }
        }

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        private static extern IntPtr SendMessage(IntPtr handle, int msg, IntPtr w, string text);
    }

    public sealed class ToggleSwitch : CheckBox
    {
        // 说明文字随开关一起绘制，长说明自动换行；开关滑块随状态平滑过渡。
        public string Description = "";
        private readonly Tween knob;
        private readonly Tween hover;

        public ToggleSwitch()
        {
            SetStyle(
                ControlStyles.UserPaint |
                ControlStyles.OptimizedDoubleBuffer |
                ControlStyles.AllPaintingInWmPaint |
                ControlStyles.ResizeRedraw,
                true);
            AutoSize = false;
            Height = 42;
            Cursor = Cursors.Hand;
            knob = new Tween(this, 125, 0);
            hover = new Tween(this, 95, 0);
        }

        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            knob.Set(Checked ? 1 : 0, false);
        }

        protected override void OnCheckedChanged(EventArgs e)
        {
            knob.Set(Checked ? 1 : 0);
            base.OnCheckedChanged(e);
        }

        protected override void OnMouseEnter(EventArgs e)
        {
            hover.Set(1);
            base.OnMouseEnter(e);
        }

        protected override void OnMouseLeave(EventArgs e)
        {
            hover.Set(0);
            base.OnMouseLeave(e);
        }

        protected override void OnEnabledChanged(EventArgs e)
        {
            base.OnEnabledChanged(e);
            Invalidate();
        }

        public int PreferredHeightFor(int width)
        {
            // 系统 DPI 感知窗口的 DeviceDpi 可能仍为 96；测量必须与实际绘制使用同一个 DC。
            using (Graphics g = CreateGraphics())
            {
                float scale = g.DpiX / 96F;
                int textWidth = Math.Max(10, width - (int)(38 * scale) - (int)(22 * scale));
                TextFormatFlags flags = TextFormatFlags.WordBreak | TextFormatFlags.NoPrefix;
                int title = TextRenderer.MeasureText(g, Text, Font, new Size(textWidth, 0), flags).Height;
                int detail = String.IsNullOrEmpty(Description)
                    ? 0
                    : TextRenderer.MeasureText(g, Description, Theme.Small, new Size(textWidth, 0), flags).Height +
                        (int)(3 * scale);
                return Math.Max((int)(40 * scale), Math.Max(title, (int)(22 * scale)) + detail + (int)(18 * scale));
            }
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            g.Clear(BackColor);
            g.SmoothingMode = SmoothingMode.AntiAlias;
            float scale = g.DpiX / 96F;
            int w = (int)(38 * scale);
            int h = (int)(22 * scale);
            double k = knob.Value;
            int textWidth = Math.Max(10, Width - w - (int)(22 * scale));
            TextFormatFlags flags = TextFormatFlags.WordBreak | TextFormatFlags.NoPrefix;
            Size title = TextRenderer.MeasureText(g, Text, Font, new Size(textWidth, 0), flags);
            Size detail = String.IsNullOrEmpty(Description)
                ? Size.Empty
                : TextRenderer.MeasureText(g, Description, Theme.Small, new Size(textWidth, 0), flags);
            int block = title.Height + (detail.Height > 0 ? detail.Height + (int)(3 * scale) : 0);
            int top = Math.Max(0, (Height - block) / 2);
            Color ink = Enabled ? Theme.Ink : Theme.Blend(Theme.Ink, BackColor, .5F);
            TextRenderer.DrawText(g, Text, Font, new Rectangle(0, top, textWidth, title.Height), ink, flags);
            if (detail.Height > 0)
            {
                Color detailColor = Enabled ? Theme.Muted : Theme.Blend(Theme.Muted, BackColor, .5F);
                var detailRect = new Rectangle(0, top + title.Height + (int)(3 * scale), textWidth, detail.Height);
                TextRenderer.DrawText(g, Description, Theme.Small, detailRect, detailColor, flags);
            }
            var track = new RectangleF(
                Width - w - 2 * scale,
                top + Math.Min(title.Height, block) / 2F - h / 2F,
                w,
                h);
            if (detail.Height == 0) track.Y = (Height - h) / 2F;
            track.Y = Math.Max(3 * scale, Math.Min(Height - h - 3 * scale, track.Y));
            Color off = Theme.Blend(Theme.Muted, BackColor, Theme.Dark ? .58F : .54F);
            Color fill = Motion.Mix(off, Theme.Blue, k);
            if (!Enabled)
            {
                fill = Theme.Blend(fill, BackColor, .5F);
            }
            else if (hover.Value > 0)
            {
                fill = Motion.Mix(fill, Theme.Blend(Theme.Ink, fill, .12F), hover.Value * .6);
            }
            using (GraphicsPath path = Theme.RoundedF(track, h / 2F))
            {
                using (var b = new SolidBrush(fill)) g.FillPath(b, path);
                if (k < .95)
                {
                    int rimAlpha = (int)((1 - k) * (Theme.Dark ? 36 : 22));
                    using (var rim = new Pen(Color.FromArgb(rimAlpha, Theme.Ink), 1F)) g.DrawPath(rim, path);
                }
            }
            float dot = h - 6 * scale;
            float x = track.Left + 3 * scale + (float)((track.Width - dot - 6 * scale) * k);
            using (var shadow = new SolidBrush(Color.FromArgb(40, 0, 0, 0)))
            {
                g.FillEllipse(shadow, x, track.Top + 3.6F * scale, dot, dot);
            }
            using (var b = new SolidBrush(Color.White))
            {
                g.FillEllipse(b, x, track.Top + 3 * scale, dot, dot);
            }
            if (Focused && ShowFocusCues)
            {
                RectangleF ringRect = RectangleF.Inflate(track, 2.5F * scale, 2.5F * scale);
                using (var ring = new Pen(Theme.Blend(Theme.Blue, BackColor, .6F), 2 * scale))
                using (GraphicsPath outline = Theme.RoundedF(ringRect, h / 2F + 2.5F * scale))
                {
                    g.DrawPath(ring, outline);
                }
            }
        }
    }

    // 自绘滑杆：保留 TrackBar 的取值、键盘与无障碍语义，点击轨道直接跳到对应值并可拖动。
    public sealed class ThemedSlider : TrackBar
    {
        private bool dragging;

        public ThemedSlider()
        {
            SetStyle(
                ControlStyles.UserPaint |
                ControlStyles.UserMouse |
                ControlStyles.AllPaintingInWmPaint |
                ControlStyles.OptimizedDoubleBuffer,
                true);
            TickStyle = TickStyle.None;
            AutoSize = false;
            Height = 36;
            Cursor = Cursors.Hand;
        }

        protected override void OnValueChanged(EventArgs e)
        {
            base.OnValueChanged(e);
            Invalidate();
        }

        protected override void OnGotFocus(EventArgs e)
        {
            base.OnGotFocus(e);
            Invalidate();
        }

        protected override void OnLostFocus(EventArgs e)
        {
            base.OnLostFocus(e);
            Invalidate();
        }

        private static float Pad(Graphics graphics)
        {
            return 12 * graphics.DpiX / 96F;
        }

        private int ValueAt(int x)
        {
            float pad;
            using (Graphics graphics = CreateGraphics()) pad = Pad(graphics);
            float span = Math.Max(1, Width - pad * 2);
            double ratio = Math.Max(0, Math.Min(1, (x - pad) / span));
            return Minimum + (int)Math.Round(ratio * (Maximum - Minimum));
        }

        protected override void OnMouseDown(MouseEventArgs e)
        {
            base.OnMouseDown(e);
            if (e.Button != MouseButtons.Left) return;
            Focus();
            dragging = true;
            Capture = true;
            Value = ValueAt(e.X);
        }

        protected override void OnMouseMove(MouseEventArgs e)
        {
            base.OnMouseMove(e);
            if (dragging) Value = ValueAt(e.X);
        }

        protected override void OnMouseUp(MouseEventArgs e)
        {
            base.OnMouseUp(e);
            dragging = false;
            Capture = false;
        }

        protected override void OnMouseCaptureChanged(EventArgs e)
        {
            if (!Capture) dragging = false;
            base.OnMouseCaptureChanged(e);
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            g.Clear(BackColor);
            g.SmoothingMode = SmoothingMode.AntiAlias;
            float scale = g.DpiX / 96F;
            float left = Pad(g);
            float right = Width - left;
            float y = Height / 2F;
            float ratio = Maximum == Minimum ? 0 : (float)(Value - Minimum) / (Maximum - Minimum);
            float x = left + (right - left) * ratio;
            using (var track = new Pen(Theme.Line, 4 * scale) { StartCap = LineCap.Round, EndCap = LineCap.Round })
            {
                g.DrawLine(track, left, y, right, y);
            }
            using (var done = new Pen(Theme.Blue, 4 * scale) { StartCap = LineCap.Round, EndCap = LineCap.Round })
            {
                if (x > left) g.DrawLine(done, left, y, x, y);
            }
            using (var tick = new SolidBrush(Theme.Blend(Theme.Muted, BackColor, .45F)))
            {
                for (int v = Minimum; v <= Maximum && Maximum - Minimum <= 24; v++)
                {
                    float tx = left + (right - left) * (v - Minimum) / Math.Max(1, Maximum - Minimum);
                    if (tx > x + 6 * scale)
                    {
                        g.FillEllipse(tick, tx - 1.5F * scale, y - 1.5F * scale, 3 * scale, 3 * scale);
                    }
                }
            }
            float knob = 18 * scale;
            using (var shadow = new SolidBrush(Color.FromArgb(45, 0, 0, 0)))
            {
                g.FillEllipse(shadow, x - knob / 2, y - knob / 2 + scale, knob, knob);
            }
            using (var b = new SolidBrush(Color.White))
            {
                g.FillEllipse(b, x - knob / 2, y - knob / 2, knob, knob);
            }
            using (var ring = new Pen(Theme.Blue, 3 * scale))
            {
                g.DrawEllipse(ring, x - knob / 2 + 1.5F * scale, y - knob / 2 + 1.5F * scale, knob - 3 * scale, knob - 3 * scale);
            }
            if (Focused && ShowFocusCues)
            {
                using (var focusPen = new Pen(Theme.Blend(Theme.Blue, BackColor, .35F), 4 * scale))
                {
                    g.DrawEllipse(
                        focusPen,
                        x - knob / 2 - 3 * scale,
                        y - knob / 2 - 3 * scale,
                        knob + 6 * scale,
                        knob + 6 * scale);
                }
            }
        }
    }

}
