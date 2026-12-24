using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal static class DialogLayout
    {
        private static readonly Font ProseFont = Theme.UiFont(9.5F);
        private static readonly Font EmphasisFont = Theme.UiFont(9.5F, FontStyle.Bold);
        private static readonly Font MonoFont = new Font("Consolas", 9F);

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        private struct PARAFORMAT2
        {
            public int cbSize;
            public uint dwMask;
            public ushort wNumbering;
            public ushort wReserved;
            public int dxStartIndent;
            public int dxRightIndent;
            public int dxOffset;
            public ushort wAlignment;
            public short cTabCount;
            [MarshalAs(UnmanagedType.ByValArray, SizeConst = 32)]
            public int[] rgxTabs;
            public int dySpaceBefore;
            public int dySpaceAfter;
            public int dyLineSpacing;
            public short sStyle;
            public byte bLineSpacingRule;
            public byte bOutlineLevel;
            public ushort wShadingWeight;
            public ushort wShadingStyle;
            public ushort wNumberingStart;
            public ushort wNumberingStyle;
            public ushort wNumberingTab;
            public ushort wBorderSpace;
            public ushort wBorderWidth;
            public ushort wBorders;
        }

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        private static extern IntPtr SendMessage(IntPtr handle, int msg, IntPtr w, ref PARAFORMAT2 pf);

        // 只读详情框：保留原生拖选、Ctrl+C/Ctrl+A 与滚轮，隐藏闪烁插入符；支持 MD3 行距与重点文本修饰。
        private sealed class ReadOnlyDetailsBox : RichTextBox
        {
            [DllImport("user32.dll")]
            private static extern bool HideCaret(IntPtr handle);

            private readonly bool formatted;

            internal ReadOnlyDetailsBox(bool formatted)
            {
                this.formatted = formatted;
                ReadOnly = true;
                BorderStyle = BorderStyle.None;
                DetectUrls = false;
                TabStop = false;
                Cursor = Cursors.IBeam;
                Theme.Changed += RefreshTypography;
            }

            private void SuppressCaret()
            {
                if (IsHandleCreated) HideCaret(Handle);
            }

            protected override void OnHandleCreated(EventArgs e)
            {
                base.OnHandleCreated(e);
                if (formatted) ApplyTypography();
                SuppressCaret();
            }

            protected override void OnGotFocus(EventArgs e)
            {
                base.OnGotFocus(e);
                SuppressCaret();
            }

            protected override void OnMouseDown(MouseEventArgs e)
            {
                base.OnMouseDown(e);
                SuppressCaret();
            }

            protected override void OnMouseUp(MouseEventArgs e)
            {
                base.OnMouseUp(e);
                SuppressCaret();
            }

            protected override void OnSelectionChanged(EventArgs e)
            {
                base.OnSelectionChanged(e);
                SuppressCaret();
            }

            protected override void WndProc(ref Message m)
            {
                base.WndProc(ref m);
                if (m.Msg == 0x0007 || m.Msg == 0x0201 || m.Msg == 0x0202) SuppressCaret();
            }

            private void RefreshTypography()
            {
                if (formatted && IsHandleCreated) ApplyTypography();
            }

            protected override void Dispose(bool disposing)
            {
                if (disposing) Theme.Changed -= RefreshTypography;
                base.Dispose(disposing);
            }

            private void ApplyTypography()
            {
                string raw = Text;
                if (String.IsNullOrEmpty(raw)) return;
                int selectionStart = SelectionStart;
                int selectionLength = SelectionLength;
                // RichEdit 内部按单个换行符计算字符索引，先规整 \r\n 避免高亮与分段偏移错位。
                string normalized = raw.Replace("\r\n", "\n").Replace('\r', '\n');
                var pf = new PARAFORMAT2();
                pf.cbSize = Marshal.SizeOf(typeof(PARAFORMAT2));
                pf.dwMask = 0x00000100; // PFM_LINESPACING
                pf.bLineSpacingRule = 5;
                pf.dyLineSpacing = 27; // 1.35x 行距
                SelectAll();
                SelectionFont = ProseFont;
                SelectionColor = Theme.Ink;
                SendMessage(Handle, 0x0447, IntPtr.Zero, ref pf);

                // 修饰次要解释性分句与路径/IP/快捷键，突出重点而不更改实际 Text 内容。
                Color secondary = Theme.Blend(Theme.Ink, Theme.Muted, .60F);
                int semi = -1;
                int comma = -1;
                int quoted = 0;
                for (int i = 0; i < normalized.Length; i++)
                {
                    char c = normalized[i];
                    if (c == '「' || c == '『') quoted++;
                    else if (c == '」' || c == '』') quoted = Math.Max(0, quoted - 1);
                    else if (quoted == 0)
                    {
                        if (c == '；' && semi < 0) semi = i;
                        if (c == '，' && comma < 0) comma = i;
                    }
                }
                int breakIdx = normalized.IndexOf('\n');
                if (semi > 0 && semi + 1 < normalized.Length && (breakIdx < 0 || semi < breakIdx))
                {
                    Select(semi, normalized.Length - semi);
                    SelectionColor = secondary;
                }
                else
                {
                    if (comma > 0 && normalized.Length - comma > 10 && breakIdx < 0)
                    {
                        Select(comma, normalized.Length - comma);
                        SelectionColor = secondary;
                    }
                    else if (breakIdx > 0 && breakIdx + 1 < normalized.Length)
                    {
                        string firstLine = normalized.Substring(0, breakIdx).Trim();
                        bool firstIsPath = firstLine.Contains("\\") ||
                            firstLine.Contains(":/") ||
                            Regex.IsMatch(firstLine, @"^\d+\.\d+\.\d+\.\d+");
                        if (firstIsPath)
                        {
                            Select(0, breakIdx);
                            SelectionColor = Theme.OnPrimaryContainer;
                        }
                        Select(breakIdx + 1, normalized.Length - breakIdx - 1);
                        SelectionColor = firstIsPath ? Theme.Ink : secondary;
                    }
                }
                const string highlightPattern =
                    @"(Ctrl\+Alt\+F12|(?:\d{1,3}\.){3}\d{1,3}(?::\d+)?|[「『][^」』]{1,32}[」』])";
                foreach (Match m in Regex.Matches(normalized, highlightPattern))
                {
                    Select(m.Index, m.Length);
                    SelectionFont = m.Value.StartsWith("「") || m.Value.StartsWith("『") ? EmphasisFont : MonoFont;
                    SelectionColor = Theme.OnPrimaryContainer;
                }
                const string emphasisPattern = @"(?<=^|[，；\n\s])(?:这台电脑|本机|不可恢复|无法撤销)";
                foreach (Match m in Regex.Matches(normalized, emphasisPattern))
                {
                    Select(m.Index, m.Length);
                    SelectionFont = EmphasisFont;
                    SelectionColor = Theme.Ink;
                }
                const string codePattern =
                    @"(?m)^[ \t]*(?:\d{4,}|\d{2,}(?:[ \t-]+\d{2,})+|[A-Fa-f0-9]{4}(?:[ \t-]+[A-Fa-f0-9]{4}){3})[ \t]*$";
                foreach (Match m in Regex.Matches(normalized, codePattern))
                {
                    Select(m.Index, m.Length);
                    SelectionFont = MonoFont;
                    SelectionColor = Theme.OnPrimaryContainer;
                }
                Select(selectionStart, selectionLength);
            }
        }

        internal static Panel Body(ModernWindow window)
        {
            var body = new Panel { Dock = DockStyle.Fill, Padding = new Padding(24, 4, 24, 14) };
            window.Surface.Controls.Add(body);
            return body;
        }

        internal static void StyleSecondary(Button button)
        {
            RoundedButton rounded = button as RoundedButton;
            button.BackColor = Theme.Surface;
            button.ForeColor = Theme.Ink;
            if (rounded != null)
            {
                rounded.Border = Theme.OutlineVariant;
                rounded.Radius = 8;
            }
        }

        internal static void Actions(ModernWindow window, Button primary, Button secondary = null)
        {
            var footer = new Panel
            {
                Dock = DockStyle.Bottom,
                Height = 62,
                Padding = new Padding(24, 12, 24, 12),
                BackColor = Theme.SurfaceContainerLow
            };
            footer.Paint += delegate(object sender, PaintEventArgs e)
            {
                using (var line = new Pen(Theme.OutlineVariant)) e.Graphics.DrawLine(line, 0, 0, footer.Width, 0);
            };
            var row = new FlowLayoutPanel
            {
                Dock = DockStyle.Fill,
                FlowDirection = FlowDirection.RightToLeft,
                WrapContents = false,
                Margin = Padding.Empty,
                BackColor = Theme.SurfaceContainerLow
            };
            RoundedButton primaryRounded = primary as RoundedButton;
            if (primaryRounded != null) primaryRounded.Radius = 8;
            if (secondary != null) StyleSecondary(secondary);
            foreach (Button button in new[] { primary, secondary }.Where(b => b != null))
            {
                int width = Math.Max(88, TextRenderer.MeasureText(button.Text, button.Font).Width + 36);
                button.Size = new Size(width, 36);
                button.Margin = new Padding(10, 0, 0, 0);
                row.Controls.Add(button);
            }
            footer.Controls.Add(row);
            window.Surface.Controls.Add(footer);
            window.AcceptButton = primary;
            window.CancelButton = secondary ?? primary;
        }

        internal static int MeasureBodyHeight(string text, int width, bool prose = false)
        {
            Font font = prose ? ProseFont : Theme.Body;
            int raw = TextRenderer.MeasureText(
                text ?? "",
                font,
                new Size(Math.Max(120, width), Int32.MaxValue),
                TextFormatFlags.WordBreak | TextFormatFlags.TextBoxControl | TextFormatFlags.NoPrefix).Height;
            return prose ? (int)Math.Ceiling(raw * 1.44) + 12 : raw;
        }

        internal static Control ReadOnlyText(
            string text, string accessible, bool framed, Action<int> onContentHeight = null)
        {
            Color surface = framed ? Theme.Ice : Theme.Surface;
            var details = new ReadOnlyDetailsBox(!framed)
            {
                Dock = DockStyle.Fill,
                Text = text ?? "",
                Font = framed ? Theme.Body : ProseFont,
                BackColor = surface,
                ForeColor = Theme.Ink,
                ScrollBars = framed ? RichTextBoxScrollBars.Vertical : RichTextBoxScrollBars.None,
                AccessibleName = accessible
            };
            Theme.AttachEditMenu(details);
            Theme.ThemeScrollbars(details);
            if (!framed)
            {
                var wrap = new Panel
                {
                    Dock = DockStyle.Fill,
                    BackColor = Theme.Surface,
                    Padding = new Padding(0, 2, 0, 2)
                };
                if (onContentHeight != null)
                {
                    bool pending = false;
                    int height = 0;
                    details.ContentsResized += delegate(object sender, ContentsResizedEventArgs e)
                    {
                        if (e.NewRectangle.Height <= 0 || !wrap.IsHandleCreated || details.RecreatingHandle) return;
                        height = e.NewRectangle.Height + wrap.Padding.Vertical;
                        if (pending) return;
                        // 消息可能来自 RichEdit 创建过程。切换滚动条会重建句柄，等原生控件创建结束后再合并处理。
                        pending = true;
                        wrap.BeginInvoke((MethodInvoker)delegate
                        {
                            try
                            {
                                if (!wrap.IsDisposed && !details.IsDisposed) onContentHeight(height);
                            }
                            finally { pending = false; }
                        });
                    };
                }
                wrap.Controls.Add(details);
                return wrap;
            }
            var card = new RoundedPanel
            {
                Dock = DockStyle.Fill,
                Fill = Theme.Ice,
                Border = Color.Empty,
                Radius = 8,
                Padding = new Padding(14, 12, 10, 12)
            };
            card.Controls.Add(details);
            return card;
        }

        internal static void FitTextHeight(Form form, Control wrap, int neededHeight, int maxHeight)
        {
            if (form.IsDisposed || wrap.IsDisposed || !wrap.IsHandleCreated) return;
            float scale;
            using (Graphics g = form.CreateGraphics()) scale = Math.Max(1F, g.DpiY / 96F);
            int limit = Math.Max(
                1,
                Math.Min(
                    Screen.FromControl(form).WorkingArea.Height - (int)Math.Round(64 * scale),
                    (int)Math.Round(maxHeight * scale)));
            int delta = neededHeight + 6 - wrap.Height;
            int target = Math.Min(limit, form.ClientSize.Height + Math.Max(0, delta));
            if ((delta > 2 || form.ClientSize.Height > limit) && target != form.ClientSize.Height)
            {
                form.ClientSize = new Size(form.ClientSize.Width, target);
            }
            RichTextBox details = wrap.Controls.OfType<RichTextBox>().FirstOrDefault();
            if (details != null)
            {
                RichTextBoxScrollBars scrollBars = neededHeight > wrap.ClientSize.Height
                    ? RichTextBoxScrollBars.Vertical
                    : RichTextBoxScrollBars.None;
                if (details.ScrollBars != scrollBars) details.ScrollBars = scrollBars;
            }
        }

        internal static RoundedPanel OptionCard(ToggleSwitch toggle)
        {
            toggle.Dock = DockStyle.Fill;
            toggle.BackColor = Theme.Ice;
            var card = new RoundedPanel
            {
                Dock = DockStyle.Bottom,
                Height = 46,
                Fill = Theme.Ice,
                Border = Color.Empty,
                Radius = 8,
                Padding = new Padding(14, 2, 12, 2),
                Margin = new Padding(0, 8, 0, 0)
            };
            card.Controls.Add(toggle);
            return card;
        }
    }

    internal sealed partial class ConfirmDialog : ModernWindow
    {
        private readonly ToggleSwitch option;
        internal bool OptionChecked { get { return option != null && option.Checked; } }

        internal ConfirmDialog(string title, string text, string confirm, bool danger, string optionText = null)
        {
            int rawMeasured = DialogLayout.MeasureBodyHeight(text, 404, false);
            bool framed = rawMeasured > 140 || (text ?? "").Length > 240;
            title = I18n.Dynamic(title);
            text = I18n.Dynamic(text);
            confirm = I18n.T(confirm);
            if (optionText != null) optionText = I18n.T(optionText);
            int width = framed ? 512 : 452;
            int measured = DialogLayout.MeasureBodyHeight(text, width - 48, !framed);
            int contentHeight = Math.Max(34, Math.Min(240, measured + (framed ? 26 : 4)));
            int optionHeight = optionText == null ? 0 : 56;
            Text = title;
            ResizeWindow = false;
            MinimumSize = new Size(340, 150);
            ClientSize = new Size(width, Math.Max(154, Math.Min(476, 128 + contentHeight + optionHeight)));
            StartPosition = FormStartPosition.CenterParent;
            Panel body = DialogLayout.Body(this);
            Control content = null;
            content = DialogLayout.ReadOnlyText(
                text, I18n.T("确认详情"), framed, h => DialogLayout.FitTextHeight(this, content, h, 490));
            body.Controls.Add(content);
            if (optionText != null)
            {
                var gap = new Panel { Dock = DockStyle.Bottom, Height = 10, BackColor = Theme.Surface };
                option = new ToggleSwitch { Text = optionText, AccessibleName = optionText };
                RoundedPanel optionCard = DialogLayout.OptionCard(option);
                body.Controls.Add(gap);
                body.Controls.Add(optionCard);
            }
            AddActions(confirm, danger);
        }

        internal DialogResult ShowOnOwnerScreen(Form owner)
        {
            StartPosition = FormStartPosition.Manual;
            // 长路径换行会在 RichEdit 创建后异步调整高度，需按最终尺寸重新定位。
            EventHandler center = delegate
            {
                Rectangle area = Screen.FromControl(owner).WorkingArea;
                Location = new Point(area.Left + (area.Width - Width) / 2, area.Top + (area.Height - Height) / 2);
            };
            Load += center;
            SizeChanged += center;
            return ShowDialog(owner);
        }

        private void AddActions(string confirm, bool danger)
        {
            Button cancel = Theme.Button(I18n.T("取消"), delegate { DialogResult = DialogResult.Cancel; }, false);
            Button done = Theme.Button(I18n.T(confirm), delegate { DialogResult = DialogResult.OK; }, true);
            if (danger) done.BackColor = Theme.Danger;
            DialogLayout.Actions(this, done, cancel);
            Shown += delegate { cancel.Focus(); };
        }
    }

    public sealed class AboutDialog : ModernWindow
    {
        public const string RepositoryUrl = "https://github.com/noway1467/fq";
        private readonly Bitmap logo = Theme.AppLogo(160);
        private readonly Font titleFont = Theme.UiFont(16F, FontStyle.Bold);

        public AboutDialog()
        {
            Text = I18n.T("关于飞Q");
            ResizeWindow = false;
            ClientSize = new Size(432, 418);
            MinimumSize = new Size(380, 340);
            StartPosition = FormStartPosition.CenterParent;
            var body = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                ColumnCount = 1,
                RowCount = 5,
                Padding = new Padding(22, 8, 22, 12)
            };
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            foreach (int height in new[] { 78, 28, 72, 44, 68 })
            {
                body.RowStyles.Add(new RowStyle(SizeType.Absolute, height));
            }
            var brand = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                ColumnCount = 2,
                RowCount = 2,
                Margin = Padding.Empty
            };
            brand.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 76));
            brand.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            brand.RowStyles.Add(new RowStyle(SizeType.Percent, 56));
            brand.RowStyles.Add(new RowStyle(SizeType.Percent, 44));
            var icon = new Panel
            {
                Dock = DockStyle.Fill,
                Margin = new Padding(0, 4, 14, 8),
                AccessibleName = I18n.T("飞Q图标")
            };
            icon.Paint += delegate(object sender, PaintEventArgs e)
            {
                e.Graphics.InterpolationMode = InterpolationMode.HighQualityBicubic;
                e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                int size = Math.Min(icon.Width, icon.Height);
                e.Graphics.DrawImage(logo, new Rectangle(0, 0, size, size));
            };
            brand.Controls.Add(icon, 0, 0);
            brand.SetRowSpan(icon, 2);
            Label title = Theme.Label(I18n.T("飞Q"), titleFont, Theme.Ink);
            title.Dock = DockStyle.Fill;
            brand.Controls.Add(title, 1, 0);
            string versionText = "Windows  " + typeof(AboutDialog).Assembly.GetName().Version.ToString(3);
            Label version = Theme.Label(versionText, Theme.Small, Theme.Muted);
            version.Dock = DockStyle.Fill;
            brand.Controls.Add(version, 1, 1);
            body.Controls.Add(brand, 0, 0);
            Label intro = Theme.Label(I18n.T("局域网聊天与文件传输"), Theme.Body, Theme.Muted);
            intro.Dock = DockStyle.Fill;
            intro.Margin = Padding.Empty;
            body.Controls.Add(intro, 0, 1);
            var card = new RoundedPanel
            {
                Dock = DockStyle.Fill,
                Fill = Theme.Ice,
                Border = Color.Empty,
                Radius = 8,
                Padding = new Padding(14, 8, 14, 8),
                Margin = new Padding(0, 4, 0, 8)
            };
            var sourceIcon = new Panel { Dock = DockStyle.Left, Width = 36, BackColor = Theme.Ice };
            sourceIcon.Paint += delegate(object sender, PaintEventArgs e)
            {
                Theme.Glyph(e.Graphics, "code", new Rectangle(0, (sourceIcon.Height - 24) / 2, 24, 24), Theme.Blue);
            };
            var repository = new LinkLabel
            {
                Dock = DockStyle.Fill,
                Text = I18n.T("GitHub 仓库\ngithub.com/noway1467/fq"),
                Font = Theme.Body,
                BackColor = Theme.Ice,
                LinkColor = Theme.OnPrimaryContainer,
                ActiveLinkColor = Theme.Blue,
                VisitedLinkColor = Theme.OnPrimaryContainer,
                TextAlign = ContentAlignment.MiddleLeft,
                LinkBehavior = LinkBehavior.HoverUnderline,
                AccessibleName = I18n.T("GitHub 仓库：github.com/noway1467/fq")
            };
            repository.Links.Add(0, repository.Text.Length, RepositoryUrl);
            repository.LinkClicked += delegate { MessageLinks.Open(repository, RepositoryUrl); };
            card.Controls.Add(repository);
            card.Controls.Add(sourceIcon);
            body.Controls.Add(card, 0, 2);
            Button update = Theme.Button(I18n.T("检查更新"), null, false);
            update.Dock = DockStyle.Fill;
            update.Margin = new Padding(0, 0, 0, 6);
            update.Click += async delegate { await UpdatePrompt.Check(this, update); };
            body.Controls.Add(update, 0, 3);
            Label note = Theme.Label(
                I18n.T("新版设备默认 TLS 加密 · 首次核对配对码\n") +
                I18n.T("内置表情与头像：Twemoji · CC BY 4.0\n") +
                I18n.T("© Twitter, Inc. 及贡献者；许可随程序内置。"),
                Theme.Small,
                Theme.Muted);
            note.Dock = DockStyle.Fill;
            note.Margin = Padding.Empty;
            body.Controls.Add(note, 0, 4);
            Surface.Controls.Add(body);
            Button done = Theme.Button(I18n.T("确定"), delegate { DialogResult = DialogResult.OK; }, true);
            DialogLayout.Actions(this, done);
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                logo.Dispose();
                titleFont.Dispose();
            }
            base.Dispose(disposing);
        }
    }

    public sealed class NoticeDialog : ModernWindow
    {
        public NoticeDialog(string title, string text) : this(title, text, null, null) { }

        public NoticeDialog(string title, string text, string linkText, string linkUrl)
        {
            title = I18n.Dynamic(title);
            text = I18n.Dynamic(text);
            if (linkText != null) linkText = I18n.T(linkText);
            bool hasLink = !String.IsNullOrWhiteSpace(linkText) && !String.IsNullOrWhiteSpace(linkUrl);
            int rawMeasured = DialogLayout.MeasureBodyHeight(text, 404, false);
            bool framed = rawMeasured > 140 || (text ?? "").Length > 240;
            int width = framed ? 528 : 452;
            int measured = DialogLayout.MeasureBodyHeight(text, width - 48, !framed);
            int contentHeight = Math.Max(34, Math.Min(290, measured + (framed ? 28 : 4)));
            Text = title;
            ResizeWindow = false;
            ClientSize = new Size(width, Math.Max(154, Math.Min(476, 128 + contentHeight + (hasLink ? 34 : 0))));
            MinimumSize = new Size(340, 150);
            StartPosition = FormStartPosition.CenterParent;
            Panel body = DialogLayout.Body(this);
            Control content = null;
            content = DialogLayout.ReadOnlyText(
                text, I18n.T("提示详情"), framed, h => DialogLayout.FitTextHeight(this, content, h, 490));
            body.Controls.Add(content);
            if (hasLink)
            {
                var linkPanel = new Panel { Dock = DockStyle.Bottom, Height = 34, Padding = new Padding(0, 6, 0, 0) };
                var link = new LinkLabel
                {
                    Dock = DockStyle.Fill,
                    Text = linkText,
                    Font = Theme.Body,
                    BackColor = Color.Transparent,
                    LinkColor = Theme.Blue,
                    ActiveLinkColor = Theme.Blue,
                    VisitedLinkColor = Theme.Blue,
                    TextAlign = ContentAlignment.MiddleLeft,
                    AccessibleName = linkText
                };
                link.Links.Add(0, link.Text.Length, linkUrl);
                link.LinkClicked += delegate(object sender, LinkLabelLinkClickedEventArgs e)
                {
                    MessageLinks.Open(link, e.Link.LinkData as string);
                };
                linkPanel.Controls.Add(link);
                body.Controls.Add(linkPanel);
            }
            Button done = Theme.Button(I18n.T("确定"), delegate { DialogResult = DialogResult.OK; }, true);
            DialogLayout.Actions(this, done);
            Shown += delegate { done.Focus(); };
        }
    }

    public sealed class MessageTextDialog : ModernWindow
    {
        public MessageTextDialog(string text)
        {
            Text = I18n.T("消息全文");
            ClientSize = new Size(640, 540);
            MinimumSize = new Size(380, 280);
            StartPosition = FormStartPosition.CenterParent;
            var content = new RichTextBox
            {
                Dock = DockStyle.Fill,
                ReadOnly = true,
                BorderStyle = BorderStyle.None,
                Font = Theme.Body,
                BackColor = Theme.Ice,
                ForeColor = Theme.Ink,
                DetectUrls = false,
                HideSelection = false,
                ScrollBars = RichTextBoxScrollBars.Vertical,
                Text = MessageText.NormalizeLineBreaks(text),
                AccessibleName = I18n.T("消息全文（可选择复制）")
            };
            Theme.AttachEditMenu(content);
            Theme.ThemeScrollbars(content);
            var card = new RoundedPanel
            {
                Dock = DockStyle.Fill,
                Fill = Theme.Ice,
                Border = Color.Empty,
                Radius = 8,
                Padding = new Padding(14, 12, 10, 10)
            };
            card.Controls.Add(content);
            var frame = new Panel { Dock = DockStyle.Fill, Padding = new Padding(22, 8, 22, 12) };
            frame.Controls.Add(card);
            Surface.Controls.Add(frame);
            Button close = Theme.Button(I18n.T("关闭"), delegate { DialogResult = DialogResult.OK; }, false);
            DialogLayout.StyleSecondary(close);
            DialogLayout.Actions(this, close);
            Shown += delegate
            {
                content.Focus();
                content.Select(0, 0);
            };
        }
    }

}
