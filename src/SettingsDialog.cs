using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public enum SettingsPage { General, Appearance, Files, Diagnostics }

    public sealed partial class SettingsDialog : ModernWindow
    {
        private readonly Font titleFont = new Font(Theme.Body.FontFamily, 15F, FontStyle.Bold);
        private readonly string[] tabNames = { "通用", "外观", "文件", "诊断" };
        private readonly string[] tabSubtitles =
        {
            "个人资料、网络端口与窗口行为",
            "明暗主题、配色预设与聊天背景",
            "自动接收、发送额度与本地存储",
            "故障日志记录与本机运行信息"
        };
        private readonly string[] tabIcons = { "person", "palette", "folder", "pulse" };
        private readonly FlowLayoutPanel[] pages = new FlowLayoutPanel[4];
        private readonly SettingsTabButton[] tabs = new SettingsTabButton[4];
        private readonly List<RoundedInput> outlinedInputs = new List<RoundedInput>();
        private readonly List<RoundedButton> actionButtons = new List<RoundedButton>();
        private int selectedTab;
        private TextBox mainHotkeyInput;
        private Keys mainHotkey;

        private void DisplayMainHotkey()
        {
            mainHotkeyInput.Text = mainHotkey == Keys.None
                ? "未设置"
                : new KeysConverter().ConvertToString(mainHotkey);
        }

        private void RecordMainHotkey(Keys keys)
        {
            Keys key = keys & Keys.KeyCode;
            if (key == Keys.ControlKey || key == Keys.ShiftKey || key == Keys.Menu) return;
            mainHotkey = keys == Keys.Back || keys == Keys.Delete ? Keys.None : keys;
            DisplayMainHotkey();
        }

        private void SelectTab(int index)
        {
            selectedTab = index;
            body.SuspendLayout();
            body.AutoScrollPosition = Point.Empty;
            for (int i = 0; i < pages.Length; i++)
            {
                pages[i].Visible = i == index;
                tabs[i].Active = i == index;
                tabs[i].AccessibleDescription = i == index ? "当前标签" : "切换标签";
                tabs[i].Invalidate();
            }
            if (pageTitle != null) pageTitle.Text = tabNames[index];
            if (pageSubtitle != null) pageSubtitle.Text = tabSubtitles[index];
            body.ResumeLayout(true);
        }

        protected override bool ProcessCmdKey(ref Message msg, Keys keyData)
        {
            if (mainHotkeyInput != null && mainHotkeyInput.Focused &&
                keyData != Keys.Tab && keyData != (Keys.Shift | Keys.Tab) && keyData != Keys.Escape)
            {
                RecordMainHotkey(keyData);
                return true;
            }
            if (keyData == (Keys.Control | Keys.Tab) ||
                keyData == (Keys.Control | Keys.Shift | Keys.Tab))
            {
                int next = (selectedTab + ((keyData & Keys.Shift) != 0 ? 3 : 1)) % 4;
                SelectTab(next);
                tabs[next].Focus();
                return true;
            }
            return base.ProcessCmdKey(ref msg, keyData);
        }


        private readonly OverlayScrollPanel body = new OverlayScrollPanel
        {
            Dock = DockStyle.Fill,
            AutoScroll = true,
            BackColor = Theme.Canvas,
            Padding = new Padding(0, 0, 0, 8)
        };
        private Label pageTitle;
        private Label pageSubtitle;
        private Panel previewPanel;
        private string backgroundMode;
        private string backgroundPath;
        private int backgroundVersion;
        private Button image;
        private Button save;
        private Action refreshPattern;
        private Action refreshPresets;
        private Action applyDynamicRoles;
        private Action onThemeChanged;
        public AppSettings Value { get; private set; }

        public SettingsDialog(
            AppSettings current,
            string dataPath,
            int port,
            bool startupAvailable = false,
            bool startupEnabled = false,
            SettingsPage initialPage = SettingsPage.General,
            Func<IWin32Window, Task> cleanReceived = null,
            Func<Keys, string> applyHotkey = null,
            Func<Task<HistoryCompactionResult>> compactHistory = null,
            Action<IWin32Window> manageHistory = null)
        {
            Text = "设置";
            ClientSize = new Size(740, 720);
            ResizeWindow = false;
            UseUnifiedChrome(Theme.Canvas);
            MinimumSize = new Size(560, 500);
            StartPosition = FormStartPosition.CenterParent;
            // 全窗统一使用柔和画布底色：顶栏、侧栏、页标题与操作栏连成一体，设置项承托在卡片上，形成“画布 → 卡片 → 控件”三层。
            var footer = new Panel
            {
                Dock = DockStyle.Bottom,
                Height = 72,
                Padding = new Padding(24, 12, 24, 16),
                BackColor = Theme.Canvas,
                AccessibleName = "设置操作栏"
            };
            var nav = new Panel { Dock = DockStyle.Left, Width = 192, BackColor = Theme.Canvas };
            nav.Paint += delegate(object sender, PaintEventArgs e)
            {
                using (var pen = new Pen(Color.FromArgb(Theme.Dark ? 24 : 18, Theme.Ink)))
                {
                    e.Graphics.DrawLine(pen, nav.Width - 1, 0, nav.Width - 1, nav.Height);
                }
            };
            pageTitle = Theme.Label("通用", titleFont, Theme.Ink);
            pageSubtitle = Theme.Label(tabSubtitles[0], Theme.Small, Theme.Muted);
            var header = new Panel
            {
                Dock = DockStyle.Top,
                Height = 74,
                BackColor = Theme.Canvas,
                Padding = new Padding(22, 10, 22, 6)
            };
            pageTitle.Dock = DockStyle.Top;
            pageTitle.Height = 32;
            pageSubtitle.Dock = DockStyle.Top;
            pageSubtitle.Height = 20;
            header.Controls.Add(pageSubtitle);
            header.Controls.Add(pageTitle);
            Surface.Controls.Add(body);
            Surface.Controls.Add(header);
            Surface.Controls.Add(footer);
            Surface.Controls.Add(nav);

            string avatarValue = Protocol.NormalizeAvatar(current.Avatar) ?? "default";
            string avatarIdentity = "device:" + current.DeviceId;
            var avatarPreview = new PictureBox
            {
                Dock = DockStyle.Fill,
                Margin = Padding.Empty,
                SizeMode = PictureBoxSizeMode.Zoom,
                Image = Theme.ContactAvatar(64, avatarIdentity, false, avatarValue),
                AccessibleName = "个人头像",
                BackColor = Theme.Surface
            };
            avatarPreview.Disposed += delegate
            {
                if (avatarPreview.Image != null) avatarPreview.Image.Dispose();
            };
            var avatarRow = new TableLayoutPanel
            {
                Top = -1,
                Height = 76,
                ColumnCount = 2,
                RowCount = 1,
                AccessibleName = "个人头像设置",
                BackColor = Theme.Surface
            };
            avatarRow.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            avatarRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 76));
            avatarRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            avatarRow.Controls.Add(avatarPreview, 0, 0);
            Button avatarButton = Theme.Button("更换头像…", delegate
            {
                using (var picker = new AvatarPickerDialog(avatarValue, avatarIdentity))
                {
                    if (picker.ShowDialog(this) == DialogResult.OK)
                    {
                        avatarValue = picker.SelectedValue;
                        Image old = avatarPreview.Image;
                        avatarPreview.Image = Theme.ContactAvatar(64, avatarIdentity, false, avatarValue);
                        old.Dispose();
                    }
                }
            }, false);
            avatarButton.Width = 118;
            avatarButton.Anchor = AnchorStyles.Left;
            avatarButton.Margin = new Padding(12, 0, 0, 0);
            StyleAction(avatarButton);
            avatarRow.Controls.Add(avatarButton, 1, 0);
            body.Controls.Add(avatarRow);

            TextBox name = Input("昵称", current.Nickname, 8, 32);
            TextBox group = Input("部门", current.Group, 80, 32);
            TextBox connectionPort = Input("端口", current.Port.ToString(CultureInfo.InvariantCulture), 152, 5);
            Label portHint = Theme.Label(
                "当前监听 " + port + "，修改后重启飞Q生效，范围 1024–65535。", Theme.Small, Theme.Muted);
            portHint.Top = 220;
            portHint.Height = 50;
            body.Controls.Add(portHint);

            var close = new ToggleSwitch
            {
                Text = "关闭时收起到托盘",
                Checked = current.CloseToTray,
                BackColor = Theme.Surface
            };
            close.SetBounds(26, 232, 458, 42);
            body.Controls.Add(close);
            var notifications = new ToggleSwitch
            {
                Text = "新消息气泡通知",
                Checked = current.Notifications,
                BackColor = Theme.Surface
            };
            notifications.SetBounds(26, 274, 458, 42);
            body.Controls.Add(notifications);
            var startup = new ToggleSwitch
            {
                Text = "开机自启动",
                AccessibleName = "开机自启动",
                Checked = startupAvailable ? startupEnabled : current.StartWithWindows,
                Enabled = startupAvailable,
                BackColor = Theme.Surface
            };
            startup.SetBounds(26, 275, 458, 42);
            body.Controls.Add(startup);

            mainHotkey = MainForm.ValidMainWindowHotkey((Keys)current.MainWindowHotkey)
                ? (Keys)current.MainWindowHotkey
                : Keys.None;
            mainHotkeyInput = Input("打开主窗口快捷键", "", 276, 64);
            mainHotkeyInput.ReadOnly = true;
            mainHotkeyInput.ShortcutsEnabled = false;
            mainHotkeyInput.KeyDown += delegate(object sender, KeyEventArgs e)
            {
                RecordMainHotkey(e.KeyData);
                e.SuppressKeyPress = true;
            };
            DisplayMainHotkey();
            Control hotkeyFrame = mainHotkeyInput.Parent;
            body.Controls.Remove(hotkeyFrame);
            var hotkeyRow = new TableLayoutPanel
            {
                Top = 277,
                Height = 46,
                ColumnCount = 2,
                RowCount = 1,
                BackColor = Theme.Surface
            };
            hotkeyRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            hotkeyRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 72));
            hotkeyFrame.Dock = DockStyle.Fill;
            hotkeyFrame.Margin = new Padding(0, 0, 6, 0);
            Button clearHotkey = Theme.Button("清除", delegate
            {
                mainHotkey = Keys.None;
                DisplayMainHotkey();
            }, false);
            // 输入框四周留有聚焦光晕，按钮上下各让出同样宽度，与输入框外框等高对齐。
            clearHotkey.AccessibleName = "清除主窗口快捷键";
            clearHotkey.Dock = DockStyle.Fill;
            clearHotkey.Margin = new Padding(0, 3, 0, 3);
            StyleAction(clearHotkey);
            hotkeyRow.Controls.Add(hotkeyFrame, 0, 0);
            hotkeyRow.Controls.Add(clearHotkey, 1, 0);
            body.Controls.Add(hotkeyRow);
            mainHotkeyInput.Enter += delegate { body.ScrollControlIntoView(hotkeyRow); };

            var auto = new ToggleSwitch
            {
                Text = "自动接收文件",
                AccessibleName = "自动接收文件",
                Checked = current.AutoReceiveFiles,
                BackColor = Theme.Surface
            };
            auto.SetBounds(26, 316, 458, 42);
            body.Controls.Add(auto);
            var autoRetry = new ToggleSwitch
            {
                Text = "断网/重启自动重试收发",
                AccessibleName = "自动重试收发",
                Checked = current.AutoRetryTransfers,
                BackColor = Theme.Surface,
                Top = 358
            };
            body.Controls.Add(autoRetry);
            var autoDrop = new ToggleSwitch
            {
                Text = "拖入文件自动发送",
                AccessibleName = "拖入文件自动发送",
                Description = "仅发本次拖入文件，不夹带草稿或已排队附件",
                Checked = current.AutoSendDroppedFiles,
                BackColor = Theme.Surface
            };
            autoDrop.SetBounds(26, 520, 458, 52);
            body.Controls.Add(autoDrop);
            TextBox batchLimit = Input("单批文件上限（100–50000）", current.BatchFileLimit.ToString(), 521, 5);
            TextBox pendingLimit = Input("待处理文件上限（100–50000）", current.PendingFileLimit.ToString(), 580, 5);
            TextBox concurrentLimit = Input("同时接收文件数（1–6）", current.ConcurrentReceiveLimit.ToString(), 620, 1);
            TextBox folder = Input("文件保存文件夹", current.ReceiveFolder ?? AppSettings.DefaultReceiveFolder, 404, 240);
            folder.Parent.Width = 350;
            Button browse = Theme.Button("选择文件夹", delegate
            {
                using (var dialog = new FolderBrowserDialog
                {
                    Description = "选择飞Q接收文件的保存文件夹",
                    SelectedPath = folder.Text,
                    ShowNewFolderButton = true
                })
                {
                    if (dialog.ShowDialog(this) == DialogResult.OK) folder.Text = dialog.SelectedPath;
                }
            }, false);
            browse.SetBounds(386, 434, 96, 40);
            StyleAction(browse);
            body.Controls.Add(browse);
            Button reset = Theme.Button(
                "恢复默认目录", delegate { folder.Text = AppSettings.DefaultReceiveFolder; }, false);
            reset.SetBounds(26, 486, 146, 36);
            StyleAction(reset);
            body.Controls.Add(reset);

            Button clearReceived = Theme.Button("清理已接收文件", null, false);
            clearReceived.AccessibleName = "清理已接收文件";
            clearReceived.Enabled = cleanReceived != null;
            clearReceived.SetBounds(26, 740, 180, 40);
            StyleAction(clearReceived);
            body.Controls.Add(clearReceived);
            clearReceived.Click += async delegate
            {
                clearReceived.Enabled = false;
                try { await cleanReceived(this); }
                finally { if (!IsDisposed) clearReceived.Enabled = true; }
            };
            Label cleanHint = Theme.Label(
                "仅清理飞Q登记的接收文件（含以前目录）；保留其他文件。", Theme.Small, Theme.Muted);
            cleanHint.Top = 741;
            cleanHint.Height = 54;
            cleanHint.AutoSize = false;
            body.Controls.Add(cleanHint);

            Button compactButton = Theme.Button("整理聊天记录索引", null, false);
            compactButton.Top = 820;
            compactButton.Height = 40;
            compactButton.Enabled = compactHistory != null;
            StyleAction(compactButton);
            body.Controls.Add(compactButton);
            Button historyButton = Theme.Button("聊天记录保存、导入与导出", delegate
            {
                if (manageHistory != null) manageHistory(this);
            }, false);
            historyButton.Top = 821;
            historyButton.Height = 40;
            historyButton.Enabled = manageHistory != null;
            StyleAction(historyButton);
            body.Controls.Add(historyButton);
            compactButton.Click += async delegate
            {
                compactButton.Enabled = false;
                try
                {
                    HistoryCompactionResult result = await compactHistory();
                    if (!IsDisposed)
                    {
                        string text = "已整理 " + result.Conversations + " 个会话，释放 " +
                            Theme.SizeText(result.BytesReleased) + "。消息顺序与删除标记已保留。" +
                            (result.Backup == null ? "" : "\n原始坏行已保留在资料目录的恢复备份中。");
                        using (var notice = new NoticeDialog("聊天记录整理完成", text)) notice.ShowDialog(this);
                    }
                }
                catch (Exception failure)
                {
                    if (!IsDisposed)
                    {
                        using (var notice = new NoticeDialog("整理未完成", failure.Message))
                        {
                            notice.ShowDialog(this);
                        }
                    }
                }
                finally
                {
                    if (!IsDisposed) compactButton.Enabled = true;
                }
            };

            Label info = Theme.Label("端口 " + port + " · 资料目录 " + dataPath, Theme.Small, Theme.Muted);
            info.SetBounds(26, 532, 458, 40);
            info.AutoEllipsis = true;
            body.Controls.Add(info);

            var dark = new ToggleSwitch
            {
                Text = "夜间模式",
                AccessibleName = "夜间模式",
                Checked = current.DarkMode,
                BackColor = Theme.Surface
            };
            dark.SetBounds(26, 590, 458, 42);
            body.Controls.Add(dark);
            var follow = new ToggleSwitch
            {
                Text = "跟随系统主题",
                AccessibleName = "跟随系统切换",
                Checked = current.FollowSystemTheme,
                BackColor = Theme.Surface,
                Top = 290
            };
            body.Controls.Add(follow);
            Action followTheme = delegate
            {
                dark.Enabled = !follow.Checked;
                if (follow.Checked) dark.Checked = Theme.SystemDark;
            };
            follow.CheckedChanged += delegate
            {
                followTheme();
                if (refreshPresets != null) refreshPresets();
                if (previewPanel != null) previewPanel.Invalidate();
            };
            followTheme();

            var diagnostics = new ToggleSwitch
            {
                Text = "记录故障诊断",
                AccessibleName = "记录故障诊断",
                Description = "仅记时间与事件码（限 128 KiB），不含聊天与路径",
                Checked = current.DiagnosticsEnabled,
                BackColor = Theme.Surface
            };
            diagnostics.SetBounds(26, 700, 458, 52);
            body.Controls.Add(diagnostics);
            var journal = new Diagnostics(dataPath, () => current.DiagnosticsEnabled);
            Button viewLog = Theme.Button("查看诊断记录", delegate
            {
                try
                {
                    using (var dialog = new NoticeDialog("诊断记录（可选择复制）", journal.Read()))
                    {
                        dialog.ShowDialog(this);
                    }
                }
                catch (Exception e)
                {
                    using (var dialog = new NoticeDialog("读取失败", e.Message)) dialog.ShowDialog(this);
                }
            }, false);
            viewLog.SetBounds(26, 798, 168, 36);
            StyleAction(viewLog);
            body.Controls.Add(viewLog);
            Button clearLog = Theme.Button("清除诊断记录", delegate
            {
                try { journal.Clear(); }
                catch (Exception e)
                {
                    using (var dialog = new NoticeDialog("清除失败", e.Message)) dialog.ShowDialog(this);
                }
            }, false);
            clearLog.SetBounds(204, 798, 168, 36);
            StyleAction(clearLog);
            body.Controls.Add(clearLog);

            TableLayoutPanel accent;
            TableLayoutPanel appearance;
            BuildAppearanceControls(current, dark, follow, out accent, out appearance);

            // 错误提示独占一行并以柔和浅红胶囊呈现；空 Label 也会遮住兄弟控件，不能与按钮使用重叠坐标。
            Label error = Theme.Label("", Theme.Small, Theme.DangerInk);
            error.Dock = DockStyle.Fill;
            error.Padding = new Padding(10, 2, 10, 2);
            error.AutoEllipsis = true;
            error.Visible = false;
            error.AccessibleName = "设置错误";
            footer.Controls.Add(error);
            footer.Paint += delegate(object sender, PaintEventArgs e)
            {
                using (var pen = new Pen(Color.FromArgb(Theme.Dark ? 24 : 18, Theme.Ink)))
                {
                    e.Graphics.DrawLine(pen, 0, 0, footer.Width, 0);
                }
                if (error.Visible && error.Width > 8 && error.Height > 8)
                {
                    e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                    RectangleF pill = RectangleF.Inflate(error.Bounds, 0, -2);
                    if (pill.Width > 8 && pill.Height > 8)
                    {
                        using (GraphicsPath path = Theme.RoundedF(pill, 8))
                        {
                            using (var b = new SolidBrush(Theme.DangerSurface)) e.Graphics.FillPath(b, path);
                            using (var rim = new Pen(Color.FromArgb(Theme.Dark ? 72 : 46, Theme.Danger), 1F))
                            {
                                e.Graphics.DrawPath(rim, path);
                            }
                        }
                    }
                }
            };
            connectionPort.TextChanged += delegate
            {
                if (error.Text.StartsWith("端口", StringComparison.Ordinal)) error.Text = "";
            };

            var actionRow = new FlowLayoutPanel
            {
                Dock = DockStyle.Bottom,
                Height = 40,
                FlowDirection = FlowDirection.RightToLeft,
                WrapContents = false,
                Margin = Padding.Empty,
                BackColor = Theme.Canvas
            };
            footer.Controls.Add(actionRow);
            error.TextChanged += delegate
            {
                error.Visible = error.Text.Length > 0;
                float scale = actionRow.Height / 40F;
                var measureSize = new Size(Math.Max(1, footer.Width - footer.Padding.Horizontal - 20), 0);
                int detail = TextRenderer.MeasureText(
                    error.Text, error.Font, measureSize, TextFormatFlags.WordBreak | TextFormatFlags.NoPrefix).Height;
                int extra = error.Visible
                    ? Math.Max((int)(36 * scale), detail + (int)(14 * scale))
                    : (int)(4 * scale);
                footer.Height = actionRow.Height + footer.Padding.Vertical + extra;
                footer.Invalidate();
            };

            Button cancel = Theme.Button("取消", delegate { DialogResult = DialogResult.Cancel; }, false);
            cancel.Size = new Size(90, 38);
            StyleAction(cancel);
            CancelButton = cancel;
            save = Theme.Button("保存", delegate
            {
                if (String.IsNullOrWhiteSpace(name.Text))
                {
                    error.Text = "昵称不能为空";
                    SelectTab(0);
                    name.Focus();
                    return;
                }
                int selectedPort;
                if (!Int32.TryParse(
                    connectionPort.Text.Trim(), NumberStyles.None, CultureInfo.InvariantCulture, out selectedPort) ||
                    selectedPort < 1024 || selectedPort > 65535)
                {
                    error.Text = "端口须为 1024–65535 的整数";
                    SelectTab(0);
                    connectionPort.Focus();
                    return;
                }
                int selectedBatch;
                int selectedPending;
                if (!Int32.TryParse(batchLimit.Text.Trim(), out selectedBatch) ||
                    selectedBatch < AppSettings.MinFileLimit || selectedBatch > AppSettings.MaxFileLimit)
                {
                    error.Text = "单批文件上限须为 100–50000 的整数";
                    SelectTab(2);
                    batchLimit.Focus();
                    return;
                }
                if (!Int32.TryParse(pendingLimit.Text.Trim(), out selectedPending) ||
                    selectedPending < AppSettings.MinFileLimit || selectedPending > AppSettings.MaxFileLimit)
                {
                    error.Text = "待处理文件上限须为 100–50000 的整数";
                    SelectTab(2);
                    pendingLimit.Focus();
                    return;
                }
                int selectedConcurrent;
                if (!Int32.TryParse(
                    concurrentLimit.Text.Trim(),
                    NumberStyles.None,
                    CultureInfo.InvariantCulture,
                    out selectedConcurrent) ||
                    selectedConcurrent < 1 || selectedConcurrent > 6)
                {
                    error.Text = "同时接收文件数须为 1–6 的整数";
                    SelectTab(2);
                    concurrentLimit.Focus();
                    return;
                }
                if (!MainForm.ValidMainWindowHotkey(mainHotkey))
                {
                    error.Text = "快捷键须包含 Ctrl 或 Alt；不可使用 F12 或 Ctrl+Alt+Delete";
                    SelectTab(0);
                    mainHotkeyInput.Focus();
                    return;
                }
                try
                {
                    string path = ReceiveStorage.Folder(folder.Text);
                    ReceiveStorage.ValidateWritable(path);
                    var candidate = new AppSettings
                    {
                        Port = selectedPort,
                        Avatar = avatarValue,
                        Nickname = Protocol.Field(name.Text.Trim()),
                        Group = String.IsNullOrWhiteSpace(group.Text) ? "我的局域网" : Protocol.Field(group.Text.Trim()),
                        Signature = current.Signature,
                        CloseToTray = close.Checked,
                        StartWithWindows = startup.Checked,
                        Notifications = notifications.Checked,
                        DiagnosticsEnabled = diagnostics.Checked,
                        AutoSendDroppedFiles = autoDrop.Checked,
                        AutoReceiveFiles = auto.Checked,
                        AutoRetryTransfers = autoRetry.Checked,
                        ReceiveFolder = path,
                        ChatFontSize = messageSize,
                        ChatBackground = backgroundMode,
                        BackgroundImage = backgroundPath,
                        DarkMode = dark.Checked,
                        FollowSystemTheme = follow.Checked,
                        Accent = AccentKeys[accentIndex],
                        BatchFileLimit = selectedBatch,
                        PendingFileLimit = selectedPending,
                        ConcurrentReceiveLimit = selectedConcurrent,
                        MainWindowHotkey = (int)mainHotkey,
                        AllowLanClipboardPush = current.AllowLanClipboardPush
                    };
                    string hotkeyError = applyHotkey == null ? null : applyHotkey(mainHotkey);
                    if (hotkeyError != null)
                    {
                        error.Text = hotkeyError;
                        SelectTab(0);
                        mainHotkeyInput.Focus();
                        return;
                    }
                    Value = candidate;
                    DialogResult = DialogResult.OK;
                }
                catch (Exception e)
                {
                    error.Text = "保存目录不可用：" + e.Message;
                    SelectTab(2);
                    folder.Focus();
                }
            }, true);
            save.Size = new Size(92, 38);
            save.Margin = Padding.Empty;
            ((RoundedButton)save).Radius = 8;
            ((RoundedButton)save).Raised = true;
            cancel.Margin = new Padding(0, 0, 10, 0);
            actionRow.Controls.Add(save);
            actionRow.Controls.Add(cancel);
            AcceptButton = save;

            // 页面只创建一次，切换仅改变可见性，尚未保存的控件状态不会丢失。
            dark.Top = 290;
            accent.Top = 291;
            info.Top = 900;
            Control[] fields = body.Controls.Cast<Control>().OrderBy(c => c.Top).ToArray();
            body.Controls.Clear();
            for (int i = 0; i < pages.Length; i++)
            {
                pages[i] = new SettingsCardPage
                {
                    FlowDirection = FlowDirection.TopDown,
                    WrapContents = false,
                    AutoSize = true,
                    AutoSizeMode = AutoSizeMode.GrowAndShrink,
                    Padding = new Padding(22, 4, 22, 26),
                    Visible = false,
                    AccessibleName = "设置内容：" + tabNames[i],
                    BackColor = Theme.Canvas
                };
                body.Controls.Add(pages[i]);
            }
            // 卡片内控件左右统一内缩；首末控件按自身留白补足上下内边距（开关上下自带留白，输入框四周留有聚焦光晕）。
            const int cardInset = 18;
            const int inputHalo = 3;
            Func<Control, int> cardPad = c =>
                c is ToggleSwitch
                    ? 8
                    : c is RoundedInputBase || c.Controls.OfType<RoundedInputBase>().Any()
                        ? 16 - inputHalo
                        : 16;
            int page = 0;
            foreach (Control field in fields)
            {
                if (field == dark) page = 1;
                else if (field == auto || field == clearReceived || field == cleanHint ||
                    field == compactButton || field == historyButton) page = 2;
                else if (field == diagnostics || field == info || field == viewLog || field == clearLog) page = 3;
                var layout = (SettingsCardPage)pages[page];
                if (field == reset || field == clearLog) continue;
                Control row = field;
                if (field == browse)
                {
                    var actions = new TableLayoutPanel
                    {
                        ColumnCount = 2,
                        RowCount = 1,
                        Height = 40,
                        Margin = new Padding(cardInset, 4, cardInset, 6),
                        BackColor = Theme.Surface
                    };
                    actions.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
                    actions.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
                    browse.Dock = DockStyle.Fill;
                    reset.Dock = DockStyle.Fill;
                    browse.Margin = new Padding(0, 0, 6, 0);
                    reset.Margin = new Padding(6, 0, 0, 0);
                    actions.Controls.Add(browse, 0, 0);
                    actions.Controls.Add(reset, 1, 0);
                    row = actions;
                }
                else if (field == viewLog)
                {
                    var logActions = new TableLayoutPanel
                    {
                        ColumnCount = 2,
                        RowCount = 1,
                        Height = 40,
                        Margin = new Padding(cardInset, 4, cardInset, 6),
                        BackColor = Theme.Surface
                    };
                    logActions.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
                    logActions.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
                    viewLog.Dock = DockStyle.Fill;
                    clearLog.Dock = DockStyle.Fill;
                    viewLog.Margin = new Padding(0, 0, 6, 0);
                    clearLog.Margin = new Padding(6, 0, 0, 0);
                    logActions.Controls.Add(viewLog, 0, 0);
                    logActions.Controls.Add(clearLog, 1, 0);
                    row = logActions;
                }
                else
                {
                    string section = field == fields[0] ? "个人资料"
                        : field is Label && field.Text == "端口" ? "连接"
                        : field == close ? "消息与窗口"
                        : field == auto ? "文件接收"
                        : field == clearReceived ? "存储管理"
                        : field == autoDrop ? "文件发送"
                        : field == dark ? "主题与配色"
                        : field == appearance ? "预览与背景"
                        : field == diagnostics ? "故障诊断"
                        : field == info ? "本机信息"
                        : null;
                    if (section != null)
                    {
                        Label heading = Theme.Label(section, Theme.Section, Theme.Muted);
                        heading.Height = 22;
                        heading.Margin = new Padding(4, layout.Controls.Count > 0 ? 22 : 2, 4, 8);
                        layout.Controls.Add(heading);
                        layout.Cards.Add(new List<Control>());
                    }
                    if (field is Label && field != info && field != cleanHint && field != portHint) field.Height = 20;
                    if (field is ToggleSwitch) field.Height = ((ToggleSwitch)field).PreferredHeightFor(458);
                    field.Margin = new Padding(cardInset, 0, cardInset, field is Label ? 2 : 6);
                    // 描边输入框四周含聚焦光晕：外边距扣掉光晕宽度，可见外框与标签文字、按钮左右对齐，上下间距与其它设置项一致。
                    if (field is RoundedInputBase)
                    {
                        field.Margin = new Padding(cardInset - inputHalo, 0, cardInset - inputHalo, 6 - inputHalo);
                    }
                    else if (field.Controls.OfType<RoundedInputBase>().Any())
                    {
                        field.Margin = new Padding(cardInset - inputHalo, 0, cardInset, 6 - inputHalo);
                    }
                    // 主题色按钮各自带 3 像素外边距，整组外扩同样宽度，按钮外缘与下方预览、预设对齐。
                    else if (field == accent)
                    {
                        field.Margin = new Padding(cardInset - 3, 2, cardInset - 3, 6);
                    }
                    // 直接放在页面里的圆角按钮会用页面底色清角；套一层卡片色容器，圆角外露出的是卡片而不是页面底色。
                    if (field == clearReceived || field == compactButton || field == historyButton)
                    {
                        var holder = new Panel
                        {
                            Height = field.Height,
                            Margin = field.Margin,
                            BackColor = Theme.Surface
                        };
                        field.Dock = DockStyle.Fill;
                        field.Margin = Padding.Empty;
                        holder.Controls.Add(field);
                        row = holder;
                    }
                }
                layout.Controls.Add(row);
                layout.Cards[layout.Cards.Count - 1].Add(row);
            }
            foreach (SettingsCardPage layout in pages)
            {
                foreach (List<Control> card in layout.Cards)
                {
                    Control first = card[0];
                    Control last = card[card.Count - 1];
                    first.Margin = new Padding(first.Margin.Left, cardPad(first), first.Margin.Right, first.Margin.Bottom);
                    last.Margin = new Padding(last.Margin.Left, last.Margin.Top, last.Margin.Right, cardPad(last));
                }
            }

            // 侧栏：4 个分类自上而下排列，右侧细线与底栏顶线自然交汇。
            for (int i = 0; i < tabs.Length; i++)
            {
                int index = i;
                tabs[i] = new SettingsTabButton
                {
                    Text = tabNames[i],
                    Icon = tabIcons[i],
                    AccessibleName = "设置标签：" + tabNames[i]
                };
                tabs[i].SetBounds(0, 14 + i * 48, nav.Width - 1, 44);
                tabs[i].Click += delegate { SelectTab(index); };
                tabs[i].KeyDown += delegate(object sender, KeyEventArgs e)
                {
                    if (e.KeyCode == Keys.Left || e.KeyCode == Keys.Right ||
                        e.KeyCode == Keys.Up || e.KeyCode == Keys.Down)
                    {
                        int step = e.KeyCode == Keys.Right || e.KeyCode == Keys.Down ? 1 : 3;
                        int next = (selectedTab + step) % 4;
                        SelectTab(next);
                        tabs[next].Focus();
                        e.Handled = true;
                    }
                };
                nav.Controls.Add(tabs[i]);
            }
            string appVersion = typeof(SettingsDialog).Assembly.GetName().Version.ToString(3);
            Label navFooter = Theme.Label("飞Q 设置 · " + appVersion, Theme.Small, Theme.Muted);
            navFooter.SetBounds(22, nav.Height - 36, nav.Width - 34, 22);
            navFooter.Anchor = AnchorStyles.Left | AnchorStyles.Bottom;
            nav.Controls.Add(navFooter);

            applyDynamicRoles = delegate
            {
                if (IsDisposed) return;
                Color inputBack = Theme.Dark ? Theme.Canvas : Theme.SurfaceContainerLow;
                foreach (RoundedInput box in outlinedInputs)
                {
                    box.Input.BackColor = inputBack;
                    box.Invalidate();
                }
                Color actionBack = Theme.Dark ? Theme.SurfaceContainerLow : Theme.Surface;
                foreach (RoundedButton btn in actionButtons)
                {
                    btn.BackColor = actionBack;
                    btn.ForeColor = Theme.Ink;
                    btn.Border = Theme.OutlineVariant;
                    btn.Invalidate();
                }
                refreshAccent();
                refreshPresets();
                refreshPattern();
                nav.Invalidate();
                footer.Invalidate();
                if (previewPanel != null) previewPanel.Invalidate();
                foreach (FlowLayoutPanel layout in pages) layout.Invalidate();
            };
            onThemeChanged = delegate { applyDynamicRoles(); };
            Theme.Changed += onThemeChanged;
            applyDynamicRoles();

            Action fit = delegate
            {
                foreach (FlowLayoutPanel layout in pages)
                {
                    layout.SuspendLayout();
                    foreach (Control field in layout.Controls)
                    {
                        // 按页面内边距与各自外边距计算宽度：卡片内控件等宽，并为右侧覆盖滚动条预留系统滚动条宽度。
                        int width = Math.Max(
                            160,
                            body.Width - SystemInformation.VerticalScrollBarWidth -
                            layout.Padding.Horizontal - field.Margin.Horizontal);
                        field.Width = width;
                        ToggleSwitch toggle = field as ToggleSwitch;
                        if (toggle != null)
                        {
                            field.Height = toggle.PreferredHeightFor(width);
                        }
                        else if (field == info || field == cleanHint || field == portHint)
                        {
                            field.Height = TextRenderer.MeasureText(
                                field.Text,
                                field.Font,
                                new Size(width, Int32.MaxValue),
                                TextFormatFlags.WordBreak | TextFormatFlags.TextBoxControl | TextFormatFlags.NoPrefix
                            ).Height + 4;
                        }
                    }
                    layout.ResumeLayout(true);
                    layout.Invalidate();
                }
            };
            body.SizeChanged += delegate { fit(); };
            fit();
            SelectTab((int)initialPage);
            // 系统滚动条换成右缘覆盖式细滚动条；内容宽度仍预留系统滚动条宽度，覆盖层落在这段空白上。
            body.AttachRail();
        }

        // 预览底色取壁纸四个取色点的平均值；主题预设色板的底色半圆同样使用该色。
    }
}
