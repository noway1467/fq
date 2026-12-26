using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class TransferWindow
    {
        internal sealed class FailedRetryEntry
        {
            internal string Id;
            internal string LocateKey;
            internal bool Outgoing;
            internal ChatRecord Record;
            internal FileTransferState PrimaryFile;
            internal string PrimaryFileName;
            internal string DisplayTitle;
            internal string TooltipText;
            internal string PeerName;
            internal string MetaText;
            internal string FailureReason;
            internal int FileCount;
            internal string Fingerprint;
        }

        private FailedRetryEntry[] CollectFailedRetryEntries(Item[] rows)
        {
            var entries = new List<FailedRetryEntry>();
            var outgoingOrder = new List<string>();
            var outgoingGroups = new Dictionary<string, List<Item>>(StringComparer.Ordinal);
            var incomingIndex = new List<Tuple<int, Item>>();
            var outgoingPosition = new Dictionary<string, int>(StringComparer.Ordinal);
            int seq = 0;
            for (int i = 0; i < rows.Length; i++)
            {
                Item item = rows[i];
                if (IsFailedRetryableIncoming(item))
                {
                    incomingIndex.Add(Tuple.Create(seq++, item));
                }
                else if (IsFailedRetryableOutgoing(item))
                {
                    string key = item.Record.PeerId + "/" + item.Record.Packet;
                    List<Item> group;
                    if (!outgoingGroups.TryGetValue(key, out group))
                    {
                        group = new List<Item>();
                        outgoingGroups[key] = group;
                        outgoingOrder.Add(key);
                        outgoingPosition[key] = seq++;
                    }
                    group.Add(item);
                }
            }
            var merged = new List<Tuple<int, FailedRetryEntry>>(incomingIndex.Count + outgoingOrder.Count);
            foreach (Tuple<int, Item> pair in incomingIndex)
            {
                merged.Add(Tuple.Create(pair.Item1, BuildIncomingFailedEntry(pair.Item2)));
            }
            foreach (string packetKey in outgoingOrder)
            {
                merged.Add(Tuple.Create(outgoingPosition[packetKey], BuildOutgoingFailedEntry(outgoingGroups[packetKey])));
            }
            merged.Sort((a, b) => a.Item1.CompareTo(b.Item1));
            for (int i = 0; i < merged.Count; i++) entries.Add(merged[i].Item2);
            return entries.ToArray();
        }

        private static FailedRetryEntry BuildIncomingFailedEntry(Item item)
        {
            string rawReason = !String.IsNullOrEmpty(item.File.Error) &&
                item.State.IndexOf(item.File.Error, StringComparison.Ordinal) < 0
                ? item.State + "：" + item.File.Error
                : item.State;
            string reason = I18n.Dynamic(rawReason);
            string meta = I18n.Tf("来自 {0}", item.Peer) + item.MetaSuffix;
            string tooltip = item.File.Name + "\n" + meta + "\n" + reason;
            return new FailedRetryEntry
            {
                Id = item.Key,
                LocateKey = item.Key,
                Outgoing = false,
                Record = item.Record,
                PrimaryFile = item.File,
                PrimaryFileName = item.File.Name,
                DisplayTitle = item.File.Name,
                TooltipText = tooltip,
                PeerName = item.Peer,
                MetaText = meta,
                FailureReason = reason,
                FileCount = 1,
                Fingerprint = String.Join("\0", new[] { item.Key, item.File.Name, meta, reason })
            };
        }

        private static FailedRetryEntry BuildOutgoingFailedEntry(List<Item> group)
        {
            Item first = group[0];
            int count = group.Count;
            string title = count == 1
                ? first.File.Name
                : I18n.Tf("{0} 等 {1} 个文件", first.File.Name, count);
            long totalSize = group.Sum(entry => entry.File.Size);
            string time = first.TimeText ?? "";
            string meta = I18n.Tf("发送给 {0}", first.Peer) + " · " + Theme.SizeText(totalSize) +
                (time.Length > 0 ? " · " + time : "");
            string recordState = first.Record.State ?? "";
            string fileState = first.State ?? "";
            string rawReason = !String.IsNullOrEmpty(recordState) ? recordState : fileState;
            if (String.IsNullOrEmpty(rawReason)) rawReason = "发送失败";
            string reason = I18n.Dynamic(rawReason);
            var names = group.Take(8).Select(entry => entry.File.Name).ToList();
            if (count > 8) names.Add(I18n.Tf("另有 {0} 个文件", count - 8));
            string tooltip = String.Join("\n", names) + "\n" + meta + "\n" + reason;
            string id = first.Record.PeerId + "/" + first.Record.Packet + "/out";
            return new FailedRetryEntry
            {
                Id = id,
                LocateKey = first.Key,
                Outgoing = true,
                Record = first.Record,
                PrimaryFile = first.File,
                PrimaryFileName = first.File.Name,
                DisplayTitle = title,
                TooltipText = tooltip,
                PeerName = first.Peer,
                MetaText = meta,
                FailureReason = reason,
                FileCount = count,
                Fingerprint = String.Join("\0", new[] { id, title, meta, reason, count.ToString() })
            };
        }

        internal void OpenFailedRetryDialog()
        {
            if (IsDisposed || Disposing) return;
            FailedRetryEntry[] entries = CollectFailedRetryEntries(CurrentScopeItems());
            bool busy = batchOperationPending || taskOperationPending || marked.Count > 0;
            if (failedRetryDialog != null && !failedRetryDialog.IsDisposed)
            {
                failedRetryDialog.UpdateEntries(entries, busy);
                if (failedRetryDialog.WindowState == FormWindowState.Minimized)
                    failedRetryDialog.WindowState = FormWindowState.Normal;
                failedRetryDialog.BringToFront();
                failedRetryDialog.Activate();
                return;
            }
            failedRetryDialog = new FailedRetryDialog(this, entries, busy);
            failedRetryDialog.FormClosed += delegate { failedRetryDialog = null; };
            failedRetryDialog.Show(this);
        }

        internal bool LocateTaskByKey(string key)
        {
            if (IsDisposed || String.IsNullOrEmpty(key)) return false;
            for (int i = 0; i < list.Items.Count; i++)
            {
                Item item = (Item)list.Items[i];
                if (item.Key != key) continue;
                list.SelectedIndex = i;
                list.TopIndex = Math.Max(0, i - 1);
                return true;
            }
            return false;
        }

        internal bool RetryFailedEntry(FailedRetryEntry entry)
        {
            if (entry == null || batchOperationPending || taskOperationPending || IsDisposed) return false;
            if (!entry.Outgoing)
            {
                Item current = CurrentScopeItems().FirstOrDefault(item => item.Key == entry.Id);
                if (current == null || !IsFailedRetryableIncoming(current)) return false;
                bool ok = RunTransferAction(current, false);
                if (!IsDisposed) RefreshRows();
                return ok;
            }
            Item target = CurrentScopeItems().FirstOrDefault(
                item => item.Record.Outgoing && item.Record.PeerId == entry.Record.PeerId &&
                    item.Record.Packet == entry.Record.Packet && IsFailedRetryableOutgoing(item));
            if (target == null) return false;
            bool started = main.RetryOutgoingRecordFromTasks(target.Record);
            if (!IsDisposed) RefreshRows();
            return started;
        }

        internal async Task<bool> DismissFailedRetryEntryAsync(FailedRetryEntry entry)
        {
            if (entry == null || batchOperationPending || taskOperationPending || IsDisposed) return false;
            if (!InvokeRequired && SynchronizationContext.Current == null)
                SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            taskOperationPending = true;
            SyncQuickBatchEnabled();
            try
            {
                if (!entry.Outgoing)
                {
                    Item current = CurrentScopeItems().FirstOrDefault(item => item.Key == entry.Id);
                    if (current == null || !IsFailedRetryableIncoming(current)) return false;
                    await main.CancelReceiveTask(current.Record, current.File.Id);
                    return true;
                }
                Item target = CurrentScopeItems().FirstOrDefault(item => item.Record.PeerId == entry.Record.PeerId &&
                    item.Record.Packet == entry.Record.Packet && IsFailedRetryableOutgoing(item));
                if (target == null) return false;
                bool stopped = await main.StopOutgoingRetryAsync(target.Record);
                if (stopped) main.FileReceiveStatus(I18n.T("已移出重试列表，本机原文件保留。"));
                return stopped;
            }
            catch (Exception error)
            {
                if (IsDisposed || Disposing) main.FileReceiveStatus("操作未完成：" + error.Message);
                else using (var notice = new NoticeDialog("操作未完成", error.Message)) notice.ShowDialog(this);
                return false;
            }
            finally
            {
                taskOperationPending = false;
                if (!IsDisposed)
                {
                    localFileSignature = null;
                    RefreshRows();
                }
            }
        }

        private async Task StopOutgoingFromMenuAsync(ChatRecord record)
        {
            if (record == null || batchOperationPending || taskOperationPending || IsDisposed) return;
            if (!InvokeRequired && SynchronizationContext.Current == null)
                SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            taskOperationPending = true;
            SyncQuickBatchEnabled();
            try
            {
                if (await main.StopOutgoingRetryAsync(record))
                    main.FileReceiveStatus(I18n.T("已停止重试，本机原文件保留。"));
            }
            catch (Exception error)
            {
                if (IsDisposed || Disposing) main.FileReceiveStatus("操作未完成：" + error.Message);
                else using (var notice = new NoticeDialog("操作未完成", error.Message)) notice.ShowDialog(this);
            }
            finally
            {
                taskOperationPending = false;
                if (!IsDisposed)
                {
                    localFileSignature = null;
                    RefreshRows();
                }
            }
        }

        internal sealed class FailedRetryDialog : ModernWindow
        {
            private const int PageSize = 50;
            private readonly TransferWindow ownerWindow;
            private readonly Label summaryLabel = Theme.Label("", Theme.Body, Theme.Muted);
            private readonly Label pageLabel = Theme.Label("", Theme.Small, Theme.Muted);
            private readonly RoundedButton prevButton;
            private readonly RoundedButton nextButton;
            private readonly Panel listViewport;
            private readonly OverlayScrollPanel listHost;
            private readonly Panel listContent;
            private readonly Label emptyLabel = Theme.Label("", Theme.Body, Theme.Muted);
            private readonly Label footerHint = Theme.Label("", Theme.Small, Theme.Muted);
            private readonly Button retryAllButton;
            private readonly Button closeButton;
            private readonly Panel footerDivider = new Panel { Dock = DockStyle.Top, Height = 1 };
            private readonly Panel footerPanel;
            private readonly ToolTip tips = new ToolTip();
            private FailedRetryEntry[] entries = new FailedRetryEntry[0];
            private int page;
            private bool busy;
            private string renderedSignature;

            internal FailedRetryDialog(TransferWindow owner, FailedRetryEntry[] initial, bool isBusy)
            {
                ownerWindow = owner;
                Text = I18n.T("待重试失败项");
                ClientSize = new Size(600, 512);
                MinimumSize = new Size(460, 320);
                StartPosition = FormStartPosition.CenterParent;
                UseSecondaryChrome();

                var root = new BufferedLayoutTable
                {
                    Dock = DockStyle.Fill,
                    ColumnCount = 1,
                    RowCount = 3,
                    Margin = Padding.Empty
                };
                root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
                root.RowStyles.Add(new RowStyle(SizeType.Absolute, 42));
                root.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
                root.RowStyles.Add(new RowStyle(SizeType.Absolute, 58));

                var header = new BufferedPanel
                {
                    Dock = DockStyle.Fill,
                    Padding = new Padding(20, 4, 20, 4),
                    Margin = Padding.Empty
                };
                var pager = new FlowLayoutPanel
                {
                    Dock = DockStyle.Right,
                    AutoSize = true,
                    AutoSizeMode = AutoSizeMode.GrowAndShrink,
                    WrapContents = false,
                    FlowDirection = FlowDirection.LeftToRight,
                    Margin = Padding.Empty,
                    Padding = Padding.Empty
                };
                prevButton = (RoundedButton)Theme.IconButton("chevron-left", I18n.T("上一页"), delegate
                {
                    if (page == 0) return;
                    page--;
                    RebuildCards(true);
                }, false);
                nextButton = (RoundedButton)Theme.IconButton("chevron-right", I18n.T("下一页"), delegate
                {
                    int totalPages = Math.Max(1, (entries.Length + PageSize - 1) / PageSize);
                    if (page + 1 >= totalPages) return;
                    page++;
                    RebuildCards(true);
                }, false);
                foreach (RoundedButton nav in new[] { prevButton, nextButton })
                {
                    nav.Size = new Size(28, 28);
                    nav.MinimumSize = new Size(28, 28);
                    nav.Radius = 7;
                    nav.Margin = new Padding(2, 3, 2, 3);
                    tips.SetToolTip(nav, nav.AccessibleName);
                }
                pageLabel.AutoSize = true;
                pageLabel.TextAlign = ContentAlignment.MiddleCenter;
                pageLabel.Margin = new Padding(6, 9, 6, 0);
                pager.Controls.Add(prevButton);
                pager.Controls.Add(pageLabel);
                pager.Controls.Add(nextButton);
                summaryLabel.Dock = DockStyle.Fill;
                summaryLabel.AutoEllipsis = true;
                header.Controls.Add(summaryLabel);
                header.Controls.Add(pager);
                summaryLabel.BringToFront();
                root.Controls.Add(header, 0, 0);

                listViewport = new BufferedPanel
                {
                    Dock = DockStyle.Fill,
                    Margin = Padding.Empty
                };
                listHost = new OverlayScrollPanel
                {
                    Dock = DockStyle.Fill,
                    AutoScroll = true,
                    Padding = Padding.Empty,
                    Margin = Padding.Empty
                };
                listContent = new BufferedPanel
                {
                    Location = Point.Empty,
                    Width = 560,
                    Height = 0,
                    Margin = Padding.Empty
                };
                emptyLabel.Dock = DockStyle.Fill;
                emptyLabel.TextAlign = ContentAlignment.MiddleCenter;
                listHost.Controls.Add(listContent);
                listHost.Controls.Add(emptyLabel);
                emptyLabel.BringToFront();
                listHost.SizeChanged += delegate { LayoutCardWidths(); };
                listViewport.Controls.Add(listHost);
                listHost.AttachRail();
                root.Controls.Add(listViewport, 0, 1);

                footerPanel = new BufferedPanel
                {
                    Dock = DockStyle.Fill,
                    Margin = Padding.Empty
                };
                var footerInner = new BufferedLayoutTable
                {
                    Dock = DockStyle.Fill,
                    ColumnCount = 3,
                    RowCount = 1,
                    Padding = new Padding(20, 10, 20, 10),
                    Margin = Padding.Empty
                };
                footerInner.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
                footerInner.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
                footerInner.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 112));
                footerInner.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 92));
                footerHint.Dock = DockStyle.Fill;
                footerHint.AutoEllipsis = true;
                footerHint.UseMnemonic = false;
                footerHint.Text = I18n.T("移出仅停止重试，保留原文件与记录");
                retryAllButton = Theme.Button(I18n.T("全部重试"), delegate { ownerWindow.RetryFailedCurrentScope(); }, true);
                retryAllButton.Dock = DockStyle.Fill;
                retryAllButton.Margin = new Padding(8, 0, 6, 0);
                closeButton = Theme.Button(I18n.T("关闭"), delegate { Close(); }, false);
                closeButton.Dock = DockStyle.Fill;
                closeButton.Margin = new Padding(4, 0, 0, 0);
                DialogLayout.StyleSecondary(closeButton);
                CancelButton = closeButton;
                footerInner.Controls.Add(footerHint, 0, 0);
                footerInner.Controls.Add(retryAllButton, 1, 0);
                footerInner.Controls.Add(closeButton, 2, 0);
                footerPanel.Controls.Add(footerInner);
                footerPanel.Controls.Add(footerDivider);
                root.Controls.Add(footerPanel, 0, 2);

                Surface.Controls.Add(root);
                Theme.Changed += ApplyColors;
                ApplyColors();
                UpdateEntries(initial, isBusy);
            }

            internal void ApplyLanguage()
            {
                Text = I18n.T("待重试失败项");
                prevButton.AccessibleName = I18n.T("上一页");
                nextButton.AccessibleName = I18n.T("下一页");
                tips.SetToolTip(prevButton, prevButton.AccessibleName);
                tips.SetToolTip(nextButton, nextButton.AccessibleName);
                footerHint.Text = I18n.T("移出仅停止重试，保留原文件与记录");
                retryAllButton.Text = I18n.T("全部重试");
                closeButton.Text = I18n.T("关闭");
                renderedSignature = null;
                RebuildCards(true);
            }

            internal void SetBusy(bool isBusy)
            {
                if (busy == isBusy) return;
                busy = isBusy;
                SyncEnabledState();
            }

            internal void UpdateEntries(FailedRetryEntry[] next, bool isBusy)
            {
                entries = next ?? new FailedRetryEntry[0];
                busy = isBusy;
                int totalPages = Math.Max(1, (entries.Length + PageSize - 1) / PageSize);
                if (page >= totalPages) page = totalPages - 1;
                RebuildCards(false);
            }

            private void ApplyColors()
            {
                BackColor = Theme.Surface;
                listViewport.BackColor = listHost.BackColor = listContent.BackColor = emptyLabel.BackColor = Theme.Surface;
                summaryLabel.ForeColor = pageLabel.ForeColor = emptyLabel.ForeColor = footerHint.ForeColor = Theme.Muted;
                footerDivider.BackColor = Theme.Line;
                footerPanel.BackColor = Theme.SurfaceContainerLow;
                prevButton.BackColor = nextButton.BackColor = Theme.Surface;
                prevButton.ForeColor = nextButton.ForeColor = Theme.Muted;
                DialogLayout.StyleSecondary(closeButton);
                foreach (Control child in listContent.Controls)
                {
                    FailedRetryCard card = child as FailedRetryCard;
                    if (card != null) card.ApplyColors();
                }
                Invalidate(true);
            }

            private void SyncEnabledState()
            {
                bool allow = !busy && entries.Length > 0;
                retryAllButton.Enabled = allow;
                foreach (Control child in listContent.Controls)
                {
                    FailedRetryCard card = child as FailedRetryCard;
                    if (card != null) card.SetBusy(busy);
                }
            }

            private void RebuildCards(bool force)
            {
                int total = entries.Length;
                int totalPages = Math.Max(1, (total + PageSize - 1) / PageSize);
                int start = page * PageSize;
                int count = Math.Max(0, Math.Min(PageSize, total - start));
                string nextSummary = total == 0 ? "" : I18n.Tf("当前筛选范围内共 {0} 项待重试", total);
                if (summaryLabel.Text != nextSummary) summaryLabel.Text = nextSummary;
                bool paged = totalPages > 1;
                prevButton.Visible = nextButton.Visible = pageLabel.Visible = paged;
                if (paged)
                {
                    prevButton.Enabled = page > 0;
                    nextButton.Enabled = page + 1 < totalPages;
                    pageLabel.Text = (page + 1) + " / " + totalPages;
                }
                emptyLabel.Text = I18n.T("当前没有待重试的失败项");
                emptyLabel.Visible = total == 0;
                listContent.Visible = total > 0;

                string sig = page + "|" + String.Join("\n", entries.Skip(start).Take(count).Select(e => e.Fingerprint));
                if (!force && sig == renderedSignature)
                {
                    SyncEnabledState();
                    return;
                }
                renderedSignature = sig;

                int scrollY = force ? 0 : -listHost.AutoScrollPosition.Y;
                listHost.AutoScrollPosition = Point.Empty;
                listHost.SuspendLayout();
                listContent.SuspendLayout();
                foreach (Control old in listContent.Controls.Cast<Control>().ToArray())
                {
                    tips.SetToolTip(old, null);
                    foreach (Control button in old.Controls) tips.SetToolTip(button, null);
                    listContent.Controls.Remove(old);
                    old.Dispose();
                }
                float scale;
                using (Graphics g = CreateGraphics()) scale = g.DpiX / 96F;
                int cardH = (int)Math.Round(86 * scale);
                int gap = (int)Math.Round(8 * scale);
                int padX = (int)Math.Round(20 * scale);
                int padTop = (int)Math.Round(4 * scale);
                int padBottom = (int)Math.Round(8 * scale);
                int hostW = Math.Max(1, listHost.ClientSize.Width);
                int width = ComputeCardWidth(hostW, padX);
                int y = padTop;
                for (int i = 0; i < count; i++)
                {
                    FailedRetryEntry entry = entries[start + i];
                    var card = new FailedRetryCard(entry, tips, busy,
                        delegate { ownerWindow.LocateTaskByKey(entry.LocateKey); },
                        delegate { ownerWindow.RetryFailedEntry(entry); },
                        async delegate { await ownerWindow.DismissFailedRetryEntryAsync(entry); });
                    card.Location = new Point(padX, y);
                    card.Size = new Size(width, cardH);
                    listContent.Controls.Add(card);
                    y += cardH + gap;
                }
                listContent.Location = Point.Empty;
                listContent.Size = new Size(hostW, count > 0 ? y - gap + padBottom : 0);
                listContent.ResumeLayout(true);
                listHost.ResumeLayout(true);
                LayoutCardWidths();
                if (scrollY > 0) listHost.AutoScrollPosition = new Point(0, scrollY);
                SyncEnabledState();
            }

            private static int ComputeCardWidth(int hostWidth, int padX)
            {
                return Math.Max(220, hostWidth - padX * 2);
            }

            private void LayoutCardWidths()
            {
                if (listContent == null || listContent.IsDisposed) return;
                float scale;
                using (Graphics g = CreateGraphics()) scale = g.DpiX / 96F;
                int padX = (int)Math.Round(20 * scale);
                int hostW = Math.Max(1, listHost.ClientSize.Width);
                int width = ComputeCardWidth(hostW, padX);
                if (listContent.Width == hostW &&
                    (listContent.Controls.Count == 0 ||
                        (listContent.Controls[0].Left == padX && listContent.Controls[0].Width == width)))
                {
                    return;
                }
                listContent.SuspendLayout();
                listContent.Width = hostW;
                foreach (Control child in listContent.Controls)
                {
                    child.Left = padX;
                    child.Width = width;
                }
                listContent.ResumeLayout(true);
            }

            protected override void Dispose(bool disposing)
            {
                if (disposing && !IsDisposed)
                {
                    Theme.Changed -= ApplyColors;
                    tips.Dispose();
                }
                base.Dispose(disposing);
            }
        }

        private sealed class FailedRetryCard : Panel
        {
            private readonly FailedRetryEntry entry;
            private readonly Action onLocate;
            private readonly RoundedButton retryButton;
            private readonly RoundedButton dismissButton;
            private Color fillColor;
            private Color borderColor;
            private bool hovered;

            internal FailedRetryCard(
                FailedRetryEntry entry,
                ToolTip tips,
                bool busy,
                Action onLocate,
                Action onRetry,
                Func<Task> onDismiss)
            {
                this.entry = entry;
                this.onLocate = onLocate;
                SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer |
                    ControlStyles.UserPaint | ControlStyles.ResizeRedraw, true);
                Margin = Padding.Empty;
                Padding = Padding.Empty;
                Cursor = Cursors.Hand;

                retryButton = (RoundedButton)Theme.IconButton("refresh", I18n.Tf("重试 {0}", entry.DisplayTitle),
                    delegate { onRetry(); }, false);
                retryButton.Tag = "retry:" + entry.Id;
                retryButton.Radius = 18;
                retryButton.MinimumSize = Size.Empty;
                tips.SetToolTip(retryButton, I18n.T("重试此项"));

                dismissButton = (RoundedButton)Theme.IconButton("close", I18n.Tf("移出 {0}", entry.DisplayTitle),
                    async delegate { await onDismiss(); }, false);
                dismissButton.Tag = "dismiss:" + entry.Id;
                dismissButton.Radius = 18;
                dismissButton.MinimumSize = Size.Empty;
                tips.SetToolTip(dismissButton, I18n.T("移出重试列表"));

                MouseEnter += delegate { SetHovered(true); };
                MouseLeave += delegate { SetHovered(false); };
                MouseClick += delegate(object sender, MouseEventArgs e)
                {
                    if (e.Button == MouseButtons.Left && e.X < retryButton.Left) this.onLocate();
                };
                tips.SetToolTip(this, entry.TooltipText);

                Controls.Add(retryButton);
                Controls.Add(dismissButton);
                SizeChanged += delegate { LayoutChildren(); };
                ApplyColors();
                SetBusy(busy);
                LayoutChildren();
            }

            private void SetHovered(bool value)
            {
                if (hovered == value) return;
                hovered = value;
                fillColor = hovered ? Theme.SurfaceContainerHigh : Theme.SurfaceContainerLow;
                BackColor = fillColor;
                retryButton.BackColor = fillColor;
                dismissButton.BackColor = fillColor;
                Invalidate(true);
            }

            internal void SetBusy(bool busy)
            {
                retryButton.Enabled = !busy;
                dismissButton.Enabled = !busy;
            }

            internal void ApplyColors()
            {
                fillColor = hovered ? Theme.SurfaceContainerHigh : Theme.SurfaceContainerLow;
                BackColor = fillColor;
                borderColor = Theme.Blend(Theme.Line, Theme.Surface, 0.55F);
                retryButton.BackColor = fillColor;
                retryButton.ForeColor = Theme.Blue;
                retryButton.HoverBack = Theme.Sky;
                retryButton.HoverFore = Theme.OnPrimaryContainer;
                retryButton.Border = Color.Empty;
                dismissButton.BackColor = fillColor;
                dismissButton.ForeColor = Theme.Muted;
                dismissButton.HoverBack = Theme.DangerSurface;
                dismissButton.HoverFore = Theme.Danger;
                dismissButton.Border = Color.Empty;
                Invalidate(true);
            }

            private void LayoutChildren()
            {
                float s;
                using (Graphics g = CreateGraphics()) s = g.DpiX / 96F;
                int padX = (int)Math.Round(12 * s);
                int btnSize = (int)Math.Round(34 * s);
                int gap = (int)Math.Round(8 * s);
                int btnY = Math.Max(4, (Height - btnSize) / 2);
                int dismissX = Math.Max(padX, Width - padX - btnSize);
                int retryX = Math.Max(padX, dismissX - gap - btnSize);
                dismissButton.Bounds = new Rectangle(dismissX, btnY, btnSize, btnSize);
                retryButton.Bounds = new Rectangle(retryX, btnY, btnSize, btnSize);
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                Graphics g = e.Graphics;
                g.SmoothingMode = SmoothingMode.Default;
                using (var clear = new SolidBrush(Theme.Surface)) g.FillRectangle(clear, ClientRectangle);
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                float s = g.DpiX / 96F;
                var cardRect = new RectangleF(0.5F, 0.5F, Math.Max(1F, Width - 1F), Math.Max(1F, Height - 1F));
                using (GraphicsPath cardPath = Theme.RoundedF(cardRect, 10F * s))
                using (var fill = new SolidBrush(fillColor))
                using (var pen = new Pen(borderColor, 1F))
                {
                    g.FillPath(fill, cardPath);
                    g.DrawPath(pen, cardPath);
                }
                int padX = (int)Math.Round(12 * s);
                int iconSize = (int)Math.Round(38 * s);
                int iconY = Math.Max(4, (Height - iconSize) / 2);
                var badge = new Rectangle(padX, iconY, iconSize, iconSize);
                Theme.DrawFileBadge(g, badge, entry.PrimaryFileName);
                if (entry.FileCount > 1)
                {
                    string countText = "×" + entry.FileCount;
                    var measure = TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine | TextFormatFlags.NoPadding;
                    int pillW = Math.Max((int)Math.Round(22 * s),
                        TextRenderer.MeasureText(g, countText, Theme.Small, Size.Empty, measure).Width + (int)Math.Round(8 * s));
                    int pillH = (int)Math.Round(16 * s);
                    var pill = new Rectangle(badge.Right - pillW + (int)Math.Round(4 * s),
                        badge.Bottom - pillH + (int)Math.Round(2 * s), pillW, pillH);
                    using (GraphicsPath path = Theme.Rounded(pill, pillH / 2))
                    using (var fill = new SolidBrush(Theme.Blue)) g.FillPath(fill, path);
                    TextRenderer.DrawText(g, countText, Theme.Small, pill, Color.White,
                        measure | TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter);
                }
                int textLeft = badge.Right + (int)Math.Round(12 * s);
                int infoRight = Math.Max(textLeft, retryButton.Left - (int)Math.Round(10 * s));
                int textWidth = Math.Max(0, infoRight - textLeft);
                if (textWidth <= 0) return;
                int topY = (int)Math.Round(9 * s);
                int titleH = (int)Math.Round(23 * s);
                int metaH = (int)Math.Round(19 * s);
                int reasonH = (int)Math.Round(20 * s);
                var flags = TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine |
                    TextFormatFlags.EndEllipsis | TextFormatFlags.VerticalCenter | TextFormatFlags.NoPadding;
                DrawTitleWithExtension(g, entry.DisplayTitle, new Rectangle(textLeft, topY, textWidth, titleH), flags);
                TextRenderer.DrawText(g, entry.MetaText, Theme.Small,
                    new Rectangle(textLeft, topY + titleH + (int)Math.Round(2 * s), textWidth, metaH), Theme.Muted, flags);
                TextRenderer.DrawText(g, entry.FailureReason, Theme.Small,
                    new Rectangle(textLeft, topY + titleH + metaH + (int)Math.Round(4 * s), textWidth, reasonH),
                    Theme.Danger, flags);
            }

            private static void DrawTitleWithExtension(Graphics g, string text, Rectangle area, TextFormatFlags flags)
            {
                var measure = TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine | TextFormatFlags.NoPadding;
                string name = text ?? "";
                if (TextRenderer.MeasureText(g, name, Theme.Strong, Size.Empty, measure).Width > area.Width)
                {
                    int split = name.LastIndexOf(" 等 ", StringComparison.Ordinal);
                    if (split <= 0) split = name.LastIndexOf(" (", StringComparison.Ordinal);
                    if (split <= 0)
                    {
                        int dot = name.LastIndexOf('.');
                        if (dot > 0 && name.IndexOf(' ', dot) < 0) split = dot;
                    }
                    if (split > 0)
                    {
                        string suffix = name.Substring(split);
                        int suffixW = TextRenderer.MeasureText(g, suffix, Theme.Strong, Size.Empty, measure).Width;
                        if (suffixW < area.Width / 2)
                        {
                            var head = new Rectangle(area.Left, area.Top, area.Width - suffixW, area.Height);
                            var tail = new Rectangle(head.Right, area.Top, suffixW, area.Height);
                            TextRenderer.DrawText(g, name.Substring(0, split), Theme.Strong, head, Theme.Ink, flags);
                            TextRenderer.DrawText(g, suffix, Theme.Strong, tail, Theme.Ink,
                                measure | TextFormatFlags.VerticalCenter);
                            return;
                        }
                    }
                }
                TextRenderer.DrawText(g, name, Theme.Strong, area, Theme.Ink, flags);
            }
        }
    }
}
