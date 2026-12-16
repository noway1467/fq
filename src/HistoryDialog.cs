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
        private CancellationTokenSource reading;
        private readonly MainForm main;
        private readonly ToolTip tips = new ToolTip();
        private readonly System.Windows.Forms.Timer sizeSave = new System.Windows.Forms.Timer { Interval = 500 };
        private bool loaded;
        private WindowPlacement placement;
        private readonly Action render;
        private readonly Action<string> search;
        internal bool RestoreMaximized { get; private set; }

        public HistoryDialog(
            LocalStore store,
            Peer peer,
            MainForm main = null,
            string initialQuery = "",
            bool categories = false)
        {
            this.main = main;
            Text = "聊天记录 · " + peer.DisplayName;
            UseSecondaryChrome();
            ShowInTaskbar = true;
            ClientSize = new Size(960, 680);
            MinimumSize = new Size(560, 480);
            StartPosition = FormStartPosition.CenterScreen;
            sizeSave.Tick += delegate
            {
                sizeSave.Stop();
                SaveSize();
            };
            SizeChanged += delegate
            {
                if (!loaded || WindowState == FormWindowState.Minimized) return;
                RestoreMaximized = WindowState == FormWindowState.Maximized;
                Rectangle bounds = WindowState == FormWindowState.Normal ? Bounds : RestoreBounds;
                placement = new WindowPlacement { Width = bounds.Width, Height = bounds.Height };
                sizeSave.Stop();
                sizeSave.Start();
            };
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
            summary.AccessibleName = "聊天记录搜索结果";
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

            var input = new SearchBox { Dock = DockStyle.Fill, Margin = Padding.Empty };
            input.Input.AccessibleName = "搜索聊天记录";
            input.Input.MaxLength = 200;
            input.Placeholder = "搜索消息或文件名";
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
            string[] names = { "全部记录", "图片 / 视频", "文件", "链接" };
            string[] glyphs = { "history", "image", "folder", "link" };
            for (int index = 0; index < names.Length; index++)
            {
                int selected = index;
                Button tab = Theme.IconButton(glyphs[index], names[index], delegate
                {
                    category = selected;
                    page = 0;
                    render();
                }, false);
                tab.Size = new Size(42, 42);
                tab.Margin = new Padding(0, 0, index < names.Length - 1 ? 8 : 0, 0);
                tips.SetToolTip(tab, names[index]);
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
            Shown += fitSearch;

            Button last = Theme.Button("末页", delegate
            {
                // 读取时按当前筛选的实际总数钳制，窗口打开后仍可能收到新消息。
                page = Int32.MaxValue;
                render();
            }, false);
            last.AccessibleName = "末页";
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
            destination.AccessibleName = "跳转页码";
            destinationShell.Placeholder = "页码";
            Action jump = delegate
            {
                int requested;
                if (!Int32.TryParse(destination.Text.Trim(), out requested) ||
                    requested < 1 || requested > totalPages)
                {
                    summary.Text = "请输入 1 至 " + totalPages + " 的页码";
                    destination.Focus();
                    destination.Select(0, destination.Text.Length);
                    return;
                }
                page = requested - 1;
                render();
            };
            Button go = Theme.Button("跳转", delegate { jump(); }, false);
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
                    tab.AccessibleDescription = index == category ? "已选中" : "";
                }
                try
                {
                    LocalStore.ArchivePage found;
                    if (store.LargeHistory(peer.Id))
                    {
                        summary.Text = "正在读取聊天记录…";
                        body.SetRecords(new ChatRecord[0], query);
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
                                (mediaFiles.Length > 1 ? "（共 " + mediaFiles.Length + " 项）" : "");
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
                                AccessibleName = "定位媒体消息"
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
                    totalPages = found.Total == 0 ? 0 : (found.Total - 1) / LocalStore.ArchivePage.Size + 1;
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
                                page = chosen - 1;
                                render();
                            }
                        }, current);
                        if (!current) DialogLayout.StyleSecondary(pick);
                        pick.AccessibleName = "第 " + number + " 页";
                        pick.Width = Math.Max(38, TextRenderer.MeasureText(pick.Text, pick.Font).Width + 16);
                        pick.Height = 34;
                        pick.Margin = new Padding(0, 1, 6, 0);
                        numbers.Controls.Add(pick);
                    }
                    destination.Text = Math.Max(1, page + 1).ToString();
                    last.Enabled = page + 1 < totalPages;
                    pageBar.Enabled = true;
                    pageBar.Visible = totalPages > 1;
                    summary.Text = names[category] + " · " +
                        (query.Length == 0 ? "共 " : "找到 ") + found.Total + " 条" +
                        (query.Length == 0 ? "记录" : "匹配记录") +
                        (totalPages == 0 ? "" : " · 第 " + (page + 1) + " / " + totalPages + " 页");
                }
                catch (OperationCanceledException) { }
                catch (Exception error)
                {
                    if (!request.IsCancellationRequested && !IsDisposed)
                    {
                        body.SetRecords(new ChatRecord[0]);
                        while (mediaGrid.Controls.Count > 0) mediaGrid.Controls[0].Dispose();
                        summary.Text = "读取失败：" + error.Message;
                    }
                }
                finally
                {
                    if (reading == request) reading = null;
                    request.Dispose();
                }
            };
            input.Input.TextChanged += delegate
            {
                page = 0;
                render();
            };
            search = query =>
            {
                category = 0;
                page = 0;
                if (input.Input.Text == query) render();
                else input.Input.Text = query;
            };
            if (main != null)
            {
                body.DeleteRequested += delegate(ChatRecord[] selected)
                {
                    main.DeleteMessages(peer, selected, this);
                };
            }
            render();
        }

        internal void RefreshHistory(string query = null)
        {
            if (query == null) render();
            else search(query);
        }

        private void Locate(ChatRecord record)
        {
            LocatedRecord = record;
            DialogResult = DialogResult.OK;
            if (!Modal) Close();
        }

        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);
            Rectangle area = Screen.FromControl(main ?? (Control)this).WorkingArea;
            WindowPlacement saved = main == null ? null : main.HistoryWindowPlacement;
            MinimumSize = new Size(
                Math.Min(MinimumSize.Width, area.Width),
                Math.Min(MinimumSize.Height, area.Height));
            int targetWidth = saved != null && saved.Width > 0 ? saved.Width : Width;
            int targetHeight = saved != null && saved.Height > 0
                ? saved.Height
                : Math.Min(Height, (int)(area.Height * .84));
            Size = new Size(
                Math.Min(area.Width, Math.Max(MinimumSize.Width, targetWidth)),
                Math.Min(area.Height, Math.Max(MinimumSize.Height, targetHeight)));
            Location = new Point(
                Math.Max(area.Left, Math.Min(Left, area.Right - Width)),
                Math.Max(area.Top, Math.Min(Top, area.Bottom - Height)));
            loaded = true;
        }

        private void SaveSize()
        {
            if (placement != null && main != null && !main.IsDisposed && !main.Disposing)
            {
                main.SaveHistoryWindowPlacement(placement);
                placement = null;
            }
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                if (reading != null) reading.Cancel();
                sizeSave.Stop();
                SaveSize();
                sizeSave.Dispose();
                tips.Dispose();
            }
            base.Dispose(disposing);
        }
    }
}
