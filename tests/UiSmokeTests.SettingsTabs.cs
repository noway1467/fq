using System;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static partial class UiSmokeTests
    {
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
                        foreach (string action in new[] { "清理已接收文件", "整理聊天记录索引", "聊天记录保存、导入与导出" })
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
