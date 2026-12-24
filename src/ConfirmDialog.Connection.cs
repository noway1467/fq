using System;
using System.Drawing;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class ConfirmDialog
    {
        private static readonly Font CodeFont = new Font("Consolas", 17F, FontStyle.Bold);

        internal static ConfirmDialog Pairing(string name, string code, bool scanned)
        {
            string title = I18n.T(scanned ? "扫码配对请求" : "核对设备安全身份");
            string detail = I18n.T(scanned ? "请确认是你刚扫码的设备。" : "请核对两台设备上的配对码，一致后再继续。");
            return new ConfirmDialog(title, name, detail + (I18n.IsEnglish ? " " : "") + I18n.T("信任后可在联系人菜单撤销。"),
                I18n.T(scanned ? "允许连接" : "信任并继续"), "shield", code, null);
        }

        internal static ConfirmDialog ClipboardTrust(string name, bool trusted)
        {
            string detail = (trusted ? "" : I18n.T("将先核对配对码。") + (I18n.IsEnglish ? " " : ""))
                + I18n.T("开启后，双方可同步剪贴板中的文字和图片。");
            return new ConfirmDialog(I18n.T("开启剪贴板同步"), name, detail, I18n.T("确认信任"), "paste", null, null);
        }

        internal static ConfirmDialog RemoteAccess(string address)
        {
            return new ConfirmDialog(I18n.T("是否允许远程控制？"), address,
                I18n.T("对方可以查看屏幕并操作这台电脑。按 Ctrl+Alt+F12 停止控制。"),
                I18n.T("允许本次控制"), "monitor", null, I18n.T("始终允许此设备"));
        }

        private ConfirmDialog(string title, string device, string detail, string action,
            string glyph, string code, string optionText)
        {
            Text = title;
            ResizeWindow = false;
            StartPosition = FormStartPosition.CenterParent;
            const int width = 436;
            string name = String.IsNullOrWhiteSpace(device) ? I18n.T("未命名设备") : device;
            const TextFormatFlags nameFlags = TextFormatFlags.WordBreak | TextFormatFlags.NoPrefix | TextFormatFlags.TextBoxControl;
            int measuredName = TextRenderer.MeasureText(name, Theme.Strong, new Size(width - 118, Int32.MaxValue),
                nameFlags).Height;
            int nameHeight = Math.Max(52, Math.Min(116, measuredName + 16));
            int infoHeight = Math.Max(40, DialogLayout.MeasureBodyHeight(detail, width - 52) + 12);
            int codeHeight = code == null ? 0 : 84;
            int optionHeight = optionText == null ? 0 : 50;
            int height = 144 + nameHeight + infoHeight + codeHeight + optionHeight;
            MinimumSize = new Size(340, 180);
            ClientSize = new Size(width, height);
            Panel body = DialogLayout.Body(this);
            var deviceRow = new Panel { Dock = DockStyle.Top, Height = nameHeight };
            var icon = new RoundedPanel { Width = 40, Height = 40, Radius = 12, Fill = Theme.Sky };
            icon.Paint += delegate(object sender, PaintEventArgs e)
            {
                float edge = icon.Width * .58F;
                float inset = (icon.Width - edge) / 2;
                Theme.Glyph(e.Graphics, glyph, new RectangleF(inset, inset, edge, edge), Theme.OnPrimaryContainer);
            };
            var names = new OverlayScrollPanel { Dock = DockStyle.Fill, AutoScroll = true };
            Label identity = Theme.Label(name, Theme.Strong, Theme.Ink);
            identity.AccessibleName = I18n.T("对方设备");
            identity.UseMnemonic = false;
            names.Controls.Add(identity);
            deviceRow.Padding = new Padding(54, 0, 0, 0);
            deviceRow.Controls.Add(names);
            deviceRow.Controls.Add(icon);
            names.AttachRail();
            names.SizeChanged += delegate
            {
                icon.Top = (deviceRow.Height - icon.Height) / 2;
                int available = Math.Max(1, names.Width - (int)Math.Ceiling(14 * WindowScale));
                int needed = TextRenderer.MeasureText(name, identity.Font, new Size(available, Int32.MaxValue), nameFlags).Height;
                identity.Size = new Size(available, Math.Max(names.Height, needed + 2));
            };
            if (optionText != null)
            {
                option = new ToggleSwitch { Text = optionText, AccessibleName = optionText };
                body.Controls.Add(DialogLayout.OptionCard(option));
            }
            Label info = Theme.Label(detail, Theme.Body, Theme.Ink);
            info.UseMnemonic = false;
            info.AccessibleName = I18n.T("确认详情");
            info.Dock = DockStyle.Fill;
            body.Controls.Add(info);
            if (code != null)
            {
                var group = new RoundedPanel { Dock = DockStyle.Top, Height = codeHeight, Fill = Theme.Ice, Radius = 12 };
                Label caption = Theme.Label(I18n.T("配对码"), Theme.Small, Theme.Muted);
                caption.Dock = DockStyle.Top;
                caption.Height = 30;
                caption.TextAlign = ContentAlignment.BottomCenter;
                Label digits = Theme.Label(code, CodeFont, Theme.OnPrimaryContainer);
                digits.AccessibleName = I18n.T("配对码");
                digits.Dock = DockStyle.Fill;
                digits.TextAlign = ContentAlignment.MiddleCenter;
                digits.Padding = new Padding(0, 0, 0, 6);
                group.Controls.Add(digits);
                group.Controls.Add(caption);
                body.Controls.Add(group);
            }
            body.Controls.Add(deviceRow);
            info.BringToFront();
            AddActions(action, false);
        }
    }
}
