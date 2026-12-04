using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text.RegularExpressions;
using System.Windows.Forms;

namespace FeiqLight
{
    internal static class DialogLayout
    {
        private static readonly Font ProseFont = new Font("Microsoft YaHei UI", 9.5F);
        private static readonly Font EmphasisFont = new Font("Microsoft YaHei UI", 9.5F, FontStyle.Bold);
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
            [DllImport("user32.dll")] private static extern bool HideCaret(IntPtr handle);
            private readonly bool formatted;

            internal ReadOnlyDetailsBox(bool formatted)
            {
                this.formatted = formatted;
                ReadOnly = true; BorderStyle = BorderStyle.None; DetectUrls = false; TabStop = false; Cursor = Cursors.IBeam;
                Theme.Changed += RefreshTypography;
            }
            private void SuppressCaret() { if (IsHandleCreated) HideCaret(Handle); }
            protected override void OnHandleCreated(EventArgs e)
            {
                base.OnHandleCreated(e);
                if (formatted) ApplyTypography();
                SuppressCaret();
            }
            protected override void OnGotFocus(EventArgs e) { base.OnGotFocus(e); SuppressCaret(); }
            protected override void OnMouseDown(MouseEventArgs e) { base.OnMouseDown(e); SuppressCaret(); }
            protected override void OnMouseUp(MouseEventArgs e) { base.OnMouseUp(e); SuppressCaret(); }
            protected override void OnSelectionChanged(EventArgs e) { base.OnSelectionChanged(e); SuppressCaret(); }
            protected override void WndProc(ref Message m) { base.WndProc(ref m); if (m.Msg == 0x0007 || m.Msg == 0x0201 || m.Msg == 0x0202) SuppressCaret(); }
            private void RefreshTypography() { if (formatted && IsHandleCreated) ApplyTypography(); }
            protected override void Dispose(bool disposing)
            {
                if (disposing) Theme.Changed -= RefreshTypography;
                base.Dispose(disposing);
            }

