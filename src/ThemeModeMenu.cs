using System;
using System.Drawing;
using System.Windows.Forms;

namespace FeiqLight
{
    internal enum ThemeMode { Automatic, Day, Night }

    internal sealed class ThemeModeMenu : ToolStripControlHost
    {
        private readonly ModeButton[] buttons = new ModeButton[3];

        private sealed class ModeButton : Button
        {
            internal string Glyph;
            internal bool Selected;

            internal ModeButton()
            {
                SetStyle(ControlStyles.SupportsTransparentBackColor | ControlStyles.OptimizedDoubleBuffer, true);
                BackColor = Color.Transparent;
                FlatStyle = FlatStyle.Flat;
                Cursor = Cursors.Hand;
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                Graphics g = e.Graphics;
                g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
                float scale = g.DpiX / 96F;
                bool hover = ClientRectangle.Contains(PointToClient(Cursor.Position)) || (Focused && ShowFocusCues);
                if (Selected || hover)
                {
                    RectangleF face = RectangleF.Inflate(ClientRectangle, -3 * scale, -3 * scale);
                    Color fill = Selected ? Theme.Blend(Theme.Blue, Theme.Ice, Theme.Dark ? .28F : .17F) : Theme.Surface;
                    using (var path = Theme.RoundedF(face, face.Height / 2))
                    using (var brush = new SolidBrush(fill)) g.FillPath(brush, path);
                }
                float size = 21 * scale;
                Theme.Glyph(g, Glyph, new RectangleF((Width - size) / 2, (Height - size) / 2, size, size),
                    Selected ? Theme.OnPrimaryContainer : hover ? Theme.Ink : Theme.Muted);
            }
        }

        internal ThemeModeMenu(ToolTip tips, Action<ThemeMode> select) : base(new Panel())
        {
            Name = "theme-modes";
            Tag = Name;
            AccessibleName = "主题模式";
            AutoSize = false;
            Control.BackColor = Theme.Surface;
            Control.AccessibleName = AccessibleName;
            string[] names = { "自动（跟随系统）", "日间", "夜间" };
            string[] glyphs = { "theme-auto", "sun", "moon" };
            for (int i = 0; i < names.Length; i++)
            {
                ThemeMode mode = (ThemeMode)i;
                var button = new ModeButton { Glyph = glyphs[i], AccessibleName = names[i] };
                button.Click += delegate { select(mode); };
                tips.SetToolTip(button, names[i]);
                buttons[i] = button;
                Control.Controls.Add(button);
            }
            Control.SizeChanged += delegate { LayoutButtons(); };
            Control.Paint += PaintLabel;
            LayoutButtons();
        }

        private void LayoutButtons()
        {
            float scale = Control.Height / 42F;
            int step = (int)Math.Round(38 * scale);
            int left = Control.Width - (int)Math.Round(9 * scale) - buttons.Length * step;
            int top = (int)Math.Round(5 * scale);
            for (int i = 0; i < buttons.Length; i++)
            {
                buttons[i].SetBounds(left + i * step, top, step, Control.Height - 2 * top);
            }
        }

        private void PaintLabel(object sender, PaintEventArgs e)
        {
            float scale = e.Graphics.DpiX / 96F;
            e.Graphics.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
            Rectangle group = Rectangle.Union(buttons[0].Bounds, buttons[2].Bounds);
            using (var path = Theme.RoundedF(group, group.Height / 2F))
            using (var brush = new SolidBrush(Theme.Ice)) e.Graphics.FillPath(brush, path);
            using (var line = new Pen(Theme.Blend(Theme.Muted, Theme.Ice, .35F), scale))
            {
                for (int i = 1; i < buttons.Length; i++)
                {
                    int x = buttons[i].Left;
                    e.Graphics.DrawLine(line, x, Height / 2F - 7 * scale, x, Height / 2F + 7 * scale);
                }
            }
            float edge = 19 * scale;
            Theme.Glyph(e.Graphics, "palette", new RectangleF(14 * scale, (Height - edge) / 2, edge, edge), Theme.Muted);
            int left = Theme.MenuTextLeft(Owner, scale);
            var area = new Rectangle(left, 0, Math.Max(0, buttons[0].Left - left), Height);
            TextRenderer.DrawText(e.Graphics, AccessibleName, Theme.Body, area, Theme.Ink,
                TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
        }

        internal void UpdateMode(AppSettings settings)
        {
            ThemeMode mode = settings.FollowSystemTheme ? ThemeMode.Automatic
                : settings.DarkMode ? ThemeMode.Night : ThemeMode.Day;
            Control.BackColor = Theme.Surface;
            for (int i = 0; i < buttons.Length; i++)
            {
                bool active = (ThemeMode)i == mode;
                ModeButton button = buttons[i];
                button.Selected = active;
                button.AccessibleDescription = active ? "已选中" : "";
            }
            Control.Invalidate(true);
        }
    }
}
