using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class GuestWindow : ModernWindow
    {
        private readonly MainForm main;
        private readonly LanService network;
        private readonly Font monoFont = new Font("Consolas", 9.5F);
        private readonly Panel headerStrip = new BufferedCanvas();
        private readonly StatusChip statusChip = new StatusChip();
        private readonly Panel workspace = new BufferedCanvas();
        private readonly RoundedPanel filesPane = new RoundedPanel { Radius = 12, Border = Color.Empty };
        private readonly Panel filesHeader = new BufferedCanvas();
        private readonly Label listTitle = Theme.Label(I18n.T("待分享文件"), Theme.Section, Theme.Ink);
        private readonly Label fileSummary = Theme.Label(I18n.T("0 个文件"), Theme.Small, Theme.Muted);
        private readonly Panel listHost = new BufferedCanvas();
        private readonly ModernListBox files = new ModernListBox();
        private readonly Panel emptyPanel = new BufferedCanvas();
        private readonly Panel inspectorPane = new BufferedCanvas();
        private readonly RoundedPanel linkBlock = new RoundedPanel { Radius = 12, Border = Color.Empty };
        private readonly Panel linkActions = new BufferedCanvas();
        private readonly Label linkCaption = Theme.Label(I18n.T("分享链接"), Theme.Small, Theme.Muted);
        private readonly RoundedPanel linkFieldWrap = new RoundedPanel { Radius = 8, Border = Color.Empty };
        private readonly TextBox linkBox = new TextBox { ReadOnly = true, BorderStyle = BorderStyle.None };
        private readonly ToggleSwitch upload = new ToggleSwitch { Text = I18n.T("允许上传"), AccessibleName = I18n.T("允许浏览器上传") };
        private readonly ToggleSwitch allowText = new ToggleSwitch { Text = I18n.T("文本互传"), AccessibleName = I18n.T("允许文本互传") };
        private readonly Label netTitle = Theme.Label(I18n.T("局域网地址"), Theme.Small, Theme.Muted);
        private readonly AddressPicker addressPicker;
        private readonly Label lifetimeTitle = Theme.Label(I18n.T("链接有效期"), Theme.Small, Theme.Muted);
        private readonly RoundedInput lifetimeField = new RoundedInput();
        private readonly TextBox lifetime;
        private RoundedButton lifetimeUnitButton;
        private ContextMenuStrip lifetimeUnitMenu;
        private string lifetimeUnit = AppSettings.GuestUnitMinutes;
        private string lastFiniteLifetimeText = "60";
        private bool loadingConfig;
        private readonly Button saveLifetime;
        private readonly Panel footerBar = new BufferedCanvas();
        private readonly Label state = Theme.Label("", Theme.Small, Theme.Muted);
        private readonly Button choose, chooseFolder, removeBtn, clearBtn, refreshIp, copy, qr, openTasks, start, textTransfer;
        private readonly Timer timer = new Timer { Interval = 1000 };
        private readonly Timer copyReset = new Timer { Interval = 1800 };
        private readonly Timer windowSaveTimer = new Timer { Interval = 500 };
        private readonly ToolTip tips = new ToolTip();
        private volatile GuestTransfer session;
        private GuestTextWindow textWindow;
        internal Func<FileInfo, FileAttributes> ReadAttributes = info => info.Attributes;
        private bool hasReceivedFiles;
        private bool showingShareFiles;
        private string lastEmptyCaption;
        private bool stateError;
        private bool windowLoaded, placementPending;
        private WindowPlacement placement;

        internal bool RestoreMaximized { get { return placement != null && placement.Maximized; } }

        internal GuestWindow(MainForm main, LanService network)
        {
            lifetime = lifetimeField.Input;
            lifetime.MaxLength = 9;
            lifetime.AccessibleName = I18n.T("链接有效期");
            this.main = main;
            this.network = network;
            loadingConfig = true;
            upload.Checked = network.Settings.GuestAllowUpload;
            allowText.Checked = network.Settings.GuestAllowText;
            lastFiniteLifetimeText = GuestTransfer.DisplayLifetimeValue(network.Settings);
            lifetime.Text = network.Settings.GuestLifetimeUnit == AppSettings.GuestUnitNever
                ? I18n.T("不过期")
                : lastFiniteLifetimeText;
            ConfigureLifetimeUnit();
            saveLifetime = Theme.Button(I18n.T("保存"), delegate {
                try
                {
                    SaveLifetime();
                    SetState("有效期已保存", false);
                }
                catch (Exception error)
                {
                    SetState(error.Message, true);
                    if (!lifetime.ReadOnly) lifetime.Focus();
                }
            }, false);
            saveLifetime.AccessibleName = I18n.T("保存有效期");
            ConfigureLifetimeAutoSave();
            tips.SetToolTip(upload, I18n.T("每次最多接收 1000 个文件，共 100 GiB"));
            tips.SetToolTip(lifetime, I18n.T("从开启时起计算，退出期间也计时。重启后在原网络恢复有效分享。"));
            Text = I18n.T("临时浏览器传输");
            ClientSize = new Size(920, 620);
            MinimumSize = new Size(680, 580);
            UseSecondaryChrome();

            addressPicker = new AddressPicker(monoFont);
            addressPicker.SelectedIndexChanged += delegate
            {
                UpdateLinkPreview();
                PersistOptions();
            };
            upload.CheckedChanged += delegate { PersistOptions(); };
            allowText.CheckedChanged += delegate { PersistOptions(); };

            // 顶栏直接落在 Canvas 背景上，不用线条硬隔断。
            headerStrip.Controls.Add(statusChip);
            sharesButton = Theme.Button(I18n.T("分享列表"), delegate { ShowShares(false); }, false);
            pendingButton = Theme.Button(I18n.T("待恢复"), delegate { ShowShares(true); }, false);
            pendingButton.Visible = false;
            headerStrip.Controls.Add(pendingButton);
            headerStrip.Controls.Add(sharesButton);

            // 主体工作区卡片：白底/深卡衬于 Canvas 之上，突出核心文件操作区。
            listTitle.AutoSize = true;
            fileSummary.AutoSize = false;fileSummary.AutoEllipsis=true;
            choose = Theme.IconButton("plus", I18n.T("添加文件"), delegate { PickFiles(); }, false);
            chooseFolder = Theme.IconButton("folder", I18n.T("添加文件夹"), delegate {
                if(session!=null)return;
                try { string[] selected=SharedFolderPicker.Show(this);if(selected.Length>0)AddFiles(selected); }
                catch(COMException error){SetState("无法选择文件夹："+error.Message,true);}
            }, false);
            tips.SetToolTip(chooseFolder,I18n.T("添加文件夹（包含子目录文件，不发送空文件夹）"));
            removeBtn = Theme.IconButton("trash", I18n.T("移除所选"), delegate { RemoveSelectedFile(); }, false);
            clearBtn = Theme.IconButton("eraser", I18n.T("清空列表"), delegate { ClearFiles(); }, false);
            tips.SetToolTip(choose, I18n.T("添加待分享文件"));
            tips.SetToolTip(removeBtn, I18n.T("移除选中文件"));
            tips.SetToolTip(clearBtn, I18n.T("清空待分享列表"));
            filesHeader.Controls.Add(listTitle);
            filesHeader.Controls.Add(fileSummary);
            filesHeader.Controls.Add(choose);
            filesHeader.Controls.Add(chooseFolder);
            filesHeader.Controls.Add(removeBtn);
            filesHeader.Controls.Add(clearBtn);

            files.BorderStyle = BorderStyle.None;
            files.DrawMode = DrawMode.OwnerDrawFixed;
            files.ItemHeight = 56;
            files.IntegralHeight = false;
            files.AccessibleName = I18n.T("临时分享文件");
            files.DrawItem += DrawFileItem;
            files.SelectedIndexChanged += delegate { UpdateActions(); };
            files.KeyDown += (sender, e) => { if (e.KeyCode == Keys.Delete && session == null) { e.Handled = true; RemoveSelectedFile(); } };

            emptyPanel.Cursor = Cursors.Hand;
            emptyPanel.Click += delegate { if (session == null) PickFiles(); };
            emptyPanel.Paint += PaintEmptyFiles;

            files.Dock = DockStyle.Fill;
            emptyPanel.Dock = DockStyle.Fill;
            files.AttachTo(listHost);
            listHost.Controls.Add(emptyPanel);
            emptyPanel.BringToFront();

            filesPane.Controls.Add(filesHeader);
            filesPane.Controls.Add(listHost);

            EnableFileDrop(filesPane);
            EnableFileDrop(listHost);
            EnableFileDrop(files);
            EnableFileDrop(emptyPanel);

            // 侧栏控制区：独立 elevated 链接卡片 + 轻量开关与网卡选择器。
            linkCaption.AutoEllipsis = true;
            linkCaption.TextAlign = ContentAlignment.MiddleLeft;
            linkBox.Font = monoFont;
            linkBox.AccessibleName = I18n.T("临时传输链接");
            Theme.AttachEditMenu(linkBox);
            linkFieldWrap.Controls.Add(linkBox);
            linkFieldWrap.Layout += delegate { LayoutLinkBox(); };
            linkBox.FontChanged += delegate { LayoutLinkBox(); };

            copy = Theme.Button(I18n.T("复制链接"), delegate { CopyLink(); }, false);
            ((RoundedButton)copy).Glyph = "copy";
            ((RoundedButton)copy).ShowLabel = true;
            qr = Theme.Button(I18n.T("二维码"), delegate { OpenQr(); }, false);
            ((RoundedButton)qr).Glyph = "qr";
            ((RoundedButton)qr).ShowLabel = true;
            linkBlock.Controls.Add(linkCaption);
            linkBlock.Controls.Add(linkFieldWrap);
            linkActions.Controls.Add(copy);
            linkActions.Controls.Add(qr);
            linkBlock.Controls.Add(linkActions);

            refreshIp = Theme.IconButton("refresh", I18n.T("刷新局域网地址"), delegate { ReloadAddresses(false, true); }, false);
            tips.SetToolTip(refreshIp, I18n.T("重新扫描本机局域网地址"));

            inspectorPane.Controls.Add(linkBlock);
            inspectorPane.Controls.Add(upload);
            inspectorPane.Controls.Add(allowText);
            inspectorPane.Controls.Add(netTitle);
            inspectorPane.Controls.Add(addressPicker);
            inspectorPane.Controls.Add(refreshIp);
            inspectorPane.Controls.Add(lifetimeTitle);
            inspectorPane.Controls.Add(lifetimeField);
            inspectorPane.Controls.Add(saveLifetime);
            InitializeQrSection();

            workspace.Controls.Add(filesPane);
            workspace.Controls.Add(inspectorPane);

            // 底栏延续 Canvas 层次，无冗余分割线。
            state.AutoEllipsis = true;
            state.TextAlign = ContentAlignment.MiddleLeft;
            openTasks = Theme.Button(I18n.T("查看已接收"), delegate { main.OpenTransfers("browser-guests"); }, false);
            openTasks.Visible = false;
            textTransfer = Theme.Button(I18n.T("文本互传"), delegate { OpenText(); }, false);
            tips.SetToolTip(allowText,I18n.T("仅本次会话开放；文本不进聊天历史，会话结束自动清空。"));
            start = Theme.Button(I18n.T("开启临时传输"), delegate { Toggle(); }, true);
            footerBar.Controls.Add(state);
            footerBar.Controls.Add(openTasks);
            footerBar.Controls.Add(textTransfer);
            footerBar.Controls.Add(start);

            Surface.Controls.Add(headerStrip);
            Surface.Controls.Add(workspace);
            Surface.Controls.Add(footerBar);

            windowSaveTimer.Tick += delegate { windowSaveTimer.Stop(); SaveWindowPlacement(); };
            LocationChanged += TrackWindowPlacement;
            SizeChanged += TrackWindowPlacement;
            Surface.SizeChanged += delegate { Relayout(); };
            VisibleChanged += delegate
            {
                if (!Visible) return;
                ApplyColors();
                Relayout();
                UpdateActions();
            };
            DpiChangedAfterParent += delegate { ApplyColors(); Relayout(); };
            Theme.Changed += ApplyColors;
            main.GuestShares.Changed += SharesChanged;
            copyReset.Tick += delegate { copyReset.Stop(); if (!IsDisposed) copy.Text = I18n.T("复制链接"); };
            timer.Tick += delegate
            {
                GuestTransfer current = session;
                if (current != null && !current.Active) SharesChanged();
                else if (current != null) UpdateStatusChip();
            };
            timer.Start();

            loadingConfig = false;
            ApplyColors();
            SharesChanged();
            Relayout();
        }

        private float CurrentDpiScale()
        {
            if (IsDisposed) return 1F;
            using (Graphics g = CreateGraphics()) return Math.Max(1F, g.DpiX / 96F);
        }

        private int MeasureButtonWidth(Button button, float scale, int extra, int minimum)
        {
            int textW = TextRenderer.MeasureText(button.Text, button.Font, Size.Empty, TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix).Width;
            return Math.Max((int)Math.Round(minimum * scale), textW + (int)Math.Round(extra * scale));
        }

        private void LayoutLinkBox()
        {
            int padX = Math.Max(8, (int)Math.Round(10 * CurrentDpiScale()));
            int boxH = Math.Max(16, linkBox.PreferredHeight);
            Rectangle bounds = new Rectangle(padX, Math.Max(0, (linkFieldWrap.ClientSize.Height - boxH) / 2), Math.Max(10, linkFieldWrap.ClientSize.Width - padX * 2), boxH);
            if (linkBox.Bounds != bounds) linkBox.Bounds = bounds;
        }

        private void Relayout()
        {
            if (IsDisposed || Surface.ClientSize.Width <= 0 || Surface.ClientSize.Height <= 0) return;
            float s = CurrentDpiScale();
            int width = Surface.ClientSize.Width, height = Surface.ClientSize.Height;
            int outer = (int)Math.Round(18 * s), gap = (int)Math.Round(16 * s);
            bool split = width >= (int)Math.Round(680 * s);
            bool active = session != null && session.Active;
            int actionHeight = (int)Math.Round(36 * s);
            int headerHeight = (int)Math.Round(52 * s), footerHeight = (int)Math.Round(62 * s);
            SuspendLayout();
            try
            {
                headerStrip.SetBounds(0, 0, width, headerHeight);
                statusChip.UpdateExtent();
                statusChip.Location = new Point(outer, (headerHeight - statusChip.Height) / 2);
                LayoutShareButton(s);
                footerBar.SetBounds(0, height - footerHeight, width, footerHeight);
                int top = (footerHeight - actionHeight) / 2;
                int startWidth = MeasureButtonWidth(start, s, 34, 128);
                start.SetBounds(width - outer - startWidth, top, startWidth, actionHeight);
                int right = start.Left - gap;
                foreach (Button button in new[] { openTasks, textTransfer })
                {
                    if (!button.Visible) continue;
                    int buttonWidth = MeasureButtonWidth(button, s, 28, 104);
                    button.SetBounds(right - buttonWidth, top, buttonWidth, actionHeight);
                    right = button.Left - gap;
                }
                state.SetBounds(outer, 0, Math.Max(1, right - outer), footerHeight);

                int available = width - 2 * outer;
                int bodyHeight = Math.Max(120, footerBar.Top - headerHeight);
                workspace.SetBounds(0, headerHeight, width, bodyHeight);
                int panelWidth = split ? Math.Min((int)(340 * s), Math.Max((int)(290 * s), width * 37 / 100)) : available;
                int panelHeight = LayoutInspector(panelWidth, bodyHeight, s, split, active);
                int filesHeight = split ? bodyHeight : Math.Max(80, bodyHeight - gap - panelHeight);
                int filesWidth = split ? available - gap - panelWidth : available;
                filesPane.SetBounds(outer, 0, filesWidth, filesHeight);
                inspectorPane.SetBounds(split ? filesPane.Right + gap : outer, split ? 0 : filesHeight + gap,
                    panelWidth, panelHeight);
                LayoutFilesPane(filesWidth, filesHeight, s);
                if (active) RefreshInlineQr();
            }
            finally { ResumeLayout(true); }
        }

        private void LayoutFilesPane(int pw, int ph, float s)
        {
            // 内缩子控件矩形，确保主卡片四周 12px 圆角不被内嵌方框盖住。
            int padX = (int)Math.Round(16 * s);
            int padY = (int)Math.Round(6 * s);
            int hdrH = (int)Math.Round(42 * s);
            int innerW = Math.Max(80, pw - padX * 2);
            filesHeader.Bounds = new Rectangle(padX, padY, innerW, hdrH);

            int iconSize = (int)Math.Round(32 * s);
            int btnY = (hdrH - iconSize) / 2;
            int gap = (int)Math.Round(6 * s);
            clearBtn.Bounds = new Rectangle(innerW - iconSize, btnY, iconSize, iconSize);
            removeBtn.Bounds = new Rectangle(clearBtn.Left - gap - iconSize, btnY, iconSize, iconSize);
            chooseFolder.Bounds = new Rectangle(removeBtn.Left - gap - iconSize, btnY, iconSize, iconSize);
            choose.Bounds = new Rectangle(chooseFolder.Left - gap - iconSize, btnY, iconSize, iconSize);

            int titleW = listTitle.PreferredWidth;
            listTitle.Bounds = new Rectangle(0, (hdrH - listTitle.PreferredHeight) / 2, titleW, listTitle.PreferredHeight);
            int sumX = listTitle.Right + (int)Math.Round(10 * s);
            int sumMaxW = Math.Max(0, choose.Left - (int)Math.Round(8 * s) - sumX);
            fileSummary.Bounds = new Rectangle(sumX, (hdrH - fileSummary.PreferredHeight) / 2, sumMaxW, fileSummary.PreferredHeight);

            listHost.Bounds = new Rectangle(padX, filesHeader.Bottom, innerW, Math.Max(40, ph - filesHeader.Bottom - padY));
        }

        private int LayoutInspector(int width, int availableHeight, float scale, bool split, bool active)
        {
            int gap = (int)Math.Round(12 * scale), height = (int)Math.Round(36 * scale);
            int columnGap = 2 * gap;
            int column = split ? width : (width - columnGap) / 2;
            int right = split ? 0 : column + columnGap;
            int heading = (int)Math.Round(24 * scale);
            int switches = Math.Max(upload.PreferredHeightFor(column), allowText.PreferredHeightFor(column));
            upload.SetBounds(0, 0, column, switches);
            allowText.SetBounds(right, split ? switches + gap / 2 : 0, column, switches);
            int next = allowText.Bottom + gap;
            netTitle.SetBounds(0, next, column, heading);
            addressPicker.SetBounds(0, next + heading, column - height - gap, height);
            refreshIp.SetBounds(column - height, addressPicker.Top, height, height);
            int lifetimeTop = split ? addressPicker.Bottom + gap : next;
            lifetimeTitle.SetBounds(right, lifetimeTop, column, heading);
            int saveWidth = (int)Math.Round(68 * scale);
            saveLifetime.SetBounds(width - saveWidth, lifetimeTop + heading, saveWidth, height);
            lifetimeField.SetBounds(right, saveLifetime.Top, saveLifetime.Left - right - gap, height);
            LayoutLifetimeUnitButton(scale);
            if (!active)
            {
                HideActiveQrAndPill();
                return saveLifetime.Bottom;
            }

            int pad = (int)Math.Round(14 * scale);
            int inside = width - 2 * pad;
            int buttonWidth = split ? (inside - gap) / 2 : (int)Math.Round(104 * scale);
            int fieldWidth = split ? inside : inside - 2 * (gap + buttonWidth);
            linkCaption.SetBounds(pad, pad, inside, heading);
            linkFieldWrap.SetBounds(pad, linkCaption.Bottom, fieldWidth, height);
            int buttonTop = split ? linkFieldWrap.Bottom + gap : linkFieldWrap.Top;
            linkActions.SetBounds(split ? pad : linkFieldWrap.Right + gap, buttonTop, 2 * buttonWidth + gap, height);
            copy.SetBounds(0, 0, buttonWidth, height);
            qr.SetBounds(buttonWidth + gap, 0, buttonWidth, height);
            linkBlock.SetBounds(0, 0, width, linkActions.Bottom + pad);
            LayoutLinkBox();
            return LayoutActiveQrAndPill(width, availableHeight, scale, split, linkBlock.Bottom + gap);
        }

        private static void StyleToolbarIcon(Button button, bool accentTonal)
        {
            RoundedButton rounded = button as RoundedButton;
            if (rounded == null) return;
            rounded.Border = Color.Empty;
            rounded.Radius = 8;
            if (accentTonal)
            {
                button.BackColor = Theme.Sky;
                button.ForeColor = Theme.OnPrimaryContainer;
                rounded.HoverBack = Theme.Blend(Theme.Blue, Theme.Sky, .12F);
                rounded.HoverFore = Theme.OnPrimaryContainer;
            }
            else
            {
                button.BackColor = Theme.Surface;
                button.ForeColor = Theme.Ink;
                rounded.HoverBack = Theme.Hover;
                rounded.HoverFore = Theme.Ink;
            }
        }

        private static void StyleActionButton(Button button, int toneKind, int radius)
        {
            // toneKind: 0=surface on Canvas, 1=Ice tonal inside Surface card, 2=Sky tonal primary, 3=Danger filled, 4=Primary filled
            RoundedButton rounded = button as RoundedButton;
            if (rounded != null) { rounded.Border = Color.Empty; rounded.Radius = radius; }
            switch (toneKind)
            {
                case 4: button.BackColor = Theme.Blue; button.ForeColor = Color.White; break;
                case 3: button.BackColor = Theme.Danger; button.ForeColor = Color.White; break;
                case 2: button.BackColor = Theme.Sky; button.ForeColor = Theme.OnPrimaryContainer; break;
                case 1: button.BackColor = Theme.Ice; button.ForeColor = Theme.Ink; break;
                default: button.BackColor = Theme.Surface; button.ForeColor = Theme.Ink; break;
            }
        }

        private void ApplyColors()
        {
            if (IsDisposed) return;
            Surface.BackColor = Theme.Canvas;
            headerStrip.BackColor = Theme.Canvas;
            workspace.BackColor = inspectorPane.BackColor = Theme.Canvas;
            footerBar.BackColor = state.BackColor = Theme.Canvas;
            state.ForeColor = stateError ? Theme.Danger : Theme.Muted;

            filesPane.BackColor = Theme.Canvas;
            filesPane.Fill = Theme.Surface;
            filesHeader.BackColor = listHost.BackColor = files.BackColor = emptyPanel.BackColor = Theme.Surface;
            listTitle.BackColor = fileSummary.BackColor = Theme.Surface;
            listTitle.ForeColor = Theme.Ink;
            fileSummary.ForeColor = Theme.Muted;
            files.ForeColor = Theme.Ink;

            upload.BackColor = Theme.Canvas;
            allowText.BackColor = Theme.Canvas;
            netTitle.BackColor = Theme.Canvas;
            netTitle.ForeColor = Theme.Muted;
            lifetimeTitle.BackColor = Theme.Canvas;
            lifetimeTitle.ForeColor = Theme.Muted;
            ApplyLifetimeColors();
            StyleActionButton(saveLifetime, 0, 8);

            linkBlock.BackColor = Theme.Canvas;
            linkBlock.Fill = Theme.Surface;
            linkActions.BackColor = linkCaption.BackColor = Theme.Surface;
            linkFieldWrap.BackColor = Theme.Surface;
            linkFieldWrap.Fill = Theme.Ice;
            linkBox.BackColor = Theme.Ice;

            StyleToolbarIcon(choose, true);
            StyleToolbarIcon(chooseFolder, false);
            StyleToolbarIcon(removeBtn, false);
            StyleToolbarIcon(clearBtn, false);
            clearBtn.ForeColor = Theme.Muted;

            StyleActionButton(copy, 2, 8);
            StyleActionButton(qr, 1, 8);
            StyleActionButton(refreshIp, 0, 8);
            refreshIp.ForeColor = Theme.Muted;
            StyleActionButton(openTasks, 0, 8);
            StyleActionButton(textTransfer, 0, 8);
            StyleActionButton(pendingButton, 1, 8);
            pendingButton.ForeColor = Theme.Danger;
            StyleActionButton(sharesButton, 2, 8);
            bool active = session != null && session.Active;
            StyleActionButton(start, active ? 3 : 4, 8);

            using (Graphics g = files.CreateGraphics())
            {
                float scale = g.DpiX / 96F;
                files.ItemHeight = (int)Math.Round(56 * scale);
            }
            UpdateStatusChip();
            UpdateLinkCardStyle();
            ApplyQrColors();
            statusChip.Invalidate();
            addressPicker.Invalidate();
            files.Invalidate();
            emptyPanel.Invalidate();
            filesPane.Invalidate();
            headerStrip.Invalidate();
            footerBar.Invalidate();
        }

        private void UpdateStatusChip()
        {
            bool active = session != null && session.Active;
            if (active)
            {
                string label = session.NeverExpires
                    ? I18n.T("开放中 · 不过期")
                    : I18n.T("开放中") + " · "
                        + I18n.Dynamic(GuestTransfer.FormatRemaining(session.RemainingMilliseconds, true));
                statusChip.Set(label, true);
            }
            else statusChip.Set(I18n.T("新建分享"), false);
        }

        private void UpdateLinkCardStyle()
        {
            bool active = session != null && session.Active;
            linkBlock.Fill = Theme.Surface;
            linkCaption.ForeColor = Theme.Muted;
            linkBox.ForeColor = active ? Theme.Ink : Theme.Muted;
            linkBlock.Invalidate();
        }

        internal void ReloadAddresses(bool applyPreferred = false, bool reportUnavailable = false)
        {
            if (session != null) return;
            var verified = GuestNetwork.Current(network);
            string[] items;
            if (network.LoopbackOnly)
            {
                items = verified.Keys.Distinct().ToArray();
            }
            else
            {
                items = network.NetworkLinks()
                    .Select(l => l.Address.ToString())
                    .Distinct()
                    .Where(verified.ContainsKey)
                    .ToArray();
            }
            bool previousLoading = loadingConfig;
            loadingConfig = true;
            try
            {
                if (applyPreferred)
                {
                    addressPicker.SetItems(items);
                    addressPicker.RestoreItem(network.Settings.GuestPreferredAddress);
                }
                else
                {
                    addressPicker.SetItemsWithPreferred(items, network.Settings.GuestPreferredAddress);
                }
            }
            finally { loadingConfig = previousLoading; }
            if (reportUnavailable && items.Length == 0 && !network.LoopbackOnly && network.NetworkLinks().Count > 0)
            {
                SetState("无法确认当前局域网身份，请点击刷新地址或切换网络后重试", true);
            }
            UpdateLinkPreview();
        }

        private void PickFiles()
        {
            if (session != null) return;
            using (var picker = new OpenFileDialog { Multiselect = true, Title = I18n.T("选择临时分享的文件") })
                if (picker.ShowDialog(this) == DialogResult.OK) AddFiles(picker.FileNames);
        }

        private void AddFiles(IEnumerable<string> paths)
        {
            if (session != null) return;
            var existing = new HashSet<string>(files.Items.Cast<ShareEntry>().Select(e => e.FullPath), StringComparer.OrdinalIgnoreCase);
            int skipped = 0;
            files.BeginUpdate();
            foreach (string raw in paths)
            {
                if (string.IsNullOrWhiteSpace(raw)) { skipped++; continue; }
                try
                {
                    var expanded=SendBatch.Expand(new[]{raw},StoreZipStream.MaxEntries);
                    int incomingCount = expanded.Count(item => !existing.Contains(item.Path));
                    if (files.Items.Count + incomingCount > StoreZipStream.MaxEntries)
                    {
                        files.EndUpdate();
                        UpdateActions();
                        SetState(I18n.Tf("单次最多选择 {0} 个文件", StoreZipStream.MaxEntries), true);
                        return;
                    }
                    foreach(var item in expanded) {
                        FileInfo info=new FileInfo(item.Path);
                        if((ReadAttributes(info)&FileAttributes.ReparsePoint)!=0){skipped++;continue;}
                        if(!existing.Add(info.FullName))continue;
                        ShareEntry entry=ShareEntry.FromPath(info.FullName);entry.Relative=item.Relative;
                        if(item.Relative!=null)entry.Folder=item.Relative;
                        files.Items.Add(entry);
                    }
                }
                catch (IOException) { skipped++; }
                catch (UnauthorizedAccessException) { skipped++; }
            }
            files.EndUpdate();
            if (skipped > 0) SetState("已忽略空文件夹、链接及名称不安全或不可读取的条目", false);
            else SetState("", false);
            UpdateActions();
        }

        private void RemoveSelectedFile()
        {
            if (session != null || files.SelectedIndex < 0) return;
            int index = files.SelectedIndex;
            files.Items.RemoveAt(index);
            if (files.Items.Count > 0) files.SelectedIndex = Math.Min(index, files.Items.Count - 1);
            UpdateActions();
        }

        private void ClearFiles()
        {
            if (session != null || files.Items.Count == 0) return;
            files.Items.Clear();
            UpdateActions();
        }

        private void EnableFileDrop(Control target)
        {
            target.AllowDrop = true;
            target.DragEnter += (sender, e) =>
            {
                bool ok = session == null && e.Data != null && e.Data.GetDataPresent(DataFormats.FileDrop);
                e.Effect = ok ? DragDropEffects.Copy : DragDropEffects.None;
            };
            target.DragDrop += (sender, e) =>
            {
                if (session != null || e.Data == null) return;
                string[] dropped = e.Data.GetData(DataFormats.FileDrop) as string[];
                if (dropped != null && dropped.Length > 0) AddFiles(dropped);
            };
        }

        private string Link()
        {
            if (session == null || !session.Active) throw new IOException("请先开启临时传输。");
            string selectedIp = addressPicker.SelectedItem;
            if (string.IsNullOrEmpty(selectedIp)) throw new IOException("没有可用的局域网地址。");
            return session.Url(selectedIp);
        }

        private string StateText()
        {
            int received = session.SavedFiles.Length;
            return received == 0 ? "" : I18n.Tf("已接收 {0} 个文件", received);
        }

        private void SetState(string text, bool error)
        {
            string display = I18n.Dynamic(text ?? "");
            stateError = error;
            state.Text = display;
            state.ForeColor = error ? Theme.Danger : Theme.Muted;
            tips.SetToolTip(state, display);
        }

        private void UpdateLinkPreview()
        {
            if (session != null && session.Active && addressPicker.SelectedItem != null)
            {
                linkBox.Text = session.Url(addressPicker.SelectedItem);
            }
            else
            {
                linkBox.Clear();
            }
            UpdateLinkCardStyle();
            RefreshInlineQr();
        }

        private void CopyLink()
        {
            try
            {
                Clipboard.SetText(Link());
                copy.Text = I18n.T("已复制");
                copyReset.Stop();
                copyReset.Start();
            }
            catch (ExternalException) { SetState("剪贴板正被占用，请直接从上方链接框复制", true); }
            catch (Exception e) { SetState(e.Message, true); }
        }

        private void Toggle()
        {
            if (session != null) { Stop(); return; }
            try
            {
                ReloadAddresses(false, true);
                if (addressPicker.SelectedItem == null)
                {
                    if (!network.LoopbackOnly && network.NetworkLinks().Count > 0)
                        throw new IOException("无法确认当前局域网身份，请刷新地址或切换网络后重试");
                    throw new IOException("没有可用的局域网，请先连接 Wi-Fi、热点或以太网。");
                }
                SaveLifetime();
                var selected = files.Items.Cast<ShareEntry>().Select(entry =>
                    new SendBatch.Item { Path = entry.FullPath, Relative = entry.Relative });
                session = main.GuestShares.Create(selected, addressPicker.SelectedItem).Server;
                showingShareFiles = false;
                SetState(StateText(), false);
                UpdateActions();
            }
            catch (Exception e) { SetState(e.Message, true); }
        }

        private void UpdateActions()
        {
            bool active = session != null && session.Active;
            int count = files.Items.Count;
            long totalSize = files.Items.Cast<ShareEntry>().Sum(e => e.Size);
            string countLabel = count == 1 ? I18n.T("1 个文件") : I18n.Tf("{0} 个文件", count);
            fileSummary.Text = count == 0 ? "" : countLabel + " · " + Theme.SizeText(totalSize);
            emptyPanel.Visible = count == 0;
            files.Visible = count > 0;

            UpdateStatusChip();
            statusChip.Location = new Point(statusChip.Left, (headerStrip.Height - statusChip.Height) / 2);
            listTitle.Text = I18n.T(active ? "已分享文件" : "待分享文件");
            LayoutShareButton(CurrentDpiScale());

            start.Text = I18n.T(active ? "结束临时传输" : "开启临时传输");
            StyleActionButton(start, active ? 3 : 4, 8);
            start.Invalidate();

            bool layoutChanged = linkBlock.Visible != active || textTransfer.Visible != (active && session.AllowText);
            linkBlock.Visible = active;
            choose.Visible = chooseFolder.Visible = removeBtn.Visible = clearBtn.Visible = !active;
            netTitle.Visible = addressPicker.Visible = refreshIp.Visible = !active;
            lifetimeTitle.Visible = lifetimeField.Visible = saveLifetime.Visible = !active;
            upload.Visible = allowText.Visible = !active;
            emptyPanel.Cursor = active ? Cursors.Default : Cursors.Hand;
            string emptyCaption = EmptyFilesCaption();
            if (layoutChanged || emptyCaption != lastEmptyCaption)
            {
                lastEmptyCaption = emptyCaption;
                emptyPanel.AccessibleName = emptyCaption;
                emptyPanel.Invalidate();
            }
            removeBtn.Enabled = !active && files.SelectedIndex >= 0;
            clearBtn.Enabled = !active && count > 0;
            upload.Enabled = allowText.Enabled = !active;
            textTransfer.Visible = active && session.AllowText;
            textTransfer.Enabled = active && session.AllowText;
            lifetimeField.Enabled = saveLifetime.Enabled = !active;
            if (lifetimeUnitButton != null) lifetimeUnitButton.Enabled = !active;
            ApplyLifetimeColors();
            refreshIp.Enabled = !active;
            addressPicker.Enabled = !active;
            copy.Enabled = qr.Enabled = active;
            bool tasksWasVisible = openTasks.Visible;
            openTasks.Visible = hasReceivedFiles || (session != null && session.SavedFiles.Length > 0);
            if (layoutChanged || tasksWasVisible != openTasks.Visible) Relayout();
            UpdateLinkPreview();
        }


        protected override void Dispose(bool disposing)
        {
            if (disposing && !IsDisposed)
            {
                windowSaveTimer.Stop();
                if (placementPending && !main.IsDisposed && !main.Disposing) SaveWindowPlacement();
                windowSaveTimer.Dispose();
                Theme.Changed -= ApplyColors;
                main.GuestShares.Changed -= SharesChanged;
                timer.Stop(); timer.Dispose();
                copyReset.Stop(); copyReset.Dispose();
                tips.Dispose();
                if (lifetimeUnitMenu != null) lifetimeUnitMenu.Dispose();
                ClearInlineQrBitmap();
                CloseQrDialog();
                monoFont.Dispose();
                if(textWindow!=null){textWindow.ClearAndClose();textWindow=null;}
            }
            base.Dispose(disposing);
        }
    }
}
