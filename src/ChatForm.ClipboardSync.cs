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
                    using (var confirm = ConfirmDialog.ClipboardTrust(peer.DisplayName, trusted))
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
