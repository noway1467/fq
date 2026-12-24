using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Linq;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed class HistoryCleanupDialog : ModernWindow
    {
        private sealed class Choice<T>
        {
            internal readonly string Label;
            internal readonly T Value;
            internal Choice(string label, T value) { Label = label; Value = value; }
            public override string ToString() { return Label; }
        }

        private sealed class PickerButton<T> : Control
        {
            private readonly List<Choice<T>> items = new List<Choice<T>>();
            private int selectedIndex = -1;
            private bool hovered;
            private ContextMenuStrip menu;

            internal event EventHandler SelectedIndexChanged;

            internal PickerButton(string accessibleName)
            {
                AccessibleName = accessibleName;
                AccessibleRole = AccessibleRole.ComboBox;
                Dock = DockStyle.Fill;
                Cursor = Cursors.Hand;
                TabStop = true;
                SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer |
                    ControlStyles.UserPaint | ControlStyles.ResizeRedraw, true);
                Font = Theme.Body;
                Margin = new Padding(0, 4, 0, 4);
                MouseEnter += delegate { hovered = true; Invalidate(); };
                MouseLeave += delegate { hovered = false; Invalidate(); };
                Click += delegate { ShowPopup(); };
                KeyDown += delegate(object sender, KeyEventArgs e)
                {
                    if (e.KeyCode == Keys.Space || e.KeyCode == Keys.Enter || e.KeyCode == Keys.Down && e.Alt)
                    {
                        ShowPopup();
                        e.Handled = true;
                    }
                    else if (e.KeyCode == Keys.Down && selectedIndex + 1 < items.Count)
                    {
                        SelectedIndex = selectedIndex + 1;
                        e.Handled = true;
                    }
                    else if (e.KeyCode == Keys.Up && selectedIndex > 0)
                    {
                        SelectedIndex = selectedIndex - 1;
                        e.Handled = true;
                    }
                };
            }

            internal void Add(string label, T value)
            {
                items.Add(new Choice<T>(label, value));
            }

            internal Choice<T> SelectedItem
            {
                get { return selectedIndex >= 0 && selectedIndex < items.Count ? items[selectedIndex] : null; }
            }

            internal int SelectedIndex
            {
                get { return selectedIndex; }
                set
                {
                    if (value < 0 || value >= items.Count || value == selectedIndex) return;
                    selectedIndex = value;
                    Text = SelectedItem.Label;
                    Invalidate();
                    if (SelectedIndexChanged != null) SelectedIndexChanged(this, EventArgs.Empty);
                }
            }

            private void ShowPopup()
            {
                if (items.Count == 0) return;
                if (menu == null) CreatePopup();
                for (int i = 0; i < items.Count; i++)
                {
                    ((ToolStripMenuItem)menu.Items[i]).Checked = i == selectedIndex;
                }
                menu.MinimumSize = new Size(Width, 0);
                menu.Show(this, new Point(0, Height + 2));
            }

            private void CreatePopup()
            {
                menu = Theme.Menu();
                for (int i = 0; i < items.Count; i++)
                {
                    int idx = i;
                    Peer peer = items[i].Value as Peer;
                    ToolStripMenuItem item = peer == null
                        ? new ToolStripMenuItem(items[i].Label)
                        : new ProfileMenuItem
                        {
                            Text = items[i].Label,
                            Identity = peer.Id,
                            Avatar = peer.Avatar,
                            Detail = Convert.ToString(peer.Endpoint)
                        };
                    item.Click += delegate { SelectedIndex = idx; };
                    menu.Items.Add(item);
                }
            }

            protected override void Dispose(bool disposing)
            {
                // Closed 触发后 WinForms 仍会访问菜单句柄。
                if (disposing && menu != null)
                {
                    menu.Dispose();
                    menu = null;
                }
                base.Dispose(disposing);
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                Graphics g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                using (var bg = new SolidBrush(Theme.Surface)) g.FillRectangle(bg, ClientRectangle);
                var rect = new RectangleF(0.5f, 0.5f, Width - 1f, Height - 1f);
                Color fill = hovered ? Theme.SurfaceContainerHigh : Theme.SurfaceContainerLow;
                Color border = Focused ? Theme.Blue : (hovered ? Theme.Blue : Theme.OutlineVariant);
                using (GraphicsPath path = Theme.RoundedF(rect, 8f))
                using (var brush = new SolidBrush(fill))
                using (var pen = new Pen(border, Focused ? 1.5f : 1f))
                {
                    g.FillPath(brush, path);
                    g.DrawPath(pen, path);
                }
                int left = 12;
                if (typeof(T) == typeof(Peer) && SelectedItem != null)
                {
                    Peer peer = SelectedItem.Value as Peer;
                    int edge = Height - 8;
                    if (peer == null) Theme.Glyph(g, "people", new Rectangle(left, 6, edge - 4, edge - 4), Theme.Blue);
                    else
                    {
                        int halo = Theme.AvatarHalo(edge);
                        g.DrawImageUnscaled(Theme.CachedAvatar(edge, peer.Id, false, peer.Avatar), left - halo, 4 - halo);
                    }
                    left += edge + 8;
                }
                var textRect = new Rectangle(left, 0, Math.Max(1, Width - left - 28), Height);
                TextRenderer.DrawText(
                    g, Text, Font, textRect, Theme.Ink, TextFormatFlags.SingleLine | TextFormatFlags.VerticalCenter |
                    TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
                int cx = Width - 18;
                int cy = Height / 2;
                using (var pen = new Pen(Theme.Muted, 1.5f))
                {
                    g.DrawLines(pen, new[] { new PointF(cx - 4, cy - 2), new PointF(cx, cy + 2), new PointF(cx + 4, cy - 2) });
                }
            }
        }

        private readonly LocalStore store;
        private readonly LanService network;
        private readonly MainForm main;
        private readonly PickerButton<Peer> peerPicker = new PickerButton<Peer>(I18n.T("清理筛选联系人"));
        private readonly PickerButton<int> datePicker = new PickerButton<int>(I18n.T("清理筛选日期"));
        private readonly PickerButton<long> sizePicker = new PickerButton<long>(I18n.T("清理筛选附件大小"));
        private readonly Label previewLabel = Theme.Label(I18n.T("正在统计…"), Theme.Body, Theme.Muted);
        private readonly Label recordCount = Theme.Label("—", Theme.Title, Theme.Ink);
        private readonly Label fileCount = Theme.Label("—", Theme.Title, Theme.Ink);
        private readonly Label fileSize = Theme.Label("—", Theme.Title, Theme.OnPrimaryContainer);
        private readonly Label protectedItems = Theme.Label("", Theme.Small, Theme.Muted);
        private readonly Button deleteRecordsButton;
        private readonly Button deleteFilesButton;
        private readonly Button closeButton;
        private HistoryCleanupPreview currentPreview;
        private int previewVersion;
        private bool busy;

        internal HistoryCleanupPreview CurrentPreview { get { return currentPreview; } }

        internal HistoryCleanupDialog(LocalStore store, LanService network, MainForm main)
        {
            this.store = store;
            this.network = network;
            this.main = main;
            Text = I18n.T("按条件清理聊天记录");
            ClientSize = new Size(620, 454);
            MinimumSize = new Size(580, 440);
            StartPosition = FormStartPosition.CenterParent;
            UseSecondaryChrome();

            var body = new BufferedLayoutTable
            {
                Dock = DockStyle.Fill,
                ColumnCount = 2,
                RowCount = 5,
                Padding = new Padding(24, 14, 24, 16),
                BackColor = Theme.Surface
            };
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 88));
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, 44));
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, 44));
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, 44));
            body.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, 52));

            peerPicker.Add(I18n.T("全部联系人"), null);
            foreach (Peer peer in network.Peers.OrderBy(p => p.DisplayName, StringComparer.OrdinalIgnoreCase))
            {
                peerPicker.Add(peer.DisplayName, peer);
            }
            peerPicker.SelectedIndex = 0;

            datePicker.Add(I18n.T("全部日期"), 0);
            datePicker.Add(I18n.T("7 天前"), 7);
            datePicker.Add(I18n.T("30 天前"), 30);
            datePicker.Add(I18n.T("90 天前"), 90);
            datePicker.Add(I18n.T("180 天前"), 180);
            datePicker.SelectedIndex = 0;

            sizePicker.Add(I18n.T("不限大小"), 0);
            sizePicker.Add(I18n.T("仅含附件"), 1);
            sizePicker.Add("≥ 1 MiB", 1L * 1024 * 1024);
            sizePicker.Add("≥ 10 MiB", 10L * 1024 * 1024);
            sizePicker.Add("≥ 50 MiB", 50L * 1024 * 1024);
            sizePicker.Add("≥ 100 MiB", 100L * 1024 * 1024);
            sizePicker.SelectedIndex = 0;

            peerPicker.SelectedIndexChanged += delegate { RefreshPreviewAsync(); };
            datePicker.SelectedIndexChanged += delegate { RefreshPreviewAsync(); };
            sizePicker.SelectedIndexChanged += delegate { RefreshPreviewAsync(); };

            body.Controls.Add(RowLabel(I18n.T("联系人")), 0, 0);
            body.Controls.Add(peerPicker, 1, 0);
            body.Controls.Add(RowLabel(I18n.T("日期范围")), 0, 1);
            body.Controls.Add(datePicker, 1, 1);
            body.Controls.Add(RowLabel(I18n.T("附件大小")), 0, 2);
            body.Controls.Add(sizePicker, 1, 2);

            var previewCard = new RoundedPanel
            {
                Dock = DockStyle.Fill,
                Radius = 12,
                Fill = Theme.SurfaceContainerLow,
                Border = Theme.OutlineVariant,
                Padding = new Padding(18, 10, 18, 10),
                Margin = new Padding(0, 12, 0, 6)
            };
            var metrics = new BufferedLayoutTable
            {
                Dock = DockStyle.Fill, ColumnCount = 3, RowCount = 4,
                BackColor = previewCard.Fill, AccessibleName = I18n.T("清理预览")
            };
            metrics.RowStyles.Add(new RowStyle(SizeType.Absolute, 26));
            metrics.RowStyles.Add(new RowStyle(SizeType.Percent, 45));
            metrics.RowStyles.Add(new RowStyle(SizeType.Percent, 55));
            metrics.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            previewLabel.Dock = DockStyle.Fill;
            previewLabel.Margin = Padding.Empty;
            previewLabel.AutoEllipsis = true;
            previewLabel.Font = Theme.Section;
            metrics.Controls.Add(previewLabel, 0, 0);
            metrics.SetColumnSpan(previewLabel, 3);
            string[] titles = { I18n.T("聊天记录"), I18n.T("接收文件"), I18n.T("可释放空间") };
            Label[] values = { recordCount, fileCount, fileSize };
            for (int i = 0; i < titles.Length; i++)
            {
                metrics.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, i == 2 ? 38 : 31));
                var label = Theme.Label(titles[i], Theme.Body, Theme.Muted);
                label.TextAlign = ContentAlignment.BottomLeft;
                label.Dock = DockStyle.Fill;
                label.Margin = Padding.Empty;
                metrics.Controls.Add(label, i, 1);
                values[i].TextAlign = ContentAlignment.TopLeft;
                values[i].Dock = DockStyle.Fill;
                values[i].Margin = new Padding(0, 3, 0, 0);
                values[i].AccessibleName = titles[i];
                metrics.Controls.Add(values[i], i, 2);
            }
            protectedItems.Dock = DockStyle.Fill;
            protectedItems.AutoSize = true;
            protectedItems.Margin = new Padding(0, 4, 0, 0);
            protectedItems.Padding = new Padding(0, 5, 0, 0);
            protectedItems.Paint += delegate(object sender, PaintEventArgs e)
            {
                using (var pen = new Pen(Theme.Line)) e.Graphics.DrawLine(pen, 0, 0, protectedItems.Width, 0);
            };
            protectedItems.Visible = false;
            metrics.Controls.Add(protectedItems, 0, 3);
            metrics.SetColumnSpan(protectedItems, 3);
            previewCard.Controls.Add(metrics);
            body.Controls.Add(previewCard, 0, 3);
            body.SetColumnSpan(previewCard, 2);

            var buttons = new FlowLayoutPanel
            {
                Dock = DockStyle.Fill,
                FlowDirection = FlowDirection.RightToLeft,
                WrapContents = false,
                Padding = new Padding(0, 8, 0, 0),
                BackColor = Theme.Surface
            };
            closeButton = Theme.Button(I18n.T("取消"), delegate { DialogResult = DialogResult.Cancel; Close(); }, false);
            deleteFilesButton = Theme.Button(I18n.T("清理接收文件"), async delegate { await ConfirmAndDeleteFilesAsync(); }, false);
            deleteRecordsButton = Theme.Button(I18n.T("删除聊天记录"), async delegate { await ConfirmAndDeleteRecordsAsync(); }, false);
            foreach (Button b in new[] { closeButton, deleteFilesButton, deleteRecordsButton })
            {
                DialogLayout.StyleSecondary(b);
                b.Width = b == closeButton ? 96 : 156;
                b.Height = 38;
                b.Margin = new Padding(10, 0, 0, 0);
            }
            ApplyDangerButtonState(deleteFilesButton, false);
            ApplyDangerButtonState(deleteRecordsButton, false);
            buttons.Controls.Add(closeButton);
            buttons.Controls.Add(deleteFilesButton);
            buttons.Controls.Add(deleteRecordsButton);
            body.Controls.Add(buttons, 0, 4);
            body.SetColumnSpan(buttons, 2);
            Surface.Controls.Add(body);

            CancelButton = closeButton;
            Shown += delegate { RefreshPreviewAsync(); };
        }

        private static void ApplyDangerButtonState(Button button, bool enabled)
        {
            button.Enabled = enabled;
            button.ForeColor = enabled ? Theme.DangerInk : Theme.Muted;
        }

        private void ShowPreviewStatus(string text)
        {
            currentPreview = null;
            ApplyDangerButtonState(deleteRecordsButton, false);
            ApplyDangerButtonState(deleteFilesButton, false);
            previewLabel.Text = text;
            recordCount.Text = fileCount.Text = fileSize.Text = "—";
            protectedItems.Visible = false;
        }

        private static Label RowLabel(string text)
        {
            Label label = Theme.Label(text, Theme.Section, Theme.Muted);
            label.Dock = DockStyle.Fill;
            label.TextAlign = ContentAlignment.MiddleLeft;
            return label;
        }

        private HistoryCleanupFilter BuildFilter(out string peerLabel)
        {
            Choice<Peer> peerChoice = peerPicker.SelectedItem;
            Choice<int> dateChoice = datePicker.SelectedItem;
            Choice<long> sizeChoice = sizePicker.SelectedItem;
            peerLabel = peerChoice == null ? "全部联系人" : peerChoice.Label;
            int days = dateChoice == null ? 0 : dateChoice.Value;
            return new HistoryCleanupFilter
            {
                PeerId = peerChoice == null || peerChoice.Value == null ? "" : peerChoice.Value.Id,
                BeforeLocal = days > 0 ? DateTime.Now.Date.AddDays(-days) : (DateTime?)null,
                MinAttachmentBytes = sizeChoice == null ? 0 : sizeChoice.Value
            };
        }

        private bool IsRecordBusy(ChatRecord record)
        {
            return main != null && main.IsCleanupRecordBusy(record);
        }

        private bool IsFileBusy(ChatRecord record, FileTransferState file)
        {
            return main != null && main.IsCleanupFileBusy(record, file);
        }

        private async void RefreshPreviewAsync()
        {
            if (IsDisposed || Disposing || busy) return;
            int version = ++previewVersion;
            string peerLabel;
            HistoryCleanupFilter filter = BuildFilter(out peerLabel);
            string[] peerIds = network.Peers.Select(p => p.Id).ToArray();
            ShowPreviewStatus("正在统计…");
            try
            {
                HistoryCleanupPreview preview = await Task.Run(() =>
                    HistoryCleanupEngine.Preview(store, peerIds, filter, peerLabel, IsRecordBusy, IsFileBusy));
                if (IsDisposed || Disposing || version != previewVersion) return;
                currentPreview = preview;
                previewLabel.Text = preview.DeletableRecords.Count == 0 && preview.DeletableReceivedFileCount == 0
                    ? "没有可清理的记录或文件" : "清理预览";
                recordCount.Text = preview.DeletableRecords.Count + " 条";
                fileCount.Text = preview.DeletableReceivedFileCount + " 个";
                fileSize.Text = Theme.SizeText(preview.DeletableReceivedBytes);
                protectedItems.Text = preview.ProtectedSummary();
                protectedItems.Visible = protectedItems.Text.Length > 0;
                ApplyDangerButtonState(deleteRecordsButton, !busy && preview.DeletableRecords.Count > 0);
                ApplyDangerButtonState(deleteFilesButton, !busy && preview.DeletableReceivedFileCount > 0);
            }
            catch (Exception error)
            {
                if (IsDisposed || Disposing || version != previewVersion) return;
                ShowPreviewStatus("预览失败：" + error.Message);
            }
        }

        private void SetCleaning(bool cleaning)
        {
            busy = cleaning;
            peerPicker.Enabled = datePicker.Enabled = sizePicker.Enabled = !cleaning;
            closeButton.Text = cleaning ? "关闭窗口" : "取消";
            if (cleaning)
            {
                previewVersion++;
                ShowPreviewStatus("正在清理…");
            }
            else RefreshPreviewAsync();
        }

        private async Task ConfirmAndDeleteRecordsAsync()
        {
            if (busy || currentPreview == null || currentPreview.DeletableRecords.Count == 0) return;
            HistoryCleanupPreview snapshot = currentPreview;
            string detail = snapshot.DeletableRecords.Count + " 条聊天记录\n"
                + snapshot.ScopeText + "\n删除后无法撤销";
            using (var confirm = new ConfirmDialog("确认删除聊天记录？", detail, "删除记录", true))
            {
                if (confirm.ShowDialog(this) != DialogResult.OK) return;
            }
            SetCleaning(true);
            try
            {
                var removed = new List<HistoryCleanupEngine.RemovedBatch>();
                int deleted;
                try
                {
                    deleted = await Task.Run(() => HistoryCleanupEngine.DeleteMatchedRecords(
                        store, snapshot, IsRecordBusy, removed, network));
                }
                finally
                {
                    // 各会话分别提交，后续失败或弹窗关闭时仍需发布已经落盘的结果。
                    if (main != null) main.NotifyCleanupChanged(removed);
                }
                if (IsDisposed || Disposing || !Visible) return;
                using (var done = new NoticeDialog("聊天记录已清理", "已删除 " + deleted + " 条聊天记录，已接收文件与原件保留。"))
                {
                    done.ShowDialog(this);
                }
            }
            catch (Exception error)
            {
                if (!IsDisposed)
                {
                    using (var notice = new NoticeDialog("删除记录未完成", error.Message)) notice.ShowDialog(this);
                }
            }
            finally
            {
                if (!IsDisposed) SetCleaning(false);
            }
        }

        private async Task ConfirmAndDeleteFilesAsync()
        {
            if (busy || currentPreview == null || currentPreview.DeletableReceivedFileCount == 0) return;
            HistoryCleanupPreview snapshot = currentPreview;
            string detail = snapshot.DeletableReceivedFileCount + " 个文件 · "
                + Theme.SizeText(snapshot.DeletableReceivedBytes) + "\n"
                + snapshot.ScopeText + "\n删除后无法撤销";
            using (var confirm = new ConfirmDialog("确认删除本机接收文件？", detail, "删除文件", true))
            {
                if (confirm.ShowDialog(this) != DialogResult.OK) return;
            }
            SetCleaning(true);
            try
            {
                var changed = new Dictionary<ChatRecord, List<string>>();
                ReceivedFilesDeletionResult result;
                try
                {
                    result = await Task.Run(() => HistoryCleanupEngine.DeleteMatchedReceivedFiles(
                        store, snapshot, IsFileBusy, (record, path) => {
                            List<string> paths;
                            if (!changed.TryGetValue(record, out paths)) changed.Add(record, paths = new List<string>());
                            paths.Add(path);
                        }));
                }
                finally
                {
                    if (main != null) main.NotifyCleanupFilesChanged(changed);
                }
                if (IsDisposed || Disposing || !Visible) return;
                string summary = "已删除 " + result.DeletedCount + " 个本机接收文件。"
                    + (result.SkippedBusyCount > 0 ? "\n已跳过 " + result.SkippedBusyCount + " 个在途文件。" : "")
                    + (result.FailedCount > 0 ? "\n已保留 " + result.FailedCount + " 个未授权、已修改或被占用的文件。" : "");
                using (var done = new NoticeDialog("接收文件已清理", summary)) done.ShowDialog(this);
            }
            catch (Exception error)
            {
                if (!IsDisposed)
                {
                    using (var notice = new NoticeDialog("清理文件未完成", error.Message)) notice.ShowDialog(this);
                }
            }
            finally
            {
                if (!IsDisposed) SetCleaning(false);
            }
        }
    }
}
