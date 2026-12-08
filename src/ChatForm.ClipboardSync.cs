using System;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class ChatForm
    {
        private async Task ToggleClipboardSync(ToolStripMenuItem item)
        {
            if (!item.Enabled) return;
            item.Enabled = false;
            try
            {
                bool enable = !network.ClipboardSyncEnabled(peer);
                if (enable)
                {
                    string id = peer.DeviceId, fingerprint = peer.Fingerprint;
                    bool trusted = network.Security != null && network.Security.IsTrusted(id, fingerprint);
                    string detail = "信任「" + peer.DisplayName + "」并开启剪贴板同步？" +
                        (trusted ? "" : "将先核对设备配对身份。") + "开启后允许与该设备双向同步文字和图片，不写入聊天记录。";
                    using (var confirm = new ConfirmDialog("开启剪贴板同步", detail, "确认信任", false))
                        if (confirm.ShowDialog(this) != DialogResult.OK) return;
                    EnsureChatContext();
                    if (peer.DeviceId != id || peer.Fingerprint != fingerprint) return;
                    int epoch = network.TransportEpoch;
                    if (!trusted && network.Security != null) await Task.Run(() => network.VerifyPeer(peer));
                    if (IsDisposed || epoch != network.TransportEpoch || peer.DeviceId != id || peer.Fingerprint != fingerprint) return;
                }
                main.SetClipboardSync(peer, enable);
                item.Checked = network.ClipboardSyncEnabled(peer);
            }
            catch (Exception error) { if (!IsDisposed) Error("剪贴板同步未更改", error.Message); }
            finally { if (!IsDisposed) item.Enabled = true; }
        }
    }
}
