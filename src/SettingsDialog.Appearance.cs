using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class SettingsDialog
    {
        private static readonly string[] AccentKeys = { "blue", "green", "purple", "amber", "rose", "slate" };
        private static readonly string[] AccentNames = { "经典蓝", "青绿色", "紫罗兰", "琥珀金", "绯樱粉", "墨韵灰" };
        private int accentIndex;
        private int messageSize;
        private Action refreshAccent;

        private void BuildAppearanceControls(
            AppSettings current,
            ToggleSwitch dark,
            ToggleSwitch follow,
            out TableLayoutPanel accent,
            out TableLayoutPanel appearance)
        {
            accentIndex = Math.Max(0, Array.IndexOf(AccentKeys, Theme.NormalizeAccent(current.Accent)));
            accent = new TableLayoutPanel
            {
                ColumnCount = 3,
                RowCount = 2,
                Height = 104,
                AccessibleName = I18n.T("主题颜色"),
                Margin = new Padding(0, 4, 0, 10),
                BackColor = Theme.Surface
            };
            for (int r = 0; r < 2; r++) accent.RowStyles.Add(new RowStyle(SizeType.Percent, 50));
            var choices = new Button[AccentKeys.Length];
            refreshAccent = delegate
            {
                for (int i = 0; i < choices.Length; i++)
                {
                    var choice = (RoundedButton)choices[i];
                    choice.Text = I18n.T(AccentNames[i]);
                    choice.Swatch = Theme.Hex(Theme.PaletteHex(dark.Checked, AccentKeys[i])[0]);
                    choice.SwatchMarked = i == accentIndex;
                    StyleChoice(choice, i == accentIndex);
                }
            };
            for (int i = 0; i < 3; i++) accent.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F / 3));
            for (int i = 0; i < choices.Length; i++)
            {
                int index = i;
                choices[i] = Theme.Button(I18n.T(AccentNames[i]), delegate
                {
                    accentIndex = index;
                    refreshAccent();
                    if (refreshPresets != null) refreshPresets();
                }, false);
                choices[i].AccessibleName = I18n.T(AccentNames[i]);
                choices[i].Dock = DockStyle.Fill;
                choices[i].Margin = new Padding(3, 5, 3, 5);
                accent.Controls.Add(choices[i], i % 3, i / 3);
            }
            refreshAccent();
            accent.Top = 638;
            body.Controls.Add(accent);

            backgroundMode = current.ChatBackground ?? "orbits";
            backgroundPath = current.BackgroundImage ?? "";
            messageSize = Math.Max(9, Math.Min(18, current.ChatFontSize));
            refreshPattern = delegate { };
            refreshPresets = delegate { };
            appearance = new TableLayoutPanel
            {
                ColumnCount = 1,
                RowCount = 6,
                Height = 548,
                Top = 292,
                AccessibleName = I18n.T("聊天外观"),
                BackColor = Theme.Surface
            };
            appearance.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            foreach (int height in new[] { 134, 218, 34, 48, 56, 58 })
            {
                appearance.RowStyles.Add(new RowStyle(SizeType.Absolute, height));
            }
            Panel preview = new BufferedPreviewPanel
            {
                Dock = DockStyle.Fill,
                Margin = new Padding(0, 0, 0, 16),
                AccessibleName = I18n.T("主题预览")
            };
            previewPanel = preview;
            appearance.Controls.Add(preview, 0, 0);
            preview.Paint += delegate(object sender, PaintEventArgs e)
            {
                Graphics g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                float scale = g.DpiX / 96F;
                string[] hex = Theme.PaletteHex(dark.Checked, AccentKeys[accentIndex]);
                Color blue = Theme.Hex(hex[0]);
                Color surface = Theme.Hex(hex[1]);
                Color ink = Theme.Hex(hex[2]);
                var rect = new RectangleF(1F, 1F, Math.Max(2, preview.Width - 2), Math.Max(2, preview.Height - 2));
                float r = Math.Min(12 * scale, Math.Min(rect.Width, rect.Height) / 2F);
                using (GraphicsPath frame = Theme.RoundedF(rect, r))
                {
                    PaintPreviewBackdrop(g, frame, rect, hex, dark.Checked, backgroundMode, scale);
                    using (var font = Theme.UiFont(messageSize))
                    {
                        Rectangle left;
                        Rectangle right;
                        PreviewBounds(g, preview.ClientSize, font, out left, out right);
                        Rectangle leftDrop = left;
                        leftDrop.Offset(0, Math.Max(1, (int)Math.Round(scale)));
                        Rectangle rightDrop = right;
                        rightDrop.Offset(0, Math.Max(1, (int)Math.Round(scale)));
                        using (var shadow = new SolidBrush(Color.FromArgb(dark.Checked ? 36 : 14, Color.Black)))
                        {
                            using (GraphicsPath p = Theme.Rounded(leftDrop, 10)) g.FillPath(shadow, p);
                            using (GraphicsPath p = Theme.Rounded(rightDrop, 10)) g.FillPath(shadow, p);
                        }
                        using (GraphicsPath path = Theme.Rounded(left, 10))
                        using (var b = new SolidBrush(surface))
                        {
                            g.FillPath(b, path);
                        }
                        Color outFill = Theme.OutgoingFor(blue, surface, Theme.Hex(hex[5]), dark.Checked);
                        using (GraphicsPath path = Theme.Rounded(right, 10))
                        using (var b = new SolidBrush(outFill))
                        {
                            g.FillPath(b, path);
                        }
                        TextFormatFlags flags = TextFormatFlags.HorizontalCenter |
                            TextFormatFlags.VerticalCenter |
                            TextFormatFlags.SingleLine |
                            TextFormatFlags.NoPrefix;
                        TextRenderer.DrawText(g, I18n.T("今天也保持联系"), font, left, ink, flags);
                        TextRenderer.DrawText(g, I18n.T("消息与输入字号预览"), font, right, ink, flags);
                    }
                    Color outlineColor = dark.Checked
                        ? Color.FromArgb(30, Color.White)
                        : Color.FromArgb(24, 20, 32, 48);
                    using (var outline = new Pen(outlineColor, 1F)) g.DrawPath(outline, frame);
                }
            };

            var presets = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                ColumnCount = 2,
                RowCount = 4,
                Margin = new Padding(0, 0, 0, 6),
                BackColor = Theme.Surface
            };
            for (int i = 0; i < 2; i++) presets.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
            for (int i = 0; i < 4; i++) presets.RowStyles.Add(new RowStyle(SizeType.Percent, 25));
            string[] presetNames =
            {
                "晴空 · 经典", "薄荷 · 日间", "暖阳 · 日间", "绯樱 · 日间",
                "深海 · 夜间", "森幽 · 夜间", "暮紫 · 夜间", "石墨 · 夜间"
            };
            string[] presetAccents = { "blue", "green", "amber", "rose", "blue", "green", "purple", "slate" };
            bool[] presetDark = { false, false, false, false, true, true, true, true };
            string[] presetPatterns = { "orbits", "lines", "aurora", "orbits", "orbits", "lines", "aurora", "grid" };
            var presetButtons = new Button[presetNames.Length];
            refreshPresets = delegate
            {
                string activeAccent = AccentKeys[accentIndex];
                for (int j = 0; j < presetButtons.Length; j++)
                {
                    bool matched = !follow.Checked &&
                        dark.Checked == presetDark[j] &&
                        activeAccent == presetAccents[j] &&
                        backgroundMode == presetPatterns[j];
                    StyleChoice(presetButtons[j], matched);
                }
            };
            for (int i = 0; i < presetNames.Length; i++)
            {
                int choice = i;
                Button pick = Theme.Button(I18n.T(presetNames[i]), delegate
                {
                    follow.Checked = false;
                    dark.Checked = presetDark[choice];
                    accentIndex = Math.Max(0, Array.IndexOf(AccentKeys, presetAccents[choice]));
                    SelectBackground(presetPatterns[choice]);
                    refreshAccent();
                    refreshPresets();
                    preview.Invalidate();
                }, false);
                string[] presetHex = Theme.PaletteHex(presetDark[i], presetAccents[i]);
                ((RoundedButton)pick).Swatch = Theme.Hex(presetHex[0]);
                ((RoundedButton)pick).SwatchBase = PaletteWall(presetHex);
                pick.Dock = DockStyle.Fill;
                pick.Margin = new Padding(i % 2 == 0 ? 0 : 6, 0, i % 2 == 0 ? 6 : 0, 12);
                presetButtons[i] = pick;
                presets.Controls.Add(pick, i % 2, i / 2);
            }
            appearance.Controls.Add(presets, 0, 1);

            Label sizeLabel = Theme.Label(I18n.Tf("聊天字号 · {0} pt", messageSize), Theme.Body, Theme.Ink);
            sizeLabel.Dock = DockStyle.Fill;
            sizeLabel.Margin = new Padding(0, 4, 0, 0);
            appearance.Controls.Add(sizeLabel, 0, 2);
            var sizeSlider = new ThemedSlider
            {
                Minimum = 9,
                Maximum = 18,
                Value = messageSize,
                Dock = DockStyle.Fill,
                AccessibleName = I18n.T("聊天字号"),
                BackColor = Theme.Surface
            };
            sizeSlider.ValueChanged += delegate
            {
                messageSize = sizeSlider.Value;
                sizeLabel.Text = I18n.Tf("聊天字号 · {0} pt", messageSize);
                preview.Invalidate();
            };
            appearance.Controls.Add(sizeSlider, 0, 3);

            var patterns = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                ColumnCount = 5,
                RowCount = 1,
                Margin = new Padding(0, 2, 0, 10),
                BackColor = Theme.Surface
            };
            string[] patternNames = { "纯色", "星环", "流线", "网格", "极光" };
            string[] patternKeys = { "none", "orbits", "lines", "grid", "aurora" };
            var patternButtons = new Button[patternKeys.Length];
            refreshPattern = delegate
            {
                for (int j = 0; j < patternKeys.Length; j++)
                {
                    patternButtons[j].Text = (backgroundMode == patternKeys[j] ? "✓ " : "") + I18n.T(patternNames[j]);
                    StyleChoice(patternButtons[j], backgroundMode == patternKeys[j]);
                }
                if (image != null)
                {
                    image.Text = backgroundMode == "image"
                        ? I18n.Tf("背景图片 · {0}", Path.GetFileName(backgroundPath))
                        : I18n.T("选择背景图片…");
                    StyleChoice(image, backgroundMode == "image");
                }
            };
            for (int i = 0; i < patternKeys.Length; i++)
            {
                int choice = i;
                patterns.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F / patternKeys.Length));
                patternButtons[i] = Theme.Button(
                    I18n.T(patternNames[i]), delegate { SelectBackground(patternKeys[choice]); }, false);
                patternButtons[i].Dock = DockStyle.Fill;
                patternButtons[i].Margin = new Padding(i == 0 ? 0 : 6, 0, i == patternKeys.Length - 1 ? 0 : 6, 0);
                patterns.Controls.Add(patternButtons[i], i, 0);
            }
            refreshPattern();
            appearance.Controls.Add(patterns, 0, 4);

            image = Theme.Button(I18n.T(backgroundMode == "image" ? "已选择背景图片 · 更换" : "选择背景图片…"), async delegate
            {
                using (var picker = new OpenFileDialog
                {
                    Title = I18n.T("选择聊天背景（不超过 20 MiB）"),
                    Filter = I18n.IsEnglish ? "Images|*.jpg;*.jpeg;*.png;*.bmp;*.gif" : "图片|*.jpg;*.jpeg;*.png;*.bmp;*.gif",
                    CheckFileExists = true
                })
                {
                    if (picker.ShowDialog(this) == DialogResult.OK)
                    {
                        Activate();
                        string chosen = picker.FileName;
                        await ImportBackgroundAsync(
                            chosen,
                            Task.Run(delegate { using (Bitmap validated = ChatWallpaper.Load(chosen)) { } }));
                    }
                    else
                    {
                        Activate();
                    }
                }
            }, false);
            image.AutoEllipsis = true;
            image.Dock = DockStyle.Fill;
            image.Margin = new Padding(0, 0, 0, 8);
            refreshPattern();
            refreshPresets();
            appearance.Controls.Add(image, 0, 5);
            body.Controls.Add(appearance);

            dark.CheckedChanged += delegate
            {
                refreshAccent();
                refreshPresets();
                preview.Invalidate();
            };
            foreach (Button choice in choices) choice.Click += delegate { preview.Invalidate(); };
        }
    }
}
