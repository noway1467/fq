using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class MainForm : ModernWindow
    {
        internal bool PlainToolsForTests;
        private readonly LanService network;
        private readonly LocalStore store;
        private readonly Diagnostics diagnostics;
        private readonly Dictionary<string, ChatForm> chats = new Dictionary<string, ChatForm>();
        private readonly Dictionary<string, int> unread = new Dictionary<string, int>();
        private readonly Dictionary<string, string> previews = new Dictionary<string, string>();
        private readonly Dictionary<string, string> draftPreviews =
            new Dictionary<string, string>(StringComparer.Ordinal);
        private readonly Dictionary<string, DateTime> times = new Dictionary<string, DateTime>();
        private readonly List<string> recent = new List<string>();
        private readonly ConversationList contacts = new ConversationList();
        private readonly TableLayoutPanel layout;
        private readonly SidebarDivider sidebarDivider = new SidebarDivider { Dock = DockStyle.Fill, Margin = Padding.Empty };
        private const int MinimumWindowWidth = 720;
        private const int MinimumWindowHeight = 520;
        private readonly TextBox search;
        private readonly SearchBox searchBox;
        private readonly Button menuButton;
        private readonly Button addButton;
        private readonly Button settingsButton;
        private readonly Button homeTransfersButton;
        private readonly Button homeGuestButton;
        private readonly Label status = Theme.Label(I18n.T("连接中"), Theme.Small, Theme.Muted);
        private readonly RoundedButton refresh;
        private readonly ChatHost chatHost = new ChatHost { Dock = DockStyle.Fill, BackColor = Theme.Wallpaper };
        private readonly Panel homeHeader = new BufferedPanel
        {
            Dock = DockStyle.Top,
            Height = 74,
            Padding = new Padding(16, 8, 12, 8),
            BackColor = Theme.Surface
        };
        private readonly ToolTip homeTips = new ToolTip();
        private readonly NotifyIcon tray;
        private Keys registeredMainHotkey;
        private string mainHotkeyFailure;
        private int mainHotkeyId = 942;
        private readonly TabStrip tabs = new TabStrip
        {
            Dock = DockStyle.Fill,
            Padding = new Padding(14, 0, 8, 0),
            Margin = Padding.Empty
        };
        private ContextMenuStrip mainMenu;
        private ContextMenuStrip conversationMenu;
        private ProfileMenuItem profileItem;
        private ToolsWindow toolsWindow;
        private TransferWindow transferWindow;
        private GuestWindow guestWindow;
        internal readonly GuestShares GuestShares;
        private long guestPacket = DateTime.UtcNow.Ticks;
        private readonly List<ToolsGateway> gateways = new List<ToolsGateway>();
        private bool toolsRestored;
        private readonly List<RoundedButton> filters = new List<RoundedButton>();
        private bool exiting;
        private bool started;
        internal readonly ReceiveCoordinator Receives;
        private bool windowLoaded;
        private readonly WindowsStartup startup;
        private string startupFailure;
        private bool startInTray;
        private int peersRefreshQueued;
        private readonly System.Windows.Forms.Timer windowSaveTimer = new System.Windows.Forms.Timer { Interval = 500 };
        private readonly System.Windows.Forms.Timer shareTimer = new System.Windows.Forms.Timer { Interval = 1000 };
        private readonly ClipboardSync clipboardSync;
        private int filter;
        private string fingerprint;
        private Peer latestSender;
        public ChatForm ActiveChat { get; private set; }
        private GlobalHistorySearch globalSearch;
        internal void SetClipboardSync(Peer peer, bool enabled)
        {
            clipboardSync.SetEnabled(peer, enabled);
        }

        public MainForm(LanService network, LocalStore store, WindowsStartup startup = null, bool startInTray = false)
        {
            I18n.Configure(network.Settings.Language);
            this.startup = startup;
            this.startInTray = startInTray;
            Receives = new ReceiveCoordinator(
                () => network.Settings.ConcurrentReceiveLimit,
                () => network.Settings.AutoReceiveFiles,
                () => network.Settings.AutoRetryTransfers);
            Receives.Changed = ScheduleReceives;
            diagnostics = new Diagnostics(store.Root, () => network.Settings.DiagnosticsEnabled);
            network.BeginRefreshTiming = diagnostics.BeginRefresh;
            this.network = network;
            this.store = store;
            GuestShares = new GuestShares(this, network, store.Root);
            store.ReceivedFileRecovered += OnReceivedFileRecovered;
            Disposed += delegate { store.ReceivedFileRecovered -= OnReceivedFileRecovered; };
            InitializeUpdates();
            Text = I18n.T("飞Q");
            ClientSize = new Size(1120, 760);
            MinimumSize = new Size(MinimumWindowWidth, MinimumWindowHeight);
            clipboardSync = new ClipboardSync(network, store, FileReceiveStatus);
            network.ReceiveClipboard = (peer, text, authorized) =>
                ClipboardDelivery.Receive(this, peer, text, authorized, FileReceiveStatus, clipboardSync.Received);
            network.ReceiveClipboardImage = (peer, png, authorized) =>
                ClipboardDelivery.ReceiveImage(
                    this, peer, png, authorized, FileReceiveStatus, clipboardSync.ReceivedImage);
            store.IncomingCancellations();
            Activated += delegate
            {
                if (ActiveChat != null && ActiveChat.Visible) ActiveChat.RefreshLocalFilesAsync();
            };
            var restored = new HashSet<string>(network.Peers.Select(p => p.Id));
            foreach (SavedConversation item in SavedConversation.Normalize(network.Settings.Conversations)
                .OrderByDescending(c => c.MessageUtcTicks))
            {
                if (!restored.Contains(item.Id)) continue;
                if (item.MessageUtcTicks > 0)
                {
                    times[item.Id] = new DateTime(item.MessageUtcTicks, DateTimeKind.Utc).ToLocalTime();
                    recent.Add(item.Id);
                }
                if (!String.IsNullOrEmpty(item.Preview)) previews[item.Id] = item.Preview;
                if (item.Unread > 0) unread[item.Id] = item.Unread;
            }
            windowSaveTimer.Tick += delegate
            {
                windowSaveTimer.Stop();
                SaveWindowPlacement();
            };
            LocationChanged += TrackWindowPlacement;
            SizeChanged += TrackWindowPlacement;
            layout = new BufferedLayoutTable
            {
                Dock = DockStyle.Fill,
                ColumnCount = 3,
                RowCount = 1,
                Margin = Padding.Empty,
                BackColor = Theme.Surface
            };
            layout.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, AppSettings.DefaultSidebarWidth));
            layout.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 8));
            layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            layout.SuspendLayout();
            Surface.Controls.Add(layout);

            var sidebar = new BufferedLayoutTable
            {
                Dock = DockStyle.Fill,
                RowCount = 4,
                ColumnCount = 1,
                BackColor = Theme.Surface,
                Margin = Padding.Empty
            };
            sidebar.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            sidebar.RowStyles.Add(new RowStyle(SizeType.Absolute, 64));
            sidebar.RowStyles.Add(new RowStyle(SizeType.Absolute, 50));
            sidebar.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            sidebar.RowStyles.Add(new RowStyle(SizeType.Absolute, 50));
            sidebar.SuspendLayout();
            layout.Controls.Add(sidebar, 0, 0);
            layout.Controls.Add(sidebarDivider, 1, 0);
            chatHost.Margin = Padding.Empty;
            layout.Controls.Add(chatHost, 2, 0);
            sidebarDivider.WidthRequested += SetSidebarWidth;
            sidebarDivider.ResetRequested += delegate
            {
                SetSidebarWidth((int)Math.Round(AppSettings.DefaultSidebarWidth * WindowScale));
            };
            layout.SizeChanged += delegate { ApplySidebarWidth(); };

            var top = new BufferedLayoutTable
            {
                Dock = DockStyle.Fill,
                ColumnCount = 3,
                RowCount = 1,
                Padding = new Padding(8, 10, 10, 8),
                Margin = Padding.Empty,
                BackColor = Theme.Surface
            };
            top.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 44));
            top.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            top.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 42));
            top.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            top.SuspendLayout();
            Button menu = Theme.IconButton("menu", I18n.T("菜单"), ShowMenu, false);
            menuButton = menu;
            menu.Dock = DockStyle.Fill;
            menu.Margin = Padding.Empty;
            top.Controls.Add(menu, 0, 0);
            var query = new SearchBox { Dock = DockStyle.Fill, Margin = new Padding(4, 2, 6, 2) };
            searchBox = query;
            search = query.Input;
            search.AccessibleName = I18n.T("查找联系人");
            search.MaxLength = 100;
            query.Placeholder = I18n.T("搜索联系人或消息");
            search.TextChanged += delegate { RefreshPeers(); };
            top.Controls.Add(query, 1, 0);
            int lastSidebarWidth = -1;
            sidebar.SizeChanged += delegate
            {
                if (WindowState == FormWindowState.Minimized || sidebar.Width <= 0 || sidebar.Width == lastSidebarWidth)
                {
                    return;
                }
                lastSidebarWidth = sidebar.Width;
                float scale = WindowScale;
                bool compact = sidebar.Width < 280 * scale;
                Func<int, int> pixel = value => (int)Math.Round(value * scale);
                top.Padding = new Padding(
                    pixel(compact ? 4 : 8), pixel(10), pixel(compact ? 4 : 10), pixel(8));
                top.ColumnStyles[0].Width = pixel(compact ? 36 : 44);
                top.ColumnStyles[2].Width = pixel(compact ? 36 : 42);
                query.Placeholder = I18n.T(compact ? "搜索" : "搜索联系人或消息");
                query.Invalidate();
                tabs.Padding = new Padding(pixel(compact ? 4 : 14), 0, pixel(compact ? 4 : 8), 0);
            };
            Button add = Theme.IconButton("plus", I18n.T("添加联系人"), delegate { AddPeer(); }, false);
            addButton = add;
            add.Dock = DockStyle.Fill;
            add.Margin = Padding.Empty;
            top.Controls.Add(add, 2, 0);
            sidebar.Controls.Add(top, 0, 0);

            string[] names = { "全部", "未读", "在线" };
            for (int i = 0; i < names.Length; i++)
            {
                int value = i;
                var button = (RoundedButton)Theme.Button(I18n.T(names[i]), delegate
                {
                    filter = value;
                    RefreshFilters();
                    RefreshPeers();
                }, false);
                button.Tag = names[i];
                button.Size = new Size(88, 44);
                button.Margin = Padding.Empty;
                filters.Add(button);
                tabs.Add(button);
            }
            sidebar.Controls.Add(tabs, 0, 1);
            contacts.Dock = DockStyle.Fill;
            contacts.Margin = Padding.Empty;
            contacts.PeerActivated += OpenChat;
            contacts.PeerMenuRequested += ShowConversationMenu;
            var contactArea = new BufferedPanel { Dock = DockStyle.Fill, Margin = Padding.Empty };
            globalSearch = new GlobalHistorySearch(store, this);
            contactArea.Controls.Add(contacts);
            contactArea.Controls.Add(globalSearch);
            sidebar.Controls.Add(contactArea, 0, 2);

            var footer = new BufferedPanel
            {
                Dock = DockStyle.Fill,
                Padding = new Padding(14, 1, 10, 0),
                Margin = Padding.Empty,
                BackColor = Theme.Surface
            };
            footer.Paint += delegate(object sender, PaintEventArgs e)
            {
                using (var line = new Pen(Theme.Line)) e.Graphics.DrawLine(line, 0, 0, footer.Width, 0);
            };
            status.Dock = DockStyle.Fill;
            status.AutoEllipsis = true;
            status.Padding = Padding.Empty;
            footer.Controls.Add(status);
            var connectionDot = new Panel { Dock = DockStyle.Left, Width = 16, AccessibleName = I18n.T("连接状态指示") };
            connectionDot.Paint += delegate(object sender, PaintEventArgs e)
            {
                float scale = e.Graphics.DpiX / 96F;
                float diameter = 6 * scale;
                e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                using (var dot = new SolidBrush(started ? Theme.Online : Theme.Muted))
                {
                    e.Graphics.FillEllipse(dot, 0, (connectionDot.Height - diameter) / 2, diameter, diameter);
                }
            };
            footer.Controls.Add(connectionDot);
            status.TextChanged += delegate
            {
                connectionDot.Invalidate();
                homeTips.SetToolTip(status, status.Text);
            };
            homeTips.SetToolTip(status, status.Text);
            refresh = (RoundedButton)Theme.IconButton("refresh", I18n.T("刷新"), delegate { RefreshNetwork(); }, false);
            refresh.PlainHover = true;
            refresh.Dock = DockStyle.Right;
            refresh.Size = new Size(40, 40);
            refresh.Margin = Padding.Empty;
            footer.Controls.Add(refresh);
            var settings = (RoundedButton)Theme.IconButton("settings", I18n.T("设置"), delegate { OpenSettings(); }, false);
            settingsButton = settings;
            settings.PlainHover = true;
            settings.Dock = DockStyle.Right;
            settings.Size = new Size(40, 40);
            settings.Margin = new Padding(0, 0, 4, 0);
            footer.Controls.Add(settings);
            sidebar.Controls.Add(footer, 0, 3);

            chatHost.Hint = I18n.T("选择联系人开始聊天");
            Button homeTransfers = Theme.IconButton("transfer", I18n.T("传输任务"), delegate { OpenTransfers(); }, false);
            Button homeGuest = Theme.IconButton("link", I18n.T("临时浏览器传输"), delegate { OpenGuest(); }, false);
            homeTransfersButton = homeTransfers;
            homeGuestButton = homeGuest;
            foreach (Button button in new[] { homeGuest, homeTransfers })
            {
                button.Dock = DockStyle.Right;
                button.Width = 44;
                button.Margin = Padding.Empty;
                homeHeader.Controls.Add(button);
                homeTips.SetToolTip(button, button.AccessibleName);
            }
            chatHost.Controls.Add(homeHeader);
            layout.ResumeLayout(true);
            sidebar.ResumeLayout(true);
            top.ResumeLayout(true);

            tray = new NotifyIcon { Icon = Theme.TrayIcon, Text = I18n.T("飞Q"), Visible = true };
            ContextMenuStrip trayMenu = Theme.Menu(120);
            trayMenu.Items.Add(I18n.T("打开"), null, delegate { Restore(); });
            trayMenu.Items.Add(I18n.T("设置"), null, delegate { OpenSettings(); });
            trayMenu.Items.Add(I18n.T("退出"), null, delegate { Ui(ExitApplication); });
            tray.ContextMenuStrip = trayMenu;
            // NotifyIcon 在 Opening 之前按菜单当前尺寸计算弹出位置，先排好版，首次右键也从鼠标处向上展开。
            Theme.StyleMenu(trayMenu, 120);
            tray.DoubleClick += delegate { Restore(); };
            tray.BalloonTipClicked += delegate
            {
                Restore();
                if (latestSender != null) OpenChat(latestSender);
            };
            network.PeersChanged += OnPeersChanged;
            network.MessageReceived += OnMessage;
            network.OfferCanceled += OnOfferCanceled;
            network.OfferFileCanceled += OnOfferFileCanceled;
            network.DeliveryChanged += OnDelivery;
            network.CommitOutgoing = store.Append;
            network.OutgoingHistory = store.OutgoingOfferHistory;
            network.CommitReceivedFile = (sender, packet, file, path) =>
                store.CommitReceivedFile(sender.Id, packet, file.Id, path);
            network.Error += OnError;
            network.TransferChanged += OnTransfer;
            autoRetryTimer.Tick += delegate
            {
                autoRetryTimer.Stop();
                TriggerAutoRetry();
            };
            network.ConnectionInterrupted += OnConnectionInterrupted;
            RefreshFilters();
            ApplyWallpaper();
            shareTimer.Tick += delegate
            {
                if (!started) return;
                Peer[] choices = OnlineVisiblePeers();
                if (choices.Length == 0) return;
                try
                {
                    string[] files = WindowsShare.Take(store.Root);
                    if (files == null) return;
                    Show();
                    WindowState = FormWindowState.Normal;
                    Activate();
                    using (var dialog = new ForwardDialog(choices, files.Length))
                    {
                        if (dialog.ShowDialog(this) == DialogResult.OK)
                        {
                            OpenChat(dialog.Target);
                            ActiveChat.QueueSharedFiles(files);
                        }
                    }
                }
                catch (Exception e)
                {
                    OnError("系统分享未完成：" + e.Message);
                }
            };
            shareTimer.Start();
            InitializeRejections();
            Theme.Changed += ApplyWallpaper;
            Microsoft.Win32.SystemEvents.UserPreferenceChanged += SystemThemeChanged;
            // ModernWindow 可能在基类构造时创建句柄，此时 network 尚未赋值。
            if (IsHandleCreated)
            {
                mainHotkeyFailure = SetMainWindowHotkey((Keys)network.Settings.MainWindowHotkey);
                if (mainHotkeyFailure != null) status.Text = I18n.Dynamic(mainHotkeyFailure);
            }
            if (startup != null && network.Settings.StartWithWindows)
            {
                // 交付 EXE 带版本号；用户原来开启过自启动时，首次运行新版就迁移快捷方式，不能等再次保存设置。
                try
                {
                    startup.SetEnabled(true);
                }
                catch (Exception error)
                {
                    startupFailure = I18n.Dynamic("开机自启动更新失败：" + error.Message);
                    status.Text = startupFailure;
                }
            }
        }

        internal void ApplyLanguage()
        {
            Text = I18n.T("飞Q");
            tray.Text = I18n.T("飞Q");
            menuButton.AccessibleName = I18n.T("菜单");
            addButton.AccessibleName = I18n.T("添加联系人");
            refresh.AccessibleName = I18n.T("刷新");
            settingsButton.AccessibleName = I18n.T("设置");
            homeTransfersButton.AccessibleName = I18n.T("传输任务");
            homeGuestButton.AccessibleName = I18n.T("临时浏览器传输");
            homeTips.SetToolTip(homeTransfersButton, homeTransfersButton.AccessibleName);
            homeTips.SetToolTip(homeGuestButton, homeGuestButton.AccessibleName);
            search.AccessibleName = I18n.T("查找联系人");
            contacts.AccessibleName = I18n.T("会话列表");
            bool compact = searchBox.Parent != null && searchBox.Parent.Width < 280 * WindowScale;
            searchBox.Placeholder = I18n.T(compact ? "搜索" : "搜索联系人或消息");
            searchBox.Invalidate();
            foreach (RoundedButton item in filters)
            {
                string key = item.Tag as string;
                if (key != null) item.Text = I18n.T(key);
                item.Invalidate();
            }
            tabs.Relayout();
            chatHost.Hint = I18n.T("选择联系人开始聊天");
            chatHost.Invalidate();
            if (tray.ContextMenuStrip != null && tray.ContextMenuStrip.Items.Count >= 3)
            {
                tray.ContextMenuStrip.Items[0].Text = I18n.T("打开");
                tray.ContextMenuStrip.Items[1].Text = I18n.T("设置");
                tray.ContextMenuStrip.Items[2].Text = I18n.T("退出");
                Theme.StyleMenu(tray.ContextMenuStrip, 120);
            }
            if (mainMenu != null)
            {
                mainMenu.Dispose();
                mainMenu = null;
                profileItem = null;
            }
            fingerprint = null;
            RefreshPeers();
            foreach (ChatForm chat in chats.Values) if (!chat.IsDisposed) chat.ApplyLanguage();
            if (transferWindow != null && !transferWindow.IsDisposed)
            {
                transferWindow.ApplyLanguage();
                RefreshResumeSummary();
            }
            if (guestWindow != null && !guestWindow.IsDisposed) guestWindow.ApplyLanguage();
        }

        private async void LocateHistoryRecord(Peer peer, string expectedId, ChatRecord target)
        {
            if (target == null || exiting || IsDisposed || Disposing || peer.Hidden || peer.Id != expectedId) return;
            try
            {
                Restore();
                OpenChat(peer);
                ChatForm chat = ActiveChat;
                if (chat == null || chat.IsDisposed || chat.Disposing) return;
                await chat.LocateMessageAsync(target);
            }
            catch (Exception error)
            {
                if (!IsDisposed && !Disposing && !exiting)
                {
                    status.Text = I18n.Dynamic("无法定位：" + error.GetBaseException().Message);
                }
            }
        }

    }
}
