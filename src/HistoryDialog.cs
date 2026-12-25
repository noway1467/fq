using System;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed class HistoryDialog : ModernWindow
    {
        internal ChatRecord LocatedRecord { get; private set; }
        internal event Action<ChatRecord> RecordLocated;
        private CancellationTokenSource reading;
        private readonly MainForm main;
        private readonly ToolTip tips = new ToolTip();
        private readonly SearchBox input;
        private readonly System.Windows.Forms.Timer searchDebounce = new System.Windows.Forms.Timer { Interval = 150 };
        private bool suppressDebounce;
        private bool loaded;
        private WindowPlacement placement;
        private readonly Action render;
        private readonly Action<string> search;
        private readonly Action resetPage;
        private readonly Action languageChanged;
        internal bool RestoreMaximized { get { return placement != null && placement.Maximized; } }

        public HistoryDialog(
            LocalStore store,
            Peer peer,
            MainForm main = null,
            string initialQuery = "",
            bool categories = false)
        {
            this.main = main;
            Text = I18n.Tf("聊天记录 · {0}", peer.DisplayName);
            UseSecondaryChrome();
            ShowInTaskbar = true;
            ClientSize = new Size(960, 680);
            MinimumSize = new Size(560, 480);
            StartPosition = FormStartPosition.CenterScreen;
            LocationChanged += TrackWindowPlacement;
            SizeChanged += TrackWindowPlacement;
            VisibleChanged += TrackWindowPlacement;
            Surface.BackColor = Theme.Wallpaper;
            var top = new Panel
            {
                Dock = DockStyle.Top,
                Height = 88,
                Padding = new Padding(22, 10, 22, 10),
                BackColor = Theme.Surface
            };
            Label summary = Theme.Label("", Theme.Small, Theme.Muted);
            summary.Dock = DockStyle.Bottom;
            summary.Height = 24;
            summary.AccessibleName = I18n.T("聊天记录搜索结果");
            top.Controls.Add(summary);
            var searchRow = new TableLayoutPanel
            {
                Dock = DockStyle.Fill,
                ColumnCount = 2,
                RowCount = 1,
                Margin = Padding.Empty,
                Padding = Padding.Empty
            };
            searchRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            searchRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 204));
            searchRow.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            top.Controls.Add(searchRow);
            searchRow.BringToFront();

            input = new SearchBox { Dock = DockStyle.Fill, Margin = Padding.Empty };
            input.Input.AccessibleName = I18n.T("搜索聊天记录");
            input.Input.MaxLength = 200;
            input.Placeholder = I18n.T("搜索消息或文件名");
            searchRow.Controls.Add(input, 0, 0);
            input.Input.Text = initialQuery;

            var body = new BubbleHistory
            {
                Dock = DockStyle.Fill,
                Margin = new Padding(10),
                BackColor = Theme.Wallpaper,
                RecordLimit = 500,
                CharacterLimit = Int32.MaxValue
            };
            if (main != null)
            {
                body.IsPathMissing = main.IsLocalFileMissing;
                body.MissingFileDetected += (record, path) => main.ReportMissingLocalFile(record, path);
                Action<string[]> refresh = paths =>
                {
                    if (!body.IsDisposed) body.NotifyLocalFilesChanged(paths);
                };
                main.LocalFilesChanged += refresh;
                body.Disposed += delegate { main.LocalFilesChanged -= refresh; };
            }
            body.RecordActivated += Locate;
            var frame = new Panel
            {
                Dock = DockStyle.Fill,
                Padding = new Padding(10, 0, 10, 10),
                BackColor = Theme.Wallpaper
            };
            frame.Controls.Add(body);
            Surface.Controls.Add(frame);
            Surface.Controls.Add(top);

            int category = categories ? 1 : 0;
            var mediaGrid = new MediaBrowserGrid
            {
                Visible = false,
                BackColor = Theme.SurfaceContainerLow
            };
            frame.Controls.Add(mediaGrid);
            var categoryTabs = new FlowLayoutPanel
            {
                Dock = DockStyle.Fill,
                Padding = new Padding(12, 1, 0, 1),
                Margin = Padding.Empty,
                BackColor = Theme.Surface,
                WrapContents = false
            };
            searchRow.Controls.Add(categoryTabs, 1, 0);

            var pageBar = new Panel
            {
                Dock = DockStyle.Bottom,
                Height = 54,
                Padding = new Padding(18, 9, 18, 9),
                Visible = false,
                BackColor = Theme.Surface
            };
            pageBar.Paint += delegate(object sender, PaintEventArgs e)
            {
                using (var line = new Pen(Theme.Line)) e.Graphics.DrawLine(line, 0, 0, pageBar.Width, 0);
            };
            var pages = new FlowLayoutPanel
            {
                Dock = DockStyle.Fill,
                Padding = Padding.Empty,
                Margin = Padding.Empty,
                WrapContents = false,
                BackColor = Theme.Surface
            };
            var numbers = new FlowLayoutPanel
            {
                AutoSize = true,
                WrapContents = false,
                Margin = Padding.Empty,
                BackColor = Theme.Surface
            };
            pages.Controls.Add(numbers);

            int page = 0;
            int totalPages = 0;
            int totalRecords = 0;
            string[] names = { "全部记录", "图片 / 视频", "文件", "链接" };
            string[] glyphs = { "history", "image", "folder", "link" };
            for (int index = 0; index < names.Length; index++)
            {
                int selected = index;
                Button tab = Theme.IconButton(glyphs[index], I18n.T(names[index]), delegate
                {
                    searchDebounce.Stop();
                    category = selected;
                    page = 0;
                    render();
                }, false);
                tab.Size = new Size(42, 42);
                tab.Margin = new Padding(0, 0, index < names.Length - 1 ? 8 : 0, 0);
                tips.SetToolTip(tab, I18n.T(names[index]));
                categoryTabs.Controls.Add(tab);
            }
            EventHandler fitSearch = delegate
            {
                float scale = DeviceDpi / 96F;
                if (searchRow.IsHandleCreated)
                {
                    using (Graphics graphics = searchRow.CreateGraphics()) scale = graphics.DpiX / 96F;
                }
                int rowHeight = searchRow.ClientSize.Height;
                int desiredSide = (int)Math.Round(42 * scale);
                int maxSide = rowHeight > 2 ? rowHeight - 2 : Math.Max(1, rowHeight);
                int buttonSide = rowHeight > 0 ? Math.Min(desiredSide, maxSide) : desiredSide;
                int topPad = rowHeight > buttonSide ? (rowHeight - buttonSide) / 2 : 0;
                int bottomPad = rowHeight > buttonSide ? Math.Max(0, rowHeight - buttonSide - topPad) : 0;
                int leadingGap = Math.Max(10, (int)Math.Round(buttonSide * 12F / 42F));
                int buttonGap = Math.Max(6, (int)Math.Round(buttonSide * 8F / 42F));
                var expectedPadding = new Padding(leadingGap, topPad, 0, bottomPad);
                bool changed = false;
                if (categoryTabs.Padding != expectedPadding)
                {
                    categoryTabs.Padding = expectedPadding;
                    changed = true;
                }
                int count = categoryTabs.Controls.Count;
                for (int i = 0; i < count; i++)
                {
                    Control tab = categoryTabs.Controls[i];
                    if (tab.Width != buttonSide || tab.Height != buttonSide)
                    {
                        tab.Size = new Size(buttonSide, buttonSide);
                        changed = true;
                    }
                    var margin = new Padding(0, 0, i < count - 1 ? buttonGap : 0, 0);
                    if (tab.Margin != margin)
                    {
                        tab.Margin = margin;
                        changed = true;
                    }
                }
                // 右列精确贴合分类按钮总宽，消除最右侧多余留白并让搜索框占满剩余空间。
                int buttonsWidth = leadingGap + count * buttonSide + Math.Max(0, count - 1) * buttonGap;
                if (Math.Abs(searchRow.ColumnStyles[1].Width - buttonsWidth) > .5F)
                {
                    searchRow.ColumnStyles[1].Width = buttonsWidth;
                    searchRow.PerformLayout();
                }
                if (changed) categoryTabs.PerformLayout();
            };
            searchRow.SizeChanged += fitSearch;
            Load += fitSearch;

            Button last = Theme.Button(I18n.T("末页"), delegate
            {
                // 读取时按当前筛选的实际总数钳制，窗口打开后仍可能收到新消息。
                searchDebounce.Stop();
                page = Int32.MaxValue;
                render();
            }, false);
            last.AccessibleName = I18n.T("末页");
            last.Size = new Size(58, 34);
            last.Margin = new Padding(0, 1, 0, 0);
            DialogLayout.StyleSecondary(last);
            pages.Controls.Add(last);
            var destinationShell = new RoundedInput
            {
                Width = 68,
                Height = 34,
                Padding = new Padding(6, 0, 6, 0),
                Margin = new Padding(10, 1, 6, 0)
            };
            TextBox destination = destinationShell.Input;
            destination.Text = "1";
            destination.MaxLength = 6;
            destination.TextAlign = HorizontalAlignment.Center;
            destination.AccessibleName = I18n.T("跳转页码");
            destinationShell.Placeholder = I18n.T("页码");
            Action jump = delegate
            {
                int requested;
                if (!Int32.TryParse(destination.Text.Trim(), out requested) ||
                    requested < 1 || requested > totalPages)
                {
                    summary.Text = I18n.Tf("请输入 1 至 {0} 的页码", totalPages);
                    destination.Focus();
                    destination.Select(0, destination.Text.Length);
                    return;
                }
                searchDebounce.Stop();
                page = requested - 1;
                render();
            };
            Button go = Theme.Button(I18n.T("跳转"), delegate { jump(); }, false);
            go.Width = 58;
            go.Height = 34;
            go.Margin = new Padding(0, 1, 0, 0);
            DialogLayout.StyleSecondary(go);
            destination.KeyDown += delegate(object sender, KeyEventArgs key)
            {
                if (key.KeyCode == Keys.Enter)
                {
                    key.SuppressKeyPress = true;
                    jump();
                }
            };
            pages.Controls.Add(destinationShell);
            pages.Controls.Add(go);
            pageBar.Controls.Add(pages);
            Surface.Controls.Add(pageBar);
            frame.BringToFront();

            Action updateSummary = delegate
            {
                bool filtered = input.Input.TextLength > 0;
                string totalText = totalRecords == 1
                    ? I18n.T(filtered ? "找到 1 条匹配记录" : "共 1 条记录")
                    : I18n.Tf(filtered ? "找到 {0} 条匹配记录" : "共 {0} 条记录", totalRecords);
                summary.Text = I18n.T(names[category]) + " · " + totalText +
                    (totalPages == 0 ? "" : " · " + I18n.Tf("第 {0} / {1} 页", page + 1, totalPages));
            };
            languageChanged = delegate
            {
                Text = I18n.Tf("聊天记录 · {0}", peer.DisplayName);
                summary.AccessibleName = I18n.T("聊天记录搜索结果");
                input.Input.AccessibleName = I18n.T("搜索聊天记录");
                input.Placeholder = I18n.T("搜索消息或文件名");
                input.Invalidate();
                destination.AccessibleName = I18n.T("跳转页码");
                destinationShell.Placeholder = I18n.T("页码");
                last.Text = last.AccessibleName = I18n.T("末页");
                go.Text = I18n.T("跳转");
                foreach (Control number in numbers.Controls) number.AccessibleName = I18n.Tf("第 {0} 页", number.Text);
                for (int index = 0; index < names.Length; index++)
                {
                    Control tab = categoryTabs.Controls[index];
                    tab.AccessibleName = I18n.T(names[index]);
                    tab.AccessibleDescription = index == category ? I18n.T("已选中") : "";
                    tips.SetToolTip(tab, tab.AccessibleName);
                }
                body.RefreshLanguage();
                if (searchDebounce.Enabled) return;
                // 媒体卡片含文件数，读取失败时也需按当前语言重新呈现错误。
                if (category == 1 || !pageBar.Enabled) render();
                else updateSummary();
            };
            render = async delegate
            {
                if (reading != null) reading.Cancel();
                var request = new CancellationTokenSource();
                reading = request;
                string query = input.Input.Text;
                int wanted = page;
                int wantedCategory = category;
                pageBar.Enabled = false;
                for (int index = 0; index < categoryTabs.Controls.Count; index++)
                {
                    Control tab = categoryTabs.Controls[index];
                    tab.BackColor = index == category ? Theme.Sky : Theme.Surface;
                    tab.ForeColor = index == category ? Theme.Blue : Theme.Muted;
                    tab.AccessibleDescription = index == category ? I18n.T("已选中") : "";
                }
                try
                {
                    LocalStore.ArchivePage found;
                    if (store.LargeHistory(peer.Id))
                    {
                        summary.Text = I18n.T(String.IsNullOrWhiteSpace(query) ? "正在读取聊天记录…" : "正在搜索…");
                        found = await Task.Run(
                            () => store.ReadArchive(
                                peer.Id,
                                query,
                                wanted,
                                null,
                                request.Token,
                                record => GlobalHistorySearch.MatchesCategory(record, wantedCategory)),
                            request.Token);
                    }
                    else
                    {
                        found = store.ReadArchive(
                            peer.Id,
                            query,
                            wanted,
                            null,
                            request.Token,
                            record => GlobalHistorySearch.MatchesCategory(record, wantedCategory));
                    }
                    if (request.IsCancellationRequested || IsDisposed) return;
                    page = found.Page;
                    body.SetRecords(found.Records, query);
                    body.Visible = category != 1;
                    mediaGrid.Visible = category == 1;
                    while (mediaGrid.Controls.Count > 0) mediaGrid.Controls[0].Dispose();
                    if (category == 1)
                    {
                        foreach (ChatRecord record in found.Records.AsEnumerable().Reverse())
                        {
                            FileTransferState[] mediaFiles = (record.Transfers ?? new FileTransferState[0])
                                .Where(file => MediaPreview.Supported(file.Name))
                                .ToArray();
                            if (mediaFiles.Length == 0)
                            {
                                mediaFiles = record.GetLocalFiles().Where(MediaPreview.Supported)
                                    .Select(localPath => new FileTransferState
                                    {
                                        Name = Path.GetFileName(localPath),
                                        LocalPath = localPath
                                    }).ToArray();
                            }
                            var tile = new Panel
                            {
                                Width = 164,
                                Height = 178,
                                Margin = new Padding(6),
                                BackColor = Theme.Surface
                            };
                            string labelText = (mediaFiles.Length == 0 ? record.ReplySummary() : mediaFiles[0].Name) +
                                (mediaFiles.Length > 1 ? I18n.Tf("（共 {0} 项）", mediaFiles.Length) : "");
                            Label caption = Theme.Label(labelText, Theme.Small, Theme.Ink);
                            caption.Dock = DockStyle.Bottom;
                            caption.Height = 40;
                            caption.AutoEllipsis = true;
                            tile.Controls.Add(caption);
                            var picture = new PictureBox
                            {
                                Dock = DockStyle.Fill,
                                SizeMode = PictureBoxSizeMode.Zoom,
                                BackColor = Theme.SurfaceContainerLow,
                                Cursor = Cursors.Hand,
                                AccessibleName = I18n.T("定位媒体消息")
                            };
                            tile.Controls.Add(picture);
                            picture.BringToFront();
                            picture.Disposed += delegate
                            {
                                if (picture.Image != null) picture.Image.Dispose();
                            };
                            Action locate = () => Locate(record);
                            picture.Click += delegate { locate(); };
                            caption.Click += delegate { locate(); };
                            mediaGrid.Controls.Add(tile);
                            string path = mediaFiles
                                .Select(file => file.LocalPath)
                                .FirstOrDefault(value => !String.IsNullOrEmpty(value));
                            mediaGrid.Register(picture, path);
                        }
                    }
                    if (main != null) main.CheckLocalFilesAsync(found.Records);
                    totalRecords = found.Total;
                    totalPages = totalRecords == 0 ? 0 : (totalRecords - 1) / LocalStore.ArchivePage.Size + 1;
                    while (numbers.Controls.Count > 0) numbers.Controls[0].Dispose();
                    int first = Math.Max(1, Math.Min(page, totalPages - 2));
                    for (int number = first; number <= Math.Min(totalPages, first + 2); number++)
                    {
                        int chosen = number;
                        bool current = chosen == page + 1;
                        Button pick = Theme.Button(number.ToString(), delegate
                        {
                            if (page != chosen - 1)
                            {
                                searchDebounce.Stop();
                                page = chosen - 1;
                                render();
                            }
                        }, current);
                        if (!current) DialogLayout.StyleSecondary(pick);
                        pick.AccessibleName = I18n.Tf("第 {0} 页", number);
                        pick.Width = Math.Max(38, TextRenderer.MeasureText(pick.Text, pick.Font).Width + 16);
                        pick.Height = 34;
                        pick.Margin = new Padding(0, 1, 6, 0);
                        numbers.Controls.Add(pick);
                    }
                    destination.Text = Math.Max(1, page + 1).ToString();
                    last.Enabled = page + 1 < totalPages;
                    pageBar.Enabled = true;
                    pageBar.Visible = totalPages > 1;
                    updateSummary();
                }
                catch (OperationCanceledException) { }
                catch (Exception error)
                {
                    if (!request.IsCancellationRequested && !IsDisposed)
                    {
                        body.SetRecords(new ChatRecord[0]);
                        while (mediaGrid.Controls.Count > 0) mediaGrid.Controls[0].Dispose();
                        summary.Text = I18n.Dynamic("读取失败：" + error.Message);
                    }
                }
                finally
                {
                    if (reading == request) reading = null;
                    request.Dispose();
                }
            };
            resetPage = delegate { page = 0; };
            searchDebounce.Tick += delegate
            {
                searchDebounce.Stop();
                if (IsDisposed || Disposing) return;
                page = 0;
                render();
            };
            input.Input.TextChanged += delegate
            {
                if (suppressDebounce) return;
                searchDebounce.Stop();
                searchDebounce.Start();
            };
            search = query =>
            {
                searchDebounce.Stop();
                category = 0;
                page = 0;
                if (input.Input.Text != query)
                {
                    suppressDebounce = true;
                    try { input.Input.Text = query; }
                    finally { suppressDebounce = false; }
                }
                render();
            };
            if (main != null)
            {
                body.DeleteRequested += delegate(ChatRecord[] selected)
                {
                    main.DeleteMessages(peer, selected, this);
                };
            }
            I18n.Changed += languageChanged;
            render();
        }

        internal void RefreshHistory(string query = null)
        {
            searchDebounce.Stop();
            if (query == null) render();
            else search(query);
        }

        protected override bool ProcessCmdKey(ref Message msg, Keys keyData)
        {
            if (keyData == (Keys.Control | Keys.F))
            {
                input.Input.Focus();
                input.Input.SelectAll();
                return true;
            }
            if (keyData == Keys.Escape)
            {
                if (input.Input.TextLength > 0)
                {
                    searchDebounce.Stop();
                    suppressDebounce = true;
                    try { input.Input.Clear(); }
                    finally { suppressDebounce = false; }
                    resetPage();
                    render();
                    return true;
                }
                Close();
                return true;
            }
            return base.ProcessCmdKey(ref msg, keyData);
        }

        private void Locate(ChatRecord record)
        {
            LocatedRecord = record;
            if (Modal)
            {
                DialogResult = DialogResult.OK;
                return;
            }
            Action<ChatRecord> handler = RecordLocated;
            if (handler != null) handler(record);
        }

        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);
            WindowPlacement saved = main == null ? null : main.HistoryWindowPlacement;
            if (saved != null && saved.Width > 0 && saved.Height > 0 &&
                (saved.HasPosition || saved.X != 0 || saved.Y != 0 || saved.Maximized))
            {
                placement = saved;
                WindowGeometry.Restore(this, saved);
            }
            else
            {
                Rectangle area = Screen.FromControl(main ?? (Control)this).WorkingArea;
                MinimumSize = new Size(Math.Min(MinimumSize.Width, area.Width), Math.Min(MinimumSize.Height, area.Height));
                int width = saved != null && saved.Width > 0 ? saved.Width : Width;
                int height = saved != null && saved.Height > 0 ? saved.Height : Math.Min(Height, (int)(area.Height * .84));
                Size = new Size(Math.Min(area.Width, width), Math.Min(area.Height, height));
                Location = new Point(area.Left + (area.Width - Width) / 2, area.Top + (area.Height - Height) / 2);
            }
            loaded = true;
        }

        private void TrackWindowPlacement(object sender, EventArgs e)
        {
            if (!loaded || main == null || main.IsDisposed || main.Disposing) return;
            bool initial = placement == null;
            if (WindowGeometry.Track(this, ref placement) && !initial) main.TrackHistoryWindow(placement);
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing && !IsDisposed)
            {
                I18n.Changed -= languageChanged;
                searchDebounce.Stop();
                searchDebounce.Dispose();
                if (reading != null) reading.Cancel();
                if (main != null && !main.IsDisposed && !main.Disposing) main.FlushHistoryWindow(placement);
                tips.Dispose();
            }
            base.Dispose(disposing);
        }
    }
}