            private void ApplyTypography()
            {
                string raw = Text;
                if (String.IsNullOrEmpty(raw)) return;
                int selectionStart = SelectionStart, selectionLength = SelectionLength;
                // RichEdit 内部按单个换行符计算字符索引，先规整 \r\n 避免高亮与分段偏移错位。
                string normalized = raw.Replace("\r\n", "\n").Replace('\r', '\n');
                PARAFORMAT2 pf = new PARAFORMAT2();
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
                int semi = -1, comma = -1, quoted = 0;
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
                        bool firstIsPath = firstLine.Contains("\\") || firstLine.Contains(":/") || Regex.IsMatch(firstLine, @"^\d+\.\d+\.\d+\.\d+");
                        if (firstIsPath)
                        {
                            Select(0, breakIdx);
                            SelectionColor = Theme.OnPrimaryContainer;
                        }
                        Select(breakIdx + 1, normalized.Length - breakIdx - 1);
                        SelectionColor = firstIsPath ? Theme.Ink : secondary;
                    }
                }
                foreach (Match m in Regex.Matches(normalized, @"(Ctrl\+Alt\+F12|(?:\d{1,3}\.){3}\d{1,3}(?::\d+)?|[「『][^」』]{1,32}[」』])"))
                {
                    Select(m.Index, m.Length);
                    SelectionFont = m.Value.StartsWith("「") || m.Value.StartsWith("『") ? EmphasisFont : MonoFont;
                    SelectionColor = Theme.OnPrimaryContainer;
                }
                foreach (Match m in Regex.Matches(normalized, @"(?<=^|[，；\n\s])(?:这台电脑|本机|不可恢复|无法撤销)"))
                {
                    Select(m.Index, m.Length);
                    SelectionFont = EmphasisFont;
                    SelectionColor = Theme.Ink;
                }
                foreach (Match m in Regex.Matches(normalized, @"(?m)^[ \t]*(?:\d{4,}|\d{2,}(?:[ \t-]+\d{2,})+|[A-Fa-f0-9]{4}(?:[ \t-]+[A-Fa-f0-9]{4}){3})[ \t]*$"))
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
            Panel body = new Panel { Dock = DockStyle.Fill, Padding = new Padding(24, 4, 24, 14) };
            window.Surface.Controls.Add(body); return body;
        }
        internal static void StyleSecondary(Button button)
        {
            RoundedButton rounded = button as RoundedButton;
            button.BackColor = Theme.Surface;
            button.ForeColor = Theme.Ink;
            if (rounded != null) { rounded.Border = Theme.OutlineVariant; rounded.Radius = 8; }
        }
        internal static void Actions(ModernWindow window, Button primary, Button secondary = null)
        {
            Panel footer = new Panel { Dock = DockStyle.Bottom, Height = 62, Padding = new Padding(24, 12, 24, 12), BackColor = Theme.SurfaceContainerLow };
            footer.Paint += delegate(object sender, PaintEventArgs e) { using (Pen line = new Pen(Theme.OutlineVariant)) e.Graphics.DrawLine(line, 0, 0, footer.Width, 0); };
            FlowLayoutPanel row = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.RightToLeft, WrapContents = false, Margin = Padding.Empty, BackColor = Theme.SurfaceContainerLow };
            RoundedButton primaryRounded = primary as RoundedButton;
            if (primaryRounded != null) primaryRounded.Radius = 8;
            if (secondary != null) StyleSecondary(secondary);
            foreach (Button button in new[] { primary, secondary }.Where(b => b != null))
            {
                button.Size = new Size(Math.Max(88, TextRenderer.MeasureText(button.Text, button.Font).Width + 36), 36);
                button.Margin = new Padding(10, 0, 0, 0); row.Controls.Add(button);
            }
            footer.Controls.Add(row); window.Surface.Controls.Add(footer); window.AcceptButton = primary; window.CancelButton = secondary ?? primary;
        }
        internal static int MeasureBodyHeight(string text, int width, bool prose = false)
        {
            Font font = prose ? ProseFont : Theme.Body;
            int raw = TextRenderer.MeasureText(text ?? "", font, new Size(Math.Max(120, width), Int32.MaxValue), TextFormatFlags.WordBreak | TextFormatFlags.TextBoxControl | TextFormatFlags.NoPrefix).Height;
            return prose ? (int)Math.Ceiling(raw * 1.44) + 12 : raw;
        }
        internal static Control ReadOnlyText(string text, string accessible, bool framed, Action<int> onContentHeight = null)
        {
            Color surface = framed ? Theme.Ice : Theme.Surface;
            ReadOnlyDetailsBox details = new ReadOnlyDetailsBox(!framed)
            {
                Dock = DockStyle.Fill, Text = text ?? "", Font = framed ? Theme.Body : ProseFont, BackColor = surface,
                ForeColor = Theme.Ink,
                ScrollBars = framed ? RichTextBoxScrollBars.Vertical : RichTextBoxScrollBars.None,
                AccessibleName = accessible
            };
            Theme.AttachEditMenu(details); Theme.ThemeScrollbars(details);
            if (!framed)
            {
                Panel wrap = new Panel { Dock = DockStyle.Fill, BackColor = Theme.Surface, Padding = new Padding(0, 2, 0, 2) };
                if (onContentHeight != null)
                {
                    bool adjusting = false;
                    details.ContentsResized += delegate(object sender, ContentsResizedEventArgs e)
                    {
                        if (adjusting || e.NewRectangle.Height <= 0) return;
                        adjusting = true;
                        try { onContentHeight(e.NewRectangle.Height + wrap.Padding.Vertical); }
                        finally { adjusting = false; }
                    };
                }
                wrap.Controls.Add(details); return wrap;
            }
            RoundedPanel card = new RoundedPanel { Dock = DockStyle.Fill, Fill = Theme.Ice, Border = Color.Empty, Radius = 8, Padding = new Padding(14, 12, 10, 12) };
            card.Controls.Add(details); return card;
        }
        internal static void FitTextHeight(Form form, Control wrap, int neededHeight, int maxHeight)
        {
            if (form.IsDisposed || wrap.IsDisposed || !wrap.IsHandleCreated) return;
            float scale;
            using (Graphics g = form.CreateGraphics()) scale = Math.Max(1F, g.DpiY / 96F);
            int limit = Math.Max(1, Math.Min(Screen.FromControl(form).WorkingArea.Height - (int)Math.Round(64 * scale), (int)Math.Round(maxHeight * scale)));
            int delta = neededHeight + 6 - wrap.Height;
            int target = Math.Min(limit, form.ClientSize.Height + Math.Max(0, delta));
            if ((delta > 2 || form.ClientSize.Height > limit) && target != form.ClientSize.Height) form.ClientSize = new Size(form.ClientSize.Width, target);
            RichTextBox details = wrap.Controls.OfType<RichTextBox>().FirstOrDefault();
            if (details != null)
            {
                RichTextBoxScrollBars scrollBars = neededHeight > wrap.ClientSize.Height ? RichTextBoxScrollBars.Vertical : RichTextBoxScrollBars.None;
                if (details.ScrollBars != scrollBars) details.ScrollBars = scrollBars;
            }
        }
        internal static RoundedPanel OptionCard(ToggleSwitch toggle)
        {
            toggle.Dock = DockStyle.Fill; toggle.BackColor = Theme.Ice;
            RoundedPanel card = new RoundedPanel { Dock = DockStyle.Bottom, Height = 46, Fill = Theme.Ice, Border = Color.Empty, Radius = 8, Padding = new Padding(14, 2, 12, 2), Margin = new Padding(0, 8, 0, 0) };
            card.Controls.Add(toggle); return card;
        }
    }
    internal sealed class ConfirmDialog : ModernWindow
    {
        private readonly ToggleSwitch option;
        internal bool OptionChecked { get { return option != null && option.Checked; } }
        internal ConfirmDialog(string title, string text, string confirm, bool danger, string optionText = null)
        {
            int rawMeasured = DialogLayout.MeasureBodyHeight(text, 404, false);
            bool framed = rawMeasured > 140 || (text ?? "").Length > 240;
            int width = framed ? 512 : 452;
            int measured = DialogLayout.MeasureBodyHeight(text, width - 48, !framed);
            int contentHeight = Math.Max(34, Math.Min(240, measured + (framed ? 26 : 4)));
            int optionHeight = optionText == null ? 0 : 56;
            Text = title; ResizeWindow = false;
            ClientSize = new Size(width, Math.Max(154, Math.Min(476, 128 + contentHeight + optionHeight)));
            MinimumSize = new Size(340, 150); StartPosition = FormStartPosition.CenterParent;
            Panel body = DialogLayout.Body(this);
            Control content = null;
            content = DialogLayout.ReadOnlyText(text, "确认详情", framed, h => DialogLayout.FitTextHeight(this, content, h, 490));
            body.Controls.Add(content);
            if (optionText != null)
            {
                Panel gap = new Panel { Dock = DockStyle.Bottom, Height = 10, BackColor = Theme.Surface };
                option = new ToggleSwitch { Text = optionText, AccessibleName = optionText };
                RoundedPanel optionCard = DialogLayout.OptionCard(option);
                body.Controls.Add(gap); body.Controls.Add(optionCard);
            }
            Button cancel = Theme.Button("取消", delegate { DialogResult = DialogResult.Cancel; }, false);
            Button done = Theme.Button(confirm, delegate { DialogResult = DialogResult.OK; }, true); if (danger) done.BackColor = Theme.Danger;
            DialogLayout.Actions(this, done, cancel); Shown += delegate { cancel.Focus(); };
        }
    }
    public sealed class AboutDialog : ModernWindow
    {
        public const string RepositoryUrl="https://github.com/noway1467/fq";
        private readonly Bitmap logo=Theme.AppLogo(160);
        private readonly Font titleFont = new Font(Theme.Body.FontFamily,16F,FontStyle.Bold);
        public AboutDialog()
        {
            Text="关于飞Q";ResizeWindow=false;ClientSize=new Size(432,374);MinimumSize=new Size(380,340);StartPosition=FormStartPosition.CenterParent;
            TableLayoutPanel body=new TableLayoutPanel {Dock=DockStyle.Fill,ColumnCount=1,RowCount=4,Padding=new Padding(22,8,22,12)};
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,100));foreach(int height in new[]{78,28,72,68})body.RowStyles.Add(new RowStyle(SizeType.Absolute,height));
            TableLayoutPanel brand=new TableLayoutPanel {Dock=DockStyle.Fill,ColumnCount=2,RowCount=2,Margin=Padding.Empty};brand.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute,76));brand.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,100));brand.RowStyles.Add(new RowStyle(SizeType.Percent,56));brand.RowStyles.Add(new RowStyle(SizeType.Percent,44));
            Panel icon=new Panel {Dock=DockStyle.Fill,Margin=new Padding(0,4,14,8),AccessibleName="飞Q图标"};icon.Paint+=delegate(object sender,PaintEventArgs e){e.Graphics.InterpolationMode=InterpolationMode.HighQualityBicubic;e.Graphics.SmoothingMode=SmoothingMode.AntiAlias;int size=Math.Min(icon.Width,icon.Height);e.Graphics.DrawImage(logo,new Rectangle(0,0,size,size));};brand.Controls.Add(icon,0,0);brand.SetRowSpan(icon,2);
            Label title=Theme.Label("飞Q",titleFont,Theme.Ink);title.Dock=DockStyle.Fill;brand.Controls.Add(title,1,0);
            Label version=Theme.Label("Windows  "+typeof(AboutDialog).Assembly.GetName().Version.ToString(3),Theme.Small,Theme.Muted);version.Dock=DockStyle.Fill;brand.Controls.Add(version,1,1);body.Controls.Add(brand,0,0);
            Label intro=Theme.Label("局域网聊天与文件传输 · 无需服务器",Theme.Body,Theme.Muted);intro.Dock=DockStyle.Fill;intro.Margin=Padding.Empty;body.Controls.Add(intro,0,1);
            RoundedPanel card=new RoundedPanel {Dock=DockStyle.Fill,Fill=Theme.Ice,Border=Color.Empty,Radius=8,Padding=new Padding(14,8,14,8),Margin=new Padding(0,4,0,8)};
            Panel sourceIcon=new Panel {Dock=DockStyle.Left,Width=36,BackColor=Theme.Ice};sourceIcon.Paint+=delegate(object sender,PaintEventArgs e){Theme.Glyph(e.Graphics,"code",new Rectangle(0,(sourceIcon.Height-24)/2,24,24),Theme.Blue);};
            LinkLabel repository=new LinkLabel {Dock=DockStyle.Fill,Text="GitHub 仓库\ngithub.com/noway1467/fq",Font=Theme.Body,BackColor=Theme.Ice,LinkColor=Theme.OnPrimaryContainer,ActiveLinkColor=Theme.Blue,VisitedLinkColor=Theme.OnPrimaryContainer,TextAlign=ContentAlignment.MiddleLeft,LinkBehavior=LinkBehavior.HoverUnderline,AccessibleName="GitHub 仓库：github.com/noway1467/fq"};repository.Links.Add(0,repository.Text.Length,RepositoryUrl);repository.LinkClicked+=delegate {MessageLinks.Open(repository,RepositoryUrl);};card.Controls.Add(repository);card.Controls.Add(sourceIcon);body.Controls.Add(card,0,2);
            Label note=Theme.Label("新版设备默认 TLS 加密 · 首次核对配对码\n内置表情与头像：Twemoji · CC BY 4.0\n© Twitter, Inc. 及贡献者；许可随程序内置。",Theme.Small,Theme.Muted);note.Dock=DockStyle.Fill;note.Margin=Padding.Empty;body.Controls.Add(note,0,3);
            Surface.Controls.Add(body);
            Button done=Theme.Button("确定",delegate {DialogResult=DialogResult.OK;},true);
            DialogLayout.Actions(this,done);
        }
        protected override void Dispose(bool disposing) {if(disposing){logo.Dispose();titleFont.Dispose();}base.Dispose(disposing);}
    }
    public sealed class NoticeDialog : ModernWindow
    {
        public NoticeDialog(string title, string text) : this(title, text, null, null) { }
        public NoticeDialog(string title, string text, string linkText, string linkUrl)
        {
            bool hasLink = !String.IsNullOrWhiteSpace(linkText) && !String.IsNullOrWhiteSpace(linkUrl);
            int rawMeasured = DialogLayout.MeasureBodyHeight(text, 404, false);
            bool framed = rawMeasured > 140 || (text ?? "").Length > 240;
            int width = framed ? 528 : 452;
            int measured = DialogLayout.MeasureBodyHeight(text, width - 48, !framed);
            int contentHeight = Math.Max(34, Math.Min(290, measured + (framed ? 28 : 4)));
            Text = title; ResizeWindow = false;
            ClientSize = new Size(width, Math.Max(154, Math.Min(476, 128 + contentHeight + (hasLink ? 34 : 0))));
            MinimumSize = new Size(340, 150); StartPosition = FormStartPosition.CenterParent;
            Panel body = DialogLayout.Body(this);
            Control content = null;
            content = DialogLayout.ReadOnlyText(text, "提示详情", framed, h => DialogLayout.FitTextHeight(this, content, h, 490));
            body.Controls.Add(content);
            if (hasLink)
            {
                Panel linkPanel = new Panel { Dock = DockStyle.Bottom, Height = 34, Padding = new Padding(0, 6, 0, 0) };
                LinkLabel link = new LinkLabel { Dock = DockStyle.Fill, Text = linkText, Font = Theme.Body, BackColor = Color.Transparent, LinkColor = Theme.Blue, ActiveLinkColor = Theme.Blue, VisitedLinkColor = Theme.Blue, TextAlign = ContentAlignment.MiddleLeft, AccessibleName = linkText };
                link.Links.Add(0, link.Text.Length, linkUrl);
                link.LinkClicked += delegate(object sender, LinkLabelLinkClickedEventArgs e) { MessageLinks.Open(link, e.Link.LinkData as string); };
                linkPanel.Controls.Add(link); body.Controls.Add(linkPanel);
            }
            Button done = Theme.Button("确定", delegate { DialogResult = DialogResult.OK; }, true); DialogLayout.Actions(this, done);
            Shown += delegate { done.Focus(); };
        }
    }
    public sealed class MessageTextDialog : ModernWindow
    {
        public MessageTextDialog(string text)
        {
            Text = "消息全文"; ClientSize = new Size(640, 540); MinimumSize = new Size(380, 280); StartPosition = FormStartPosition.CenterParent;
            RichTextBox content = new RichTextBox { Dock = DockStyle.Fill, ReadOnly = true, BorderStyle = BorderStyle.None, Font = Theme.Body,
                BackColor = Theme.Ice, ForeColor = Theme.Ink, DetectUrls = false, HideSelection = false, ScrollBars = RichTextBoxScrollBars.Vertical,
                Text = MessageText.NormalizeLineBreaks(text), AccessibleName = "消息全文（可选择复制）" };
            Theme.AttachEditMenu(content); Theme.ThemeScrollbars(content);
            RoundedPanel card = new RoundedPanel { Dock = DockStyle.Fill, Fill = Theme.Ice, Border = Color.Empty, Radius = 8, Padding = new Padding(14, 12, 10, 10) };
            card.Controls.Add(content);
            Panel frame = new Panel { Dock = DockStyle.Fill, Padding = new Padding(22, 8, 22, 12) }; frame.Controls.Add(card);
            Surface.Controls.Add(frame);
            Button close = Theme.Button("关闭", delegate { DialogResult = DialogResult.OK; }, false);
            DialogLayout.StyleSecondary(close);
            DialogLayout.Actions(this, close);
            Shown += delegate { content.Focus(); content.Select(0, 0); };
        }
    }
    internal sealed class ContactProfileDialog : ModernWindow
    {
        private readonly PictureBox avatar;
        internal ContactProfileDialog(Peer peer, Func<string, bool> save)
        {
            bool department = !String.IsNullOrWhiteSpace(peer.Group);
            Text = "联系人资料"; ResizeWindow = false; ClientSize = new Size(408, department ? 458 : 398); MinimumSize = new Size(356, 360); StartPosition = FormStartPosition.CenterParent;
            Panel body = DialogLayout.Body(this); body.AutoScroll = true;
            // 内容独立滚动，较小工作区也能查看 IP，底部保存区始终可见。
            TableLayoutPanel fields = new TableLayoutPanel { Dock = DockStyle.Top, AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink, ColumnCount = 1, RowCount = department ? 7 : 5, Margin = Padding.Empty };
            fields.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            foreach (int height in department ? new[] { 124, 24, 48, 24, 34, 24, 34 } : new[] { 124, 24, 48, 24, 34 }) fields.RowStyles.Add(new RowStyle(SizeType.Absolute, height));
            avatar = new PictureBox { Image = Theme.ContactAvatar(96, peer.Id, peer.Online, peer.Avatar), SizeMode = PictureBoxSizeMode.Zoom, Size = new Size(116, 116), Anchor = AnchorStyles.None, Margin = Padding.Empty, Cursor = Cursors.Hand, AccessibleName = "联系人资料头像", AccessibleDescription = "点击查看大图" }; fields.Controls.Add(avatar, 0, 0);
            avatar.Click += delegate {
                try { using(AvatarPreviewDialog preview = new AvatarPreviewDialog(peer.Id, peer.Avatar)) preview.ShowDialog(this); }
                catch(Exception error) { using(NoticeDialog notice = new NoticeDialog("无法查看头像", error.Message)) notice.ShowDialog(this); }
            };
            Label name = Theme.Label("昵称", Theme.Small, Theme.Muted); name.Dock = DockStyle.Fill; fields.Controls.Add(name, 0, 1);
            RoundedInput input = new RoundedInput { Dock = DockStyle.Fill, Margin = new Padding(0, 0, 0, 6) }; input.Input.MaxLength = 64; input.Input.Text = String.IsNullOrEmpty(peer.Note) ? peer.Nickname : peer.Note; input.Input.AccessibleName = "联系人资料昵称"; input.Placeholder = "留空恢复对方昵称"; fields.Controls.Add(input, 0, 2);
            if (department) {
                Label title = Theme.Label("部门", Theme.Small, Theme.Muted); title.Dock = DockStyle.Fill; fields.Controls.Add(title, 0, 3);
                Label group = Theme.Label(peer.Group, Theme.Body, Theme.Ink); group.Dock = DockStyle.Fill; group.AutoEllipsis = true; group.AccessibleName = "联系人资料部门"; fields.Controls.Add(group, 0, 4);
            }
            int addressRow = department ? 5 : 3;
            Label addressTitle = Theme.Label("IP 地址", Theme.Small, Theme.Muted); addressTitle.Dock = DockStyle.Fill; fields.Controls.Add(addressTitle, 0, addressRow);
            Label address = Theme.Label(peer.Endpoint.ToString(), Theme.Body, Theme.Ink); address.Dock = DockStyle.Fill; address.AccessibleName = "联系人资料地址"; fields.Controls.Add(address, 0, addressRow + 1);
            body.Controls.Add(fields);
            Button done = Theme.Button("保存", delegate { string value = input.Input.Text.Trim(); if (save(value == peer.Nickname ? "" : value)) DialogResult = DialogResult.OK; }, true);
            DialogLayout.Actions(this, done, Theme.Button("取消", delegate { DialogResult = DialogResult.Cancel; }, false));
        }
        protected override void Dispose(bool disposing) { if (disposing && avatar.Image != null) { avatar.Image.Dispose(); avatar.Image = null; } base.Dispose(disposing); }
    }
    internal sealed class AvatarPreviewDialog : ModernWindow
    {
        private readonly PictureBox picture;
        internal AvatarPreviewDialog(string identity, string avatar)
        {
            Text = "头像"; ClientSize = new Size(460, 500); MinimumSize = new Size(280, 320); StartPosition = FormStartPosition.CenterParent;
            Bitmap image;
            string value = Protocol.NormalizeAvatar(avatar);
            if(value != null && value.StartsWith("image:", StringComparison.Ordinal)) {
                using(var bytes = new System.IO.MemoryStream(Convert.FromBase64String(value.Substring(6)))) using(Image source = Image.FromStream(bytes)) image = new Bitmap(source);
            } else image = Theme.ContactAvatar(320, identity, false, value);
            picture = new PictureBox { Dock = DockStyle.Fill, Image = image, SizeMode = PictureBoxSizeMode.Zoom, AccessibleName = "头像大图" };
            Panel body = DialogLayout.Body(this); body.Controls.Add(picture);
            Button close = Theme.Button("关闭", delegate { DialogResult = DialogResult.OK; }, false);
            DialogLayout.StyleSecondary(close);
            DialogLayout.Actions(this, close);
        }
        protected override void Dispose(bool disposing) { if(disposing && picture.Image != null) { picture.Image.Dispose(); picture.Image = null; } base.Dispose(disposing); }
    }
    public sealed class ConversationDialog : ModernWindow
    {
        public string Note { get { return note.Text.Trim(); } }
        public bool DeleteHistory { get { return history.Checked; } }
        private readonly TextBox note;
        private readonly ToggleSwitch history;
        public ConversationDialog(Peer peer, bool deleting, bool clearOnly = false)
        {
            Text=clearOnly?"清空聊天记录":deleting?"删除联系人":"设置备注"; ResizeWindow=false;
            string message=clearOnly?"仅清空本机聊天记录，已接收文件保留。":"仅从本机列表移除，已接收文件保留；收到新消息会自动恢复。";
            int introHeight=deleting?Math.Max(38,DialogLayout.MeasureBodyHeight(message,408,true)+4):0;
            ClientSize=new Size(456,deleting?194+introHeight:206); MinimumSize=new Size(368,188); StartPosition=FormStartPosition.CenterParent;
            Panel body=DialogLayout.Body(this);
            if(deleting) {
                Control intro=DialogLayout.ReadOnlyText(message,"操作说明",false);
                intro.Dock=DockStyle.Top;intro.Height=introHeight;
                body.Controls.Add(intro);
            } else {
                Label caption=Theme.Label("备注名称",Theme.Section,Theme.Ink);caption.Dock=DockStyle.Top;caption.Height=26;body.Controls.Add(caption);
            }
            RoundedInput input=new RoundedInput {Dock=DockStyle.Top,Height=44};note=input.Input;note.MaxLength=64;note.Text=peer.Note??"";note.AccessibleName="联系人备注";input.Placeholder="留空恢复对方昵称";input.Visible=!deleting;
            Panel inputGap=new Panel {Dock=DockStyle.Top,Height=6,BackColor=Theme.Surface,Visible=!deleting};
            body.Controls.Add(inputGap);inputGap.BringToFront();body.Controls.Add(input);input.BringToFront();
            history=new ToggleSwitch {Text="同时删除聊天记录",Checked=clearOnly,Enabled=!clearOnly,AccessibleName="同时删除聊天记录"};
            RoundedPanel optionCard=DialogLayout.OptionCard(history);optionCard.Dock=DockStyle.Top;optionCard.Visible=deleting;
            Panel optionGap=new Panel {Dock=DockStyle.Top,Height=10,BackColor=Theme.Surface,Visible=deleting};
            body.Controls.Add(optionGap);optionGap.BringToFront();body.Controls.Add(optionCard);optionCard.BringToFront();
            Button cancel=Theme.Button("取消",delegate{DialogResult=DialogResult.Cancel;},false);
            Button done=Theme.Button(deleting?"确认删除":"保存",delegate{DialogResult=DialogResult.OK;},true);DialogLayout.Actions(this,done,cancel);
            if(deleting) done.BackColor=Theme.Danger;
            Shown+=delegate { if(deleting) cancel.Focus(); else note.Focus(); };
        }
    }
    public sealed class AddressDialog : ModernWindow
    {
        private readonly TextBox address;
        public IPEndPoint Endpoint { get; private set; }
        public string ConnectionString { get; private set; }
        public AddressDialog(int port,Func<string> connectionCode=null)
        {
            Text = "添加联系人"; ResizeWindow = false; MinimumSize = new Size(368, 264); ClientSize = new Size(460, 264); StartPosition = FormStartPosition.CenterParent;
            Panel body = DialogLayout.Body(this);
            Label label = Theme.Label("对方 IP 地址或连接码串", Theme.Section, Theme.Ink); label.Dock=DockStyle.Top;label.Height=26;body.Controls.Add(label);
            RoundedInput input = new RoundedInput {Dock=DockStyle.Top,Height=44}; address = input.Input; address.AccessibleName = "好友 IP 地址"; input.Placeholder = "例如 192.168.1.100（默认端口 " + port + "）"; body.Controls.Add(input);input.BringToFront();
            Label error = Theme.Label("", Theme.Small, Theme.Danger); error.Dock=DockStyle.Top;error.Height=0;error.Padding=new Padding(2,8,0,0);error.TextAlign=ContentAlignment.TopLeft;error.AccessibleName="添加联系人结果";
            address.MaxLength=1024;
            TableLayoutPanel alternatives=new TableLayoutPanel{Dock=DockStyle.Top,Height=56,Padding=new Padding(0,12,0,0),Margin=Padding.Empty,ColumnCount=connectionCode==null?1:2,RowCount=1};
            alternatives.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,connectionCode==null?100:50));
            if(connectionCode!=null)alternatives.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,50));
            alternatives.RowStyles.Add(new RowStyle(SizeType.Percent,100));body.Controls.Add(alternatives);alternatives.BringToFront();
            Button image=Theme.Button("从图片识别…",async delegate {
                using(OpenFileDialog picker=new OpenFileDialog{Filter="二维码图片|*.png;*.jpg;*.jpeg;*.bmp",Title="选择连接二维码图片"}) {
                    if(picker.ShowDialog(this)!=DialogResult.OK)return;
                    try{string value=await System.Threading.Tasks.Task.Run(()=>{using(Bitmap bitmap=new Bitmap(picker.FileName))return QrDecoder.Decode(bitmap);});
                        if(IsDisposed)return;if(value==null)throw new ArgumentException("未找到二维码，请选择清晰的完整图片。");PairingCode.Parse(value);address.Text=value;error.Text="已识别，点击添加完成配对。";
                    }catch(Exception failure){if(!IsDisposed)error.Text=failure.GetBaseException().Message;}
                }
            },false);DialogLayout.StyleSecondary(image);image.Dock=DockStyle.Fill;image.Margin=new Padding(0,0,connectionCode==null?0:6,0);alternatives.Controls.Add(image,0,0);
            if(connectionCode!=null){Button own=Theme.Button("我的连接二维码",delegate{try{using(var dialog=new ConnectionCodeDialog(connectionCode()))dialog.ShowDialog(this);}catch(Exception failure){error.Text=failure.Message;}},false);DialogLayout.StyleSecondary(own);own.Dock=DockStyle.Fill;own.Margin=new Padding(6,0,0,0);alternatives.Controls.Add(own,1,0);}
            body.Controls.Add(error);error.BringToFront();
            error.TextChanged+=delegate {
                int height=String.IsNullOrEmpty(error.Text)?0:TextRenderer.MeasureText(error.Text,error.Font,new Size(Math.Max(1,body.ClientSize.Width-body.Padding.Horizontal-2),Int32.MaxValue),TextFormatFlags.WordBreak).Height+(int)(8*DeviceDpi/96F);
                int difference=height-error.Height;error.Height=height;ClientSize=new Size(ClientSize.Width,ClientSize.Height+difference);
            };
            Button add = Theme.Button("添加", delegate { try { if(address.Text.StartsWith("feiq://",StringComparison.Ordinal)){ConnectionString=PairingCode.Parse(address.Text).ToString();}else Endpoint = Parse(address.Text, port); DialogResult = DialogResult.OK; } catch (Exception e) { error.Text = e.Message; address.Focus(); } }, true);
            Button cancel=Theme.Button("取消",delegate {DialogResult=DialogResult.Cancel;},false);DialogLayout.Actions(this,add,cancel);Shown+=delegate {address.Focus();};
        }
        public static IPEndPoint Parse(string text, int defaultPort = 2425)
        {
            string[] parts = text.Trim().Split(':'); IPAddress ip; int port = defaultPort;
            if (parts.Length > 2 || !IPAddress.TryParse(parts[0], out ip) || ip.AddressFamily != AddressFamily.InterNetwork || ip.Equals(IPAddress.Any) || ip.Equals(IPAddress.Broadcast) || ip.GetAddressBytes()[0] >= 224 || (parts.Length == 2 && !Int32.TryParse(parts[1], out port)) || port < 1024 || port > 65535) throw new ArgumentException("请输入有效 IPv4 地址，端口为 1024–65535。");
            return new IPEndPoint(ip, port);
        }
    }
    public sealed class ForwardDialog : ModernWindow
    {
        public Peer Target { get; private set; }
        public ForwardDialog(Peer[] peers, int attachments = 0, string title = null, string action = null)
        {
            Text = title ?? (attachments<0?"恢复已移除的联系人":attachments>0?"转发 "+attachments+" 个附件":"转发到"); ClientSize = new Size(432, 456); MinimumSize = new Size(368, 320); ResizeWindow = false; StartPosition = FormStartPosition.CenterParent;
            var list = new ModernListBox { Dock = DockStyle.Fill, BorderStyle = BorderStyle.None, Font = Theme.Body, BackColor = Theme.SurfaceContainerLow, ForeColor = Theme.Ink, IntegralHeight = false };
            foreach (Peer peer in peers) list.Items.Add(peer.DisplayName + "  ·  " + peer.Endpoint);
            list.DrawMode = DrawMode.OwnerDrawFixed; list.ItemHeight = 58;
            list.DrawItem += delegate(object sender, DrawItemEventArgs e) {
                if (e.Index < 0) return; Peer peer = peers[e.Index]; bool selected = (e.State & DrawItemState.Selected) != 0; float scale = e.Graphics.DpiX / 96F;
                e.Graphics.SmoothingMode = SmoothingMode.Default;
                using (SolidBrush clear = new SolidBrush(Theme.SurfaceContainerLow)) e.Graphics.FillRectangle(clear, e.Bounds);
                e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                if (selected)
                {
                    RectangleF card = new RectangleF(e.Bounds.Left + 4F * scale, e.Bounds.Top + 2F * scale, Math.Max(4F, e.Bounds.Width - 14F * scale), Math.Max(4F, e.Bounds.Height - 4F * scale));
                    using (GraphicsPath path = Theme.RoundedF(card, 6F * scale))
                    using (SolidBrush brush = new SolidBrush(Theme.Sky)) e.Graphics.FillPath(brush, path);
                }
                Bitmap avatar = Theme.CachedAvatar(40, peer.Id, false, peer.Avatar); e.Graphics.DrawImageUnscaled(avatar, e.Bounds.Left + (int)(12F * scale) - Theme.AvatarHalo(40), e.Bounds.Top + (e.Bounds.Height - 40) / 2 - Theme.AvatarHalo(40));
                int textLeft = e.Bounds.Left + (int)(62F * scale), textWidth = Math.Max(1, e.Bounds.Right - textLeft - (int)(16F * scale));
                TextRenderer.DrawText(e.Graphics, peer.DisplayName, Theme.Section, new Rectangle(textLeft, e.Bounds.Top + (int)(8F * scale), textWidth, (int)(22 * scale)), selected ? Theme.OnPrimaryContainer : Theme.Ink, TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
                TextRenderer.DrawText(e.Graphics, (peer.DuplicateName?"#"+peer.ConversationNumber+" · ":"")+peer.Endpoint, Theme.Small, new Rectangle(textLeft, e.Bounds.Top + (int)(30F * scale), textWidth, (int)(18 * scale)), Theme.Muted, TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
                if (!selected && e.Index < peers.Length - 1) { e.Graphics.SmoothingMode = SmoothingMode.Default; using (Pen sep = new Pen(Theme.OutlineVariant)) e.Graphics.DrawLine(sep, textLeft, e.Bounds.Bottom - 1, e.Bounds.Right - (int)(16F * scale), e.Bounds.Bottom - 1); }
            };
            Button send = Theme.Button(action ?? (attachments<0?"恢复会话":"确认转发"), delegate { if (list.SelectedIndex >= 0) { Target = peers[list.SelectedIndex]; DialogResult = DialogResult.OK; } }, true);
            Button cancel = Theme.Button("取消", delegate { DialogResult = DialogResult.Cancel; }, false);
            send.Enabled = false; list.SelectedIndexChanged += delegate { send.Enabled = list.SelectedIndex >= 0; };
            Panel frame = new Panel { Dock = DockStyle.Fill, Padding = new Padding(24, 4, 24, 14) };
            RoundedPanel listShell = new RoundedPanel { Dock = DockStyle.Fill, Fill = Theme.SurfaceContainerLow, Border = Color.Empty, Radius = 8, Padding = new Padding(4) };
            if (peers.Length == 0) {
                Label empty = Theme.Label(attachments<0?"没有已移除的联系人":"当前没有在线联系人", Theme.Body, Theme.Muted); empty.Dock = DockStyle.Fill; empty.BackColor = Theme.SurfaceContainerLow; empty.TextAlign = ContentAlignment.MiddleCenter; listShell.Controls.Add(empty);
            }
            list.AttachTo(listShell);
            if (peers.Length == 0) list.Visible = false;
            frame.Controls.Add(listShell);
            Surface.Controls.Add(frame); DialogLayout.Actions(this, send, cancel);
        }
    }
    internal sealed class AvatarPickerDialog : ModernWindow
    {
        private sealed class AvatarChoice : Button
        {
            internal bool Active;
            private readonly Bitmap picture;
            internal AvatarChoice(int index) {
                picture = Theme.ContactAvatar(44, "", false, "builtin:" + index);
                FlatStyle = FlatStyle.Flat; FlatAppearance.BorderSize = 0; Cursor = Cursors.Hand;
                AccessibleName = "内置头像：" + EmojiAvatars.DescriptionAt(index);
                SetStyle(ControlStyles.UserPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.AllPaintingInWmPaint, true);
            }
            protected override void OnPaint(PaintEventArgs e) {
                e.Graphics.Clear(Theme.Surface); e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                Rectangle area = new Rectangle(1, 1, Width - 3, Height - 3);
                using(GraphicsPath path = Theme.Rounded(area, Theme.ControlRadius)) {
                    using(SolidBrush brush = new SolidBrush(Active ? Theme.Sky : Theme.Ice)) e.Graphics.FillPath(brush, path);
                    if(Active || Focused) using(Pen border = new Pen(Theme.Blue, 2)) e.Graphics.DrawPath(border, path);
                }
                int size = Math.Min(Width - 8, Height - 8); e.Graphics.DrawImage(picture, new Rectangle((Width - size) / 2, (Height - size) / 2, size, size));
            }
            protected override void Dispose(bool disposing) { if(disposing) picture.Dispose(); base.Dispose(disposing); }
        }
        private readonly PictureBox preview = new PictureBox { Dock = DockStyle.Fill, SizeMode = PictureBoxSizeMode.Zoom, AccessibleName = "所选头像预览" };
        private readonly AvatarChoice[] choices = new AvatarChoice[24];
        private readonly string identity;
        private readonly Button localImage, useAvatar;
        private int selectionVersion;
        public string SelectedValue { get; private set; }
        internal AvatarPickerDialog(string value, string identity)
        {
            this.identity = identity; Text = "更换头像"; ResizeWindow = false; ClientSize = new Size(496, 476); MinimumSize = new Size(460, 460); StartPosition = FormStartPosition.CenterParent;
            TableLayoutPanel content = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 2, Margin = Padding.Empty };
            content.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            content.RowStyles.Add(new RowStyle(SizeType.Absolute, 84));
            content.RowStyles.Add(new RowStyle(SizeType.Percent, 100));

            RoundedPanel topCard = new RoundedPanel { Dock = DockStyle.Fill, Fill = Theme.Ice, Border = Color.Empty, Radius = 8, Padding = new Padding(12, 8, 12, 8), Margin = new Padding(0, 0, 0, 10) };
            TableLayoutPanel top = new TableLayoutPanel { Dock = DockStyle.Fill, BackColor = Theme.Ice, ColumnCount = 3, RowCount = 1, Margin = Padding.Empty };
            top.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 68)); top.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50)); top.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
            top.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            preview.BackColor = Theme.Ice;
            top.Controls.Add(preview, 0, 0);
            localImage = Theme.Button("选择本地图片…", async delegate {
                using(OpenFileDialog picker = new OpenFileDialog { Title = "选择头像图片", Filter = "图片|*.jpg;*.jpeg;*.png;*.bmp;*.gif", CheckFileExists = true }) if(picker.ShowDialog(this) == DialogResult.OK) {
                    Activate();
                    string chosen = picker.FileName;
                    await ImportImageAsync(System.Threading.Tasks.Task.Run(() => EmojiAvatars.FromLocalImage(chosen)));
                } else Activate();
            }, false); localImage.Dock = DockStyle.Fill; localImage.Margin = new Padding(12, 10, 6, 10); DialogLayout.StyleSecondary(localImage); top.Controls.Add(localImage, 1, 0);
            Button reset = Theme.Button("使用默认头像", delegate { SetAvatar("default"); }, false); reset.Dock = DockStyle.Fill; reset.Margin = new Padding(6, 10, 0, 10); DialogLayout.StyleSecondary(reset); top.Controls.Add(reset, 2, 0);
            topCard.Controls.Add(top);
            content.Controls.Add(topCard, 0, 0);

            TableLayoutPanel grid = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 6, RowCount = 4, Margin = Padding.Empty, AccessibleName = "内置头像列表" };
            for(int i = 0; i < 6; i++) grid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F / 6));
            for(int i = 0; i < 4; i++) grid.RowStyles.Add(new RowStyle(SizeType.Percent, 25));
            for(int i = 0; i < choices.Length; i++) { int index = i; AvatarChoice choice = new AvatarChoice(i) { Dock = DockStyle.Fill, Margin = new Padding(4) }; choice.Click += delegate { SetAvatar("builtin:" + index); }; choices[i] = choice; grid.Controls.Add(choice, i % 6, i / 6); }
            content.Controls.Add(grid, 0, 1);

            Panel body = DialogLayout.Body(this); body.Controls.Add(content);
            useAvatar = Theme.Button("使用此头像", delegate { DialogResult = DialogResult.OK; }, true);
            DialogLayout.Actions(this, useAvatar, Theme.Button("取消", delegate { DialogResult = DialogResult.Cancel; }, false));
            SetAvatar(Protocol.NormalizeAvatar(value) ?? "default");
        }
        private void SetAvatar(string value) {
            selectionVersion++; localImage.Enabled = useAvatar.Enabled = true; localImage.Text = "选择本地图片…";
            SelectedValue = value; Image old = preview.Image; preview.Image = Theme.ContactAvatar(64, identity, false, value); if(old != null) old.Dispose();
            for(int i = 0; i < choices.Length; i++) { choices[i].Active = value == "builtin:" + i; choices[i].Invalidate(); }
        }
        internal void ImportImage(string path) { SetAvatar(EmojiAvatars.FromLocalImage(path)); }
        private bool CurrentImage(int version) { return !IsDisposed && !Disposing && Visible && selectionVersion == version; }
        internal async System.Threading.Tasks.Task ImportImageAsync(System.Threading.Tasks.Task<string> image)
        {
            int version = ++selectionVersion;
            localImage.Enabled = useAvatar.Enabled = false; localImage.Text = "处理图片中…";
            try {
                string value = await image;
                // 后选的内置/默认头像优先；取消或关闭窗口后的结果也不能再回写。
                if(CurrentImage(version)) SetAvatar(value);
            }
            catch(Exception error) {
                if(CurrentImage(version)) using(NoticeDialog notice = new NoticeDialog("无法使用图片", error.Message)) notice.ShowDialog(this);
            }
            finally {
                if(CurrentImage(version)) { localImage.Enabled = useAvatar.Enabled = true; localImage.Text = "选择本地图片…"; }
            }
        }
        protected override void Dispose(bool disposing) { if(disposing && preview.Image != null) { preview.Image.Dispose(); preview.Image = null; } base.Dispose(disposing); }
    }
    public enum SettingsPage { General, Appearance, Files, Diagnostics }
    public sealed class SettingsDialog : ModernWindow
    {
        private readonly Font titleFont = new Font(Theme.Body.FontFamily,15F,FontStyle.Bold);
        private readonly string[] tabNames={"通用","外观","文件","诊断"};
        private readonly string[] tabSubtitles={"个人资料、网络端口与窗口行为","明暗主题、配色预设与聊天背景","自动接收、发送额度与本地存储","故障日志记录与本机运行信息"};
        private readonly string[] tabIcons={"person","palette","folder","pulse"};
        private readonly FlowLayoutPanel[] pages=new FlowLayoutPanel[4];
        private readonly SettingsTabButton[] tabs=new SettingsTabButton[4];
        private readonly System.Collections.Generic.List<RoundedInput> outlinedInputs = new System.Collections.Generic.List<RoundedInput>();
        private readonly System.Collections.Generic.List<RoundedButton> actionButtons = new System.Collections.Generic.List<RoundedButton>();
        private int selectedTab;
        private TextBox mainHotkeyInput;
        private Keys mainHotkey;
        private void DisplayMainHotkey()
        {
            mainHotkeyInput.Text = mainHotkey == Keys.None ? "未设置" : new KeysConverter().ConvertToString(mainHotkey);
        }
        private void RecordMainHotkey(Keys keys)
        {
            Keys key = keys & Keys.KeyCode;
            if (key == Keys.ControlKey || key == Keys.ShiftKey || key == Keys.Menu) return;
            mainHotkey = keys == Keys.Back || keys == Keys.Delete ? Keys.None : keys;
            DisplayMainHotkey();
        }
        private void SelectTab(int index) {
            selectedTab=index;body.SuspendLayout();body.AutoScrollPosition=Point.Empty;
            for(int i=0;i<pages.Length;i++){pages[i].Visible=i==index;tabs[i].Active=i==index;tabs[i].AccessibleDescription=i==index?"当前标签":"切换标签";tabs[i].Invalidate();}
            if(pageTitle!=null)pageTitle.Text=tabNames[index];
            if(pageSubtitle!=null)pageSubtitle.Text=tabSubtitles[index];
            body.ResumeLayout(true);
        }
        protected override bool ProcessCmdKey(ref Message msg,Keys keyData) {
            if (mainHotkeyInput != null && mainHotkeyInput.Focused && keyData != Keys.Tab && keyData != (Keys.Shift | Keys.Tab) && keyData != Keys.Escape)
            {
                RecordMainHotkey(keyData);
                return true;
            }
            if(keyData==(Keys.Control|Keys.Tab)||keyData==(Keys.Control|Keys.Shift|Keys.Tab)){int next=(selectedTab+((keyData&Keys.Shift)!=0?3:1))%4;SelectTab(next);tabs[next].Focus();return true;}
            return base.ProcessCmdKey(ref msg,keyData);
        }
        // 侧栏导航项：图标 + 文字；选中项为与内容卡片同色的浮起胶囊，左侧强调色指示条标示当前分类；方向键在标签之间移动。
        private sealed class SettingsTabButton : Button {
            public bool Active;
            public string Icon = "";
            private readonly Tween hover;
            public SettingsTabButton(){FlatStyle=FlatStyle.Flat;FlatAppearance.BorderSize=0;BackColor=Theme.Canvas;Font=Theme.Body;AccessibleRole=AccessibleRole.PageTab;TextAlign=ContentAlignment.MiddleLeft;Cursor=Cursors.Hand;SetStyle(ControlStyles.UserPaint|ControlStyles.OptimizedDoubleBuffer|ControlStyles.AllPaintingInWmPaint,true);hover=new Tween(this,140,0);}
            protected override void OnMouseEnter(EventArgs e){hover.Set(1);base.OnMouseEnter(e);}
            protected override void OnMouseLeave(EventArgs e){hover.Set(0);base.OnMouseLeave(e);}
            protected override bool IsInputKey(Keys keyData){Keys key=keyData&Keys.KeyCode;return key==Keys.Left||key==Keys.Right||key==Keys.Up||key==Keys.Down||base.IsInputKey(keyData);}
            protected override void OnPaint(PaintEventArgs e){
                Graphics g=e.Graphics; g.Clear(BackColor); g.SmoothingMode=SmoothingMode.AntiAlias; float scale=g.DpiX/96F;
                RectangleF area=new RectangleF(12*scale,3*scale,Width-24*scale,Height-6*scale);
                float radius=10*scale;
                Color fill=Active?Theme.Surface:Motion.Mix(BackColor,Theme.Blend(Theme.Ink,BackColor,Theme.Dark?.07F:.045F),hover.Value);
                if(Active&&!Theme.Dark){
                    RectangleF drop=area;drop.Offset(0,scale);
                    using(GraphicsPath shade=Theme.RoundedF(drop,radius))using(SolidBrush b=new SolidBrush(Color.FromArgb(14,20,32,48)))g.FillPath(b,shade);
                }
                if(fill.ToArgb()!=BackColor.ToArgb()){
                    using(GraphicsPath path=Theme.RoundedF(area,radius)){
                        using(SolidBrush b=new SolidBrush(fill))g.FillPath(b,path);
                        if(Active)using(Pen rim=new Pen(Theme.Dark?Color.FromArgb(24,Color.White):Color.FromArgb(14,20,32,48),1F))g.DrawPath(rim,path);
                    }
                }
                if(Active){float bar=Math.Max(3F,(float)Math.Round(3*scale)),tall=16*scale;using(GraphicsPath mark=Theme.RoundedF(new RectangleF(area.Left+2.5F*scale,area.Top+(area.Height-tall)/2F,bar,tall),bar/2F))using(SolidBrush b=new SolidBrush(Theme.Blue))g.FillPath(b,mark);}
                int icon=(int)(18*scale);
                Color iconColor=Active?Theme.Blue:Motion.Mix(Theme.Muted,Theme.Ink,hover.Value*.55);
                Color textColor=Active?Theme.Ink:Motion.Mix(Theme.Blend(Theme.Ink,Theme.Muted,.78F),Theme.Ink,hover.Value);
                Theme.Glyph(g,Icon,new Rectangle((int)(26*scale),(Height-icon)/2,icon,icon),iconColor);
                TextRenderer.DrawText(g,Text,Active?Theme.Strong:Font,new Rectangle((int)(54*scale),0,Width-(int)(66*scale),Height),textColor,TextFormatFlags.VerticalCenter|TextFormatFlags.EndEllipsis|TextFormatFlags.NoPrefix);
                if(Focused&&ShowFocusCues){
                    using(Pen ring=new Pen(Theme.Blend(Theme.Blue,fill,.75F),Math.Max(1.5F,2*scale)))
                    using(GraphicsPath focus=Theme.RoundedF(RectangleF.Inflate(area,-1.5F*scale,-1.5F*scale),Math.Max(2F,radius-1.5F*scale)))
                        g.DrawPath(ring,focus);
                }
            }
        }
        // 双缓冲主题预览画布，拖动字号滑杆或切换配色时不闪烁。
        private sealed class BufferedPreviewPanel : Panel {
            public BufferedPreviewPanel() { DoubleBuffered = true; ResizeRedraw = true; BackColor = Theme.Surface; }
        }
        // 设置分类页：每个小标题下的设置项画在同一张圆角卡片上，与页面底色区分层次，不用分隔线。
        // 卡片按组内首末控件的位置和外边距绘制，组内控件保持原有父子关系（滚动与定位仍由 body 负责）。
        private sealed class SettingsCardPage : FlowLayoutPanel {
            internal readonly System.Collections.Generic.List<System.Collections.Generic.List<Control>> Cards = new System.Collections.Generic.List<System.Collections.Generic.List<Control>>();
            public SettingsCardPage(){DoubleBuffered=true;ResizeRedraw=true;}
            protected override void OnPaint(PaintEventArgs e){
                base.OnPaint(e);
                Graphics g=e.Graphics; g.SmoothingMode=SmoothingMode.AntiAlias; float scale=g.DpiX/96F, radius=12*scale;
                foreach(System.Collections.Generic.List<Control> card in Cards) {
                    if(card.Count==0)continue;
                    Control first=card[0],last=card[card.Count-1];
                    RectangleF face=RectangleF.FromLTRB(Padding.Left,first.Top-first.Margin.Top,Width-Padding.Right,last.Bottom+last.Margin.Bottom);
                    if(face.Width<radius*2||face.Height<radius*2)continue;
                    if(!Theme.Dark){
                        RectangleF far=face;far.Offset(0,2*scale);far.Inflate(.5F,.5F);
                        using(GraphicsPath shade=Theme.RoundedF(far,radius))using(SolidBrush b=new SolidBrush(Color.FromArgb(6,20,32,48)))g.FillPath(b,shade);
                        RectangleF near=face;near.Offset(0,scale);
                        using(GraphicsPath shade=Theme.RoundedF(near,radius))using(SolidBrush b=new SolidBrush(Color.FromArgb(11,20,32,48)))g.FillPath(b,shade);
                    }
                    using(GraphicsPath path=Theme.RoundedF(face,radius)){
                        using(SolidBrush b=new SolidBrush(Theme.Surface))g.FillPath(b,path);
                        using(Pen rim=new Pen(Theme.Dark?Color.FromArgb(24,Color.White):Color.FromArgb(14,20,32,48),1F))g.DrawPath(rim,path);
                    }
                }
            }
        }
        private readonly OverlayScrollPanel body = new OverlayScrollPanel { Dock = DockStyle.Fill, AutoScroll = true, BackColor = Theme.Canvas, Padding = new Padding(0, 0, 0, 8) };
        private Label pageTitle, pageSubtitle;
        private Panel previewPanel;
        private string backgroundMode, backgroundPath;
        private int backgroundVersion;
        private Button image, save;
        private Action refreshPattern, refreshPresets, applyDynamicRoles;
        private Action onThemeChanged;
        public AppSettings Value { get; private set; }
        public SettingsDialog(AppSettings current, string dataPath, int port, bool startupAvailable = false, bool startupEnabled = false, SettingsPage initialPage = SettingsPage.General, Func<IWin32Window, System.Threading.Tasks.Task> cleanReceived = null, Func<Keys, string> applyHotkey = null, Func<System.Threading.Tasks.Task<HistoryCompactionResult>> compactHistory=null,Action<IWin32Window> manageHistory=null)
        {
            Text = "设置"; ClientSize = new Size(740, 720); ResizeWindow = false; UseUnifiedChrome(Theme.Canvas); MinimumSize = new Size(560, 500); StartPosition = FormStartPosition.CenterParent;
            // 全窗统一使用柔和画布底色：顶栏、侧栏、页标题与操作栏连成一体，设置项承托在卡片上，形成“画布 → 卡片 → 控件”三层。
            Panel footer = new Panel { Dock = DockStyle.Bottom, Height = 72, Padding = new Padding(24, 12, 24, 16), BackColor = Theme.Canvas, AccessibleName = "设置操作栏" };
            Panel nav = new Panel { Dock = DockStyle.Left, Width = 192, BackColor = Theme.Canvas };
            nav.Paint += delegate(object sender, PaintEventArgs e) { using (Pen pen = new Pen(Color.FromArgb(Theme.Dark ? 24 : 18, Theme.Ink))) e.Graphics.DrawLine(pen, nav.Width - 1, 0, nav.Width - 1, nav.Height); };
            pageTitle = Theme.Label("通用", titleFont, Theme.Ink);
            pageSubtitle = Theme.Label(tabSubtitles[0], Theme.Small, Theme.Muted);
            Panel header = new Panel { Dock = DockStyle.Top, Height = 74, BackColor = Theme.Canvas, Padding = new Padding(22, 10, 22, 6) };
            pageTitle.Dock = DockStyle.Top; pageTitle.Height = 32;
            pageSubtitle.Dock = DockStyle.Top; pageSubtitle.Height = 20;
            header.Controls.Add(pageSubtitle); header.Controls.Add(pageTitle);
            Surface.Controls.Add(body); Surface.Controls.Add(header); Surface.Controls.Add(footer); Surface.Controls.Add(nav);
            string avatarValue = Protocol.NormalizeAvatar(current.Avatar) ?? "default";
            string avatarIdentity = "device:" + current.DeviceId;
            PictureBox avatarPreview = new PictureBox { Dock = DockStyle.Fill, Margin = Padding.Empty, SizeMode = PictureBoxSizeMode.Zoom, Image = Theme.ContactAvatar(64, avatarIdentity, false, avatarValue), AccessibleName = "个人头像", BackColor = Theme.Surface };
            avatarPreview.Disposed += delegate { if(avatarPreview.Image != null) avatarPreview.Image.Dispose(); };
            TableLayoutPanel avatarRow = new TableLayoutPanel { Top = -1, Height = 76, ColumnCount = 2, RowCount = 1, AccessibleName = "个人头像设置", BackColor = Theme.Surface };
            avatarRow.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            avatarRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 76)); avatarRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100)); avatarRow.Controls.Add(avatarPreview, 0, 0);
            Button avatarButton = Theme.Button("更换头像…", delegate {
                using(AvatarPickerDialog picker = new AvatarPickerDialog(avatarValue, avatarIdentity)) if(picker.ShowDialog(this) == DialogResult.OK) {
                    avatarValue = picker.SelectedValue; Image old = avatarPreview.Image; avatarPreview.Image = Theme.ContactAvatar(64, avatarIdentity, false, avatarValue); old.Dispose();
                }
            }, false); avatarButton.Width = 118; avatarButton.Anchor = AnchorStyles.Left; avatarButton.Margin = new Padding(12, 0, 0, 0); StyleAction(avatarButton);
            avatarRow.Controls.Add(avatarButton, 1, 0); body.Controls.Add(avatarRow);
            TextBox name = Input("昵称", current.Nickname, 8, 32), group = Input("部门", current.Group, 80, 32);
            TextBox connectionPort = Input("端口", current.Port.ToString(System.Globalization.CultureInfo.InvariantCulture), 152, 5);
            Label portHint = Theme.Label("当前监听 " + port + "，修改后重启飞Q生效，范围 1024–65535。", Theme.Small, Theme.Muted);
            portHint.Top = 220; portHint.Height = 50; body.Controls.Add(portHint);
            ToggleSwitch close = new ToggleSwitch { Text = "关闭时收起到托盘", Checked = current.CloseToTray, BackColor = Theme.Surface }; close.SetBounds(26, 232, 458, 42); body.Controls.Add(close);
            ToggleSwitch notifications = new ToggleSwitch { Text = "新消息气泡通知", Checked = current.Notifications, BackColor = Theme.Surface }; notifications.SetBounds(26, 274, 458, 42); body.Controls.Add(notifications);
            ToggleSwitch startup = new ToggleSwitch { Text = "开机自启动", AccessibleName = "开机自启动", Checked = startupAvailable ? startupEnabled : current.StartWithWindows, Enabled = startupAvailable, BackColor = Theme.Surface }; startup.SetBounds(26, 275, 458, 42); body.Controls.Add(startup);
            mainHotkey = MainForm.ValidMainWindowHotkey((Keys)current.MainWindowHotkey) ? (Keys)current.MainWindowHotkey : Keys.None;
            mainHotkeyInput = Input("打开主窗口快捷键", "", 276, 64);
            mainHotkeyInput.ReadOnly = true; mainHotkeyInput.ShortcutsEnabled = false;
            mainHotkeyInput.KeyDown += delegate(object sender, KeyEventArgs e) { RecordMainHotkey(e.KeyData); e.SuppressKeyPress = true; };
            DisplayMainHotkey();
            Control hotkeyFrame = mainHotkeyInput.Parent;
            body.Controls.Remove(hotkeyFrame);
            TableLayoutPanel hotkeyRow = new TableLayoutPanel { Top = 277, Height = 46, ColumnCount = 2, RowCount = 1, BackColor = Theme.Surface };
            hotkeyRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            hotkeyRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 72));
            hotkeyFrame.Dock = DockStyle.Fill; hotkeyFrame.Margin = new Padding(0, 0, 6, 0);
            Button clearHotkey = Theme.Button("清除", delegate { mainHotkey = Keys.None; DisplayMainHotkey(); }, false);
            // 输入框四周留有聚焦光晕，按钮上下各让出同样宽度，与输入框外框等高对齐。
            clearHotkey.AccessibleName = "清除主窗口快捷键"; clearHotkey.Dock = DockStyle.Fill; clearHotkey.Margin = new Padding(0, 3, 0, 3); StyleAction(clearHotkey);
            hotkeyRow.Controls.Add(hotkeyFrame, 0, 0); hotkeyRow.Controls.Add(clearHotkey, 1, 0); body.Controls.Add(hotkeyRow);
            mainHotkeyInput.Enter += delegate { body.ScrollControlIntoView(hotkeyRow); };
            ToggleSwitch auto = new ToggleSwitch { Text = "自动接收文件", AccessibleName = "自动接收文件", Checked = current.AutoReceiveFiles, BackColor = Theme.Surface }; auto.SetBounds(26, 316, 458, 42); body.Controls.Add(auto);
            ToggleSwitch autoRetry = new ToggleSwitch { Text = "断网/重启自动重试收发", AccessibleName = "自动重试收发", Checked = current.AutoRetryTransfers, BackColor = Theme.Surface, Top = 358 }; body.Controls.Add(autoRetry);
            ToggleSwitch autoDrop=new ToggleSwitch {Text="拖入文件自动发送",AccessibleName="拖入文件自动发送",Description="仅发本次拖入文件，不夹带草稿或已排队附件",Checked=current.AutoSendDroppedFiles,BackColor=Theme.Surface};autoDrop.SetBounds(26,520,458,52);body.Controls.Add(autoDrop);
            TextBox batchLimit=Input("单批文件上限（100–50000）",current.BatchFileLimit.ToString(),521,5);
            TextBox pendingLimit=Input("待处理文件上限（100–50000）",current.PendingFileLimit.ToString(),580,5);
            TextBox concurrentLimit=Input("同时接收文件数（1–6）",current.ConcurrentReceiveLimit.ToString(),620,1);
            TextBox folder = Input("文件保存文件夹", current.ReceiveFolder ?? AppSettings.DefaultReceiveFolder, 404, 240); folder.Parent.Width = 350;
            Button browse = Theme.Button("选择文件夹", delegate
            {
                using (FolderBrowserDialog dialog = new FolderBrowserDialog { Description = "选择飞Q接收文件的保存文件夹", SelectedPath = folder.Text, ShowNewFolderButton = true })
                    if (dialog.ShowDialog(this) == DialogResult.OK) folder.Text = dialog.SelectedPath;
            }, false); browse.SetBounds(386, 434, 96, 40); StyleAction(browse); body.Controls.Add(browse);
            Button reset = Theme.Button("恢复默认目录", delegate { folder.Text = AppSettings.DefaultReceiveFolder; }, false); reset.SetBounds(26, 486, 146, 36); StyleAction(reset); body.Controls.Add(reset);
            Button clearReceived = Theme.Button("清理已接收文件", null, false);
            clearReceived.AccessibleName = "清理已接收文件"; clearReceived.Enabled = cleanReceived != null;
            clearReceived.SetBounds(26, 740, 180, 40); StyleAction(clearReceived); body.Controls.Add(clearReceived);
            clearReceived.Click += async delegate {
                clearReceived.Enabled = false;
                try { await cleanReceived(this); }
                finally { if (!IsDisposed) clearReceived.Enabled = true; }
            };
            Label cleanHint = Theme.Label("仅清理飞Q登记的接收文件（含以前目录）；保留其他文件。", Theme.Small, Theme.Muted);
            cleanHint.Top = 741; cleanHint.Height = 54; cleanHint.AutoSize = false; body.Controls.Add(cleanHint);
            Button compactButton=Theme.Button("整理聊天记录索引",null,false);compactButton.Top=820;compactButton.Height=40;compactButton.Enabled=compactHistory!=null;StyleAction(compactButton);body.Controls.Add(compactButton);
            Button historyButton=Theme.Button("聊天记录保存、导入与导出",delegate{if(manageHistory!=null)manageHistory(this);},false);historyButton.Top=821;historyButton.Height=40;historyButton.Enabled=manageHistory!=null;StyleAction(historyButton);body.Controls.Add(historyButton);
            compactButton.Click+=async delegate {
                compactButton.Enabled=false;
                try {
                    HistoryCompactionResult result=await compactHistory();
                    if(!IsDisposed)using(var notice=new NoticeDialog("聊天记录整理完成","已整理 "+result.Conversations+" 个会话，释放 "+Theme.SizeText(result.BytesReleased)+"。消息顺序与删除标记已保留。"+(result.Backup==null?"":"\n原始坏行已保留在资料目录的恢复备份中。")))notice.ShowDialog(this);
                }catch(Exception failure){if(!IsDisposed)using(var notice=new NoticeDialog("整理未完成",failure.Message))notice.ShowDialog(this);}
                finally{if(!IsDisposed)compactButton.Enabled=true;}
            };
            Label info = Theme.Label("端口 " + port + " · 资料目录 " + dataPath, Theme.Small, Theme.Muted); info.SetBounds(26, 532, 458, 40); info.AutoEllipsis = true; body.Controls.Add(info);
            ToggleSwitch dark=new ToggleSwitch { Text="夜间模式",AccessibleName="夜间模式",Checked=current.DarkMode,BackColor=Theme.Surface }; dark.SetBounds(26,590,458,42);body.Controls.Add(dark);
            ToggleSwitch follow=new ToggleSwitch { Text="跟随系统主题",AccessibleName="跟随系统切换",Checked=current.FollowSystemTheme,BackColor=Theme.Surface };follow.Top=290;body.Controls.Add(follow);
            Action followTheme=delegate {dark.Enabled=!follow.Checked;if(follow.Checked)dark.Checked=Theme.SystemDark;};follow.CheckedChanged+=delegate {followTheme();if(refreshPresets!=null)refreshPresets();if(previewPanel!=null)previewPanel.Invalidate();};followTheme();
            string[] accentKeys = { "blue", "green", "purple", "amber", "rose", "slate" };
            string[] accentNames = { "经典蓝", "青绿色", "紫罗兰", "琥珀金", "绯樱粉", "墨韵灰" };
            int accentIndex = Math.Max(0, Array.IndexOf(accentKeys, Theme.NormalizeAccent(current.Accent)));
            ToggleSwitch diagnostics=new ToggleSwitch {Text="记录故障诊断",AccessibleName="记录故障诊断",Description="仅记时间与事件码（限 128 KiB），不含聊天与路径",Checked=current.DiagnosticsEnabled,BackColor=Theme.Surface};diagnostics.SetBounds(26,700,458,52);body.Controls.Add(diagnostics);
            Diagnostics journal=new Diagnostics(dataPath,()=>current.DiagnosticsEnabled);
            Button viewLog=Theme.Button("查看诊断记录",delegate {try {using(NoticeDialog dialog=new NoticeDialog("诊断记录（可选择复制）",journal.Read()))dialog.ShowDialog(this);}catch(Exception e){using(NoticeDialog dialog=new NoticeDialog("读取失败",e.Message))dialog.ShowDialog(this);}},false);viewLog.SetBounds(26,798,168,36);StyleAction(viewLog);body.Controls.Add(viewLog);
            Button clearLog=Theme.Button("清除诊断记录",delegate {try {journal.Clear();}catch(Exception e){using(NoticeDialog dialog=new NoticeDialog("清除失败",e.Message))dialog.ShowDialog(this);}},false);clearLog.SetBounds(204,798,168,36);StyleAction(clearLog);body.Controls.Add(clearLog);
            TableLayoutPanel accent = new TableLayoutPanel { ColumnCount = 3, RowCount = 2, Height = 104, AccessibleName = "主题颜色", Margin = new Padding(0, 4, 0, 10), BackColor = Theme.Surface };
            for (int r = 0; r < 2; r++) accent.RowStyles.Add(new RowStyle(SizeType.Percent, 50));
            Button[] choices = new Button[accentKeys.Length];
            Action refreshAccent = delegate { for (int i = 0; i < choices.Length; i++) { RoundedButton choice = (RoundedButton)choices[i]; choice.Text = accentNames[i]; choice.Swatch = Theme.Hex(Theme.PaletteHex(dark.Checked, accentKeys[i])[0]); choice.SwatchMarked = i == accentIndex; StyleChoice(choice, i == accentIndex); } };
            for (int i = 0; i < 3; i++) accent.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F / 3));
            for (int i = 0; i < choices.Length; i++)
            {
                int index = i;
                choices[i] = Theme.Button(accentNames[i], delegate { accentIndex = index; refreshAccent(); if (refreshPresets != null) refreshPresets(); }, false);
                choices[i].AccessibleName = accentNames[i];
                choices[i].Dock = DockStyle.Fill; choices[i].Margin = new Padding(3, 5, 3, 5); accent.Controls.Add(choices[i], i % 3, i / 3);
            }
            refreshAccent(); accent.Top = 638; body.Controls.Add(accent);
            backgroundMode=current.ChatBackground??"orbits"; backgroundPath=current.BackgroundImage??"";
            int messageSize=Math.Max(9,Math.Min(18,current.ChatFontSize));
            refreshPattern=delegate {}; refreshPresets=delegate {};
            TableLayoutPanel appearance=new TableLayoutPanel {ColumnCount=1,RowCount=6,Height=548,Top=292,AccessibleName="聊天外观",BackColor=Theme.Surface};
            appearance.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,100));
            foreach(int height in new[]{134,218,34,48,56,58})appearance.RowStyles.Add(new RowStyle(SizeType.Absolute,height));
            Panel preview=new BufferedPreviewPanel {Dock=DockStyle.Fill,Margin=new Padding(0,0,0,16),AccessibleName="主题预览"};previewPanel=preview;appearance.Controls.Add(preview,0,0);
            preview.Paint+=delegate(object sender,PaintEventArgs e){
                Graphics g=e.Graphics; g.SmoothingMode=SmoothingMode.AntiAlias; float scale=g.DpiX/96F;
                string[] hex=Theme.PaletteHex(dark.Checked,accentKeys[accentIndex]);
                Color blue=Theme.Hex(hex[0]),surface=Theme.Hex(hex[1]),ink=Theme.Hex(hex[2]);
                RectangleF rect=new RectangleF(.5F,.5F,Math.Max(2,preview.Width-1),Math.Max(2,preview.Height-1));
                float r=Math.Min(12*scale,Math.Min(rect.Width,rect.Height)/2F);
                using(GraphicsPath frame=Theme.RoundedF(rect,r)){
                    PaintPreviewBackdrop(g,frame,rect,hex,dark.Checked,backgroundMode,scale);
                    using(Font font=new Font(Theme.Body.FontFamily,messageSize)) {
                        Rectangle left,right; PreviewBounds(g,preview.ClientSize,font,out left,out right);
                        Rectangle leftDrop=left; leftDrop.Offset(0,Math.Max(1,(int)Math.Round(scale)));
                        Rectangle rightDrop=right; rightDrop.Offset(0,Math.Max(1,(int)Math.Round(scale)));
                        using(SolidBrush shadow=new SolidBrush(Color.FromArgb(dark.Checked?36:14,Color.Black))){
                            using(GraphicsPath p=Theme.Rounded(leftDrop,10))g.FillPath(shadow,p);
                            using(GraphicsPath p=Theme.Rounded(rightDrop,10))g.FillPath(shadow,p);
                        }
                        using(GraphicsPath path=Theme.Rounded(left,10))using(SolidBrush b=new SolidBrush(surface))g.FillPath(b,path);
                        using(GraphicsPath path=Theme.Rounded(right,10))using(SolidBrush b=new SolidBrush(Theme.Blend(blue,surface,dark.Checked?.42F:.15F)))g.FillPath(b,path);
                        TextFormatFlags flags=TextFormatFlags.HorizontalCenter|TextFormatFlags.VerticalCenter|TextFormatFlags.SingleLine|TextFormatFlags.NoPrefix;
                        TextRenderer.DrawText(g,"今天也保持联系",font,left,ink,flags);TextRenderer.DrawText(g,"消息与输入字号预览",font,right,ink,flags);
                    }
                    using(Pen outline=new Pen(dark.Checked?Color.FromArgb(30,Color.White):Color.FromArgb(24,20,32,48),1F))g.DrawPath(outline,frame);
                }
            };
            TableLayoutPanel presets=new TableLayoutPanel {Dock=DockStyle.Fill,ColumnCount=2,RowCount=4,Margin=new Padding(0,0,0,6),BackColor=Theme.Surface};
            for(int i=0;i<2;i++)presets.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,50));
            for(int i=0;i<4;i++)presets.RowStyles.Add(new RowStyle(SizeType.Percent,25));
            string[] presetNames={"晴空 · 经典","薄荷 · 日间","暖阳 · 日间","绯樱 · 日间","深海 · 夜间","森幽 · 夜间","暮紫 · 夜间","石墨 · 夜间"};
            string[] presetAccents={"blue","green","amber","rose","blue","green","purple","slate"};
            bool[] presetDark={false,false,false,false,true,true,true,true};
            string[] presetPatterns={"orbits","lines","aurora","orbits","orbits","lines","aurora","grid"};
            Button[] presetButtons=new Button[presetNames.Length];
            refreshPresets=delegate {
                string activeAccent=accentKeys[accentIndex];
                for(int j=0;j<presetButtons.Length;j++) {
                    bool matched=!follow.Checked && dark.Checked==presetDark[j] && activeAccent==presetAccents[j] && backgroundMode==presetPatterns[j];
                    StyleChoice(presetButtons[j],matched);
                }
            };
            for(int i=0;i<presetNames.Length;i++){int choice=i;Button pick=Theme.Button(presetNames[i],delegate {follow.Checked=false;dark.Checked=presetDark[choice];accentIndex=Math.Max(0,Array.IndexOf(accentKeys,presetAccents[choice]));SelectBackground(presetPatterns[choice]);refreshAccent();refreshPresets();preview.Invalidate();},false);string[] presetHex=Theme.PaletteHex(presetDark[i],presetAccents[i]);((RoundedButton)pick).Swatch=Theme.Hex(presetHex[0]);((RoundedButton)pick).SwatchBase=PaletteWall(presetHex);pick.Dock=DockStyle.Fill;pick.Margin=new Padding(i%2==0?0:6,0,i%2==0?6:0,12);presetButtons[i]=pick;presets.Controls.Add(pick,i%2,i/2);}appearance.Controls.Add(presets,0,1);
            Label sizeLabel=Theme.Label("聊天字号 · "+messageSize+" pt",Theme.Body,Theme.Ink);sizeLabel.Dock=DockStyle.Fill;sizeLabel.Margin=new Padding(0,4,0,0);appearance.Controls.Add(sizeLabel,0,2);
            ThemedSlider sizeSlider=new ThemedSlider {Minimum=9,Maximum=18,Value=messageSize,Dock=DockStyle.Fill,AccessibleName="聊天字号",BackColor=Theme.Surface};sizeSlider.ValueChanged+=delegate {messageSize=sizeSlider.Value;sizeLabel.Text="聊天字号 · "+messageSize+" pt";preview.Invalidate();};appearance.Controls.Add(sizeSlider,0,3);
            TableLayoutPanel patterns=new TableLayoutPanel {Dock=DockStyle.Fill,ColumnCount=5,RowCount=1,Margin=new Padding(0,2,0,10),BackColor=Theme.Surface};
            string[] patternNames={"纯色","星环","流线","网格","极光"},patternKeys={"none","orbits","lines","grid","aurora"};
            Button[] patternButtons=new Button[patternKeys.Length];
            refreshPattern=delegate {for(int j=0;j<patternKeys.Length;j++){patternButtons[j].Text=(backgroundMode==patternKeys[j]?"✓ ":"")+patternNames[j];StyleChoice(patternButtons[j],backgroundMode==patternKeys[j]);}if(image!=null){image.Text=backgroundMode=="image"?"背景图片 · "+System.IO.Path.GetFileName(backgroundPath):"选择背景图片…";StyleChoice(image,backgroundMode=="image");}};
            for(int i=0;i<patternKeys.Length;i++){int choice=i;patterns.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,100F/patternKeys.Length));patternButtons[i]=Theme.Button(patternNames[i],delegate{SelectBackground(patternKeys[choice]);},false);patternButtons[i].Dock=DockStyle.Fill;patternButtons[i].Margin=new Padding(i==0?0:6,0,i==patternKeys.Length-1?0:6,0);patterns.Controls.Add(patternButtons[i],i,0);}refreshPattern();appearance.Controls.Add(patterns,0,4);
            image=Theme.Button(backgroundMode=="image"?"已选择背景图片 · 更换":"选择背景图片…",async delegate {
                using(OpenFileDialog picker=new OpenFileDialog {Title="选择聊天背景（不超过 20 MiB）",Filter="图片|*.jpg;*.jpeg;*.png;*.bmp;*.gif",CheckFileExists=true})if(picker.ShowDialog(this)==DialogResult.OK){
                    Activate();
                    string chosen=picker.FileName;
                    await ImportBackgroundAsync(chosen,System.Threading.Tasks.Task.Run(delegate {using(Bitmap validated=ChatWallpaper.Load(chosen)){}}));
                } else Activate();
            },false);image.AutoEllipsis=true;image.Dock=DockStyle.Fill;image.Margin=new Padding(0,0,0,8);refreshPattern();refreshPresets();appearance.Controls.Add(image,0,5);body.Controls.Add(appearance);
            dark.CheckedChanged+=delegate {refreshAccent();refreshPresets();preview.Invalidate();};foreach(Button choice in choices)choice.Click+=delegate{preview.Invalidate();};
            // 错误提示独占一行并以柔和浅红胶囊呈现；空 Label 也会遮住兄弟控件，不能与按钮使用重叠坐标。
            Label error = Theme.Label("", Theme.Small, Theme.DangerInk); error.Dock = DockStyle.Fill; error.Padding = new Padding(10, 2, 10, 2); error.AutoEllipsis = true; error.Visible = false; error.AccessibleName = "设置错误"; footer.Controls.Add(error);
            footer.Paint += delegate(object sender, PaintEventArgs e) {
                using (Pen pen = new Pen(Color.FromArgb(Theme.Dark ? 24 : 18, Theme.Ink))) e.Graphics.DrawLine(pen, 0, 0, footer.Width, 0);
                if (error.Visible && error.Width > 8 && error.Height > 8) {
                    e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                    RectangleF pill = RectangleF.Inflate(error.Bounds, 0, -2);
                    if (pill.Width > 8 && pill.Height > 8)
                        using (GraphicsPath path = Theme.RoundedF(pill, 8)) {
                            using (SolidBrush b = new SolidBrush(Theme.DangerSurface)) e.Graphics.FillPath(b, path);
                            using (Pen rim = new Pen(Color.FromArgb(Theme.Dark ? 72 : 46, Theme.Danger), 1F)) e.Graphics.DrawPath(rim, path);
                        }
                }
            };
            connectionPort.TextChanged += delegate { if(error.Text.StartsWith("端口",StringComparison.Ordinal))error.Text=""; };
            FlowLayoutPanel actionRow = new FlowLayoutPanel { Dock = DockStyle.Bottom, Height = 40, FlowDirection = FlowDirection.RightToLeft, WrapContents = false, Margin = Padding.Empty, BackColor = Theme.Canvas };
            footer.Controls.Add(actionRow);
            error.TextChanged += delegate {
                error.Visible = error.Text.Length > 0;
                float scale = actionRow.Height / 40F;
                int detail = TextRenderer.MeasureText(error.Text, error.Font, new Size(Math.Max(1, footer.Width - footer.Padding.Horizontal - 20), 0), TextFormatFlags.WordBreak | TextFormatFlags.NoPrefix).Height;
                footer.Height = actionRow.Height + footer.Padding.Vertical + (error.Visible ? Math.Max((int)(36 * scale), detail + (int)(14 * scale)) : (int)(4 * scale));
                footer.Invalidate();
            };
            Button cancel = Theme.Button("取消", delegate { DialogResult = DialogResult.Cancel; }, false); cancel.Size = new Size(90, 38); StyleAction(cancel); CancelButton = cancel;
            save = Theme.Button("保存", delegate
            {
                if (String.IsNullOrWhiteSpace(name.Text)) { error.Text = "昵称不能为空"; SelectTab(0); name.Focus(); return; }
                int selectedPort;
                if (!Int32.TryParse(connectionPort.Text.Trim(), System.Globalization.NumberStyles.None, System.Globalization.CultureInfo.InvariantCulture, out selectedPort) || selectedPort < 1024 || selectedPort > 65535)
                { error.Text = "端口须为 1024–65535 的整数"; SelectTab(0); connectionPort.Focus(); return; }
                int selectedBatch,selectedPending;
                if(!Int32.TryParse(batchLimit.Text.Trim(),out selectedBatch)||selectedBatch<AppSettings.MinFileLimit||selectedBatch>AppSettings.MaxFileLimit)
                {error.Text="单批文件上限须为 100–50000 的整数";SelectTab(2);batchLimit.Focus();return;}
                if(!Int32.TryParse(pendingLimit.Text.Trim(),out selectedPending)||selectedPending<AppSettings.MinFileLimit||selectedPending>AppSettings.MaxFileLimit)
                {error.Text="待处理文件上限须为 100–50000 的整数";SelectTab(2);pendingLimit.Focus();return;}
                int selectedConcurrent;
                if(!Int32.TryParse(concurrentLimit.Text.Trim(),System.Globalization.NumberStyles.None,System.Globalization.CultureInfo.InvariantCulture,out selectedConcurrent)||selectedConcurrent<1||selectedConcurrent>6)
                {error.Text="同时接收文件数须为 1–6 的整数";SelectTab(2);concurrentLimit.Focus();return;}
                if (!MainForm.ValidMainWindowHotkey(mainHotkey))
                { error.Text = "快捷键须包含 Ctrl 或 Alt；不可使用 F12 或 Ctrl+Alt+Delete"; SelectTab(0); mainHotkeyInput.Focus(); return; }
                try
                {
                    string path = ReceiveStorage.Folder(folder.Text); ReceiveStorage.ValidateWritable(path);
                    AppSettings candidate = new AppSettings { Port = selectedPort, Avatar = avatarValue, Nickname = Protocol.Field(name.Text.Trim()), Group = String.IsNullOrWhiteSpace(group.Text) ? "我的局域网" : Protocol.Field(group.Text.Trim()), Signature = current.Signature, CloseToTray = close.Checked, StartWithWindows = startup.Checked, Notifications = notifications.Checked,DiagnosticsEnabled = diagnostics.Checked, AutoSendDroppedFiles=autoDrop.Checked, AutoReceiveFiles = auto.Checked, AutoRetryTransfers = autoRetry.Checked, ReceiveFolder = path, ChatFontSize=messageSize,ChatBackground=backgroundMode,BackgroundImage=backgroundPath,DarkMode=dark.Checked, FollowSystemTheme=follow.Checked, Accent=accentKeys[accentIndex],
                        BatchFileLimit = selectedBatch, PendingFileLimit = selectedPending, ConcurrentReceiveLimit = selectedConcurrent, MainWindowHotkey = (int)mainHotkey,AllowLanClipboardPush=current.AllowLanClipboardPush };
                    string hotkeyError = applyHotkey == null ? null : applyHotkey(mainHotkey);
                    if (hotkeyError != null) { error.Text = hotkeyError; SelectTab(0); mainHotkeyInput.Focus(); return; }
                    Value = candidate;
                    DialogResult = DialogResult.OK;
                }
                catch (Exception e) { error.Text = "保存目录不可用：" + e.Message; SelectTab(2); folder.Focus(); }
            }, true); save.Size = new Size(92, 38); save.Margin = Padding.Empty; ((RoundedButton)save).Radius = 8; ((RoundedButton)save).Raised = true; cancel.Margin = new Padding(0, 0, 10, 0); actionRow.Controls.Add(save); actionRow.Controls.Add(cancel); AcceptButton = save;
            // 页面只创建一次，切换仅改变可见性，尚未保存的控件状态不会丢失。
            dark.Top = 290; accent.Top = 291; info.Top = 900;
            Control[] fields = body.Controls.Cast<Control>().OrderBy(c => c.Top).ToArray();
            body.Controls.Clear();
            for(int i=0;i<pages.Length;i++) {
                pages[i]=new SettingsCardPage {FlowDirection=FlowDirection.TopDown,WrapContents=false,AutoSize=true,AutoSizeMode=AutoSizeMode.GrowAndShrink,Padding=new Padding(22,4,22,26),Visible=false,AccessibleName="设置内容："+tabNames[i],BackColor=Theme.Canvas};
                body.Controls.Add(pages[i]);
            }
            // 卡片内控件左右统一内缩；首末控件按自身留白补足上下内边距（开关上下自带留白，输入框四周留有聚焦光晕）。
            const int cardInset = 18, inputHalo = 3;
            Func<Control, int> cardPad = c => c is ToggleSwitch ? 8 : c is RoundedInputBase || c.Controls.OfType<RoundedInputBase>().Any() ? 16 - inputHalo : 16;
            int page=0;
            foreach (Control field in fields)
            {
                if(field==dark)page=1;
                else if(field==auto||field==clearReceived||field==cleanHint||field==compactButton||field==historyButton)page=2;
                else if(field==diagnostics||field==info||field==viewLog||field==clearLog)page=3;
                SettingsCardPage layout=(SettingsCardPage)pages[page];
                if (field == reset || field == clearLog) continue;
                Control row = field;
                if (field == browse)
                {
                    TableLayoutPanel actions = new TableLayoutPanel { ColumnCount = 2, RowCount = 1, Height = 40, Margin = new Padding(cardInset, 4, cardInset, 6), BackColor = Theme.Surface };
                    actions.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50)); actions.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
                    browse.Dock = reset.Dock = DockStyle.Fill;
                    browse.Margin = new Padding(0, 0, 6, 0); reset.Margin = new Padding(6, 0, 0, 0); actions.Controls.Add(browse, 0, 0); actions.Controls.Add(reset, 1, 0); row = actions;
                }
                else if (field == viewLog)
                {
                    TableLayoutPanel logActions = new TableLayoutPanel { ColumnCount = 2, RowCount = 1, Height = 40, Margin = new Padding(cardInset, 4, cardInset, 6), BackColor = Theme.Surface };
                    logActions.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50)); logActions.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
                    viewLog.Dock = clearLog.Dock = DockStyle.Fill;
                    viewLog.Margin = new Padding(0, 0, 6, 0); clearLog.Margin = new Padding(6, 0, 0, 0); logActions.Controls.Add(viewLog, 0, 0); logActions.Controls.Add(clearLog, 1, 0); row = logActions;
                }
                else
                {
                    string section = field == fields[0] ? "个人资料" : field is Label && field.Text == "端口" ? "连接" : field == close ? "消息与窗口" : field == auto ? "文件接收" : field == clearReceived ? "存储管理" : field == autoDrop ? "文件发送" : field == dark ? "主题与配色" : field == appearance ? "预览与背景" : field == diagnostics ? "故障诊断" : field == info ? "本机信息" : null;
                    if (section != null) {
                        Label heading = Theme.Label(section, Theme.Section, Theme.Muted); heading.Height = 22; heading.Margin = new Padding(4, layout.Controls.Count>0?22:2, 4, 8); layout.Controls.Add(heading);
                        layout.Cards.Add(new System.Collections.Generic.List<Control>());
                    }
                    if(field is Label && field != info && field != cleanHint && field != portHint) field.Height=20;
                    if(field is ToggleSwitch) field.Height=((ToggleSwitch)field).PreferredHeightFor(458);
                    field.Margin = new Padding(cardInset, 0, cardInset, field is Label ? 2 : 6);
                    // 描边输入框四周含聚焦光晕：外边距扣掉光晕宽度，可见外框与标签文字、按钮左右对齐，上下间距与其它设置项一致。
                    if (field is RoundedInputBase) field.Margin = new Padding(cardInset - inputHalo, 0, cardInset - inputHalo, 6 - inputHalo);
                    else if (field.Controls.OfType<RoundedInputBase>().Any()) field.Margin = new Padding(cardInset - inputHalo, 0, cardInset, 6 - inputHalo);
                    // 主题色按钮各自带 3 像素外边距，整组外扩同样宽度，按钮外缘与下方预览、预设对齐。
                    else if (field == accent) field.Margin = new Padding(cardInset - 3, 2, cardInset - 3, 6);
                    // 直接放在页面里的圆角按钮会用页面底色清角；套一层卡片色容器，圆角外露出的是卡片而不是页面底色。
                    if (field == clearReceived || field == compactButton || field==historyButton) { Panel holder = new Panel { Height = field.Height, Margin = field.Margin, BackColor = Theme.Surface }; field.Dock = DockStyle.Fill; field.Margin = Padding.Empty; holder.Controls.Add(field); row = holder; }
                }
                layout.Controls.Add(row); layout.Cards[layout.Cards.Count - 1].Add(row);
            }
            foreach (SettingsCardPage layout in pages)
                foreach (System.Collections.Generic.List<Control> card in layout.Cards) {
                    Control first = card[0], last = card[card.Count - 1];
                    first.Margin = new Padding(first.Margin.Left, cardPad(first), first.Margin.Right, first.Margin.Bottom);
                    last.Margin = new Padding(last.Margin.Left, last.Margin.Top, last.Margin.Right, cardPad(last));
                }
            // 侧栏：4 个分类自上而下排列，右侧细线与底栏顶线自然交汇。
            for(int i=0;i<tabs.Length;i++) {
                int index=i;
                tabs[i]=new SettingsTabButton {Text=tabNames[i],Icon=tabIcons[i],AccessibleName="设置标签："+tabNames[i]};
                tabs[i].SetBounds(0, 14+i*48, nav.Width-1, 44);
                tabs[i].Click+=delegate {SelectTab(index);};
                tabs[i].KeyDown+=delegate(object sender,KeyEventArgs e){if(e.KeyCode==Keys.Left||e.KeyCode==Keys.Right||e.KeyCode==Keys.Up||e.KeyCode==Keys.Down){int step=e.KeyCode==Keys.Right||e.KeyCode==Keys.Down?1:3;int next=(selectedTab+step)%4;SelectTab(next);tabs[next].Focus();e.Handled=true;}};
                nav.Controls.Add(tabs[i]);
            }
            string appVersion = typeof(SettingsDialog).Assembly.GetName().Version.ToString(3);
            Label navFooter=Theme.Label("飞Q 设置 · " + appVersion,Theme.Small,Theme.Muted); navFooter.SetBounds(22, nav.Height-36, nav.Width-34, 22); navFooter.Anchor=AnchorStyles.Left|AnchorStyles.Bottom; nav.Controls.Add(navFooter);
            applyDynamicRoles = delegate {
                if (IsDisposed) return;
                Color inputBack = Theme.Dark ? Theme.Canvas : Theme.SurfaceContainerLow;
                foreach (RoundedInput box in outlinedInputs) { box.Input.BackColor = inputBack; box.Invalidate(); }
                Color actionBack = Theme.Dark ? Theme.SurfaceContainerLow : Theme.Surface;
                foreach (RoundedButton btn in actionButtons) { btn.BackColor = actionBack; btn.ForeColor = Theme.Ink; btn.Border = Theme.OutlineVariant; btn.Invalidate(); }
                refreshAccent(); refreshPresets(); refreshPattern();
                nav.Invalidate(); footer.Invalidate(); preview.Invalidate();
                foreach (FlowLayoutPanel layout in pages) layout.Invalidate();
            };
            onThemeChanged = delegate { applyDynamicRoles(); };
            Theme.Changed += onThemeChanged;
            applyDynamicRoles();
            Action fit = delegate {
                foreach(FlowLayoutPanel layout in pages) {
                    layout.SuspendLayout();
                    foreach (Control field in layout.Controls) {
                        // 按页面内边距与各自外边距计算宽度：卡片内控件等宽，并为右侧覆盖滚动条预留系统滚动条宽度。
                        int width = Math.Max(160, body.Width - SystemInformation.VerticalScrollBarWidth - layout.Padding.Horizontal - field.Margin.Horizontal);
                        field.Width = width;
                        ToggleSwitch toggle = field as ToggleSwitch;
                        if(toggle != null) field.Height = toggle.PreferredHeightFor(width);
                        else if(field == info || field == cleanHint || field == portHint)
                            field.Height = TextRenderer.MeasureText(field.Text, field.Font, new Size(width, Int32.MaxValue), TextFormatFlags.WordBreak | TextFormatFlags.TextBoxControl | TextFormatFlags.NoPrefix).Height + 4;
                    }
                    layout.ResumeLayout(true);
                    layout.Invalidate();
                }
            };
            body.SizeChanged += delegate { fit(); }; fit();SelectTab((int)initialPage);
            // 系统滚动条换成右缘覆盖式细滚动条；内容宽度仍预留系统滚动条宽度，覆盖层落在这段空白上。
            body.AttachRail();
        }
        // 预览底色取壁纸四个取色点的平均值；主题预设色板的底色半圆同样使用该色。
        private static Color PaletteWall(string[] hex)
        {
            Color w0=Theme.Hex(hex[6]),w1=Theme.Hex(hex[7]),w2=Theme.Hex(hex[8]),w3=Theme.Hex(hex[9]);
            return Color.FromArgb((w0.R+w1.R+w2.R+w3.R)/4,(w0.G+w1.G+w2.G+w3.G)/4,(w0.B+w1.B+w2.B+w3.B)/4);
        }
        // 局部绘制预览背景与轻量底纹，不修改全局 Theme，避免污染主窗口或其他已开页面。
        private static void PaintPreviewBackdrop(Graphics g, GraphicsPath clipPath, RectangleF rect, string[] hex, bool previewDark, string pattern, float scale)
        {
            Color wall = PaletteWall(hex), c0 = Theme.Hex(hex[6]), c1 = Theme.Hex(hex[7]), c2 = Theme.Hex(hex[8]), c3 = Theme.Hex(hex[9]), blue = Theme.Hex(hex[0]);
            GraphicsState state = g.Save();
            try
            {
                g.SetClip(clipPath, CombineMode.Intersect);
                if (pattern == "none")
                {
                    using (SolidBrush b = new SolidBrush(wall)) g.FillRectangle(b, rect);
                    return;
                }
                using (LinearGradientBrush grad = new LinearGradientBrush(rect, c0, c3, 35F))
                {
                    ColorBlend blend = new ColorBlend { Colors = new[] { c0, c1, c2, c3 }, Positions = new[] { 0F, .36F, .68F, 1F } };
                    grad.InterpolationColors = blend;
                    g.FillRectangle(grad, rect);
                }
                Color motif = previewDark ? Color.FromArgb(26, 255, 255, 255) : Color.FromArgb(28, Theme.Blend(Color.Black, blue, .55F));
                if (pattern == "lines")
                {
                    using (Pen pen = new Pen(motif, Math.Max(1F, 1.2F * scale)))
                    {
                        float gap = 22 * scale;
                        for (int row = 0; row * gap < rect.Height + gap; row++)
                        {
                            PointF[] pts = new PointF[16];
                            for (int i = 0; i < pts.Length; i++)
                            {
                                float t = (float)i / (pts.Length - 1);
                                float x = rect.Left + t * rect.Width;
                                float y = rect.Top + row * gap + (float)Math.Sin(t * Math.PI * 2.5 + row * .8) * 6 * scale;
                                pts[i] = new PointF(x, y);
                            }
                            g.DrawCurve(pen, pts, .5F);
                        }
                    }
                }
                else if (pattern == "grid")
                {
                    float cell = Math.Max(16F, 22 * scale);
                    using (Pen pen = new Pen(motif, Math.Max(1F, scale)))
                    {
                        for (float x = rect.Left + cell; x < rect.Right; x += cell) g.DrawLine(pen, x, rect.Top, x, rect.Bottom);
                        for (float y = rect.Top + cell; y < rect.Bottom; y += cell) g.DrawLine(pen, rect.Left, y, rect.Right, y);
                    }
                }
                else if (pattern == "aurora")
                {
                    using (SolidBrush glow0 = new SolidBrush(Color.FromArgb(previewDark ? 42 : 48, c1)))
                    using (SolidBrush glow1 = new SolidBrush(Color.FromArgb(previewDark ? 36 : 42, c3)))
                    using (Pen ring = new Pen(motif, Math.Max(1F, 1.2F * scale)))
                    {
                        g.FillEllipse(glow0, rect.Left - rect.Width * .1F, rect.Top - rect.Height * .2F, rect.Width * .68F, rect.Height * .85F);
                        g.FillEllipse(glow1, rect.Left + rect.Width * .42F, rect.Top + rect.Height * .25F, rect.Width * .72F, rect.Height * .88F);
                        g.DrawEllipse(ring, rect.Left + rect.Width * .04F, rect.Top + rect.Height * .08F, rect.Width * .62F, rect.Height * .78F);
                    }
                }
                else if (pattern == "orbits")
                {
                    using (Pen ring = new Pen(motif, Math.Max(1F, 1.15F * scale)))
                    using (SolidBrush dot = new SolidBrush(motif))
                    {
                        g.DrawEllipse(ring, rect.Left + 18 * scale, rect.Top - 22 * scale, 74 * scale, 74 * scale);
                        g.DrawEllipse(ring, rect.Right - 96 * scale, rect.Bottom - 56 * scale, 82 * scale, 82 * scale);
                        g.FillEllipse(dot, rect.Left + 74 * scale, rect.Top + 18 * scale, 4 * scale, 4 * scale);
                        g.FillEllipse(dot, rect.Right - 36 * scale, rect.Top + 26 * scale, 4.5F * scale, 4.5F * scale);
                        g.FillEllipse(dot, rect.Left + 26 * scale, rect.Bottom - 22 * scale, 3.5F * scale, 3.5F * scale);
                    }
                }
            }
            finally { g.Restore(state); }
        }
        internal static void PreviewBounds(Graphics graphics, Size area, Font font, out Rectangle left, out Rectangle right)
        {
            float scale = graphics.DpiY / 96F;
            Size text = TextRenderer.MeasureText(graphics,"消息与输入字号预览",font,Size.Empty,TextFormatFlags.SingleLine|TextFormatFlags.NoPrefix);
            int height = Math.Max(text.Height,(int)Math.Ceiling(font.GetHeight(graphics))) + (int)Math.Round(6 * scale);
            int gap = Math.Max(0, Math.Min((int)Math.Round(8 * scale), area.Height - height * 2));
            int top = Math.Max(0,(area.Height - height * 2 - gap) / 2);
            int inset = (int)Math.Round(12 * scale), available = Math.Max(1, area.Width - inset * 2);
            int width = Math.Min(available, Math.Max(text.Width + inset, available - (int)Math.Round(64 * scale)));
            left = new Rectangle(inset,top,width,height);
            right = new Rectangle(area.Width - inset - width,top + height + gap,width,height);
        }
        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                if (onThemeChanged != null) { Theme.Changed -= onThemeChanged; onThemeChanged = null; }
                titleFont.Dispose();
            }
            base.Dispose(disposing);
        }
        private void SelectBackground(string pattern)
        {
            backgroundVersion++; backgroundMode=pattern; image.Enabled=save.Enabled=true; refreshPattern();
            if (refreshPresets != null) refreshPresets();
            if (previewPanel != null) previewPanel.Invalidate();
        }
        private bool CurrentBackground(int version) { return !IsDisposed && !Disposing && Visible && backgroundVersion==version; }
        internal async System.Threading.Tasks.Task ImportBackgroundAsync(string path,System.Threading.Tasks.Task validation)
        {
            int version=++backgroundVersion; image.Enabled=save.Enabled=false; image.Text="读取背景图片中…";
            try {
                await validation;
                if(CurrentBackground(version)) { backgroundPath=path; SelectBackground("image"); }
            }
            catch(Exception error) {
                if(CurrentBackground(version)) using(NoticeDialog notice=new NoticeDialog("无法使用图片",error.Message)) notice.ShowDialog(this);
            }
            finally {
                if(CurrentBackground(version)) { image.Enabled=save.Enabled=true; refreshPattern(); if (refreshPresets != null) refreshPresets(); if (previewPanel != null) previewPanel.Invalidate(); }
            }
        }
        protected override void OnLoad(EventArgs e) { base.OnLoad(e); Height = Math.Min(Height, Screen.FromControl(this).WorkingArea.Height - 24); }
        private TextBox Input(string title, string value, int y, int max)
        {
            Label label = Theme.Label(title, Theme.Small, Theme.Muted); label.SetBounds(26, y, 458, 24); body.Controls.Add(label);
            // 描边输入框：高度含上下各约 3 像素的聚焦光晕，可见外框仍约 40 像素；深色用 Canvas 营造内凹槽，浅色用 SurfaceContainerLow。
            RoundedInput input = new RoundedInput { Outlined = true }; input.SetBounds(26, y + 28, 458, 46); input.Input.BackColor = Theme.Dark ? Theme.Canvas : Theme.SurfaceContainerLow; input.Input.Text = value; input.Input.MaxLength = max; input.Input.AccessibleName = title; outlinedInputs.Add(input); body.Controls.Add(input); return input.Input;
        }
        // 设置页操作按钮：浅色为纯白细边框加底缘投影，深色为微凸容器底色，与内凹输入框形成直观对比。
        private void StyleAction(Button button)
        {
            DialogLayout.StyleSecondary(button); RoundedButton rounded = button as RoundedButton;
            if (rounded != null) { rounded.Raised = true; rounded.BackColor = Theme.Dark ? Theme.SurfaceContainerLow : Theme.Surface; actionButtons.Add(rounded); }
        }
        private static void StyleChoice(Button button, bool selected)
        {
            RoundedButton rounded = button as RoundedButton; if (rounded == null) return;
            rounded.BackColor = selected ? Theme.Sky : (Theme.Dark ? Theme.SurfaceContainerLow : Theme.Surface);
            rounded.ForeColor = selected ? Theme.OnPrimaryContainer : Theme.Ink;
            rounded.Border = selected ? Theme.Blue : Theme.OutlineVariant; rounded.Radius = 8; rounded.Invalidate();
        }
    }
    public sealed class HistoryDialog : ModernWindow
    {
        internal ChatRecord LocatedRecord { get; private set; }
        private System.Threading.CancellationTokenSource reading;
        private readonly MainForm main;
        private readonly ToolTip tips=new ToolTip();
        private readonly Timer sizeSave=new Timer{Interval=500};
        private bool loaded;
        private WindowPlacement placement;
        public HistoryDialog(LocalStore store, Peer peer, MainForm main = null,string initialQuery="",bool categories=false)
        {
            this.main=main;
            Text = "聊天记录 · " + peer.DisplayName; UseSecondaryChrome();ShowInTaskbar=false; ClientSize = new Size(960, 680); MinimumSize = new Size(560, 480); StartPosition = FormStartPosition.CenterParent;
            sizeSave.Tick+=delegate{sizeSave.Stop();SaveSize();};
            SizeChanged+=delegate{if(!loaded||WindowState==FormWindowState.Minimized)return;Rectangle bounds=WindowState==FormWindowState.Normal?Bounds:RestoreBounds;placement=new WindowPlacement{Width=bounds.Width,Height=bounds.Height};sizeSave.Stop();sizeSave.Start();};
            Surface.BackColor = Theme.Wallpaper;
            Panel top = new Panel { Dock = DockStyle.Top, Height = 88, Padding = new Padding(22, 10, 22, 10), BackColor = Theme.Surface };
            Label summary=Theme.Label("",Theme.Small,Theme.Muted);summary.Dock=DockStyle.Bottom;summary.Height=24;summary.AccessibleName="聊天记录搜索结果";top.Controls.Add(summary);
            TableLayoutPanel searchRow=new TableLayoutPanel{Dock=DockStyle.Fill,ColumnCount=2,RowCount=1,Margin=Padding.Empty,Padding=Padding.Empty};
            searchRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,100));searchRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute,270));searchRow.RowStyles.Add(new RowStyle(SizeType.Percent,100));top.Controls.Add(searchRow);searchRow.BringToFront();
            SearchBox input = new SearchBox { Dock = DockStyle.Fill,Margin=Padding.Empty }; input.Input.AccessibleName = "搜索聊天记录"; input.Input.MaxLength=200;input.Placeholder = "搜索消息或文件名";searchRow.Controls.Add(input,0,0);
            input.Input.Text=initialQuery;
            BubbleHistory body = new BubbleHistory { Dock = DockStyle.Fill, Margin = new Padding(10), BackColor = Theme.Wallpaper, RecordLimit=500, CharacterLimit=Int32.MaxValue };
            if (main != null)
            {
                body.IsPathMissing = main.IsLocalFileMissing;
                body.MissingFileDetected += (record, path) => main.ReportMissingLocalFile(record, path);
                Action<string[]> refresh = paths => { if (!body.IsDisposed) body.NotifyLocalFilesChanged(paths); };
                main.LocalFilesChanged += refresh;
                body.Disposed += delegate { main.LocalFilesChanged -= refresh; };
            }
            body.RecordActivated += delegate(ChatRecord record) {LocatedRecord=record;DialogResult=DialogResult.OK;};
            Panel frame = new Panel { Dock = DockStyle.Fill, Padding = new Padding(10, 0, 10, 10), BackColor = Theme.Wallpaper }; frame.Controls.Add(body); Surface.Controls.Add(frame); Surface.Controls.Add(top);
            int category=categories?1:0;
            MediaBrowserGrid mediaGrid=new MediaBrowserGrid{Visible=false,BackColor=Theme.SurfaceContainerLow};frame.Controls.Add(mediaGrid);
            FlowLayoutPanel categoryTabs=new FlowLayoutPanel{Dock=DockStyle.Fill,Padding=new Padding(12,2,0,2),Margin=Padding.Empty,BackColor=Theme.Surface,WrapContents=false};searchRow.Controls.Add(categoryTabs,1,0);
            Panel pageBar=new Panel {Dock=DockStyle.Bottom, Height=54, Padding=new Padding(18,9,18,9), Visible=false, BackColor=Theme.Surface};
            pageBar.Paint+=delegate(object sender,PaintEventArgs e){using(Pen line=new Pen(Theme.Line))e.Graphics.DrawLine(line,0,0,pageBar.Width,0);};
            FlowLayoutPanel pages=new FlowLayoutPanel {Dock=DockStyle.Fill, Padding=Padding.Empty, Margin=Padding.Empty, WrapContents=false, BackColor=Theme.Surface};
            FlowLayoutPanel numbers=new FlowLayoutPanel {AutoSize=true,WrapContents=false,Margin=Padding.Empty,BackColor=Theme.Surface};pages.Controls.Add(numbers);
            int page=0,totalPages=0;Action render=null;
            string[] names={"全部记录","图片 / 视频","文件","链接"},glyphs={"history","image","folder","link"};
            for(int index=0;index<names.Length;index++){
                int selected=index;
                Button tab=Theme.IconButton(glyphs[index],names[index],delegate{category=selected;page=0;render();},false);
                tab.Margin=new Padding(0,0,4,0);tips.SetToolTip(tab,names[index]);categoryTabs.Controls.Add(tab);
            }
            EventHandler fitSearch=delegate{
                int buttonsWidth=categoryTabs.Padding.Horizontal+categoryTabs.Controls.Cast<Control>().Sum(button=>button.Width+button.Margin.Horizontal);
                float width=Math.Max(buttonsWidth,searchRow.ClientSize.Width*.3F);
                if(Math.Abs(searchRow.ColumnStyles[1].Width-width)>.5F)searchRow.ColumnStyles[1].Width=width;
            };
            searchRow.SizeChanged+=fitSearch;Shown+=fitSearch;
            RoundedInput destinationShell=new RoundedInput {Width=74,Height=34,Padding=new Padding(10,0,10,0),Margin=new Padding(10,1,6,0)};
            TextBox destination=destinationShell.Input;destination.Text="1";destination.MaxLength=6;destination.TextAlign=HorizontalAlignment.Center;destination.AccessibleName="跳转页码";destinationShell.Placeholder="页码";
            Action jump=delegate {
                int requested;
                if(!Int32.TryParse(destination.Text.Trim(),out requested)||requested<1||requested>totalPages){summary.Text="请输入 1 至 "+totalPages+" 的页码";destination.Focus();destination.Select(0,destination.Text.Length);return;}
                page=requested-1;render();
            };
            Button go=Theme.Button("跳转",delegate {jump();},false);go.Width=66;go.Height=34;go.Margin=new Padding(0,1,0,0);DialogLayout.StyleSecondary(go);
            destination.KeyDown+=delegate(object sender,KeyEventArgs key){if(key.KeyCode==Keys.Enter){key.SuppressKeyPress=true;jump();}};
            pages.Controls.Add(destinationShell);pages.Controls.Add(go);pageBar.Controls.Add(pages);Surface.Controls.Add(pageBar);
            frame.BringToFront();
            render=async delegate {
                if(reading!=null)reading.Cancel();
                var request=new System.Threading.CancellationTokenSource();reading=request;
                string query=input.Input.Text;int wanted=page,wantedCategory=category;pageBar.Enabled=false;
                for(int index=0;index<categoryTabs.Controls.Count;index++){Control tab=categoryTabs.Controls[index];tab.BackColor=index==category?Theme.Sky:Theme.Surface;tab.ForeColor=index==category?Theme.Blue:Theme.Muted;tab.AccessibleDescription=index==category?"已选中":"";}
                try {
                    LocalStore.ArchivePage found;
                    if(store.LargeHistory(peer.Id)) {
                        summary.Text="正在读取聊天记录…";body.SetRecords(new ChatRecord[0],query);
                        found=await System.Threading.Tasks.Task.Run(()=>store.ReadArchive(peer.Id,query,wanted,null,request.Token,record=>GlobalHistorySearch.MatchesCategory(record,wantedCategory)),request.Token);
                    } else found=store.ReadArchive(peer.Id,query,wanted,null,request.Token,record=>GlobalHistorySearch.MatchesCategory(record,wantedCategory));
                    if(request.IsCancellationRequested || IsDisposed)return;
                    page=found.Page;body.SetRecords(found.Records,query);
                    body.Visible=category!=1;mediaGrid.Visible=category==1;
                    while(mediaGrid.Controls.Count>0)mediaGrid.Controls[0].Dispose();
                    if(category==1) {
                        foreach(ChatRecord record in found.Records.AsEnumerable().Reverse()) {
                            FileTransferState[] mediaFiles=(record.Transfers??new FileTransferState[0]).Where(file=>MediaPreview.Supported(file.Name)).ToArray();
                            Panel tile=new Panel{Width=164,Height=178,Margin=new Padding(6),BackColor=Theme.Surface};
                            Label caption=Theme.Label((mediaFiles.Length==0?record.ReplySummary():mediaFiles[0].Name)+(mediaFiles.Length>1?"（共 "+mediaFiles.Length+" 项）":""),Theme.Small,Theme.Ink);caption.Dock=DockStyle.Bottom;caption.Height=40;caption.AutoEllipsis=true;tile.Controls.Add(caption);
                            PictureBox picture=new PictureBox{Dock=DockStyle.Fill,SizeMode=PictureBoxSizeMode.Zoom,BackColor=Theme.SurfaceContainerLow,Cursor=Cursors.Hand,AccessibleName="定位媒体消息"};tile.Controls.Add(picture);
                            picture.BringToFront();
                            picture.Disposed+=delegate{if(picture.Image!=null)picture.Image.Dispose();};
                            Action locate=()=>{LocatedRecord=record;DialogResult=DialogResult.OK;};picture.Click+=delegate{locate();};caption.Click+=delegate{locate();};mediaGrid.Controls.Add(tile);
                            string path=mediaFiles.Select(file=>file.LocalPath).FirstOrDefault(value=>!String.IsNullOrEmpty(value));
                            mediaGrid.Register(picture,path);
                        }
                    }
                    if (main != null) main.CheckLocalFilesAsync(found.Records);
                    totalPages=found.Total==0?0:(found.Total-1)/LocalStore.ArchivePage.Size+1;
                    while(numbers.Controls.Count>0)numbers.Controls[0].Dispose();
                    int first=Math.Max(1,Math.Min(page,totalPages-2));
                    for(int number=first;number<=Math.Min(totalPages,first+2);number++) {
                        int chosen=number;bool current=chosen==page+1;
                        Button pick=Theme.Button(number.ToString(),delegate {if(page!=chosen-1){page=chosen-1;render();}},current);
                        if(!current)DialogLayout.StyleSecondary(pick);
                        pick.AccessibleName="第 "+number+" 页";pick.Width=Math.Max(38,TextRenderer.MeasureText(pick.Text,pick.Font).Width+16);pick.Height=34;pick.Margin=new Padding(0,1,6,0);numbers.Controls.Add(pick);
                    }
                    destination.Text=Math.Max(1,page+1).ToString();pageBar.Enabled=true;pageBar.Visible=totalPages>1;
                    summary.Text=names[category]+" · "+(query.Length==0?"共 ":"找到 ")+found.Total+" 条"+(query.Length==0?"记录":"匹配记录")+(totalPages==0?"":" · 第 "+(page+1)+" / "+totalPages+" 页");
                } catch(OperationCanceledException) { }
                catch(Exception error){if(!request.IsCancellationRequested && !IsDisposed){body.SetRecords(new ChatRecord[0]);while(mediaGrid.Controls.Count>0)mediaGrid.Controls[0].Dispose();summary.Text="读取失败："+error.Message;}}
                finally{if(reading==request)reading=null;request.Dispose();}
            };
            input.Input.TextChanged+=delegate{page=0;render();};
            if(main!=null)body.DeleteRequested+=delegate(ChatRecord[] selected){if(main.DeleteMessages(peer,selected))render();};
            render();
        }
        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);
            Rectangle area=Screen.FromControl(main??(Control)this).WorkingArea;
            WindowPlacement saved=main==null?null:main.HistoryWindowPlacement;
            MinimumSize=new Size(Math.Min(MinimumSize.Width,area.Width),Math.Min(MinimumSize.Height,area.Height));
            Size=new Size(Math.Min(area.Width,Math.Max(MinimumSize.Width,saved!=null&&saved.Width>0?saved.Width:Width)),Math.Min(area.Height,Math.Max(MinimumSize.Height,saved!=null&&saved.Height>0?saved.Height:Math.Min(Height,(int)(area.Height*.84)))));
            Location=new Point(Math.Max(area.Left,Math.Min(Left,area.Right-Width)),Math.Max(area.Top,Math.Min(Top,area.Bottom-Height)));
            loaded=true;
        }
        private void SaveSize(){if(placement!=null&&main!=null&&!main.IsDisposed&&!main.Disposing){main.SaveHistoryWindowPlacement(placement);placement=null;}}
        protected override void Dispose(bool disposing){if(disposing){if(reading!=null)reading.Cancel();sizeSave.Stop();SaveSize();sizeSave.Dispose();tips.Dispose();}base.Dispose(disposing);}
    }
}
