using System;
using System.Drawing;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed class ConnectionCodeDialog : ModernWindow
    {
        internal ConnectionCodeDialog(string code)
        {
            Text = I18n.T("我的连接二维码"); ClientSize = new Size(390, 440); MinimumSize = new Size(350, 400); StartPosition = FormStartPosition.CenterParent;
            Panel body = DialogLayout.Body(this);
            PictureBox picture = new PictureBox { Dock = DockStyle.Top, Height = 300, SizeMode = PictureBoxSizeMode.CenterImage, BackColor = Color.White, Image = QrEncoder.CreateBitmap(code, 280), AccessibleName = I18n.T("本机连接二维码") };
            picture.Disposed += delegate { if (picture.Image != null) picture.Image.Dispose(); }; body.Controls.Add(picture);
            Label hint = Theme.Label(I18n.T("让另一台设备扫码；本机确认允许后完成配对。"), Theme.Small, Theme.Ink); hint.Dock = DockStyle.Bottom; hint.Height = 44; body.Controls.Add(hint);
            Button copy = Theme.Button(I18n.T("复制连接码串"), delegate { try { Clipboard.SetText(code); } catch (System.Runtime.InteropServices.ExternalException) { hint.Text = I18n.T("剪贴板正被占用，请稍后重试。"); } }, true);
            Button close = Theme.Button(I18n.T("关闭"), delegate { Close(); }, false); DialogLayout.Actions(this, copy, close);
        }
    }
}
