using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class ChatForm
    {
        private void InitializeQueueBar()
        {
            queue.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            queue.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            queue.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            queue.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            queue.Paint += delegate(object sender, PaintEventArgs e)
            {
                using (var line = new Pen(Theme.Line)) e.Graphics.DrawLine(line, 0, 0, queue.Width, 0);
            };
            queued.AutoSize = true;
            queued.Anchor = AnchorStyles.Left;
            queued.Margin = new Padding(0, 0, 8, 0);
            queued.TextAlign = ContentAlignment.MiddleLeft;
            queue.Controls.Add(queued, 0, 0);

            attachmentStrip.Dock = DockStyle.Fill;
            attachmentStrip.Margin = Padding.Empty;
            attachmentStrip.RemoveRequested += RemoveQueuedAttachment;
            attachmentStrip.PreviewRequested += PreviewQueuedAttachment;
            queue.Controls.Add(attachmentStrip, 1, 0);

            Button clear = Theme.Button(I18n.T("清空"), delegate
            {
                attachments.Clear();
                ClearPastedImages(true);
                UpdateQueued();
                SaveDraft();
            }, false);
            clear.AccessibleName = I18n.T("移除附件");
            clear.AutoSize = true;
            clear.MinimumSize = new Size(48, 28);
            clear.Anchor = AnchorStyles.Right;
            clear.Margin = new Padding(8, 0, 0, 0);
            ((RoundedButton)clear).PlainHover = true;
            ((RoundedButton)clear).Radius = 8;
            clear.BackColor = Theme.SurfaceContainerLow;
            clear.ForeColor = Theme.Muted;
            headTips.SetToolTip(clear, I18n.T("清空待发送附件"));
            clearAttachmentsButton = clear;
            queue.Controls.Add(clear, 2, 0);
        }

        private void UpdateQueued()
        {
            bool longText = MessageText.AsFile(editor.Text);
            bool show = attachments.Count > 0 || longText;
            queue.Visible = show;
            float height = 0;
            if (show)
            {
                using (Graphics dc = Graphics.FromHwnd(IsHandleCreated ? Handle : IntPtr.Zero))
                {
                    height = (float)Math.Round(40 * dc.DpiY / 96F);
                }
            }
            if (root.RowStyles[2].Height != height)
            {
                root.RowStyles[2].Height = height;
                ResizeComposer();
            }
            int totalCount = attachments.Count + (longText ? 1 : 0);
            queued.Text = !show ? "" : totalCount == 1 ? I18n.T("1 项") : I18n.Tf("{0} 项", totalCount);
            attachmentStrip.SetItems(attachments, longText);
            if (clearAttachmentsButton != null) clearAttachmentsButton.Enabled = attachments.Count > 0;
        }

        private void RemoveQueuedAttachment(string path)
        {
            if (String.IsNullOrEmpty(path)) return;
            int index = attachments.FindIndex(item => String.Equals(item, path, StringComparison.OrdinalIgnoreCase));
            if (index < 0) return;
            attachments.RemoveAt(index);
            ClearPastedImages(true);
            UpdateQueued();
            SaveDraft();
        }

        private void PreviewQueuedAttachment(string path)
        {
            if (String.IsNullOrEmpty(path)) return;
            try
            {
                if (Directory.Exists(path))
                {
                    Process.Start(new ProcessStartInfo(Path.GetFullPath(path)) { UseShellExecute = true });
                    return;
                }
                if (MediaPreview.Supported(path)) MediaPreview.Preview(this, path);
                else MediaPreview.Open(this, path);
            }
            catch (Exception error)
            {
                if (!IsDisposed) Error("无法打开文件", error.Message);
            }
        }

        internal bool HandleEscape()
        {
            if (history.SelectionMode)
            {
                history.EndSelection();
                return true;
            }
            if (replyTarget != null)
            {
                SetReply(null);
                return true;
            }
            return false;
        }

        private void ApplyComposerColors()
        {
            replyBar.BackColor = Theme.SurfaceContainerLow;
            replyLabel.ForeColor = Theme.Ink;
            queue.BackColor = queued.BackColor = Theme.SurfaceContainerLow;
            queued.ForeColor = Theme.Muted;
            if (clearAttachmentsButton != null)
            {
                clearAttachmentsButton.BackColor = Theme.SurfaceContainerLow;
                clearAttachmentsButton.ForeColor = Theme.Muted;
            }
            attachmentStrip.Invalidate();
            root.BackColor = inputShell.BackColor = Theme.Dark ? Theme.Surface : Theme.SurfaceContainerLow;
            inputShell.Fill = editor.BackColor = compose.BackColor = emojiButton.BackColor = attachButton.BackColor =
                sendButton.BackColor = Theme.Dark ? Theme.Ice : Theme.Surface;
            emojiButton.ForeColor = attachButton.ForeColor = sendHint.ForeColor = Theme.Muted;
            sendButton.ForeColor = Theme.Dark ? Theme.Blend(Color.White, Theme.Blue, .20F) : Theme.Blue;
            ((RoundedButton)sendButton).HoverFore = Theme.Dark
                ? Theme.Blend(Color.White, Theme.Blue, .38F)
                : Theme.Blend(Color.Black, Theme.Blue, .14F);
            UpdateComposerBorder();
        }

        private void UpdateComposerBorder()
        {
            inputShell.Border = editor.Focused
                ? Theme.Blend(Theme.Muted, Theme.OutlineVariant, .20F)
                : Theme.OutlineVariant;
            inputShell.Invalidate();
        }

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
            if (clearAttachmentsButton != null)
            {
                clearAttachmentsButton.Text = I18n.T("清空");
                clearAttachmentsButton.AccessibleName = I18n.T("移除附件");
                headTips.SetToolTip(clearAttachmentsButton, I18n.T("清空待发送附件"));
            }
            attachmentStrip.ApplyLanguage();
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
