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

        internal void ApplyLanguage()
        {
            guestHeadButton.AccessibleName = I18n.T("临时浏览器传输");
            transferHeadButton.AccessibleName = I18n.T("传输任务");
            historyHeadButton.AccessibleName = I18n.T("聊天记录");
            menuHeadButton.AccessibleName = I18n.T("会话菜单");
            foreach (Button b in new[] { guestHeadButton, transferHeadButton, historyHeadButton, menuHeadButton })
                headTips.SetToolTip(b, b.AccessibleName);
            returnToLatest.Text = I18n.T("回到最新消息");
            selectedCountLabel.Text = I18n.Tf("已选 {0} 条", history.SelectionCount);
            selectAllButton.Text = I18n.T("全选");
            deleteSelectedButton.Text = I18n.T("删除");
            deleteFilesButton.Text = I18n.T("删除文件");
            cancelSelectionButton.Text = I18n.T("取消");
            emojiButton.AccessibleName = I18n.T("表情");
            attachButton.AccessibleName = I18n.T("发送文件");
            sendButton.AccessibleName = I18n.T("发送消息");
            sendHint.Text = I18n.T("Enter 发送");
            editor.AccessibleName = I18n.T("消息输入框");
            editor.Placeholder = I18n.T("输入消息…");
            editor.Invalidate();
            cancelReplyButton.AccessibleName = I18n.T("取消引用回复");
            headTips.SetToolTip(emojiButton, I18n.T("表情"));
            headTips.SetToolTip(attachButton, I18n.T("添加待发送文件"));
            headTips.SetToolTip(sendButton, I18n.T("Enter 发送，Shift+Enter 换行"));
            if (chatMenu != null) { chatMenu.Dispose(); chatMenu = null; }
            if (emojiPicker != null) { emojiPicker.Dispose(); emojiPicker = null; }
            RefreshPeer();
            UpdateQueued();
            history.RefreshLanguage();
        }
    }
}
