using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class HistoryCleanupDialog
    {
        internal interface ICleanupPickerPopup
        {
            Control SourcePicker { get; }
            int ItemCount { get; }
            int SelectedIndex { get; }
            int ScrollOffset { get; }
            int MaxScroll { get; }
            SmoothScrollView ListView { get; }
            bool SelectRow(int index);
            void DescribeRow(int index, out string label, out string identity, out string detail, out bool selected);
        }

        private sealed class Choice<T>
        {
            internal readonly string Label;
            internal readonly T Value;
            internal Choice(string label, T value) { Label = label; Value = value; }
            public override string ToString() { return Label; }
        }

        private sealed class PickerButton<T> : Control
        {
            private readonly List<Choice<T>> items = new List<Choice<T>>();
            private int selectedIndex = -1;
            private bool hovered;
            private PickerPopup<T> popup;
            private int closedTick;
            private bool closedByAppClick;
            private bool suppressNextClick;

            internal event EventHandler SelectedIndexChanged;

            internal PickerButton(string accessibleName)
            {
                AccessibleName = accessibleName;
                AccessibleRole = AccessibleRole.ComboBox;
                Dock = DockStyle.Fill;
                Cursor = Cursors.Hand;
                TabStop = true;
                SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer |
                    ControlStyles.UserPaint | ControlStyles.ResizeRedraw, true);
                Font = Theme.Body;
                Margin = new Padding(0, 4, 0, 4);
                MouseEnter += delegate { hovered = true; Invalidate(); };
                MouseLeave += delegate { hovered = false; Invalidate(); };
                GotFocus += delegate { Invalidate(); };
                LostFocus += delegate { Invalidate(); };
                MouseDown += delegate(object sender, MouseEventArgs e)
                {
                    if (e.Button != MouseButtons.Left) return;
                    if (closedByAppClick && unchecked(Environment.TickCount - closedTick) < 250)
                    {
                        suppressNextClick = true;
                        closedByAppClick = false;
                    }
                };
                Click += delegate
                {
                    if (suppressNextClick)
                    {
                        suppressNextClick = false;
                        return;
                    }
                    ShowPopup();
                };
                KeyDown += delegate(object sender, KeyEventArgs e)
                {
                    if (e.KeyCode == Keys.Space || e.KeyCode == Keys.Enter || e.KeyCode == Keys.Down && e.Alt)
                    {
                        ShowPopup();
                        e.Handled = true;
                    }
                    else if (e.KeyCode == Keys.Down && selectedIndex + 1 < items.Count)
                    {
                        SelectedIndex = selectedIndex + 1;
                        e.Handled = true;
                    }
                    else if (e.KeyCode == Keys.Up && selectedIndex > 0)
                    {
                        SelectedIndex = selectedIndex - 1;
                        e.Handled = true;
                    }
                };
            }

            internal void Add(string label, T value)
            {
                items.Add(new Choice<T>(label, value));
            }

            internal Choice<T> SelectedItem
            {
                get { return selectedIndex >= 0 && selectedIndex < items.Count ? items[selectedIndex] : null; }
            }

            internal int SelectedIndex
            {
                get { return selectedIndex; }
                set
                {
                    if (value < 0 || value >= items.Count || value == selectedIndex) return;
                    selectedIndex = value;
                    Text = SelectedItem.Label;
                    Invalidate();
                    if (SelectedIndexChanged != null) SelectedIndexChanged(this, EventArgs.Empty);
                }
            }

            private void ShowPopup()
            {
                if (items.Count == 0) return;
                if (popup == null)
                {
                    popup = new PickerPopup<T>(this);
                    popup.Closed += delegate(object sender, ToolStripDropDownClosedEventArgs e)
                    {
                        closedTick = Environment.TickCount;
                        closedByAppClick = e.CloseReason == ToolStripDropDownCloseReason.AppClicked;
                        if (e.CloseReason == ToolStripDropDownCloseReason.Keyboard ||
                            e.CloseReason == ToolStripDropDownCloseReason.ItemClicked)
                        {
                            if (!IsDisposed && Visible && CanFocus) Focus();
                        }
                        Invalidate();
                    };
                }
                if (popup.Visible)
                {
                    popup.Close(ToolStripDropDownCloseReason.AppClicked);
                    return;
                }
                popup.ShowFor(this);
                Invalidate();
            }

            internal void PickFromPopup(int index)
            {
                if (popup != null && popup.Visible) popup.Close(ToolStripDropDownCloseReason.ItemClicked);
                SelectedIndex = index;
            }

            protected override void Dispose(bool disposing)
            {
                if (disposing && popup != null)
                {
                    popup.Dispose();
                    popup = null;
                }
                base.Dispose(disposing);
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                Graphics g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                float scale = g.DpiX / 96F;
                using (var bg = new SolidBrush(Theme.Surface)) g.FillRectangle(bg, ClientRectangle);
                bool active = Focused || (popup != null && popup.Visible);
                float stroke = active ? Math.Max(1.5F, 1.5F * scale) : 1F;
                // HighQuality 像素偏移下按半个笔宽内缩，四边与圆角完全对称不裁切。
                float inset = stroke / 2F;
                var rect = new RectangleF(inset, inset, Math.Max(2F, Width - stroke), Math.Max(2F, Height - stroke));
                float radius = Math.Min(8F * scale, Math.Min(rect.Width, rect.Height) / 2F);
                Color fill = hovered ? Theme.SurfaceContainerHigh : Theme.SurfaceContainerLow;
                Color border = active || hovered ? Theme.Blue : Theme.OutlineVariant;
                using (GraphicsPath path = Theme.RoundedF(rect, radius))
                using (var brush = new SolidBrush(fill))
                using (var pen = new Pen(border, stroke))
                {
                    g.FillPath(brush, path);
                    g.DrawPath(pen, path);
                }
                int left = (int)Math.Round(12 * scale);
                if (typeof(T) == typeof(Peer) && SelectedItem != null)
                {
                    Peer peer = SelectedItem.Value as Peer;
                    int edge = Math.Max(16, Height - (int)Math.Round(8 * scale));
                    int iconTop = (Height - edge) / 2;
                    if (peer == null)
                    {
                        int glyph = Math.Max(14, edge - (int)Math.Round(4 * scale));
                        Theme.Glyph(g, "people", new Rectangle(left, (Height - glyph) / 2, glyph, glyph), Theme.Blue);
                    }
                    else
                    {
                        int halo = Theme.AvatarHalo(edge);
                        g.DrawImageUnscaled(Theme.CachedAvatar(edge, peer.Id, false, peer.Avatar),
                            left - halo, iconTop - halo);
                    }
                    left += edge + (int)Math.Round(8 * scale);
                }
                int chevronZone = (int)Math.Round(28 * scale);
                var textRect = new Rectangle(left, 0, Math.Max(1, Width - left - chevronZone), Height);
                TextRenderer.DrawText(
                    g, Text, Font, textRect, Theme.Ink, TextFormatFlags.SingleLine | TextFormatFlags.VerticalCenter |
                    TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
                float cx = Width - 16F * scale;
                float cy = Height / 2F;
                using (var pen = new Pen(Theme.Muted, 1.5F * scale)
                {
                    StartCap = LineCap.Round,
                    EndCap = LineCap.Round,
                    LineJoin = LineJoin.Round
                })
                {
                    g.DrawLines(pen, new[]
                    {
                        new PointF(cx - 4F * scale, cy - 1.5F * scale),
                        new PointF(cx, cy + 2.5F * scale),
                        new PointF(cx + 4F * scale, cy - 1.5F * scale)
                    });
                }
            }

            private sealed class PickerPopup<TItem> : ToolStripDropDown, ICleanupPickerPopup
            {
                private readonly PickerButton<TItem> owner;
                private readonly Panel surface = new Panel();
                private readonly PickerListView list;
                private readonly ToolStripControlHost host;
                private int dpi = 96;

                public Control SourcePicker { get { return owner; } }
                public int ItemCount { get { return owner.items.Count; } }
                public int SelectedIndex { get { return owner.selectedIndex; } }
                public int ScrollOffset { get { return list.CurrentScrollOffset; } }
                public int MaxScroll { get { return list.CurrentMaxScroll; } }
                public SmoothScrollView ListView { get { return list; } }

                internal PickerPopup(PickerButton<TItem> owner)
                {
                    this.owner = owner;
                    AutoSize = false;
                    Padding = new Padding(1);
                    Margin = Padding.Empty;
                    DropShadowEnabled = true;
                    AccessibleName = owner.AccessibleName;
                    Theme.PrepareDropDown(this);
                    list = new PickerListView(this) { Dock = DockStyle.Fill };
                    surface.Controls.Add(list);
                    host = new ToolStripControlHost(surface)
                    {
                        AutoSize = false,
                        Margin = Padding.Empty,
                        Padding = Padding.Empty
                    };
                    Items.Add(host);
                }

                private int D(int value) { return (int)Math.Round(value * dpi / 96F); }

                internal void ShowFor(Control source)
                {
                    dpi = source.DeviceDpi;
                    using (Graphics g = source.CreateGraphics()) dpi = Math.Max(dpi, (int)Math.Round(g.DpiX));
                    Rectangle anchor = source.RectangleToScreen(source.ClientRectangle);
                    Rectangle work = Screen.FromControl(source).WorkingArea;
                    int below = Math.Max(0, work.Bottom - anchor.Bottom - D(10));
                    int above = Math.Max(0, anchor.Top - work.Top - D(10));
                    int contentH = list.MeasureContentHeight(dpi);
                    bool openBelow = below >= Math.Min(contentH + 2, D(220)) || below >= above;
                    int maxInnerH = Math.Max(D(72), Math.Min(D(380), (openBelow ? below : above) - 2));
                    int innerH = Math.Max(D(40), Math.Min(maxInnerH, contentH));
                    int minW = D(typeof(TItem) == typeof(Peer) ? 280 : 180);
                    int innerW = Math.Min(Math.Max(D(140), work.Width - D(16)), Math.Max(source.Width - 2, minW));

                    BackColor = Theme.Line;
                    surface.BackColor = list.BackColor = Theme.Surface;
                    surface.Size = new Size(innerW, innerH);
                    list.Size = surface.Size;
                    list.Prepare(innerW, innerH, dpi, owner.selectedIndex);
                    host.Size = surface.Size;
                    Size = new Size(innerW + 2, innerH + 2);

                    int x = Math.Max(work.Left + D(4), Math.Min(anchor.Left, work.Right - Width - D(4)));
                    int y = openBelow
                        ? anchor.Bottom + D(2)
                        : Math.Max(work.Top + D(4), anchor.Top - Height - D(2));
                    Show(new Point(x, y));
                    list.Focus();
                    list.NotifyOpened();
                }

                public bool SelectRow(int index)
                {
                    if (index < 0 || index >= owner.items.Count) return false;
                    owner.PickFromPopup(index);
                    return true;
                }

                public void DescribeRow(
                    int index,
                    out string label,
                    out string identity,
                    out string detail,
                    out bool selected)
                {
                    Choice<TItem> item = owner.items[index];
                    Peer peer = item.Value as Peer;
                    label = item.Label;
                    identity = peer == null ? "" : peer.Id;
                    detail = peer == null ? "" : Convert.ToString(peer.Endpoint);
                    selected = index == owner.selectedIndex;
                }

                private sealed class PickerListView : SmoothScrollView
                {
                    private readonly PickerPopup<TItem> popup;
                    private Rectangle[] rows = new Rectangle[0];
                    private int layoutDpi = 96;
                    private int rightPad = 6;
                    private int hoverIndex = -1;
                    private int activeIndex = -1;
                    private int pressedIndex = -1;

                    internal int CurrentScrollOffset { get { return ScrollOffset; } }
                    internal int CurrentMaxScroll { get { return MaxScroll; } }

                    internal PickerListView(PickerPopup<TItem> popup)
                    {
                        this.popup = popup;
                        AccessibleRole = AccessibleRole.List;
                        AccessibleName = popup.owner.AccessibleName;
                        TabStop = true;
                    }

                    private int S(int value) { return (int)Math.Round(value * layoutDpi / 96F); }

                    private int RowHeight(int index)
                    {
                        if (typeof(TItem) != typeof(Peer)) return S(38);
                        return popup.owner.items[index].Value == null ? S(44) : S(58);
                    }

                    internal int MeasureContentHeight(int targetDpi)
                    {
                        layoutDpi = targetDpi;
                        int y = S(6);
                        int count = popup.owner.items.Count;
                        for (int i = 0; i < count; i++) y += RowHeight(i);
                        return y + S(6);
                    }

                    internal void Prepare(int width, int viewportHeight, int targetDpi, int selected)
                    {
                        layoutDpi = targetDpi;
                        int count = popup.owner.items.Count;
                        int padY = S(6);
                        int y = padY;
                        rows = new Rectangle[count];
                        for (int i = 0; i < count; i++)
                        {
                            int h = RowHeight(i);
                            rows[i] = new Rectangle(0, y, width, h);
                            y += h;
                        }
                        int totalH = y + padY;
                        rightPad = totalH > viewportHeight ? S(14) : S(6);
                        AutoScrollMinSize = new Size(0, totalH);
                        hoverIndex = -1;
                        pressedIndex = -1;
                        activeIndex = selected >= 0 && selected < count ? selected : (count > 0 ? 0 : -1);
                        if (activeIndex >= 0) EnsureVisible(activeIndex, true);
                        else JumpTo(0);
                        Invalidate();
                    }

                    internal void NotifyOpened()
                    {
                        if (MaxScroll > 0) ShowScrollbar();
                    }

                    private void EnsureVisible(int index, bool center)
                    {
                        if (index < 0 || index >= rows.Length) return;
                        Rectangle r = rows[index];
                        int pad = S(6);
                        if (center && MaxScroll > 0)
                        {
                            int desired = r.Top - Math.Max(0, (ClientSize.Height - r.Height) / 2);
                            JumpTo(desired);
                            return;
                        }
                        if (r.Top - pad < ScrollOffset) JumpTo(r.Top - pad);
                        else if (r.Bottom + pad > ScrollOffset + ClientSize.Height)
                        {
                            JumpTo(r.Bottom + pad - ClientSize.Height);
                        }
                    }

                    private int HitTest(Point point)
                    {
                        if (InScrollbar(point)) return -1;
                        int y = point.Y + ScrollOffset;
                        for (int i = 0; i < rows.Length; i++)
                        {
                            if (y >= rows[i].Top && y < rows[i].Bottom) return i;
                        }
                        return -1;
                    }

                    private void SetHover(int index)
                    {
                        if (hoverIndex == index) return;
                        hoverIndex = index;
                        Cursor = hoverIndex >= 0 ? Cursors.Hand : Cursors.Default;
                        Invalidate();
                    }

                    protected override bool IsInputKey(Keys keyData)
                    {
                        Keys code = keyData & Keys.KeyCode;
                        if (code == Keys.Enter || code == Keys.Space) return true;
                        return base.IsInputKey(keyData);
                    }

                    protected override void OnKeyDown(KeyEventArgs e)
                    {
                        int count = rows.Length;
                        if (count == 0)
                        {
                            base.OnKeyDown(e);
                            return;
                        }
                        if (e.KeyCode == Keys.Down)
                        {
                            activeIndex = Math.Min(count - 1, activeIndex < 0 ? 0 : activeIndex + 1);
                            EnsureVisible(activeIndex, false);
                            Invalidate();
                            e.Handled = e.SuppressKeyPress = true;
                            return;
                        }
                        if (e.KeyCode == Keys.Up)
                        {
                            activeIndex = Math.Max(0, activeIndex < 0 ? 0 : activeIndex - 1);
                            EnsureVisible(activeIndex, false);
                            Invalidate();
                            e.Handled = e.SuppressKeyPress = true;
                            return;
                        }
                        if (e.KeyCode == Keys.Home)
                        {
                            activeIndex = 0;
                            EnsureVisible(activeIndex, false);
                            Invalidate();
                            e.Handled = e.SuppressKeyPress = true;
                            return;
                        }
                        if (e.KeyCode == Keys.End)
                        {
                            activeIndex = count - 1;
                            EnsureVisible(activeIndex, false);
                            Invalidate();
                            e.Handled = e.SuppressKeyPress = true;
                            return;
                        }
                        if (e.KeyCode == Keys.Enter || e.KeyCode == Keys.Space)
                        {
                            if (activeIndex >= 0 && activeIndex < count)
                            {
                                e.Handled = e.SuppressKeyPress = true;
                                popup.owner.PickFromPopup(activeIndex);
                                return;
                            }
                        }
                        base.OnKeyDown(e);
                    }

                    protected override void OnMouseMove(MouseEventArgs e)
                    {
                        base.OnMouseMove(e);
                        if (ScrollbarMouseMove(e))
                        {
                            SetHover(-1);
                            return;
                        }
                        SetHover(HitTest(e.Location));
                    }

                    protected override void OnMouseLeave(EventArgs e)
                    {
                        SetHover(-1);
                        pressedIndex = -1;
                        base.OnMouseLeave(e);
                    }

                    protected override void OnMouseDown(MouseEventArgs e)
                    {
                        base.OnMouseDown(e);
                        if (ScrollbarMouseDown(e)) return;
                        if (e.Button != MouseButtons.Left) return;
                        Focus();
                        int hit = HitTest(e.Location);
                        pressedIndex = hit;
                        if (hit >= 0)
                        {
                            activeIndex = hit;
                            Invalidate();
                        }
                    }

                    protected override void OnMouseUp(MouseEventArgs e)
                    {
                        base.OnMouseUp(e);
                        if (ScrollbarMouseUp(e)) return;
                        if (e.Button != MouseButtons.Left) return;
                        int down = pressedIndex;
                        pressedIndex = -1;
                        int hit = HitTest(e.Location);
                        if (hit >= 0 && hit == down) popup.owner.PickFromPopup(hit);
                    }

                    protected override void OnPaint(PaintEventArgs e)
                    {
                        Graphics g = e.Graphics;
                        g.Clear(Theme.Surface);
                        g.SmoothingMode = SmoothingMode.AntiAlias;
                        g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                        float scale = layoutDpi / 96F;
                        int scroll = ScrollOffset;
                        int leftPad = S(6);
                        int checkZone = S(32);
                        const TextFormatFlags textFlags = TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis |
                            TextFormatFlags.NoPrefix | TextFormatFlags.VerticalCenter;

                        for (int i = 0; i < rows.Length; i++)
                        {
                            Rectangle row = rows[i];
                            row.Offset(0, -scroll);
                            if (row.Bottom < 0 || row.Top > ClientSize.Height) continue;

                            bool selected = i == popup.owner.selectedIndex;
                            bool hot = i == hoverIndex || (hoverIndex < 0 && i == activeIndex);
                            var pill = new RectangleF(
                                leftPad,
                                row.Top + S(2),
                                Math.Max(2, ClientSize.Width - leftPad - rightPad),
                                Math.Max(2, row.Height - S(4)));
                            if (selected || hot)
                            {
                                Color fill = selected
                                    ? (i == hoverIndex ? Theme.Blend(Theme.Hover, Theme.Sky, 0.35F) : Theme.Sky)
                                    : Theme.Hover;
                                using (GraphicsPath path = Theme.RoundedF(pill, 8F * scale))
                                using (var brush = new SolidBrush(fill))
                                {
                                    g.FillPath(brush, path);
                                }
                            }

                            Choice<TItem> item = popup.owner.items[i];
                            int contentLeft = (int)Math.Round(pill.Left) + S(10);
                            int contentRight = (int)Math.Round(pill.Right) - (selected ? checkZone : S(10));
                            if (typeof(TItem) == typeof(Peer))
                            {
                                Peer peer = item.Value as Peer;
                                int avatar = S(40);
                                int avatarX = contentLeft;
                                int textLeft = avatarX + avatar + S(12);
                                int textW = Math.Max(1, contentRight - textLeft);
                                if (peer == null)
                                {
                                    int badgeSize = S(32);
                                    int badgeX = avatarX + (avatar - badgeSize) / 2;
                                    int badgeY = row.Top + (row.Height - badgeSize) / 2;
                                    using (var badgeFill = new SolidBrush(selected
                                        ? Theme.Blend(Theme.Blue, Theme.Sky, 0.16F)
                                        : Theme.Sky))
                                    {
                                        g.FillEllipse(badgeFill, badgeX, badgeY, badgeSize, badgeSize);
                                    }
                                    int glyph = S(18);
                                    Theme.Glyph(g, "people",
                                        new Rectangle(badgeX + (badgeSize - glyph) / 2,
                                            badgeY + (badgeSize - glyph) / 2, glyph, glyph),
                                        Theme.Blue);
                                    TextRenderer.DrawText(g, item.Label, Theme.Strong,
                                        new Rectangle(textLeft, row.Top, textW, row.Height), Theme.Ink, textFlags);
                                }
                                else
                                {
                                    int halo = Theme.AvatarHalo(avatar);
                                    int avatarY = row.Top + (row.Height - avatar) / 2;
                                    g.DrawImageUnscaled(Theme.CachedAvatar(avatar, peer.Id, false, peer.Avatar),
                                        avatarX - halo, avatarY - halo);
                                    int titleH = S(22);
                                    int detailH = S(18);
                                    int topY = row.Top + Math.Max(S(6), (row.Height - titleH - detailH) / 2);
                                    TextRenderer.DrawText(g, item.Label, Theme.Strong,
                                        new Rectangle(textLeft, topY, textW, titleH), Theme.Ink, textFlags);
                                    TextRenderer.DrawText(g, Convert.ToString(peer.Endpoint), Theme.Small,
                                        new Rectangle(textLeft, topY + titleH, textW, detailH), Theme.Muted, textFlags);
                                }
                            }
                            else
                            {
                                int textW = Math.Max(1, contentRight - contentLeft);
                                TextRenderer.DrawText(g, item.Label, Theme.Body,
                                    new Rectangle(contentLeft, row.Top, textW, row.Height), Theme.Ink, textFlags);
                            }

                            if (selected)
                            {
                                int checkSize = S(18);
                                int checkX = (int)Math.Round(pill.Right) - checkSize - S(10);
                                int checkY = row.Top + (row.Height - checkSize) / 2;
                                Theme.Glyph(g, "check", new Rectangle(checkX, checkY, checkSize, checkSize), Theme.Blue);
                            }
                        }
                        DrawScrollbar(g);
                    }
                }
            }
        }
    }
}
