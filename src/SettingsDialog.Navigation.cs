using System;
using System.Collections.Generic;
using System.Drawing;
using System.Linq;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class SettingsDialog
    {
        private readonly Font titleFont = Theme.UiFont(15F, FontStyle.Bold);
        private readonly string[] tabNames = { "通用", "外观", "文件", "诊断", "关于" };
        private readonly string[] tabSubtitles =
        {
            "个人资料、网络端口与窗口行为",
            "明暗主题、配色预设与聊天背景",
            "自动接收、发送额度与本地存储",
            "故障日志记录与本机运行信息",
            "版本信息、项目地址与检查更新"
        };
        private readonly string[] tabIcons = { "person", "palette", "folder", "pulse", "info" };
        private readonly FlowLayoutPanel[] pages = new FlowLayoutPanel[5];
        private readonly SettingsTabButton[] tabs = new SettingsTabButton[5];
        private readonly List<RoundedInput> outlinedInputs = new List<RoundedInput>();
        private readonly List<RoundedButton> actionButtons = new List<RoundedButton>();
        private int selectedTab;
        private bool tabInitialized;
        private TextBox mainHotkeyInput;
        private Keys mainHotkey;

        private void DisplayMainHotkey()
        {
            mainHotkeyInput.Text = mainHotkey == Keys.None
                ? I18n.T("未设置")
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
            if (tabInitialized && selectedTab == index && pages[index] != null && pages[index].Visible) return;
            tabInitialized = true;
            selectedTab = index;
            Action apply = delegate
            {
                body.SuspendLayout();
                body.AutoScrollPosition = Point.Empty;
                for (int i = 0; i < pages.Length; i++)
                {
                    pages[i].Visible = i == index;
                    tabs[i].Active = i == index;
                    tabs[i].AccessibleDescription = I18n.T(i == index ? "当前标签" : "切换标签");
                    tabs[i].Invalidate();
                }
                if (pageTitle != null) pageTitle.Text = I18n.T(tabNames[index]);
                if (pageSubtitle != null) pageSubtitle.Text = I18n.T(tabSubtitles[index]);
                body.ResumeLayout(true);
            };
            if (IsHandleCreated && Visible) FreezeRedraw(body, apply);
            else apply();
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
                int next = (selectedTab + ((keyData & Keys.Shift) != 0 ? tabs.Length - 1 : 1)) % tabs.Length;
                SelectTab(next);
                tabs[next].Focus();
                return true;
            }
            return base.ProcessCmdKey(ref msg, keyData);
        }

        private void BindPages(Panel nav, Panel header, Panel footer, Action refreshAccent, Label info,
            Label cleanHint, Label portHint, SettingsPage initialPage)
        {
            // 导航数目与页面数组保持一致，方向键包含关于页。
            for (int i = 0; i < tabs.Length; i++)
            {
                int index = i;
                tabs[i] = new SettingsTabButton
                {
                    Text = I18n.T(tabNames[i]),
                    Icon = tabIcons[i],
                    AccessibleName = I18n.Tf("设置标签：{0}", I18n.T(tabNames[i]))
                };
                tabs[i].SetBounds(0, 14 + i * 48, nav.Width - 1, 44);
                tabs[i].Anchor = AnchorStyles.Left | AnchorStyles.Right | AnchorStyles.Top;
                tabs[i].Click += delegate { SelectTab(index); };
                tabs[i].KeyDown += delegate(object sender, KeyEventArgs e)
                {
                    if (e.KeyCode == Keys.Left || e.KeyCode == Keys.Right ||
                        e.KeyCode == Keys.Up || e.KeyCode == Keys.Down)
                    {
                        int step = e.KeyCode == Keys.Right || e.KeyCode == Keys.Down ? 1 : tabs.Length - 1;
                        int next = (selectedTab + step) % tabs.Length;
                        SelectTab(next);
                        tabs[next].Focus();
                        e.Handled = true;
                    }
                };
                nav.Controls.Add(tabs[i]);
            }
            string appVersion = typeof(SettingsDialog).Assembly.GetName().Version.ToString(3);
            Label navFooter = Theme.Label(I18n.Tf("飞Q 设置 · {0}", appVersion), Theme.Small, Theme.Muted);
            navFooter.SetBounds(22, nav.Height - 36, nav.Width - 34, 22);
            navFooter.Anchor = AnchorStyles.Left | AnchorStyles.Right | AnchorStyles.Bottom;
            nav.Controls.Add(navFooter);

            applyDynamicRoles = delegate
            {
                if (IsDisposed) return;
                Color canvas = Theme.Dark ? Theme.Canvas : Theme.Blend(Theme.Blue, Theme.Canvas, .042F);
                header.BackColor = body.BackColor = canvas;
                foreach (FlowLayoutPanel layout in pages) layout.BackColor = canvas;
                foreach (RoundedInput box in outlinedInputs)
                {
                    box.Input.BackColor = FieldColor;
                    box.Invalidate();
                }
                foreach (RoundedButton btn in actionButtons)
                {
                    btn.BackColor = Theme.Dark ? Theme.Ice : Theme.SurfaceContainerLow;
                    btn.ForeColor = Theme.Ink;
                    btn.Border = Theme.Blend(Theme.Muted, Theme.Line, Theme.Dark ? .34F : .21F);
                    btn.Invalidate();
                }
                refreshAccent();
                refreshPresets();
                refreshPattern();
                if (refreshLanguage != null) refreshLanguage();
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
                int inset = (int)Math.Round((body.Width < 470 * WindowScale ? 10 : 22) * WindowScale);
                header.Padding = new Padding(inset, header.Padding.Top, inset, header.Padding.Bottom);
                foreach (FlowLayoutPanel layout in pages)
                {
                    layout.SuspendLayout();
                    layout.Padding = new Padding(inset, layout.Padding.Top, inset, layout.Padding.Bottom);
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
                        else if (field == storageActionsGrid)
                        {
                            LayoutStorageActions(storageActionsGrid, width, WindowScale);
                        }
                        else if (field == info || field == cleanHint || field == portHint)
                        {
                            field.Height = TextRenderer.MeasureText(
                                field.Text,
                                field.Font,
                                new Size(width - field.Padding.Horizontal, Int32.MaxValue),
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
    }
}
