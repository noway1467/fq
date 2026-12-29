using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class SettingsDialog
    {
        // 左侧强调色条和填充色共同标示当前分类，方向键可在标签间移动。
        private sealed class SettingsTabButton : Button
        {
            public bool Active;
            public string Icon = "";
            private readonly Tween hover;

            public SettingsTabButton()
            {
                FlatStyle = FlatStyle.Flat;
                FlatAppearance.BorderSize = 0;
                BackColor = Theme.Canvas;
                Font = Theme.Body;
                AccessibleRole = AccessibleRole.PageTab;
                TextAlign = ContentAlignment.MiddleLeft;
                Cursor = Cursors.Hand;
                SetStyle(
                    ControlStyles.UserPaint |
                    ControlStyles.OptimizedDoubleBuffer |
                    ControlStyles.AllPaintingInWmPaint,
                    true);
                hover = new Tween(this, 95, 0);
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

            protected override bool IsInputKey(Keys keyData)
            {
                Keys key = keyData & Keys.KeyCode;
                return key == Keys.Left || key == Keys.Right ||
                    key == Keys.Up || key == Keys.Down ||
                    base.IsInputKey(keyData);
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                Graphics g = e.Graphics;
                g.Clear(BackColor);
                g.SmoothingMode = SmoothingMode.AntiAlias;
                float scale = g.DpiX / 96F;
                var area = new RectangleF(12 * scale, 3 * scale, Width - 24 * scale, Height - 6 * scale);
                float radius = 10 * scale;
                Color hoverBack = Theme.Blend(Theme.Ink, BackColor, Theme.Dark ? .07F : .045F);
                Color fill = Active ? Theme.Sky : Motion.Mix(BackColor, hoverBack, hover.Value);
                if (Active && !Theme.Dark)
                {
                    RectangleF drop = area;
                    drop.Offset(0, scale);
                    using (GraphicsPath shade = Theme.RoundedF(drop, radius))
                    using (var b = new SolidBrush(Color.FromArgb(14, 20, 32, 48)))
                    {
                        g.FillPath(b, shade);
                    }
                }
                if (fill.ToArgb() != BackColor.ToArgb())
                {
                    using (GraphicsPath path = Theme.RoundedF(area, radius))
                    {
                        using (var b = new SolidBrush(fill)) g.FillPath(b, path);
                        if (Active)
                        {
                            Color rimColor = Theme.Dark
                                ? Color.FromArgb(24, Color.White)
                                : Color.FromArgb(14, 20, 32, 48);
                            using (var rim = new Pen(rimColor, 1F)) g.DrawPath(rim, path);
                        }
                    }
                }
                if (Active)
                {
                    float bar = Math.Max(3F, (float)Math.Round(3 * scale));
                    float tall = 16 * scale;
                    var markRect = new RectangleF(
                        area.Left + 2.5F * scale,
                        area.Top + (area.Height - tall) / 2F,
                        bar,
                        tall);
                    using (GraphicsPath mark = Theme.RoundedF(markRect, bar / 2F))
                    using (var b = new SolidBrush(Theme.Blue))
                    {
                        g.FillPath(b, mark);
                    }
                }
                int icon = (int)(18 * scale);
                Color iconColor = Active ? Theme.Blue : Motion.Mix(Theme.Muted, Theme.Ink, hover.Value * .55);
                Color textColor = Active
                    ? Theme.Ink
                    : Motion.Mix(Theme.Blend(Theme.Ink, Theme.Muted, .78F), Theme.Ink, hover.Value);
                Theme.Glyph(g, Icon, new Rectangle((int)(26 * scale), (Height - icon) / 2, icon, icon), iconColor);
                var labelRect = new Rectangle((int)(54 * scale), 0, Width - (int)(66 * scale), Height);
                TextRenderer.DrawText(
                    g,
                    Text,
                    Active ? Theme.Strong : Font,
                    labelRect,
                    textColor,
                    TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
                if (Focused && ShowFocusCues)
                {
                    RectangleF focusRect = RectangleF.Inflate(area, -1.5F * scale, -1.5F * scale);
                    using (var ring = new Pen(Theme.Blend(Theme.Blue, fill, .75F), Math.Max(1.5F, 2 * scale)))
                    using (GraphicsPath focus = Theme.RoundedF(focusRect, Math.Max(2F, radius - 1.5F * scale)))
                    {
                        g.DrawPath(ring, focus);
                    }
                }
            }
        }

        // 双缓冲主题预览画布，拖动字号滑杆或切换配色时不闪烁。
        private sealed class BufferedPreviewPanel : Panel
        {
            public BufferedPreviewPanel()
            {
                DoubleBuffered = true;
                ResizeRedraw = true;
                BackColor = Theme.Surface;
            }
        }

        // 设置分类页：每个小标题下的设置项画在同一张圆角卡片上，与页面底色区分层次，不用分隔线。
        // 卡片按组内首末控件的位置和外边距绘制，组内控件保持原有父子关系（滚动与定位仍由 body 负责）。
        private sealed class SettingsCardPage : FlowLayoutPanel
        {
            internal readonly List<List<Control>> Cards = new List<List<Control>>();

            public SettingsCardPage()
            {
                DoubleBuffered = true;
                ResizeRedraw = true;
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                base.OnPaint(e);
                Graphics g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                float scale = g.DpiX / 96F;
                float radius = 12 * scale;
                foreach (List<Control> card in Cards)
                {
                    if (card.Count == 0) continue;
                    Control first = card[0];
                    Control last = card[card.Count - 1];
                    RectangleF face = RectangleF.FromLTRB(
                        Padding.Left,
                        first.Top - first.Margin.Top,
                        Width - Padding.Right,
                        last.Bottom + last.Margin.Bottom);
                    if (face.Width < radius * 2 || face.Height < radius * 2) continue;
                    if (!Theme.Dark)
                    {
                        RectangleF far = face;
                        far.Offset(0, 2 * scale);
                        far.Inflate(.5F, .5F);
                        using (GraphicsPath shade = Theme.RoundedF(far, radius))
                        using (var b = new SolidBrush(Color.FromArgb(6, 20, 32, 48)))
                        {
                            g.FillPath(b, shade);
                        }
                        RectangleF near = face;
                        near.Offset(0, scale);
                        using (GraphicsPath shade = Theme.RoundedF(near, radius))
                        using (var b = new SolidBrush(Color.FromArgb(11, 20, 32, 48)))
                        {
                            g.FillPath(b, shade);
                        }
                    }
                    using (GraphicsPath path = Theme.RoundedF(face, radius))
                    {
                        using (var b = new SolidBrush(Theme.Surface)) g.FillPath(b, path);
                        Color rimColor = Theme.Dark
                            ? Color.FromArgb(24, Color.White)
                            : Color.FromArgb(14, 20, 32, 48);
                        using (var rim = new Pen(rimColor, 1F)) g.DrawPath(rim, path);
                    }
                }
            }
        }

        private static Color PaletteWall(string[] hex)
        {
            Color w0 = Theme.Hex(hex[6]);
            Color w1 = Theme.Hex(hex[7]);
            Color w2 = Theme.Hex(hex[8]);
            Color w3 = Theme.Hex(hex[9]);
            return Color.FromArgb(
                (w0.R + w1.R + w2.R + w3.R) / 4,
                (w0.G + w1.G + w2.G + w3.G) / 4,
                (w0.B + w1.B + w2.B + w3.B) / 4);
        }

        // 局部绘制预览背景与轻量底纹，不修改全局 Theme，避免污染主窗口或其他已开页面。
        private static void PaintPreviewBackdrop(
            Graphics g,
            GraphicsPath clipPath,
            RectangleF rect,
            string[] hex,
            bool previewDark,
            string pattern,
            float scale)
        {
            Color wall = PaletteWall(hex);
            Color c0 = Theme.Hex(hex[6]);
            Color c1 = Theme.Hex(hex[7]);
            Color c2 = Theme.Hex(hex[8]);
            Color c3 = Theme.Hex(hex[9]);
            Color blue = Theme.Hex(hex[0]);
            GraphicsState state = g.Save();
            try
            {
                g.SetClip(clipPath, CombineMode.Intersect);
                if (pattern == "none")
                {
                    using (var b = new SolidBrush(wall)) g.FillRectangle(b, rect);
                    return;
                }
                if (pattern == "aurora")
                {
                    ChatWallpaper.DrawAurora(g, Rectangle.Ceiling(rect), wall, blue, previewDark);
                    return;
                }
                using (var grad = new LinearGradientBrush(rect, c0, c3, 35F))
                {
                    grad.InterpolationColors = new ColorBlend
                    {
                        Colors = new[] { c0, c1, c2, c3 },
                        Positions = new[] { 0F, .36F, .68F, 1F }
                    };
                    g.FillRectangle(grad, rect);
                }
                Color motif = previewDark
                    ? Color.FromArgb(26, 255, 255, 255)
                    : Color.FromArgb(28, Theme.Blend(Color.Black, blue, .55F));
                if (pattern == "lines")
                {
                    using (var pen = new Pen(motif, Math.Max(1F, 1.2F * scale)))
                    {
                        float gap = 22 * scale;
                        for (int row = 0; row * gap < rect.Height + gap; row++)
                        {
                            var pts = new PointF[16];
                            for (int i = 0; i < pts.Length; i++)
                            {
                                float t = (float)i / (pts.Length - 1);
                                float x = rect.Left + t * rect.Width;
                                float y = rect.Top + row * gap +
                                    (float)Math.Sin(t * Math.PI * 2.5 + row * .8) * 6 * scale;
                                pts[i] = new PointF(x, y);
                            }
                            g.DrawCurve(pen, pts, .5F);
                        }
                    }
                }
                else if (pattern == "grid")
                {
                    float cell = Math.Max(16F, 22 * scale);
                    using (var pen = new Pen(motif, Math.Max(1F, scale)))
                    {
                        for (float x = rect.Left + cell; x < rect.Right; x += cell)
                        {
                            g.DrawLine(pen, x, rect.Top, x, rect.Bottom);
                        }
                        for (float y = rect.Top + cell; y < rect.Bottom; y += cell)
                        {
                            g.DrawLine(pen, rect.Left, y, rect.Right, y);
                        }
                    }
                }
                else if (pattern == "orbits")
                {
                    using (var ring = new Pen(motif, Math.Max(1F, 1.15F * scale)))
                    using (var dot = new SolidBrush(motif))
                    {
                        g.DrawEllipse(ring, rect.Left + 18 * scale, rect.Top - 22 * scale, 74 * scale, 74 * scale);
                        g.DrawEllipse(ring, rect.Right - 96 * scale, rect.Bottom - 56 * scale, 82 * scale, 82 * scale);
                        g.FillEllipse(dot, rect.Left + 74 * scale, rect.Top + 18 * scale, 4 * scale, 4 * scale);
                        g.FillEllipse(dot, rect.Right - 36 * scale, rect.Top + 26 * scale, 4.5F * scale, 4.5F * scale);
                        g.FillEllipse(dot, rect.Left + 26 * scale, rect.Bottom - 22 * scale, 3.5F * scale, 3.5F * scale);
                    }
                }
            }
            finally
            {
                g.Restore(state);
            }
        }

        internal static void PreviewBounds(
            Graphics graphics, Size area, Font font, out Rectangle left, out Rectangle right)
        {
            float scale = graphics.DpiY / 96F;
            Size text = TextRenderer.MeasureText(
                graphics,
                I18n.T("消息与输入字号预览"),
                font,
                Size.Empty,
                TextFormatFlags.SingleLine | TextFormatFlags.NoPrefix);
            int height = Math.Max(text.Height, (int)Math.Ceiling(font.GetHeight(graphics))) +
                (int)Math.Round(6 * scale);
            int gap = Math.Max(0, Math.Min((int)Math.Round(8 * scale), area.Height - height * 2));
            int top = Math.Max(0, (area.Height - height * 2 - gap) / 2);
            int inset = (int)Math.Round(12 * scale);
            int available = Math.Max(1, area.Width - inset * 2);
            int width = Math.Min(available, Math.Max(text.Width + inset, available - (int)Math.Round(64 * scale)));
            left = new Rectangle(inset, top, width, height);
            right = new Rectangle(area.Width - inset - width, top + height + gap, width, height);
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                if (onThemeChanged != null)
                {
                    Theme.Changed -= onThemeChanged;
                    onThemeChanged = null;
                }
                titleFont.Dispose();
            }
            base.Dispose(disposing);
        }

        private void SelectBackground(string pattern)
        {
            backgroundVersion++;
            backgroundMode = pattern;
            image.Enabled = true;
            save.Enabled = true;
            refreshPattern();
            if (refreshPresets != null) refreshPresets();
            if (previewPanel != null) previewPanel.Invalidate();
        }

        private bool CurrentBackground(int version)
        {
            return !IsDisposed && !Disposing && Visible && backgroundVersion == version;
        }

        internal async Task ImportBackgroundAsync(string path, Task validation)
        {
            int version = ++backgroundVersion;
            image.Enabled = false;
            save.Enabled = false;
            image.Text = I18n.T("读取背景图片中…");
            try
            {
                await validation;
                if (CurrentBackground(version))
                {
                    backgroundPath = path;
                    SelectBackground("image");
                }
            }
            catch (Exception error)
            {
                if (CurrentBackground(version))
                {
                    using (var notice = new NoticeDialog(I18n.T("无法使用图片"), I18n.Dynamic(error.Message)))
                        notice.ShowDialog(this);
                }
            }
            finally
            {
                if (CurrentBackground(version))
                {
                    image.Enabled = true;
                    save.Enabled = true;
                    refreshPattern();
                    if (refreshPresets != null) refreshPresets();
                    if (previewPanel != null) previewPanel.Invalidate();
                }
            }
        }

        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);
            Height = Math.Min(Height, Screen.FromControl(this).WorkingArea.Height - 24);
        }

        private void AddSpeedUnit(TextBox field, int initialUnit, Action<int> select)
        {
            var box = (RoundedInput)field.Parent;
            var unit = (RoundedButton)Theme.Button("", null, false);
            unit.AccessibleName = I18n.T("下载限速单位");
            unit.Glyph = "chevron-down";
            unit.ShowLabel = true;
            unit.Font = Theme.Body;
            unit.PlainHover = true;
            unit.Radius = 0;
            unit.Anchor = AnchorStyles.Right | AnchorStyles.Top | AnchorStyles.Bottom;
            int unitWidth = TextRenderer.MeasureText("MB/s", unit.Font, Size.Empty,
                TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix).Width + 52;
            unit.SetBounds(box.Width - unitWidth - 8, 7, unitWidth, box.Height - 14);
            box.Padding = new Padding(box.Padding.Left, box.Padding.Top, unitWidth + 18, box.Padding.Bottom);
            box.Controls.Add(unit);
            box.Paint += delegate(object sender, PaintEventArgs e)
            {
                int inset = RoundedInputBase.HaloWidth(e.Graphics.DpiX / 96F) + 1;
                using (var pen = new Pen(Theme.Line))
                    e.Graphics.DrawLine(pen, unit.Left - 1, inset, unit.Left - 1, box.Height - inset - 1);
            };
            box.Enter += delegate { body.ScrollControlIntoView(box); };
            var menu = Theme.Menu(116);
            var kb = new ToolStripMenuItem("KB/s");
            var mb = new ToolStripMenuItem("MB/s");
            menu.Items.AddRange(new ToolStripItem[] { kb, mb });
            Action<int> choose = factor =>
            {
                select(factor);
                kb.Checked = factor == 1;
                mb.Checked = factor == 1024;
                unit.Text = kb.Checked ? kb.Text : mb.Text;
            };
            kb.Click += delegate { choose(1); };
            mb.Click += delegate { choose(1024); };
            choose(initialUnit);
            unit.Click += delegate { menu.Show(unit, new Point(unit.Width, unit.Height), ToolStripDropDownDirection.BelowLeft); };
            Action recolor = delegate
            {
                unit.BackColor = FieldColor;
                unit.ForeColor = Theme.Ink;
                unit.HoverFore = Theme.Blue;
            };
            recolor();
            Theme.Changed += recolor;
            unit.Disposed += delegate
            {
                Theme.Changed -= recolor;
                menu.Dispose();
            };
        }

        private TableLayoutPanel BuildLanguageSelector(
            string currentLanguage, Action<string> onChanged, out Action refresh)
        {
            string selected = AppSettings.NormalizeLanguage(currentLanguage);
            var row = new TableLayoutPanel
            {
                ColumnCount = 2,
                RowCount = 1,
                Height = 44,
                AccessibleName = I18n.T("界面语言"),
                BackColor = Theme.Surface
            };
            row.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            row.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
            row.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
            string[] codes = { I18n.Zh, I18n.En };
            string[] labels = { "简体中文", "English" };
            var choices = new Button[2];
            Action update = delegate
            {
                for (int i = 0; i < choices.Length; i++)
                {
                    bool active = selected == codes[i];
                    choices[i].Text = (active ? "✓ " : "") + labels[i];
                    choices[i].AccessibleDescription = active ? I18n.T("已选中") : "";
                    StyleChoice(choices[i], active);
                }
            };
            for (int i = 0; i < choices.Length; i++)
            {
                string code = codes[i];
                choices[i] = Theme.Button(labels[i], delegate
                {
                    selected = code;
                    onChanged(code);
                    update();
                }, false);
                choices[i].AccessibleName = labels[i];
                choices[i].Dock = DockStyle.Fill;
                choices[i].Margin = new Padding(i == 0 ? 0 : 6, 0, i == 0 ? 6 : 0, 0);
                row.Controls.Add(choices[i], i, 0);
            }
            refresh = update;
            update();
            return row;
        }

        private TextBox Input(string title, string value, int y, int max)
        {
            Label unused;
            return Input(title, value, y, max, out unused);
        }

        private TextBox Input(string title, string value, int y, int max, out Label label)
        {
            label = Theme.Label(title, Theme.Body, Theme.Ink);
            label.SetBounds(26, y, 458, 24);
            body.Controls.Add(label);
            // 高度含上下各 3 像素的聚焦光晕，正文与右侧单位共用同一底色。
            var input = new RoundedInput { Outlined = true };
            input.SetBounds(26, y + 28, 458, 46);
            input.Input.BackColor = FieldColor;
            input.Input.Text = value;
            input.Input.MaxLength = max;
            input.Input.AccessibleName = title;
            outlinedInputs.Add(input);
            body.Controls.Add(input);
            return input.Input;
        }

        private static Color FieldColor
        {
            get { return Theme.Dark ? Theme.Canvas : Theme.Surface; }
        }

        private void ExportDiagnostics(Diagnostics journal)
        {
            string title = I18n.T("导出诊断记录");
            try
            {
                using (var picker = new SaveFileDialog
                {
                    Title = title,
                    Filter = I18n.T("文本文件 (*.txt)|*.txt"),
                    FileName = "FeiQ-diagnostics-" + DateTime.Now.ToString("yyyyMMdd-HHmmss") + ".txt",
                    DefaultExt = "txt",
                    RestoreDirectory = true,
                    OverwritePrompt = false
                })
                {
                    picker.FileOk += delegate(object sender, System.ComponentModel.CancelEventArgs e)
                    {
                        if (!System.IO.File.Exists(picker.FileName)) return;
                        e.Cancel = true;
                        using (var notice = new NoticeDialog(title, I18n.T("文件已存在，请换个文件名。")))
                            notice.ShowDialog(this);
                    };
                    if (picker.ShowDialog(this) != DialogResult.OK) return;
                    string result = journal.Export(picker.FileName)
                        ? I18n.T("诊断记录已导出")
                        : I18n.T("暂无记录。请开启诊断并保存，再刷新联系人。");
                    using (var notice = new NoticeDialog(title, result)) notice.ShowDialog(this);
                }
            }
            catch (Exception error)
            {
                using (var notice = new NoticeDialog(I18n.T("诊断导出失败"), I18n.Dynamic(error.Message)))
                    notice.ShowDialog(this);
            }
        }

        private TableLayoutPanel StorageActions(params Button[] buttons)
        {
            var grid = new BufferedLayoutTable
            {
                Height = 90,
                BackColor = Theme.Surface, AccessibleName = I18n.T("存储管理操作")
            };
            string[] glyphs = { "trash", "filter", "list", "transfer" };
            for (int i = 0; i < buttons.Length; i++)
            {
                var button = (RoundedButton)buttons[i];
                button.Glyph = glyphs[i];
                button.ShowLabel = true;
                StyleAction(button);
                button.Dock = DockStyle.Fill;
                grid.Controls.Add(button);
            }
            LayoutStorageActions(grid, 458, 1F);
            return grid;
        }

        private static void LayoutStorageActions(TableLayoutPanel grid, int availableWidth, float scale)
        {
            if (grid == null || grid.Controls.Count == 0) return;
            int maxButton = 0;
            int iconReserve = (int)Math.Ceiling(38 * scale);
            foreach (Control item in grid.Controls)
            {
                int text = TextRenderer.MeasureText(
                    item.Text, item.Font, Size.Empty, TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix).Width;
                if (text + iconReserve > maxButton) maxButton = text + iconReserve;
            }
            int gap = Math.Max(8, (int)Math.Round(10 * scale));
            int cols = availableWidth >= maxButton * 2 + gap ? 2 : 1;
            int rows = (grid.Controls.Count + cols - 1) / cols;
            int rowHeight = (int)Math.Round(40 * scale);
            int targetHeight = rowHeight * rows + gap * Math.Max(0, rows - 1);
            if (grid.ColumnCount == cols && grid.RowCount == rows && grid.Height == targetHeight) return;

            grid.SuspendLayout();
            grid.ColumnCount = cols;
            grid.RowCount = rows;
            grid.ColumnStyles.Clear();
            grid.RowStyles.Clear();
            for (int c = 0; c < cols; c++) grid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F / cols));
            for (int r = 0; r < rows; r++)
            {
                grid.RowStyles.Add(new RowStyle(SizeType.Absolute, rowHeight + (r > 0 ? gap : 0)));
            }
            int half = gap / 2;
            int otherHalf = gap - half;
            for (int i = 0; i < grid.Controls.Count; i++)
            {
                Control item = grid.Controls[i];
                int col = i % cols;
                int row = i / cols;
                grid.SetCellPosition(item, new TableLayoutPanelCellPosition(col, row));
                item.Margin = new Padding(
                    cols == 2 && col == 1 ? otherHalf : 0,
                    row > 0 ? gap : 0,
                    cols == 2 && col == 0 ? half : 0,
                    0);
            }
            grid.Height = targetHeight;
            grid.ResumeLayout(true);
        }

        private void StyleAction(Button button)
        {
            DialogLayout.StyleSecondary(button);
            ((RoundedButton)button).Raised = true;
            actionButtons.Add((RoundedButton)button);
        }

        private static void StyleChoice(Button button, bool selected)
        {
            RoundedButton rounded = button as RoundedButton;
            if (rounded == null) return;
            Color back = selected ? Theme.Sky : Theme.Ice;
            Color fore = selected ? Theme.OnPrimaryContainer : Theme.Ink;
            Color border = selected ? Theme.Blue : Theme.OutlineVariant;
            if (rounded.BackColor == back && rounded.ForeColor == fore && rounded.Border == border && rounded.Radius == 8)
            {
                return;
            }
            rounded.BackColor = back;
            rounded.ForeColor = fore;
            rounded.Border = border;
            rounded.Radius = 8;
            rounded.Invalidate();
        }
    }
}
