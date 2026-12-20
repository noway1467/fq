using System;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static partial class UiSmokeTests
    {
        private static void CheckThemeModes(MainForm main, LocalStore store)
        {
            Find<Button>(main, "菜单").PerformClick();
            var menu = OpenMenu();
            var row = menu.Items.OfType<ThemeModeMenu>().Single().Control;
            Check(row.Left == 0 && menu.ClientSize.Width - row.Right <= 2, "主题行没有对齐菜单两侧");
            Button automatic = Find<Button>(row, "自动（跟随系统）");
            Button day = Find<Button>(row, "日间");
            Button night = Find<Button>(row, "夜间");
            Check(automatic.AccessibleDescription == "已选中", "跟随系统未选中自动");
            using (File.Open(Path.Combine(store.Root, "settings.json"), FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                (Theme.Dark ? day : night).PerformClick();
                Check(Theme.Dark == Theme.SystemDark && automatic.AccessibleDescription == "已选中" &&
                    store.LoadSettings().FollowSystemTheme, "写盘失败后仍应用了新主题");
            }
            foreach (Button choice in new[] { night, day, automatic })
            {
                choice.PerformClick();
                Application.DoEvents();
                AppSettings settings = store.LoadSettings();
                bool dark = choice == automatic ? Theme.SystemDark : choice == night;
                Check(menu.Visible && choice.AccessibleDescription == "已选中", "切换后菜单或按钮状态错误");
                Check(Theme.Dark == dark && settings.DarkMode == dark && settings.FollowSystemTheme == (choice == automatic),
                    "选择后主题与已保存设置不一致");
                Check(row.ClientRectangle.Contains(night.Bounds) && automatic.Right <= day.Left && day.Right <= night.Left,
                    "主题按钮越界或重叠");
                using (var bitmap = new Bitmap(menu.Width, menu.Height))
                {
                    menu.DrawToBitmap(bitmap, new Rectangle(Point.Empty, menu.Size));
                    string name = choice == automatic ? "auto" : choice == night ? "night" : "day";
                    bitmap.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "menu-" + name + ".png"));
                }
            }
            menu.Close();
            int width = menu.Width;
            Find<Button>(main, "菜单").PerformClick();
            Application.DoEvents();
            Check(menu.Width == width, "重复打开后菜单变宽 " + width + " -> " + menu.Width);
            menu.Close();
        }

        private static void CheckSettingsTabs(string directory)
        {
            string folder = Path.Combine(directory, "settings-tabs");
            var original = new AppSettings { Nickname = "原昵称", ReceiveFolder = Path.Combine(folder, "received") };
            string[] names = { "通用", "外观", "文件", "诊断", "关于" };
            foreach (bool night in new[] { false, true })
            {
                Theme.Change(night, "blue");
                using (var dialog = new SettingsDialog(original, folder, 2425))
                {
                    dialog.Show();
                    Application.DoEvents();
                    var nickname = Find<TextBox>(dialog, "昵称");
                    nickname.Text = "标签页修改";
                    for (int i = 0; i < names.Length; i++)
                    {
                        SettingsTab(dialog, names[i]);
                        var visible = All(dialog).Where(c => c.Visible &&
                            (c.AccessibleName ?? "").StartsWith("设置内容：")).Single();
                        Check(visible.AccessibleName == "设置内容：" + names[i], "设置分类混在一起");
                        foreach (string action in new[] { "清理已接收文件", "按条件清理聊天记录", "整理聊天记录索引", "聊天记录保存、导入与导出" })
                            Check(Button(dialog, action).Visible == (names[i] == "文件"), "文件管理入口归属错误：" + action);
                        Check(nickname.Text == "标签页修改", "切换丢失修改");
                        Render(dialog, "preview-settings-tab-" + i + (night ? "-dark" : ""));
                    }
                    var flags = BindingFlags.Instance | BindingFlags.NonPublic;
                    object[] args = { Message.Create(dialog.Handle, 0, IntPtr.Zero, IntPtr.Zero), Keys.Control | Keys.Tab };
                    typeof(SettingsDialog).GetMethod("ProcessCmdKey", flags).Invoke(dialog, args);
                    Check(nickname.Visible, "Ctrl+Tab 未从最后一页回到通用");
                    Button general = Find<Button>(dialog, "设置标签：通用");
                    Check((bool)general.GetType().GetMethod("IsInputKey", flags).Invoke(general, new object[]{Keys.Right}),
                        "标签吞掉方向键");
                    typeof(Control).GetMethod("OnKeyDown", flags).Invoke(general, new object[]{new KeyEventArgs(Keys.Right)});
                    Check(Find<TableLayoutPanel>(dialog, "主题颜色").Visible, "右方向键未切换标签");
                    SettingsTab(dialog, "外观");
                    Find<Button>(dialog, "紫罗兰").PerformClick();
                    nickname.Text = "";
                    Button(dialog, "保存").PerformClick();
                    Check(nickname.Visible && dialog.DialogResult != DialogResult.OK, "隐藏页校验没有跳回通用");
                    nickname.Text = "最终昵称";
                    SettingsTab(dialog, "诊断");
                    Button(dialog, "保存").PerformClick();
                    Check(dialog.Value != null && dialog.Value.Nickname == "最终昵称" && dialog.Value.Accent == "purple",
                        "跨标签保存漏掉值");
                    dialog.Close();
                }
            }
            Theme.Change(false, "blue");
            using (var dialog = new SettingsDialog(original, folder, 2425))
            {
                dialog.Show();
                SettingsTab(dialog, "外观");
                Find<ToggleSwitch>(dialog, "夜间模式").Checked = true;
                Button(dialog, "取消").PerformClick();
                Check(dialog.Value == null && !original.DarkMode, "取消修改了设置");
            }
        }
    }
}
