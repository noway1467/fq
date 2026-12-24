using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed class ContactProfileDialog : ModernWindow
    {
        private readonly PictureBox avatar;

        internal ContactProfileDialog(Peer peer, Func<string, bool> save)
        {
            bool department = !String.IsNullOrWhiteSpace(peer.Group);
            Text = I18n.T("联系人资料");
            ResizeWindow = false;
            ClientSize = new Size(408, department ? 458 : 398);
            MinimumSize = new Size(356, 360);
            StartPosition = FormStartPosition.CenterParent;
            Panel body = DialogLayout.Body(this);
            body.AutoScroll = true;
            // 内容独立滚动，较小工作区也能查看 IP，底部保存区始终可见。
            var fields = new TableLayoutPanel
            {
                Dock = DockStyle.Top,
                AutoSize = true,
                AutoSizeMode = AutoSizeMode.GrowAndShrink,
                ColumnCount = 1,
                RowCount = department ? 7 : 5,
                Margin = Padding.Empty
            };
            fields.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            int[] rowHeights = department
                ? new[] { 124, 24, 48, 24, 34, 24, 34 }
                : new[] { 124, 24, 48, 24, 34 };
            foreach (int height in rowHeights) fields.RowStyles.Add(new RowStyle(SizeType.Absolute, height));
            avatar = new PictureBox
            {
                Image = Theme.ContactAvatar(96, peer.Id, peer.Online, peer.Avatar),
                SizeMode = PictureBoxSizeMode.Zoom,
                Size = new Size(116, 116),
                Anchor = AnchorStyles.None,
                Margin = Padding.Empty,
                Cursor = Cursors.Hand,
                AccessibleName = I18n.T("联系人资料头像"),
                AccessibleDescription = I18n.T("点击查看大图")
            };
            fields.Controls.Add(avatar, 0, 0);
            avatar.Click += delegate
            {
                try
                {
                    using (var preview = new AvatarPreviewDialog(peer.Id, peer.Avatar)) preview.ShowDialog(this);
                }
                catch (Exception error)
                {
                    using (var notice = new NoticeDialog("无法查看头像", error.Message)) notice.ShowDialog(this);
                }
            };
            Label name = Theme.Label(I18n.T("昵称"), Theme.Small, Theme.Muted);
            name.Dock = DockStyle.Fill;
            fields.Controls.Add(name, 0, 1);
            var input = new RoundedInput { Dock = DockStyle.Fill, Margin = new Padding(0, 0, 0, 6) };
            input.Input.MaxLength = 64;
            input.Input.Text = String.IsNullOrEmpty(peer.Note) ? peer.Nickname : peer.Note;
            input.Input.AccessibleName = I18n.T("联系人资料昵称");
            input.Placeholder = I18n.T("留空恢复对方昵称");
            fields.Controls.Add(input, 0, 2);
            if (department)
            {
                Label title = Theme.Label(I18n.T("部门"), Theme.Small, Theme.Muted);
                title.Dock = DockStyle.Fill;
                fields.Controls.Add(title, 0, 3);
                Label group = Theme.Label(peer.Group, Theme.Body, Theme.Ink);
                group.Dock = DockStyle.Fill;
                group.AutoEllipsis = true;
                group.AccessibleName = I18n.T("联系人资料部门");
                fields.Controls.Add(group, 0, 4);
            }
            int addressRow = department ? 5 : 3;
            Label addressTitle = Theme.Label(I18n.T("IP 地址"), Theme.Small, Theme.Muted);
            addressTitle.Dock = DockStyle.Fill;
            fields.Controls.Add(addressTitle, 0, addressRow);
            Label address = Theme.Label(peer.Endpoint.ToString(), Theme.Body, Theme.Ink);
            address.Dock = DockStyle.Fill;
            address.AccessibleName = I18n.T("联系人资料地址");
            fields.Controls.Add(address, 0, addressRow + 1);
            body.Controls.Add(fields);
            Button done = Theme.Button(I18n.T("保存"), delegate
            {
                string value = input.Input.Text.Trim();
                if (save(value == peer.Nickname ? "" : value)) DialogResult = DialogResult.OK;
            }, true);
            Button cancel = Theme.Button(I18n.T("取消"), delegate { DialogResult = DialogResult.Cancel; }, false);
            DialogLayout.Actions(this, done, cancel);
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing && avatar.Image != null)
            {
                avatar.Image.Dispose();
                avatar.Image = null;
            }
            base.Dispose(disposing);
        }
    }

    internal sealed class AvatarPreviewDialog : ModernWindow
    {
        private readonly PictureBox picture;

        internal AvatarPreviewDialog(string identity, string avatar)
        {
            Text = I18n.T("头像");
            ClientSize = new Size(460, 500);
            MinimumSize = new Size(280, 320);
            StartPosition = FormStartPosition.CenterParent;
            Bitmap image;
            string value = Protocol.NormalizeAvatar(avatar);
            if (value != null && value.StartsWith("image:", StringComparison.Ordinal))
            {
                using (var bytes = new System.IO.MemoryStream(Convert.FromBase64String(value.Substring(6))))
                using (Image source = Image.FromStream(bytes))
                {
                    image = new Bitmap(source);
                }
            }
            else
            {
                image = Theme.ContactAvatar(320, identity, false, value);
            }
            picture = new PictureBox
            {
                Dock = DockStyle.Fill,
                Image = image,
                SizeMode = PictureBoxSizeMode.Zoom,
                AccessibleName = I18n.T("头像大图")
            };
            Panel body = DialogLayout.Body(this);
            body.Controls.Add(picture);
            Button close = Theme.Button(I18n.T("关闭"), delegate { DialogResult = DialogResult.OK; }, false);
            DialogLayout.StyleSecondary(close);
            DialogLayout.Actions(this, close);
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing && picture.Image != null)
            {
                picture.Image.Dispose();
                picture.Image = null;
            }
            base.Dispose(disposing);
        }
    }

    public sealed class ConversationDialog : ModernWindow
    {
        public string Note { get { return note.Text.Trim(); } }
        public bool DeleteHistory { get { return history.Checked; } }
        private readonly TextBox note;
        private readonly ToggleSwitch history;

        public ConversationDialog(Peer peer, bool deleting, bool clearOnly = false)
        {
            Text = I18n.T(clearOnly ? "清空聊天记录" : deleting ? "删除联系人" : "设置备注");
            ResizeWindow = false;
            string message = I18n.T(clearOnly
                ? "仅清空本机聊天记录，已接收文件保留。"
                : "仅从本机列表移除，已接收文件保留；收到新消息会自动恢复。");
            int introHeight = deleting ? Math.Max(38, DialogLayout.MeasureBodyHeight(message, 408, true) + 4) : 0;
            ClientSize = new Size(456, deleting ? 194 + introHeight : 206);
            MinimumSize = new Size(368, 188);
            StartPosition = FormStartPosition.CenterParent;
            Panel body = DialogLayout.Body(this);
            if (deleting)
            {
                Control intro = DialogLayout.ReadOnlyText(message, I18n.T("操作说明"), false);
                intro.Dock = DockStyle.Top;
                intro.Height = introHeight;
                body.Controls.Add(intro);
            }
            else
            {
                Label caption = Theme.Label(I18n.T("备注名称"), Theme.Section, Theme.Ink);
                caption.Dock = DockStyle.Top;
                caption.Height = 26;
                body.Controls.Add(caption);
            }
            var input = new RoundedInput { Dock = DockStyle.Top, Height = 44 };
            note = input.Input;
            note.MaxLength = 64;
            note.Text = peer.Note ?? "";
            note.AccessibleName = I18n.T("联系人备注");
            input.Placeholder = I18n.T("留空恢复对方昵称");
            input.Visible = !deleting;
            var inputGap = new Panel
            {
                Dock = DockStyle.Top,
                Height = 6,
                BackColor = Theme.Surface,
                Visible = !deleting
            };
            body.Controls.Add(inputGap);
            inputGap.BringToFront();
            body.Controls.Add(input);
            input.BringToFront();
            history = new ToggleSwitch
            {
                Text = I18n.T("同时删除聊天记录"),
                Checked = clearOnly,
                Enabled = !clearOnly,
                AccessibleName = I18n.T("同时删除聊天记录")
            };
            RoundedPanel optionCard = DialogLayout.OptionCard(history);
            optionCard.Dock = DockStyle.Top;
            optionCard.Visible = deleting;
            var optionGap = new Panel
            {
                Dock = DockStyle.Top,
                Height = 10,
                BackColor = Theme.Surface,
                Visible = deleting
            };
            body.Controls.Add(optionGap);
            optionGap.BringToFront();
            body.Controls.Add(optionCard);
            optionCard.BringToFront();
            Button cancel = Theme.Button(I18n.T("取消"), delegate { DialogResult = DialogResult.Cancel; }, false);
            Button done = Theme.Button(I18n.T(deleting ? "确认删除" : "保存"), delegate { DialogResult = DialogResult.OK; }, true);
            DialogLayout.Actions(this, done, cancel);
            if (deleting) done.BackColor = Theme.Danger;
            Shown += delegate
            {
                if (deleting) cancel.Focus();
                else note.Focus();
            };
        }
    }

    public sealed class AddressDialog : ModernWindow
    {
        private readonly TextBox address;
        internal Action<ConnectionCodeDialog> ConnectionCodeShown { get; set; }
        public IPEndPoint Endpoint { get; private set; }
        public string ConnectionString { get; private set; }

        public AddressDialog(int port, Func<string> connectionCode = null)
        {
            Text = I18n.T("添加联系人");
            ResizeWindow = false;
            MinimumSize = new Size(368, 264);
            ClientSize = new Size(460, 264);
            StartPosition = FormStartPosition.CenterParent;
            Panel body = DialogLayout.Body(this);
            Label label = Theme.Label(I18n.T("对方 IP 地址或连接码串"), Theme.Section, Theme.Ink);
            label.Dock = DockStyle.Top;
            label.Height = 26;
            body.Controls.Add(label);
            var input = new RoundedInput { Dock = DockStyle.Top, Height = 44 };
            address = input.Input;
            address.AccessibleName = I18n.T("好友 IP 地址");
            input.Placeholder = I18n.Tf("例如 192.168.1.100（默认端口 {0}）", port);
            body.Controls.Add(input);
            input.BringToFront();
            Label error = Theme.Label("", Theme.Small, Theme.Danger);
            error.Dock = DockStyle.Top;
            error.Height = 0;
            error.Padding = new Padding(2, 8, 0, 0);
            error.TextAlign = ContentAlignment.TopLeft;
            error.AccessibleName = I18n.T("添加联系人结果");
            address.MaxLength = 1024;
            var alternatives = new TableLayoutPanel
            {
                Dock = DockStyle.Top,
                Height = 56,
                Padding = new Padding(0, 12, 0, 0),
                Margin = Padding.Empty,
                ColumnCount = connectionCode == null ? 1 : 2,
                RowCount = 1
            };
            alternatives.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, connectionCode == null ? 100 : 50));
            if (connectionCode != null) alternatives.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
            alternatives.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            body.Controls.Add(alternatives);
            alternatives.BringToFront();
            Button image = Theme.Button(I18n.T("从图片识别…"), async delegate
            {
                using (var picker = new OpenFileDialog
                {
                    Filter = I18n.IsEnglish ? "QR Image|*.png;*.jpg;*.jpeg;*.bmp" : "二维码图片|*.png;*.jpg;*.jpeg;*.bmp",
                    Title = I18n.T("选择连接二维码图片")
                })
                {
                    if (picker.ShowDialog(this) != DialogResult.OK) return;
                    try
                    {
                        string value = await Task.Run(() =>
                        {
                            using (var bitmap = new Bitmap(picker.FileName)) return QrDecoder.Decode(bitmap);
                        });
                        if (IsDisposed) return;
                        if (value == null) throw new ArgumentException(I18n.T("未找到二维码，请选择清晰的完整图片。"));
                        PairingCode.Parse(value);
                        address.Text = value;
                        error.Text = I18n.T("已识别，点击添加完成配对。");
                    }
                    catch (Exception failure)
                    {
                        if (!IsDisposed) error.Text = I18n.Dynamic(failure.GetBaseException().Message);
                    }
                }
            }, false);
            DialogLayout.StyleSecondary(image);
            image.Dock = DockStyle.Fill;
            image.Margin = new Padding(0, 0, connectionCode == null ? 0 : 6, 0);
            alternatives.Controls.Add(image, 0, 0);
            if (connectionCode != null)
            {
                Button own = Theme.Button(I18n.T("我的连接二维码"), delegate
                {
                    try
                    {
                        using (var dialog = new ConnectionCodeDialog(connectionCode()))
                        {
                            if (ConnectionCodeShown != null)
                                dialog.Shown += delegate { ConnectionCodeShown(dialog); };
                            dialog.ShowDialog(this);
                        }
                    }
                    catch (Exception failure)
                    {
                        error.Text = I18n.Dynamic(failure.Message);
                    }
                }, false);
                DialogLayout.StyleSecondary(own);
                own.Dock = DockStyle.Fill;
                own.Margin = new Padding(6, 0, 0, 0);
                alternatives.Controls.Add(own, 1, 0);
            }
            body.Controls.Add(error);
            error.BringToFront();
            error.TextChanged += delegate
            {
                int textWidth = Math.Max(1, body.ClientSize.Width - body.Padding.Horizontal - 2);
                int height = String.IsNullOrEmpty(error.Text)
                    ? 0
                    : TextRenderer.MeasureText(
                        error.Text,
                        error.Font,
                        new Size(textWidth, Int32.MaxValue),
                        TextFormatFlags.WordBreak).Height + (int)(8 * DeviceDpi / 96F);
                int difference = height - error.Height;
                error.Height = height;
                ClientSize = new Size(ClientSize.Width, ClientSize.Height + difference);
            };
            Button add = Theme.Button(I18n.T("添加"), delegate
            {
                try
                {
                    string value = address.Text.Trim();
                    if (value.StartsWith("feiq://", StringComparison.Ordinal))
                    {
                        ConnectionString = PairingCode.Parse(value).ToString();
                    }
                    else
                    {
                        Endpoint = Parse(value, port);
                    }
                    DialogResult = DialogResult.OK;
                }
                catch (Exception e)
                {
                    error.Text = I18n.Dynamic(e.Message);
                    address.Focus();
                }
            }, true);
            Button cancel = Theme.Button(I18n.T("取消"), delegate { DialogResult = DialogResult.Cancel; }, false);
            DialogLayout.Actions(this, add, cancel);
            Shown += delegate { address.Focus(); };
        }

        public static IPEndPoint Parse(string text, int defaultPort = 2425)
        {
            string[] parts = text.Trim().Split(':');
            IPAddress ip = null;
            int port = defaultPort;
            bool invalid = parts.Length > 2 ||
                !IPAddress.TryParse(parts[0], out ip) ||
                ip.AddressFamily != AddressFamily.InterNetwork ||
                ip.Equals(IPAddress.Any) ||
                ip.Equals(IPAddress.Broadcast) ||
                ip.GetAddressBytes()[0] >= 224 ||
                (parts.Length == 2 && !Int32.TryParse(parts[1], out port)) ||
                port < 1024 || port > 65535;
            if (invalid) throw new ArgumentException("请输入有效 IPv4 地址，端口为 1024–65535。");
            return new IPEndPoint(ip, port);
        }
    }

    public sealed class ForwardDialog : ModernWindow
    {
        public Peer Target { get; private set; }

        public ForwardDialog(Peer[] peers, int attachments = 0, string title = null, string action = null)
        {
            Text = title != null ? I18n.T(title) : (attachments < 0
                ? I18n.T("恢复已移除的联系人")
                : attachments > 0 ? I18n.Tf("转发 {0} 个附件", attachments) : I18n.T("转发到"));
            ClientSize = new Size(432, 456);
            MinimumSize = new Size(368, 320);
            ResizeWindow = false;
            StartPosition = FormStartPosition.CenterParent;
            var list = new ModernListBox
            {
                Dock = DockStyle.Fill,
                BorderStyle = BorderStyle.None,
                Font = Theme.Body,
                BackColor = Theme.SurfaceContainerLow,
                ForeColor = Theme.Ink,
                IntegralHeight = false
            };
            foreach (Peer peer in peers) list.Items.Add(peer.DisplayName + "  ·  " + peer.Endpoint);
            list.DrawMode = DrawMode.OwnerDrawFixed;
            list.ItemHeight = 58;
            list.DrawItem += delegate(object sender, DrawItemEventArgs e)
            {
                if (e.Index < 0) return;
                Peer peer = peers[e.Index];
                bool selected = (e.State & DrawItemState.Selected) != 0;
                float scale = e.Graphics.DpiX / 96F;
                e.Graphics.SmoothingMode = SmoothingMode.Default;
                using (var clear = new SolidBrush(Theme.SurfaceContainerLow)) e.Graphics.FillRectangle(clear, e.Bounds);
                e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                if (selected)
                {
                    var card = new RectangleF(
                        e.Bounds.Left + 4F * scale,
                        e.Bounds.Top + 2F * scale,
                        Math.Max(4F, e.Bounds.Width - 14F * scale),
                        Math.Max(4F, e.Bounds.Height - 4F * scale));
                    using (GraphicsPath path = Theme.RoundedF(card, 6F * scale))
                    using (var brush = new SolidBrush(Theme.Sky))
                    {
                        e.Graphics.FillPath(brush, path);
                    }
                }
                Bitmap avatar = Theme.CachedAvatar(40, peer.Id, false, peer.Avatar);
                e.Graphics.DrawImageUnscaled(
                    avatar,
                    e.Bounds.Left + (int)(12F * scale) - Theme.AvatarHalo(40),
                    e.Bounds.Top + (e.Bounds.Height - 40) / 2 - Theme.AvatarHalo(40));
                int textLeft = e.Bounds.Left + (int)(62F * scale);
                int textWidth = Math.Max(1, e.Bounds.Right - textLeft - (int)(16F * scale));
                var nameRect = new Rectangle(textLeft, e.Bounds.Top + (int)(8F * scale), textWidth, (int)(22 * scale));
                TextRenderer.DrawText(
                    e.Graphics,
                    peer.DisplayName,
                    Theme.Section,
                    nameRect,
                    selected ? Theme.OnPrimaryContainer : Theme.Ink,
                    TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
                string subText = (peer.DuplicateName ? "#" + peer.ConversationNumber + " · " : "") + peer.Endpoint;
                var subRect = new Rectangle(textLeft, e.Bounds.Top + (int)(30F * scale), textWidth, (int)(18 * scale));
                TextRenderer.DrawText(
                    e.Graphics,
                    subText,
                    Theme.Small,
                    subRect,
                    Theme.Muted,
                    TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
                if (!selected && e.Index < peers.Length - 1)
                {
                    e.Graphics.SmoothingMode = SmoothingMode.Default;
                    using (var sep = new Pen(Theme.OutlineVariant))
                    {
                        e.Graphics.DrawLine(
                            sep,
                            textLeft,
                            e.Bounds.Bottom - 1,
                            e.Bounds.Right - (int)(16F * scale),
                            e.Bounds.Bottom - 1);
                    }
                }
            };
            string buttonText = action != null ? I18n.T(action) : I18n.T(attachments < 0 ? "恢复会话" : "确认转发");
            Button send = Theme.Button(buttonText, delegate
            {
                if (list.SelectedIndex >= 0)
                {
                    Target = peers[list.SelectedIndex];
                    DialogResult = DialogResult.OK;
                }
            }, true);
            Button cancel = Theme.Button(I18n.T("取消"), delegate { DialogResult = DialogResult.Cancel; }, false);
            send.Enabled = false;
            list.SelectedIndexChanged += delegate { send.Enabled = list.SelectedIndex >= 0; };
            var frame = new Panel { Dock = DockStyle.Fill, Padding = new Padding(24, 4, 24, 14) };
            var listShell = new RoundedPanel
            {
                Dock = DockStyle.Fill,
                Fill = Theme.SurfaceContainerLow,
                Border = Color.Empty,
                Radius = 8,
                Padding = new Padding(4)
            };
            if (peers.Length == 0)
            {
                string emptyText = I18n.T(attachments < 0 ? "没有已移除的联系人" : "当前没有可选择的联系人");
                Label empty = Theme.Label(emptyText, Theme.Body, Theme.Muted);
                empty.Dock = DockStyle.Fill;
                empty.BackColor = Theme.SurfaceContainerLow;
                empty.TextAlign = ContentAlignment.MiddleCenter;
                listShell.Controls.Add(empty);
            }
            list.AttachTo(listShell);
            if (peers.Length == 0) list.Visible = false;
            frame.Controls.Add(listShell);
            Surface.Controls.Add(frame);
            DialogLayout.Actions(this, send, cancel);
        }
    }

    internal sealed class AvatarPickerDialog : ModernWindow
    {
        private sealed class AvatarChoice : Button
        {
            internal bool Active;
            private readonly Bitmap picture;

            internal AvatarChoice(int index)
            {
                picture = Theme.ContactAvatar(44, "", false, "builtin:" + index);
                FlatStyle = FlatStyle.Flat;
                FlatAppearance.BorderSize = 0;
                Cursor = Cursors.Hand;
                AccessibleName = "内置头像：" + EmojiAvatars.DescriptionAt(index);
                SetStyle(
                    ControlStyles.UserPaint |
                    ControlStyles.OptimizedDoubleBuffer |
                    ControlStyles.AllPaintingInWmPaint,
                    true);
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                e.Graphics.Clear(Theme.Surface);
                e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                var area = new Rectangle(1, 1, Width - 3, Height - 3);
                using (GraphicsPath path = Theme.Rounded(area, Theme.ControlRadius))
                {
                    using (var brush = new SolidBrush(Active ? Theme.Sky : Theme.Ice)) e.Graphics.FillPath(brush, path);
                    if (Active || Focused)
                    {
                        using (var border = new Pen(Theme.Blue, 2)) e.Graphics.DrawPath(border, path);
                    }
                }
                int size = Math.Min(Width - 8, Height - 8);
                e.Graphics.DrawImage(picture, new Rectangle((Width - size) / 2, (Height - size) / 2, size, size));
            }

            protected override void Dispose(bool disposing)
            {
                if (disposing) picture.Dispose();
                base.Dispose(disposing);
            }
        }

        private readonly PictureBox preview = new PictureBox
        {
            Dock = DockStyle.Fill,
            SizeMode = PictureBoxSizeMode.Zoom,
            AccessibleName = "所选头像预览"
        };
        private readonly AvatarChoice[] choices = new AvatarChoice[24];
        private readonly string identity;
        private readonly Button localImage;
        private readonly Button useAvatar;
        private int selectionVersion;
        public string SelectedValue { get; private set; }

        internal AvatarPickerDialog(string value, string identity)
        {
            this.identity = identity;
            Text = I18n.T("更换头像");
            ResizeWindow = false;
            ClientSize = new Size(496, 476);
            MinimumSize = new Size(460, 460);
            StartPosition = FormStartPosition.CenterParent;
            var content = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                ColumnCount = 1,
                RowCount = 2,
                Margin = Padding.Empty
            };
            content.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            content.RowStyles.Add(new RowStyle(SizeType.Absolute, 84));
            content.RowStyles.Add(new RowStyle(SizeType.Percent, 100));

            var topCard = new RoundedPanel
            {
                Dock = DockStyle.Fill,
                Fill = Theme.Ice,
                Border = Color.Empty,
                Radius = 8,
                Padding = new Padding(12, 8, 12, 8),
                Margin = new Padding(0, 0, 0, 10)
            };
            var top = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                BackColor = Theme.Ice,
                ColumnCount = 3,
                RowCount = 1,
                Margin = Padding.Empty
            };
            top.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 68));
            top.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
            top.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
            top.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            preview.BackColor = Theme.Ice;
            top.Controls.Add(preview, 0, 0);
            localImage = Theme.Button(I18n.T("选择本地图片…"), async delegate
            {
                using (var picker = new OpenFileDialog
                {
                    Title = I18n.T("选择头像图片"),
                    Filter = I18n.IsEnglish ? "Images|*.jpg;*.jpeg;*.png;*.bmp;*.gif" : "图片|*.jpg;*.jpeg;*.png;*.bmp;*.gif",
                    CheckFileExists = true
                })
                {
                    if (picker.ShowDialog(this) == DialogResult.OK)
                    {
                        Activate();
                        string chosen = picker.FileName;
                        await ImportImageAsync(Task.Run(() => EmojiAvatars.FromLocalImage(chosen)));
                    }
                    else
                    {
                        Activate();
                    }
                }
            }, false);
            localImage.Dock = DockStyle.Fill;
            localImage.Margin = new Padding(12, 10, 6, 10);
            DialogLayout.StyleSecondary(localImage);
            top.Controls.Add(localImage, 1, 0);
            Button reset = Theme.Button(I18n.T("使用默认头像"), delegate { SetAvatar("default"); }, false);
            reset.Dock = DockStyle.Fill;
            reset.Margin = new Padding(6, 10, 0, 10);
            DialogLayout.StyleSecondary(reset);
            top.Controls.Add(reset, 2, 0);
            topCard.Controls.Add(top);
            content.Controls.Add(topCard, 0, 0);

            var grid = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                ColumnCount = 6,
                RowCount = 4,
                Margin = Padding.Empty,
                AccessibleName = I18n.T("内置头像列表")
            };
            for (int i = 0; i < 6; i++) grid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F / 6));
            for (int i = 0; i < 4; i++) grid.RowStyles.Add(new RowStyle(SizeType.Percent, 25));
            for (int i = 0; i < choices.Length; i++)
            {
                int index = i;
                var choice = new AvatarChoice(i) { Dock = DockStyle.Fill, Margin = new Padding(4) };
                choice.Click += delegate { SetAvatar("builtin:" + index); };
                choices[i] = choice;
                grid.Controls.Add(choice, i % 6, i / 6);
            }
            content.Controls.Add(grid, 0, 1);

            Panel body = DialogLayout.Body(this);
            body.Controls.Add(content);
            useAvatar = Theme.Button(I18n.T("使用此头像"), delegate { DialogResult = DialogResult.OK; }, true);
            Button cancel = Theme.Button(I18n.T("取消"), delegate { DialogResult = DialogResult.Cancel; }, false);
            DialogLayout.Actions(this, useAvatar, cancel);
            SetAvatar(Protocol.NormalizeAvatar(value) ?? "default");
        }

        private void SetAvatar(string value)
        {
            selectionVersion++;
            localImage.Enabled = useAvatar.Enabled = true;
            localImage.Text = I18n.T("选择本地图片…");
            SelectedValue = value;
            Image old = preview.Image;
            preview.Image = Theme.ContactAvatar(64, identity, false, value);
            if (old != null) old.Dispose();
            for (int i = 0; i < choices.Length; i++)
            {
                choices[i].Active = value == "builtin:" + i;
                choices[i].Invalidate();
            }
        }

        internal void ImportImage(string path)
        {
            SetAvatar(EmojiAvatars.FromLocalImage(path));
        }

        private bool CurrentImage(int version)
        {
            return !IsDisposed && !Disposing && Visible && selectionVersion == version;
        }

        internal async Task ImportImageAsync(Task<string> image)
        {
            int version = ++selectionVersion;
            localImage.Enabled = useAvatar.Enabled = false;
            localImage.Text = I18n.T("处理图片中…");
            try
            {
                string value = await image;
                // 后选的内置/默认头像优先；取消或关闭窗口后的结果也不能再回写。
                if (CurrentImage(version)) SetAvatar(value);
            }
            catch (Exception error)
            {
                if (CurrentImage(version))
                {
                    using (var notice = new NoticeDialog("无法使用图片", error.Message)) notice.ShowDialog(this);
                }
            }
            finally
            {
                if (CurrentImage(version))
                {
                    localImage.Enabled = useAvatar.Enabled = true;
                    localImage.Text = I18n.T("选择本地图片…");
                }
            }
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing && preview.Image != null)
            {
                preview.Image.Dispose();
                preview.Image = null;
            }
            base.Dispose(disposing);
        }
    }
}
