using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class TransferWindow : ModernWindow
    {
        private sealed class Item
        {
            internal ChatRecord Record;
            internal FileTransferState File;
            internal string Peer;
            internal string Meta;
            internal string MetaSuffix;
            internal string SizeText;
            internal string TimeText;
            internal string Fingerprint;
            internal bool LocalMissing;
            internal string Key { get { return Record.PeerId + "/" + Record.Packet + "/" + Record.Outgoing + "/" + File.Id; } }
            internal string RawState { get { return File.DisplayStatus() ?? "等待接收"; } }
            internal string State
            {
                get
                {
                    string raw = RawState;
                    if (LocalMissing && !String.IsNullOrEmpty(File.LocalPath))
                    {
                        if (!Record.Outgoing && !FileTransferState.ActiveStage(raw) && (raw == "已保存" || raw.StartsWith("已接收", StringComparison.Ordinal))) return "本机文件已删除";
                        if (Record.Outgoing && !FileTransferState.OutgoingEnded(File.Status) &&
                            !FileTransferState.MovingBytes(raw) && !FileTransferState.Finishing(raw)) return "文件已删除或不可用";
                    }
                    return raw;
                }
            }
            internal int DisplayPercent { get { return State == "本机文件已删除" || State == "文件已删除或不可用" ? 0 : File.DisplayPercent; } }
            internal bool Complete { get { return State == "已保存" || State == "对方已校验保存"; } }
            internal bool Ended { get { return FileTransferState.TaskEnded(State); } }
            internal bool Active { get { return FileTransferState.ActiveStage(State) && !Ended; } }
            internal bool Queued { get { return !Record.Outgoing && State == "排队中"; } }
            internal string StageLabel
            {
                get
                {
                    string stage = File.ProgressStage(State);
                    return Record.Outgoing ? stage : stage.Replace(" · 点击取消", "");
                }
            }
            internal string StatusText
            {
                get
                {
                    string state = StageLabel;
                    if (State == IncomingBatchState.Deleted) return "本机已删除";
                    if (Record.Outgoing && LocalMissing && State == "对方已校验保存")
                        return "本机已删除 · 100% · " + state;
                    if (File.BytesPerSecond > 0 && FileTransferState.MovingBytes(state))
                    {
                        double seconds = File.Size * (1 - DisplayPercent / 100.0) / File.BytesPerSecond;
                        state += " · " + Theme.SizeText((long)File.BytesPerSecond) + "/s · 剩余约 " + (seconds >= 60 ? Math.Ceiling(seconds / 60) + " 分钟" : Math.Max(1, Math.Ceiling(seconds)) + " 秒");
                    }
                    return FileTransferState.ShowsPercent(State, DisplayPercent) ? DisplayPercent + "% · " + state : state;
                }
            }
            public override string ToString() { return File.Name + " · " + Peer + " · " + State; }
        }
        private sealed class TransferListBox : ModernListBox
        {
            internal TransferListBox() : base(true) { }
            internal int PressIndex { get; private set; }

            protected override void WndProc(ref Message message)
            {
                // 原生列表会在 MouseDown 回调前滚动露出部分可见的末行，需在滚动前确定点击目标。
                const int leftButtonDown = 0x0201;
                if (message.Msg == leftButtonDown) PressIndex = IndexFromPoint(new Point(message.LParam.ToInt32()));
                base.WndProc(ref message);
            }
        }
        private sealed class TaskDetail : Label
        {
            protected override void OnPaint(PaintEventArgs e)
            {
                TextRenderer.DrawText(e.Graphics, Text, Font, ClientRectangle, ForeColor,
                    TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine | TextFormatFlags.VerticalCenter |
                    TextFormatFlags.PathEllipsis);
            }
        }
        private readonly MainForm main;
        private readonly TransferListBox list = new TransferListBox();
        private readonly Label summary = Theme.Label(I18n.T("正在读取传输记录…"), Theme.Small, Theme.Muted);
        private readonly Label detail = new TaskDetail { Font = Theme.Small, ForeColor = Theme.Muted };
        private readonly Label empty = Theme.Label(I18n.T("暂无传输任务\n收到或发送的文件会显示在这里"), Theme.Body, Theme.Muted);
        private readonly Button action, secondary, more;
        private readonly Timer timer = new Timer { Interval = 500 };
        private readonly Timer storageTimer = new Timer { Interval = 3000 };
        private readonly Timer windowSaveTimer = new Timer { Interval = 500 };
        private readonly ToolTip tips = new ToolTip();
        private readonly ContextMenuStrip menu = Theme.Menu();
        private readonly RoundedButton[] filters;
        private readonly TextBox query;
        private readonly SearchBox search;
        private readonly BufferedLayoutTable body;
        private readonly TransferSourceStrip sources = new TransferSourceStrip { Dock = DockStyle.Fill, Margin = new Padding(0, 0, 0, 4) };
        private string selectedSourceId = "";
        internal Func<DateTime> LocalNow = () => DateTime.Now;
        internal string SelectedSourceId { get { return selectedSourceId; } }
        private int filter;
        private string signature;
        private string localFileSignature;
        private DateTime lastListDate;
        private ChatRecord[] lastRecords = new ChatRecord[0];
        private bool localFileExists;
        private bool taskOperationPending;
        private bool refreshingRows, updatingActions, localFilesRefreshPending;
        private Point? contextPoint;
        private bool windowLoaded, placementPending;
        private WindowPlacement placement;
        private FormWindowState refreshWindowState;
        internal bool RestoreMaximized { get { return placement != null && placement.Maximized; } }

        internal TransferWindow(MainForm main)
        {
            this.main = main; Text = I18n.T("传输任务"); ClientSize = new Size(860, 640); MinimumSize = new Size(620, 440); UseSecondaryChrome();
            body = new BufferedLayoutTable { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 5, Margin = Padding.Empty };
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            foreach (int height in new[] { 76, 42, 32, -1, 50 })
                body.RowStyles.Add(new RowStyle(height < 0 ? SizeType.Percent : SizeType.Absolute, height < 0 ? 100 : height));
            Surface.Controls.Add(body);
            sources.SourceSelected += SelectSource; body.Controls.Add(sources, 0, 0);
            var toolbar = new BufferedLayoutTable
            {
                Dock = DockStyle.Fill, ColumnCount = 5, RowCount = 1, Margin = Padding.Empty
            };
            toolbar.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            toolbar.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            search = new SearchBox { Dock = DockStyle.Fill, Margin = new Padding(0, 2, 10, 2), Placeholder = I18n.T("搜索文件或设备") };
            query = search.Input; query.AccessibleName = I18n.T("搜索传输任务");
            query.TextChanged += delegate {
                ChangeScope();
                RefreshRows();
            };
            toolbar.Controls.Add(search, 0, 0);
            string[] labels = { "全部", "进行中", "待处理", "已完成" }; filters = new RoundedButton[labels.Length];
            for (int i = 0; i < labels.Length; i++) {
                int selected = i;
                filters[i] = (RoundedButton)Theme.Button(I18n.T(labels[i]), delegate {
                    if (filter != selected) ChangeScope();
                    filter = selected;
                    UpdateTabs();
                    RefreshRows();
                }, false);
                filters[i].Tag = labels[i];
                toolbar.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute));
                filters[i].Dock = DockStyle.Fill;
                filters[i].Margin = new Padding(2, 3, 2, 3);
                toolbar.Controls.Add(filters[i], i + 1, 0);
            }
            body.Controls.Add(toolbar, 0, 1);
            body.Controls.Add(CreateSummaryRow(), 0, 2);
            list.Dock = DockStyle.Fill; list.BorderStyle = BorderStyle.None; list.DrawMode = DrawMode.OwnerDrawFixed; list.ItemHeight = 96;
            list.IntegralHeight = false; list.AccessibleName = I18n.T("传输任务列表"); list.DrawItem += DrawItem; list.SelectedIndexChanged += delegate { localFileSignature = null; UpdateActions(); };
            AttachSelectionEvents();
            var listFrame = new Panel { Dock = DockStyle.Fill, Margin = Padding.Empty };
            list.AttachTo(listFrame);
            empty.Dock = DockStyle.Fill;
            empty.TextAlign = ContentAlignment.MiddleCenter;
            listFrame.Controls.Add(empty);
            empty.BringToFront();
            body.Controls.Add(listFrame, 0, 3);
            var footer = new BufferedLayoutTable
            {
                Dock = DockStyle.Fill, ColumnCount = 4, RowCount = 1, Padding = new Padding(0, 8, 0, 0), Margin = Padding.Empty
            };
            footer.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            footer.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100)); footer.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 128)); footer.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 114)); footer.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 42));
            detail.Dock = DockStyle.Fill;
            footer.Controls.Add(detail, 0, 0);
            action = Theme.Button(I18n.T("继续接收"), delegate { RunAction(); }, true); action.Dock = DockStyle.Fill; action.Margin = new Padding(8, 0, 4, 0); footer.Controls.Add(action, 1, 0);
            secondary = Theme.Button(I18n.T("打开位置"), delegate { RunSecondary(); }, false);
            secondary.Dock = DockStyle.Fill;
            secondary.Margin = new Padding(4, 0, 4, 0);
            DialogLayout.StyleSecondary(secondary);
            footer.Controls.Add(secondary, 2, 0);
            more = Theme.IconButton("more", I18n.T("任务操作"), delegate { contextPoint=null;ShowActions(); }, false);
            more.Dock = DockStyle.Fill;
            more.Margin = Padding.Empty;
            footer.Controls.Add(more, 3, 0);
            body.Controls.Add(CreateFooter(footer), 0, 4);
            Shown += async delegate
            {
                try
                {
                    await main.LoadTransfers();
                    if (IsDisposed) return;
                    RefreshRows();
                    main.CheckLocalFilesAsync(main.TransferRecords);
                }
                catch (Exception error)
                {
                    if (!IsDisposed) summary.Text = I18n.Dynamic("读取失败：" + error.Message);
                }
            };
            main.LocalFilesChanged += OnLocalFilesChanged;
            Activated += delegate { RefreshRows(); main.CheckLocalFilesAsync(main.TransferRecords); };
            Theme.Changed += ApplyColors;
            Surface.SizeChanged += delegate { LayoutSections(); };
            timer.Tick += delegate { if (Visible && WindowState != FormWindowState.Minimized) RefreshRows(); };
            storageTimer.Tick += delegate {
                if (!Visible || WindowState == FormWindowState.Minimized) return;
                ChatRecord[] records = main.TransferRecords;
                if (lastListDate != LocalNow().Date || !records.SequenceEqual(lastRecords)) RefreshRows();
                main.CheckLocalFilesAsync(records);
            };
            windowSaveTimer.Tick += delegate { windowSaveTimer.Stop(); SaveWindowPlacement(); };
            LocationChanged += TrackWindowPlacement; SizeChanged += TrackWindowPlacement;
            VisibleChanged += delegate { if (Visible && WindowState != FormWindowState.Minimized) { localFileSignature = null; RefreshRows(); main.CheckLocalFilesAsync(main.TransferRecords); TrackWindowPlacement(this, EventArgs.Empty); } else timer.Stop(); };
            SizeChanged += delegate
            {
                bool restored = refreshWindowState == FormWindowState.Minimized && WindowState != FormWindowState.Minimized;
                refreshWindowState = WindowState;
                if (WindowState == FormWindowState.Minimized) timer.Stop();
                if (restored && Visible) { RefreshRows(); main.CheckLocalFilesAsync(main.TransferRecords); }
            };
            storageTimer.Start();
            ApplyColors();
        }
        internal void NotifyRecordsChanged() { if (!IsDisposed && !Disposing && Visible && WindowState != FormWindowState.Minimized) timer.Start(); }
        private void OnLocalFilesChanged(string[] paths)
        {
            if (IsDisposed || Disposing) return;
            ResetThumbnails();
            RefreshLocalFiles();
        }
        internal void RefreshLocalFiles() { localFileSignature = null; RefreshRows(); }
        internal void SelectSource(string id)
        {
            selectedSourceId = id ?? "";
            ChangeScope();
            RefreshRows();
            sources.EnsureSelectedVisible();
        }
        protected override bool ProcessCmdKey(ref Message message, Keys keyData)
        {
            if (keyData == (Keys.Control | Keys.A) && !query.Focused && list.Items.Count > 0)
            {
                SelectAllTasks();
                return true;
            }
            if (keyData == (Keys.Control | Keys.F)) { query.Focus(); return true; }
            if (keyData == Keys.Escape && marked.Count > 0) { EndSelection(); return true; }
            if (keyData == Keys.Escape && query.TextLength > 0) { query.Clear(); return true; }
            return base.ProcessCmdKey(ref message, keyData);
        }
        internal static string FormatTime(DateTime time, DateTime now)
        {
            DateTime local = ChatRecord.LocalTime(time);
            if (local == DateTime.MinValue) return "";
            string format = local.Date == now.Date ? "HH:mm" : local.Year == now.Year ? "MM-dd HH:mm" : "yyyy-MM-dd HH:mm";
            return local.ToString(format, CultureInfo.InvariantCulture);
        }
        private void UpdateTabs()
        {
            var toolbar = (TableLayoutPanel)search.Parent;
            float scale = toolbar.DeviceDpi / 96F;
            for (int i = 0; i < filters.Length; i++)
            {
                bool selected = filter == i;
                RoundedButton tab = filters[i];
                // 按选中时的粗体预留宽度，切换页签时搜索框和相邻按钮保持原位。
                int label = TextRenderer.MeasureText(tab.Text, Theme.Section, Size.Empty,
                    TextFormatFlags.SingleLine | TextFormatFlags.NoPrefix).Width;
                int width = Math.Max((int)Math.Round((i == 0 ? 54 : 74) * scale),
                    label + tab.Margin.Horizontal + (int)Math.Round(10 * scale));
                ColumnStyle column = toolbar.ColumnStyles[i + 1];
                if (column.Width != width) column.Width = width;
                tab.Active = selected;
                tab.Font = selected ? Theme.Section : Theme.Body;
                tab.BackColor = selected ? Theme.Sky : Theme.Surface;
                tab.ForeColor = selected ? Theme.OnPrimaryContainer : Theme.Muted;
                tab.AccessibleDescription = selected ? I18n.T("已选中") : null;
            }
        }
        private void ApplyColors()
        {
            UpdateTabs();
            list.BackColor = empty.BackColor = Theme.Surface;
            list.ForeColor = Theme.Ink;
            summary.ForeColor = detail.ForeColor = empty.ForeColor = Theme.Muted;
            selectedCount.ForeColor = Theme.OnPrimaryContainer;
            exitSelection.ForeColor = Theme.Ink;
            pauseSelected.BackColor = resumeSelected.BackColor = Theme.Sky;
            pauseSelected.ForeColor = resumeSelected.ForeColor = Theme.OnPrimaryContainer;
            deleteSelected.BackColor = Theme.DangerSurface;
            deleteSelected.ForeColor = Theme.DangerInk;
            ApplyQuickBatchColors();
            using (Graphics g = list.CreateGraphics()) list.ItemHeight = (int)(84 * g.DpiX / 96F);
            LayoutSections();
            list.Invalidate();
        }
        private void LayoutSections()
        {
            if(body==null||!body.IsHandleCreated)return;
            float scale;using(Graphics graphics=list.CreateGraphics())scale=graphics.DpiY/96F;
            int sourceHeight=(int)Math.Round(76*scale);
            int searchHeight = (int)Math.Round(42 * scale);
            bool compact = Surface.ClientSize.Height - sourceHeight - searchHeight - (int)Math.Round(100 * scale) < list.ItemHeight;
            // 最小高度优先保留一整行；收紧固定区间距，底栏仍保留四列与原操作。
            int side=(int)Math.Round(18*scale);
            var padding=new Padding(side,(int)Math.Round((compact?2:8)*scale),side,(int)Math.Round((compact?2:10)*scale));
            int summaryHeight = (int)Math.Round(32 * scale);
            int footerHeight = (int)Math.Round(50 * scale);
            if(compact)
            {
                searchHeight = Math.Max(query.PreferredHeight + search.Margin.Vertical,
                    filters.Max(tab => tab.MinimumSize.Height + tab.Margin.Vertical));
                summaryHeight = Math.Max(summary.Font.Height + summary.Margin.Vertical, (int)Math.Round(26 * scale));
                footerHeight = action.Parent.Padding.Vertical + new[] { action, secondary, more, exitSelection }
                    .Max(button => button.MinimumSize.Height + button.Margin.Vertical);
            }
            int[] heights = { sourceHeight, searchHeight, summaryHeight, -1, footerHeight };
            body.SuspendLayout();
            if(body.Padding!=padding)body.Padding=padding;
            for(int i=0;i<heights.Length;i++)if(heights[i]>=0&&body.RowStyles[i].Height!=heights[i])body.RowStyles[i].Height=heights[i];
            body.ResumeLayout(true);
            ResizeQuickBatchButtons();
        }
        private void RefreshRows()
        {
            if (refreshingRows || updatingActions) { localFilesRefreshPending = true; return; }
            refreshingRows = true;
            try
            {
                do { localFilesRefreshPending = false; RefreshRowsCore(); } while (localFilesRefreshPending && !IsDisposed && !Disposing);
            }
            finally { refreshingRows = false; }
        }
        private void RefreshRowsCore()
        {
            Item previous=list.SelectedItem as Item;
            // 任务和来源按同一口径比较本机时间，缺失时间排在有效记录之后。
            lastRecords = main.TransferRecords;
            var records = lastRecords.OrderByDescending(r => ChatRecord.LocalTime(r.Time))
                .ThenByDescending(r => r.Packet)
                .ThenBy(r => r.PeerId, StringComparer.Ordinal)
                .ToArray();
            var sourceItems = records.Where(record => record.Transfers != null && record.Transfers.Length > 0)
                .GroupBy(record => record.PeerId, StringComparer.Ordinal)
                .Select(group =>
                {
                    ChatRecord latest = group.First();
                    Peer peer = main.TransferPeer(latest.PeerId);
                    bool guest = latest.PeerId == "browser-guests";
                    return new TransferSourceStrip.Source
                    {
                        Id = latest.PeerId,
                        Name = guest ? I18n.T("浏览器访客") : peer == null ? latest.Sender : peer.DisplayName,
                        Avatar = peer == null ? null : peer.Avatar,
                        Glyph = guest ? "link" : "",
                        LatestTime = ChatRecord.LocalTime(latest.Time)
                    };
                })
                .OrderByDescending(source => source.LatestTime)
                .ThenBy(source => source.Name, StringComparer.Ordinal)
                .ThenBy(source => source.Id, StringComparer.Ordinal)
                .ToList();
            if (selectedSourceId.Length > 0 && !sourceItems.Any(source => source.Id == selectedSourceId))
            {
                Peer peer = main.TransferPeer(selectedSourceId);
                TransferSourceStrip.Source prev = sources.Items.FirstOrDefault(s => s.Id == selectedSourceId);
                string fallback = selectedSourceId == "browser-guests" ? I18n.T("浏览器访客")
                    : peer == null ? (prev == null ? selectedSourceId : prev.Name) : peer.DisplayName;
                sourceItems.Insert(0, new TransferSourceStrip.Source
                {
                    Id = selectedSourceId, Name = fallback,
                    Avatar = peer == null ? null : peer.Avatar,
                    Glyph = selectedSourceId == "browser-guests" ? "link" : ""
                });
            }
            sourceItems.Insert(0, new TransferSourceStrip.Source { Id = "", Name = I18n.T("全部"), Glyph = "transfer" });
            sources.SetItems(sourceItems.ToArray(), selectedSourceId);
            DateTime now = LocalNow();
            lastListDate = now.Date;
            string searchText = query.Text.Trim();
            var rows = records.Where(r => selectedSourceId.Length == 0 || r.PeerId == selectedSourceId)
                .SelectMany(record =>
                {
                    Peer peer = main.TransferPeer(record.PeerId);
                    string name = record.PeerId == "browser-guests" ? I18n.T("浏览器访客")
                        : peer == null ? record.Sender : peer.DisplayName;
                    return (record.Transfers ?? new FileTransferState[0]).Select(file => new Item { Record = record, File = file,
                        LocalMissing = main.IsLocalFileMissing(file.LocalPath), Peer = name });
                })
                .Where(i => filter == 0 || filter == 1 && i.Active
                    || filter == 2 && !i.Active && !i.Ended || filter == 3 && i.Complete)
                .Where(i => searchText.Length == 0 || (i.File.Name + " " + i.Peer).IndexOf(searchText,
                    StringComparison.OrdinalIgnoreCase) >= 0).ToArray();
            // 文件状态会在原对象上变化，因此缓存字符串快照，而不是对比共享对象的当前字段。
            foreach (Item row in rows)
            {
                string sizeText = Theme.SizeText(row.File.Size);
                string time = FormatTime(row.Record.Time, now);
                row.SizeText = sizeText;
                row.TimeText = time;
                row.MetaSuffix = " · " + sizeText + (time.Length > 0 ? " · " + time : "");
                row.Meta = (row.Record.Outgoing ? "发送给 " : "来自 ") + row.Peer + row.MetaSuffix;
                row.Fingerprint = String.Join("\0", new[] {
                    row.Key, row.File.Name, row.File.Size.ToString(), row.Peer, row.Meta,
                    row.LocalMissing ? "1" : "0", row.State, row.StatusText, row.File.LocalPath, row.File.Error
                });
            }
            string next=String.Join("|",rows.Select(i=>i.Key));
            if (signature != next)
            {
                signature = next;
                ReplaceRows(rows, previous);
            }
            else for (int i = 0; i < rows.Length; i++)
            {
                Item item = (Item)list.Items[i];
                item.Record = rows[i].Record;
                item.File = rows[i].File;
                if (item.Fingerprint == rows[i].Fingerprint) continue;
                item.LocalMissing = rows[i].LocalMissing;
                item.Peer = rows[i].Peer;
                item.Meta = rows[i].Meta;
                item.MetaSuffix = rows[i].MetaSuffix;
                item.SizeText = rows[i].SizeText;
                item.TimeText = rows[i].TimeText;
                item.Fingerprint = rows[i].Fingerprint;
                list.Invalidate(list.GetItemRectangle(i));
            }
            if(list.Items.Count>0&&list.SelectedIndex<0)list.SelectedIndex=0;
            bool emptyVisible = rows.Length == 0;
            string emptyText = I18n.T(query.Text.Trim().Length > 0 ? "没有匹配的文件或设备" : selectedSourceId.Length > 0 || filter != 0 ? "当前筛选下没有传输任务" : "暂无传输任务\n收到或发送的文件会显示在这里");
            if (empty.Visible != emptyVisible) empty.Visible = emptyVisible;
            if (empty.Text != emptyText) empty.Text = emptyText;
            double total=rows.Sum(i=>(double)i.File.Size),done=rows.Sum(i=>i.File.Size*(i.DisplayPercent/100.0));
            int completed = rows.Count(i => i.Complete);
            string summaryText = rows.Length == 1
                ? I18n.Tf("1 个文件 · {0} 个已完成", completed)
                : I18n.Tf("{0} 个文件 · {1} 个已完成", rows.Length, completed);
            if (total > 0) summaryText += " · " + Theme.SizeText((long)done) + " / " + Theme.SizeText((long)total);
            if (summary.Text != summaryText) summary.Text = summaryText;
            UpdateQuickBatchButtons(rows);
            timer.Enabled = Visible && WindowState != FormWindowState.Minimized && rows.Any(row => row.Active);
            UpdateActions();
        }
        internal struct RowLayout
        {
            internal int Left;
            internal int FullWidth;
            internal Rectangle NameBounds;
            internal Rectangle PeerBounds;
            internal Rectangle StatusBounds;
            internal Rectangle SizeBounds;
            internal Rectangle TimeBounds;
        }
        internal static RowLayout LayoutRow(
            Rectangle bounds,
            float scale,
            int sizeWidth,
            int timeWidth,
            bool hasTime)
        {
            int x = bounds.Left + (int)(12 * scale);
            int y = bounds.Top + (int)(6 * scale);
            int icon = (int)(48 * scale);
            int left = x + icon + (int)(14 * scale);
            int fullWidth = Math.Max(0, bounds.Right - left - (int)(20 * scale));
            int rawMetaWidth = Math.Max(Math.Max(0, sizeWidth), hasTime ? Math.Max(0, timeWidth) : 0);
            int metaGap = rawMetaWidth > 0 ? (int)(16 * scale) : 0;
            int minLeft = Math.Min(fullWidth / 2, (int)(140 * scale));
            int maxMetaWidth = Math.Max(0, fullWidth - minLeft - metaGap);
            int metaWidth = Math.Min(rawMetaWidth, maxMetaWidth);
            int textWidth = metaWidth > 0 ? Math.Max(0, fullWidth - metaWidth - metaGap) : fullWidth;
            int metaLeft = left + fullWidth - metaWidth;
            int sizeTop = y + (int)((hasTime ? 0 : 20) * scale);
            return new RowLayout
            {
                Left = left,
                FullWidth = fullWidth,
                NameBounds = new Rectangle(left, y, textWidth, (int)(24 * scale)),
                PeerBounds = new Rectangle(left, y + (int)(23 * scale), textWidth, (int)(20 * scale)),
                StatusBounds = new Rectangle(left, y + (int)(44 * scale), fullWidth, (int)(20 * scale)),
                SizeBounds = metaWidth > 0
                    ? new Rectangle(metaLeft, sizeTop, metaWidth, (int)(24 * scale))
                    : Rectangle.Empty,
                TimeBounds = metaWidth > 0 && hasTime
                    ? new Rectangle(metaLeft, y + (int)(22 * scale), metaWidth, (int)(22 * scale))
                    : Rectangle.Empty
            };
        }
        private void DrawItem(object sender, DrawItemEventArgs e)
        {
            if (e.Index < 0 || e.Index >= list.Items.Count || e.Bounds.Width <= 0 || e.Bounds.Height <= 0) return;
            // 原生 ListBox 在滚动和焦点变化时可单独请求重画一行。先合成整行，避免露出清底或半幅选中态。
            using (BufferedGraphics frame = BufferedGraphicsManager.Current.Allocate(e.Graphics, e.Bounds))
            {
                // GDI 文字与 GDI+ 图形共用从零开始的行坐标，输出时再定位到列表中的实际位置。
                frame.Graphics.ResetTransform();
                DrawTaskRow(frame.Graphics, new Rectangle(Point.Empty, e.Bounds.Size), e.Index, e.Graphics.DpiX / 96F, e.State);
                frame.Render();
            }
        }
        private void DrawTaskRow(Graphics g, Rectangle bounds, int index, float s, DrawItemState state)
        {
            Item item = (Item)list.Items[index];
            // 原生列表先要求旧行取消高亮，随后才更新 SelectedIndex。
            bool selected = marked.Count > 0 ? marked.Contains(item.Key) : (state & DrawItemState.Selected) != 0;
            // 必须先在默认无抗锯齿模式下填满整行背景，否则 GDI+ 抗锯齿会将边缘 1px 与未擦除的黑色底色混合成灰黑边框。
            g.SmoothingMode = SmoothingMode.Default;
            using (var clear = new SolidBrush(Theme.Surface)) g.FillRectangle(clear, bounds);
            g.SmoothingMode = SmoothingMode.AntiAlias;
            if (selected)
            {
                RectangleF card = new RectangleF(
                    bounds.Left + 2F * s,
                    bounds.Top + 2F * s,
                    Math.Max(4F, bounds.Width - 8F * s),
                    Math.Max(4F, bounds.Height - 4F * s));
                using (var path = Theme.RoundedF(card, 10F * s))
                using (var brush = new SolidBrush(Theme.Blend(Theme.Sky, Theme.Surface, .68F))) g.FillPath(brush, path);
            }
            DrawTaskIcon(g, bounds, item, s, selected);
            string sizeText = item.SizeText ?? Theme.SizeText(item.File.Size);
            string timeText = item.TimeText ?? "";
            bool hasTime = timeText.Length > 0;
            var measureFlags = TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine | TextFormatFlags.NoPadding;
            int sizeWidth = TextRenderer.MeasureText(g, sizeText, Theme.Section, Size.Empty, measureFlags).Width;
            int timeWidth = hasTime
                ? TextRenderer.MeasureText(g, timeText, Theme.Body, Size.Empty, measureFlags).Width
                : 0;
            RowLayout row = LayoutRow(bounds, s, sizeWidth, timeWidth, hasTime);
            var flags = TextFormatFlags.NoPrefix
                | TextFormatFlags.SingleLine
                | TextFormatFlags.EndEllipsis
                | TextFormatFlags.VerticalCenter;
            if (row.NameBounds.Width > 0)
            {
                string name = item.File.Name;
                Color nameInk = Theme.Ink;
                Rectangle nameArea = row.NameBounds;
                int dot = name.LastIndexOf('.');
                if (dot > 0 && TextRenderer.MeasureText(g, name, Theme.Strong, Size.Empty, measureFlags).Width > nameArea.Width)
                {
                    string suffix = name.Substring(dot);
                    int suffixWidth = TextRenderer.MeasureText(g, suffix, Theme.Strong, Size.Empty, measureFlags).Width;
                    if (suffixWidth < nameArea.Width / 2)
                    {
                        nameArea.Width -= suffixWidth;
                        var tail = new Rectangle(nameArea.Right, nameArea.Top, suffixWidth, nameArea.Height);
                        TextRenderer.DrawText(g, suffix, Theme.Strong, tail, nameInk, measureFlags | TextFormatFlags.VerticalCenter);
                        name = name.Substring(0, dot);
                    }
                }
                TextRenderer.DrawText(g, name, Theme.Strong, nameArea, nameInk, flags | TextFormatFlags.NoPadding);
                string metaPrefix = I18n.Tf(item.Record.Outgoing ? "发送给 {0}" : "来自 {0}", item.Peer);
                TextRenderer.DrawText(g, metaPrefix, Theme.Small, row.PeerBounds, Theme.Muted, flags | TextFormatFlags.NoPadding);
                Color statusColor = item.Complete
                    ? Theme.Blend(Theme.Online, Theme.Ink, Theme.Dark ? .9F : .72F)
                    : item.Active
                        ? Theme.Blue
                        : item.State.Contains("失败")
                            || item.State.Contains("拒绝")
                            || item.State.Contains("取消")
                            || item.State.Contains("删除")
                            || item.State.Contains("不可用")
                            || item.State.Contains("改变")
                            ? Theme.Danger
                            : Theme.Muted;
                if (item.LocalMissing && item.Complete) statusColor = Theme.Muted;
                TextRenderer.DrawText(g, I18n.Dynamic(item.StatusText), Theme.Small, row.StatusBounds, statusColor, flags | TextFormatFlags.NoPadding);
            }
            // 大小与日期固定排在右侧空白区并放大字号，避免被超长文件名或联系人名称挤占。
            var rightFlags = flags | TextFormatFlags.Right | TextFormatFlags.NoPadding;
            if (row.SizeBounds.Width > 0)
            {
                TextRenderer.DrawText(
                    g,
                    sizeText,
                    Theme.Section,
                    row.SizeBounds,
                    Theme.Ink,
                    rightFlags);
            }
            if (row.TimeBounds.Width > 0)
            {
                TextRenderer.DrawText(g, timeText, Theme.Body, row.TimeBounds, Theme.Muted, rightFlags);
            }
            if (!item.Ended && (item.DisplayPercent > 0 || item.Active) && row.FullWidth > 0)
            {
                float barH = Math.Max(3F, 4F * s);
                RectangleF bar = new RectangleF(row.Left, bounds.Bottom - barH - 7F * s, Math.Max(4F, row.FullWidth), barH);
                using (var track = Theme.RoundedF(bar, barH / 2F))
                using (var brush = new SolidBrush(Theme.Line)) g.FillPath(brush, track);
                float fillW = (float)(bar.Width * item.DisplayPercent / 100.0);
                if (fillW >= 1F)
                {
                    RectangleF doneBar = new RectangleF(bar.X, bar.Y, Math.Max(barH, fillW), barH);
                    using (var done = Theme.RoundedF(doneBar, barH / 2F))
                    using (var brush = new SolidBrush(Theme.Blue)) g.FillPath(brush, done);
                }
            }
            if (!selected && index < list.Items.Count - 1)
            {
                g.SmoothingMode = SmoothingMode.Default;
                using (var sep = new Pen(Theme.Line))
                {
                    g.DrawLine(sep, row.Left, bounds.Bottom - 1, bounds.Right - (int)(18 * s), bounds.Bottom - 1);
                }
            }
        }
        private void UpdateActions()
        {
            if (updatingActions) return;
            updatingActions = true;
            try
            {
            if (UpdateSelectionBar()) return;
            Item item = list.SelectedItem as Item;
            bool actionVisible = item != null, moreVisible = item != null;
            if (action.Visible != actionVisible) action.Visible = actionVisible;
            if (more.Visible != moreVisible) more.Visible = moreVisible;
            bool secondaryVisible=false;
            string detailText = I18n.T("选择任务查看保存位置和操作");
            if (item != null)
            {
                string nextLocalSignature = String.Join("\0", new[] { signature, item.Key, item.File.LocalPath, item.State, I18n.Language });
                // 定时进度刷新不重复访问磁盘；选中项、列表、路径或任务状态改变时重新核对。
                if (localFileSignature != nextLocalSignature)
                {
                    localFileSignature = nextLocalSignature;
                    localFileExists = !String.IsNullOrEmpty(item.File.LocalPath) && File.Exists(item.File.LocalPath);
                    if (MainForm.NormalizeLocalPath(item.File.LocalPath) != null && (!FileTransferState.ActiveStage(item.RawState) || localFileExists)) main.SetLocalFileMissing(item.File.LocalPath, !localFileExists);
                    item.LocalMissing = main.IsLocalFileMissing(item.File.LocalPath);
                }
                bool local = localFileExists;
                bool receiving = main.ReceivingTask(item.Record, item.File.Id);
                string actionKey = local ? "打开文件"
                    : item.Queued ? "暂停排队"
                    : receiving ? "暂停接收"
                    : item.Record.Outgoing ? "查看会话" : "继续接收";
                bool actionEnabled = local || receiving || item.Record.Outgoing || !item.Ended;
                if (!local && !receiving && !item.Record.Outgoing && item.State == "本机文件已删除" && item.Record.PeerId != "browser-guests") { actionKey = "重新接收"; actionEnabled = true; }
                string actionText = I18n.T(actionKey);
                if (action.Text != actionText) action.Text = actionText;
                if (action.Enabled != actionEnabled) action.Enabled = actionEnabled;
                string secondaryKey = null;
                if(item.Record.Outgoing&&main.CanCancelTransfer(item.Record,item.File.Id))secondaryKey="取消发送";
                else if(local)secondaryKey="打开位置";
                else if(!item.Record.Outgoing&&!item.Ended)secondaryKey=receiving?"取消接收":"拒绝";
                secondaryVisible=secondaryKey!=null;
                secondary.Tag = secondaryKey;
                if(secondaryVisible)
                {
                    string secondaryText = I18n.T(secondaryKey);
                    if(secondary.Text!=secondaryText)secondary.Text=secondaryText;
                    Color color = secondaryKey == "打开位置" ? Theme.Ink : Theme.Danger;
                    if (secondary.ForeColor != color) secondary.ForeColor = color;
                    bool enabled=!taskOperationPending;if(secondary.Enabled!=enabled)secondary.Enabled=enabled;
                }
                detailText = local ? item.File.LocalPath : I18n.Dynamic(String.IsNullOrEmpty(item.File.Error)
                    ? item.StageLabel : item.File.Error);
                if (!local && !item.Record.Outgoing && !String.IsNullOrEmpty(item.File.LocalPath) && (item.RawState == "已保存" || item.RawState.StartsWith("已接收", StringComparison.Ordinal))) detailText = I18n.Dynamic("本机文件已移动或删除：" + item.File.LocalPath);
                if (!local && item.Record.Outgoing && !String.IsNullOrEmpty(item.File.LocalPath)) detailText = I18n.Dynamic((item.RawState == "对方已校验保存" ? "本机原文件已移动或删除：" : "文件已删除或不可用：") + item.File.LocalPath);
            }
            if(secondary.Visible!=secondaryVisible)secondary.Visible=secondaryVisible;
            if (detail.Text != detailText) detail.Text = detailText;
            string tooltip = item == null ? "" : detailText;
            if (tips.GetToolTip(detail) != tooltip) tips.SetToolTip(detail, tooltip);
            }
            finally { updatingActions = false; if (!refreshingRows && localFilesRefreshPending && !IsDisposed) RefreshRows(); }
        }
        private async void RunAction()
        {
            Item item=list.SelectedItem as Item;if(item==null)return;
            try {
                bool local = !String.IsNullOrEmpty(item.File.LocalPath) && File.Exists(item.File.LocalPath);
                if (!local && !FileTransferState.ActiveStage(item.RawState)) { main.ReportMissingLocalFile(item.Record, item.File.LocalPath); item.LocalMissing = main.IsLocalFileMissing(item.File.LocalPath); }
                if(local)OpenLocalFile(item, false);
                else if(item.Record.Outgoing)await ShowConversation(item);
                else if(item.State == "本机文件已删除" && item.Record.PeerId != "browser-guests")RunTransferAction(item,false);
                else if(!item.Ended)main.TransferAction(item.Record,item.File.Id,item.Queued || main.ReceivingTask(item.Record,item.File.Id));
            }catch(Exception error){if(IsDisposed||Disposing)main.FileReceiveStatus("任务未完成："+error.Message);else using(var notice=new NoticeDialog("任务未完成",error.Message))notice.ShowDialog(this);}
            if(!IsDisposed){localFileSignature = null; RefreshRows();}
        }
        private async Task ShowConversation(Item item)
        {
            Peer peer=main.TransferPeer(item.Record.PeerId);
            if(peer==null)return;
            main.Restore();main.OpenChat(peer);
            ChatForm chat = main.ActiveChat;
            if (chat == null || chat.IsDisposed || chat.Disposing) return;
            await chat.LocateMessageAsync(item.Record);
        }
        private async void RunSecondary()
        {
            Item item=list.SelectedItem as Item;if(item==null||taskOperationPending)return;
            try
            {
                if (item.Record.Outgoing && main.CanCancelTransfer(item.Record, item.File.Id))
                    main.CancelTransfer(item.Record, item.File.Id, this);
                else if (secondary.Tag as string == "打开位置") OpenLocalFile(item, false, true);
                else if(!item.Record.Outgoing&&!item.Ended)await RunTaskOperation(item,!main.ReceivingTask(item.Record,item.File.Id));
            }
            catch(Exception error)
            {
                if(IsDisposed||Disposing)main.FileReceiveStatus("任务未完成："+error.Message);
                else using(var notice=new NoticeDialog("任务未完成",error.Message))notice.ShowDialog(this);
            }
            if(!IsDisposed){localFileSignature=null;RefreshRows();}
        }
        private async Task RunTaskOperation(Item item,bool reject)
        {
            if(taskOperationPending)return;
            // 模态循环结束后线程可能没有同步上下文；await 之后的界面收尾必须回到 UI 线程。
            if(!InvokeRequired&&System.Threading.SynchronizationContext.Current==null)System.Threading.SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            taskOperationPending=true;secondary.Enabled=false;
            try
            {
                if(reject)
                {
                    using(var confirm=new ConfirmDialog("拒绝此文件？",item.File.Name+"\n将拒绝此文件并清理它的接收断点，同批其他文件和聊天记录保留。","拒绝",true))
                        if(confirm.ShowDialog(this)!=DialogResult.OK)return;
                    await main.RejectTransfer(item.Record,item.File.Id);
                }
                else await main.CancelReceiveTask(item.Record,item.File.Id);
            }
            catch(Exception error)
            {
                // 等待下载线程退出期间窗口可能已关闭；已释放的窗口不能再作弹窗宿主，否则未处理异常会结束进程。
                if(IsDisposed||Disposing)main.FileReceiveStatus("任务未完成："+error.Message);
                else using(var notice=new NoticeDialog("任务未完成",error.Message))notice.ShowDialog(this);
            }
            finally{taskOperationPending=false;if(!IsDisposed){localFileSignature=null;RefreshRows();}}
        }
        private void ShowActions()
        {
            if (marked.Count > 0 || batchOperationPending) return;
            ClearTaskMenu();
            Item item = list.SelectedItem as Item;
            if (item == null) return;
            bool local=!String.IsNullOrEmpty(item.File.LocalPath)&&File.Exists(item.File.LocalPath);
            if (!FileTransferState.ActiveStage(item.RawState) || local) main.ReportMissingLocalFile(item.Record, item.File.LocalPath);
            item.LocalMissing = main.IsLocalFileMissing(item.File.LocalPath);
            if(local)
            {
                menu.Items.Add(I18n.T("打开文件"),null,delegate {OpenLocalFile(item,false);});
                menu.Items.Add(I18n.T("打开方式"),null,delegate {OpenLocalFile(item,true);});
                menu.Items.Add(I18n.T("打开文件位置"),null,delegate {OpenLocalFile(item,false,true);});
                if (CanDeleteTask(item))
                    menu.Items.Add(I18n.T("删除文件"), null, delegate
                    {
                        main.DeleteTransferFile(item.Record, item.File.LocalPath, this);
                        localFileSignature = null;
                        if (!IsDisposed) RefreshRows();
                    }).ForeColor = Theme.DangerInk;
            }
            else if(!item.Record.Outgoing&&!item.Ended) {
                bool receiving=main.ReceivingTask(item.Record,item.File.Id);
                bool pause = item.Queued || receiving;
                menu.Items.Add(I18n.T(item.Queued?"暂停排队":receiving?"暂停并保留断点":"继续接收"),null,delegate {RunTransferAction(item,pause);});
                menu.Items.Add(I18n.T("取消接收并清理断点"),null,async delegate {await RunTaskOperation(item,false);}).ForeColor=Theme.Danger;
                menu.Items.Add(I18n.T("拒绝此文件"),null,async delegate {await RunTaskOperation(item,true);}).ForeColor=Theme.Danger;
            }
            else if(!item.Record.Outgoing&&item.State=="本机文件已删除"&&item.Record.PeerId!="browser-guests")menu.Items.Add(I18n.T("重新接收"),null,delegate {RunTransferAction(item,false);});
            if (CanDeleteRecord(item))
                menu.Items.Add(I18n.T("删除记录"), null, delegate { DeleteTaskRecords(item); }).ForeColor = Theme.DangerInk;
            menu.Items.Add(I18n.T("多选"), null, delegate { ToggleTask(item); });
            if (list.Items.Cast<Item>().Any(i => CanChangeReceive(i, false)))
                menu.Items.Add(I18n.T("继续当前列表中的接收"), null, delegate { ResumeCurrentScope(); });
            if (list.Items.Cast<Item>().Any(i => CanChangeReceive(i, true)))
                menu.Items.Add(I18n.T("暂停当前列表中的接收"), null, delegate { PauseCurrentScope(); });
            if (HasRetryableFailedInScope())
                menu.Items.Add(I18n.T("只重试当前列表中的失败项"), null, delegate { RetryFailedCurrentScope(); });
            if (HasCancelableInScope())
                menu.Items.Add(I18n.T("取消当前列表中的未完成任务"), null, async delegate { await CancelCurrentScopeAsync(true); }).ForeColor = Theme.Danger;
            if(item.Record.PeerId!="browser-guests")menu.Items.Add(I18n.T("查看所在会话"),null,async delegate {try{await ShowConversation(item);}catch(Exception error){if(IsDisposed||Disposing)main.FileReceiveStatus("无法定位："+error.Message);else using(var notice=new NoticeDialog("无法定位",error.Message))notice.ShowDialog(this);}});
            if (IsFailedRetryableOutgoing(item))
            {
                menu.Items.Add(I18n.T("重新发送"), null, delegate
                {
                    if (main.RetryOutgoingRecordFromTasks(item.Record)) RefreshRows();
                });
                menu.Items.Add(I18n.T("停止重试"), null, async delegate
                {
                    await StopOutgoingFromMenuAsync(item.Record);
                }).ForeColor = Theme.Danger;
            }
            if (main.CanCancelTransfer(item.Record, item.File.Id))
                menu.Items.Add(I18n.T("取消此文件"), null, delegate { main.CancelTransfer(item.Record, item.File.Id, this); })
                    .ForeColor = Theme.Danger;
            Point? point=contextPoint;contextPoint=null;
            if(menu.Items.Count==0)return;
            Theme.StyleMenu(menu); menu.PerformLayout();
            if(point.HasValue)menu.Show(list,point.Value);
            else menu.Show(more,new Point(more.Width,0),ToolStripDropDownDirection.AboveLeft);
        }
        private bool RunTransferAction(Item item,bool pause)
        {
            try {main.TransferAction(item.Record,item.File.Id,pause);return true;}
            catch(Exception error){using(var notice=new NoticeDialog("任务未完成",error.Message))notice.ShowDialog(this);return false;}
        }
        private void OpenLocalFile(Item item, bool choose, bool reveal = false)
        {
            bool missing = reveal ? MediaPreview.RevealFileAndCheckMissing(this, item.File.LocalPath) : MediaPreview.OpenFileAndCheckMissing(this, item.File.LocalPath, choose);
            if (missing) main.ReportMissingLocalFile(item.Record, item.File.LocalPath);
        }
        protected override void Dispose(bool disposing)
        {
            if (disposing && !IsDisposed)
            {
                if (failedRetryDialog != null && !failedRetryDialog.IsDisposed) failedRetryDialog.Close();
                longPress.Dispose();
                ResetThumbnails();
                windowSaveTimer.Stop(); if (placementPending && !main.IsDisposed && !main.Disposing) SaveWindowPlacement(); windowSaveTimer.Dispose();
                main.LocalFilesChanged -= OnLocalFilesChanged; Theme.Changed -= ApplyColors; timer.Dispose(); storageTimer.Dispose(); tips.Dispose(); menu.Dispose();
            }
            base.Dispose(disposing);
        }
    }
}
