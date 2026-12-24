using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Windows.Forms;

namespace FeiqLight
{
    internal enum ThemeMode { Automatic, Day, Night }

    internal sealed class ThemeModeMenu : ToolStripControlHost
    {
        private readonly ModeButton[] buttons = new ModeButton[3];

        private sealed class ModeButton : Button
        {
            private readonly ThemeMode mode;
            internal bool Selected;

            internal ModeButton(ThemeMode mode)
            {
                this.mode = mode;
                SetStyle(ControlStyles.SupportsTransparentBackColor | ControlStyles.OptimizedDoubleBuffer, true);
                BackColor = Color.Transparent;
                FlatStyle = FlatStyle.Flat;
                // 透明按钮独立重绘时要先还原菜单底色，避免悬停和切换主题留下残影。
                SetStyle(ControlStyles.Opaque, false);
                Cursor = Cursors.Hand;
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                Graphics g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                float scale = Height / 32F;
                bool hover = ClientRectangle.Contains(PointToClient(Cursor.Position)) || (Focused && ShowFocusCues);
                g.TranslateTransform(Width / 2F, Height / 2F);
                g.ScaleTransform(scale, scale);
                if (Selected || hover) DrawFace(g, Width / scale);
                if (mode == ThemeMode.Automatic)
                {
                    Theme.Glyph(g, "theme-auto", new RectangleF(-10.5F, -10.5F, 21, 21), Theme.Ink);
                }
                else if (mode == ThemeMode.Day) DrawSun(g);
                else DrawMoon(g);
            }

            private void DrawFace(Graphics g, float width)
            {
                var face = new RectangleF(3 - width / 2, -13, width - 6, 26);
                Color color = Selected ? Theme.Hex(Theme.Dark ? "#364B86" : "#DCEEFF") : Theme.Hover;
                using (var path = Theme.RoundedF(face, 13))
                using (var brush = new SolidBrush(color)) g.FillPath(brush, path);
            }

            private static void DrawSun(Graphics g)
            {
                Color top = Theme.Dark ? Theme.Muted : Theme.Hex("#FFD966");
                Color bottom = Theme.Dark ? Theme.Muted : Theme.Hex("#FF973B");
                using (var light = new LinearGradientBrush(new Point(0, -10), new Point(0, 10), top, bottom))
                using (var ray = new Pen(light, 1.4F) { StartCap = LineCap.Round, EndCap = LineCap.Round })
                {
                    for (int i = 0; i < 8; i++)
                    {
                        double angle = i * Math.PI / 4;
                        float x = (float)Math.Cos(angle);
                        float y = (float)Math.Sin(angle);
                        g.DrawLine(ray, x * 6.2F, y * 6.2F, x * 8.1F, y * 8.1F);
                    }
                    g.FillEllipse(light, -4.3F, -4.3F, 8.6F, 8.6F);
                }
            }

            private static void DrawMoon(Graphics g)
            {
                Color top = Theme.Hex(Theme.Dark ? "#E1FFFF" : "#737CBD");
                Color bottom = Theme.Hex(Theme.Dark ? "#9486FF" : "#22284F");
                using (var moon = new GraphicsPath())
                using (var fill = new LinearGradientBrush(new Point(-4, -8), new Point(3, 8), top, bottom))
                {
                    moon.AddBezier(-2, -7.5F, -10, -5.2F, -9, 6.5F, -.7F, 7.4F);
                    moon.AddBezier(-.7F, 7.4F, 3.3F, 7.9F, 6.6F, 5.3F, 7.6F, 2.2F);
                    moon.AddBezier(7.6F, 2.2F, 7.9F, 1.4F, 7.5F, 1.1F, 6.7F, 1.4F);
                    moon.AddBezier(6.7F, 1.4F, 1.1F, 3.4F, -3.7F, -1.4F, -1.5F, -6.6F);
                    moon.AddBezier(-1.5F, -6.6F, -1.2F, -7.3F, -1.4F, -7.7F, -2, -7.5F);
                    g.FillPath(fill, moon);
                }
            }
        }

        internal ThemeModeMenu(ToolTip tips, Action<ThemeMode> select) : base(new Panel())
        {
            Name = "theme-modes";
            Tag = Name;
            AccessibleName = I18n.T("主题模式");
            AutoSize = false;
            Control.BackColor = Theme.Surface;
            Control.AccessibleName = AccessibleName;
            string[] names = { I18n.T("自动（跟随系统）"), I18n.T("日间"), I18n.T("夜间") };
            for (int i = 0; i < names.Length; i++)
            {
                ThemeMode mode = (ThemeMode)i;
                var button = new ModeButton(mode) { AccessibleName = names[i] };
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
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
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
                button.AccessibleDescription = active ? I18n.T("已选中") : "";
            }
            Control.Invalidate(true);
        }
    }
}
