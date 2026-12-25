using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static class SharingUiTests
    {
        [DllImport("user32.dll")] private static extern bool PrintWindow(IntPtr window, IntPtr dc, uint flags);
        private static string output;
        private static int passed, failed;
        private static IEnumerable<Control> All(Control parent) { foreach (Control child in parent.Controls) { yield return child; foreach (Control nested in All(child)) yield return nested; } }
        private static Button Button(Control parent, string text) { return All(parent).OfType<Button>().Single(b => b.Text == text); }
        private static void Check(bool value, string message) { if (!value) throw new Exception(message); }
        private static void Run(string name, Action test) { try { test(); passed++; Console.WriteLine("PASS " + name); } catch (Exception e) { failed++; Console.WriteLine("FAIL " + name + ": " + e); } }
        private static void Layout(Form form)
        {
            Application.DoEvents();
            foreach (Button button in All(form).OfType<Button>().Where(b => b.Visible)) Check(button.Parent.ClientRectangle.Contains(button.Bounds), "按钮越界：" + button.Text + " " + button.Bounds);
            foreach (ScrollableControl scroll in All(form).OfType<ScrollableControl>().Where(c => c.Visible && c.AutoScroll)) Check(!scroll.HorizontalScroll.Visible, "出现多余的横向滚动条");
        }
        private static void Snapshot(Form form, string name)
        {
            form.Refresh(); Application.DoEvents(); Thread.Sleep(100);
            // 原生窗口渲染只读取本测试窗口，不依赖抢占前台，也不截取被遮挡的其他程序。
            using (Bitmap bitmap = new Bitmap(form.Width, form.Height))
            {
                using (Graphics g = Graphics.FromImage(bitmap)) { IntPtr dc = g.GetHdc(); try { Check(PrintWindow(form.Handle, dc, 2), "原生窗口渲染失败"); } finally { g.ReleaseHdc(dc); } }
                bitmap.Save(Path.Combine(output, name + ".png"), ImageFormat.Png);
            }
            File.WriteAllLines(Path.Combine(output, name + "-layout.txt"), All(form).Where(c => c.Visible).Select(c => c.GetType().Name + " " + c.AccessibleName + " " + c.Bounds + " parent=" + c.Parent.ClientSize));
        }
        [STAThread] private static int Main(string[] args)
        {
            Application.SetUnhandledExceptionMode(UnhandledExceptionMode.ThrowException); Application.EnableVisualStyles(); Application.SetCompatibleTextRenderingDefault(false);
            output = Path.GetFullPath(args[0]); Directory.CreateDirectory(output); string data = Path.GetFullPath(args[1]); Directory.CreateDirectory(data);
            if (args.Length > 2 && args[2] == "preview") { Preview(data); return 0; }
            foreach (bool dark in new[] { false, true })
            {
                Theme.Configure(dark, "blue"); string theme = dark ? "dark" : "light";
                Run("文件设置："+theme+" 可调额度、范围校验与保存",()=>{
                    string receive=Path.Combine(data,"settings-"+theme);Directory.CreateDirectory(receive);
                    using(var dialog=new SettingsDialog(new AppSettings{ReceiveFolder=receive},data,2425,false,false,SettingsPage.Files)){
                        dialog.Show();Application.DoEvents();
                        TextBox batch=All(dialog).OfType<TextBox>().Single(box=>box.AccessibleName=="单批文件上限（100–50000）");
                        TextBox pending=All(dialog).OfType<TextBox>().Single(box=>box.AccessibleName=="待处理文件上限（100–50000）");
                        Check(batch.Visible&&pending.Visible&&batch.Text=="5000"&&pending.Text=="10000","文件页未显示默认额度");
                        Panel body=(Panel)typeof(SettingsDialog).GetField("body",BindingFlags.NonPublic|BindingFlags.Instance).GetValue(dialog);
                        body.AutoScrollPosition=new Point(0,Math.Max(0,batch.Parent.Top-120));Layout(dialog);
                        Check(body.RectangleToScreen(body.ClientRectangle).Contains(pending.RectangleToScreen(pending.ClientRectangle)),"额度输入无法完整滚动到视口");Snapshot(dialog,"file-limits-"+theme);
                        batch.Text="99";Button(dialog,"保存").PerformClick();Check(dialog.DialogResult!=DialogResult.OK,"接受超出范围额度");
                        batch.Text="50000";pending.Text="20000";Button(dialog,"保存").PerformClick();Check(dialog.Value.BatchFileLimit==50000&&dialog.Value.PendingFileLimit==20000,"保存额度错误");
                    }
                });
                Run("共享窗口：" + theme + " 空列表、多个长路径、最小/常用/最大化及操作", () => {
                    string profile = Path.Combine(data, theme, "profile");
                    using (ToolsWindow window = new ToolsWindow(-1, true, profile))
                    {
                        window.Show(); Layout(window); Check(!Button(window, "开启共享").Enabled && !Button(window, "移除所选").Enabled, "空状态按钮未禁用"); Snapshot(window, "sharing-empty-" + theme);
                        ToolsService service = (ToolsService)typeof(ToolsWindow).GetField("service", BindingFlags.NonPublic | BindingFlags.Instance).GetValue(window);
                        string[] paths = new[] { Path.Combine(data, theme, "共享资料"), Path.Combine(data, theme, "Design assets - English"), Path.Combine(data, theme, "这是用于验证长目录名称不会遮挡操作按钮的共享资料目录") };
                        foreach (string path in paths) Directory.CreateDirectory(path); service.AddFolders(paths); typeof(ToolsWindow).GetMethod("UpdateState", BindingFlags.NonPublic | BindingFlags.Instance).Invoke(window, null);
                        ListBox list = All(window).OfType<ListBox>().Single();
                        Button shareCopy = (Button)typeof(ToolsWindow).GetField("copyCode", BindingFlags.NonPublic | BindingFlags.Instance).GetValue(window);
                        Check(list.Items.Count == 3 && shareCopy.Enabled, "列表或连接码未更新");
                        Rectangle workArea = Screen.FromControl(window).WorkingArea;
                        Check(workArea.Contains(window.Bounds),
                            "共享窗口默认开屏超出屏幕工作区：" + window.Bounds + " vs " + workArea);
                        Layout(window); Snapshot(window, "sharing-" + theme);
                        try
                        {
                            I18n.Configure("en");
                            Layout(window);
                            Check(window.Text == "Share & Remote" && shareCopy.Text == "Copy Code" &&
                                list.Items.Count == 3 && service.Folders.Length == 3, "切语后共享窗口或活动目录状态异常");
                            Snapshot(window, "sharing-en-" + theme);
                        }
                        finally { I18n.Configure("zh"); }
                        window.Size = window.MinimumSize; Layout(window); Check(list.Height >= list.ItemHeight, "最小尺寸连一行目录都显示不全"); Snapshot(window, "sharing-minimum-" + theme);
                        TableLayoutPanel body = (TableLayoutPanel)typeof(ToolsWindow).GetField("body", BindingFlags.NonPublic | BindingFlags.Instance).GetValue(window);
                        float nativeScale = window.CurrentVerticalDpiScale();
                        int nativeFixed = window.MeasureFixedBodyHeight();
                        Check(body.Height >= ToolsWindow.MinimumBodyHeightForDpi(nativeScale, nativeFixed),
                            "共享窗口最小高度低于当前 DPI 基线：" + body.Height);
                        if (!dark)
                        {
                            Control sharePill = (Control)typeof(ToolsWindow).GetField(
                                "sharePill", BindingFlags.NonPublic | BindingFlags.Instance).GetValue(window);
                            Button copyRemote = (Button)typeof(ToolsWindow).GetField(
                                "copyRemoteCode", BindingFlags.NonPublic | BindingFlags.Instance).GetValue(window);
                            float[] scales = new[] { 1.0F, 1.25F, 1.5F, 2.0F };
                            int previousFixed = 0;
                            int previousBody = 0;
                            try
                            {
                                for (int i = 0; i < scales.Length; i++)
                                {
                                    float scale = scales[i];
                                    window.ApplyDpiLayout(scale, true);
                                    window.Size = window.MinimumSize;
                                    Layout(window);
                                    int actualFixed = window.MeasureFixedBodyHeight();
                                    int expectedBody = ToolsWindow.MinimumBodyHeightForDpi(scale, actualFixed);
                                    int expectedList = (int)Math.Round(132F * scale);
                                    Check(actualFixed > previousFixed, "高 DPI 固定行与边距未随缩放增长：" + scale);
                                    Check(body.Height >= expectedBody && body.Height > previousBody,
                                        "高 DPI 内容最小高度未同步放大：" + scale + " -> " + body.Height);
                                    Check(expectedBody - actualFixed >= expectedList && list.Height >= list.ItemHeight,
                                        "高 DPI 下目录列表可用高度被挤压：" + scale + " list=" + list.Height);
                                    Check(sharePill.Height >= (int)Math.Round(26F * scale) &&
                                        copyRemote.Height >= (int)Math.Round(28F * scale) &&
                                        copyRemote.Parent.ClientRectangle.Contains(copyRemote.Bounds),
                                        "高 DPI 下状态胶囊或远控复制按钮被固定行裁切：" + scale);
                                    previousFixed = actualFixed;
                                    previousBody = body.Height;
                                }
                            }
                            finally
                            {
                                window.ApplyDpiLayout(nativeScale, true);
                                Layout(window);
                            }
                        }
                        window.WindowState = FormWindowState.Maximized; Layout(window); Snapshot(window, "sharing-maximized-" + theme); window.WindowState = FormWindowState.Normal;
                        Button(window, "停止共享").PerformClick(); Check(service.Folder == null, "停止无效"); list.SelectedIndex = 1; Button(window, "移除所选").PerformClick(); Check(service.SavedFolders.Length == 2 && service.Folder == null && Directory.Exists(paths[1]), "移除重开共享或删除目录");
                        Button(window, "开启共享").PerformClick(); Check(service.Folders.Length == 2, "重新开启丢目录"); window.Close();
                    }
                });
                Run("常用弹窗：" + theme + " 错误校验、长正文滚动、确认/取消和主题", () => {
                    using (AddressDialog address = new AddressDialog(2425))
                    {
                        address.Show(); Button(address, "添加").PerformClick(); Layout(address); Check(address.DialogResult != DialogResult.OK && All(address).OfType<Label>().Any(l => l.Text.Contains("有效 IPv4")), "无效输入未提示"); Snapshot(address, "dialog-address-" + theme); Button(address, "取消").PerformClick();
                    }
                    Peer peer = new Peer { Nickname = "共享文件测试", Endpoint = new IPEndPoint(IPAddress.Loopback, 2425), Login = "test" };
                    using (ConversationDialog note = new ConversationDialog(peer, false)) { note.Show(); Layout(note); All(note).OfType<TextBox>().Single().Text = "测试备注"; Snapshot(note, "dialog-note-" + theme); Button(note, "保存").PerformClick(); Check(note.Note == "测试备注", "备注未保留"); }
                    using (ConversationDialog remove = new ConversationDialog(peer, true)) { remove.Show(); Layout(remove); Snapshot(remove, "dialog-remove-" + theme); Button(remove, "取消").PerformClick(); }
                    using (NoticeDialog notice = new NoticeDialog("无法共享文件夹", "文件夹可能已被移动，或当前账号没有读取权限。\n请选择仍可访问的目录后重试。")) { notice.Show(); Layout(notice); Snapshot(notice, "dialog-notice-" + theme); Button(notice, "确定").PerformClick(); }
                    string text = String.Concat(Enumerable.Repeat("中文错误详情 / Very long path with details 👩🏽‍💻\r\n", 80));
                    using (NoticeDialog notice = new NoticeDialog("完整错误详情", text))
                    {
                        notice.Show(); Layout(notice); RichTextBox details = All(notice).OfType<RichTextBox>().Single(); Check(details.ReadOnly && details.Text.Replace("\r", "") == text.Replace("\r", ""), "正文丢失或可编辑"); details.Select(details.TextLength, 0); details.ScrollToCaret(); Check(details.GetPositionFromCharIndex(details.TextLength - 1).Y < details.Height, "长正文不能滚到最后"); Snapshot(notice, "dialog-long-" + theme); notice.Close();
                    }
                    using (ConfirmDialog confirm = new ConfirmDialog("是否允许远程控制？", "127.0.0.1 请求查看屏幕并操作此电脑。\n可随时按 Ctrl+Alt+F12 停止。", "允许本次控制", false, "始终允许此设备"))
                    {
                        confirm.Show(); Layout(confirm); Check(!confirm.OptionChecked, "默认信任对方"); Snapshot(confirm, "dialog-confirm-" + theme); All(confirm).OfType<ToggleSwitch>().Single().Checked = true; Check(confirm.OptionChecked, "选项未生效"); Button(confirm, "取消").PerformClick(); Check(confirm.DialogResult == DialogResult.Cancel, "取消失效");
                    }
                });
                Run("聊天输入：" + theme + " 提示/正文同位置、字号变化、换行和长文滚动", () => {
                    AppSettings settings = new AppSettings { CloseToTray = false, Notifications = false, DarkMode = dark };
                    using (LanService network = new LanService(settings, 2425, true, "ui-polish"))
                    using (MainForm main = new MainForm(network, new LocalStore(Path.Combine(data, theme, "chat"))))
                    using (ChatForm chat = new ChatForm(new Peer { Nickname = "输入布局测试", Endpoint = new IPEndPoint(IPAddress.Loopback, 2425), Login = "test", Online = true }, network, new LocalStore(Path.Combine(data, theme, "chat")), main))
                    {
                        chat.Show(); chat.ClientSize = new Size(900, 560); Application.DoEvents(); ChatEditor input = All(chat).OfType<ChatEditor>().Single();
                        var card = (RoundedPanel)input.Parent;
                        Button emoji = Button(chat,"表情"), attach = Button(chat,"发送文件"), send = Button(chat,"发送消息");
                        Control toolbar = send.Parent; Label sendHint = All(toolbar).OfType<Label>().Single();
                        Check(toolbar.Parent == card && input.Bounds.Bottom <= toolbar.Top && input.Width == toolbar.Width,"正文与工具栏没有在同一卡片上下排列");
                        Check(emoji.Parent == toolbar && attach.Parent == toolbar && emoji.Right <= attach.Left && attach.Right <= sendHint.Left && sendHint.Right <= send.Left && send.Width == send.Height && sendHint.Text == "Enter 发送", "底部操作顺序、发送提示或圆形按钮尺寸错误");
                        Color cardFill = card.Fill;
                        Check(input.BackColor.ToArgb() == cardFill.ToArgb() && toolbar.BackColor.ToArgb() == cardFill.ToArgb() && card.BackColor.ToArgb() != cardFill.ToArgb(),"编辑器和工具栏没有同一张有层次的卡片底色");
                        foreach (int size in new[] { 9, 14, 18 })
                        {
                            settings.ChatFontSize = size; chat.ApplyAppearance(); input.Clear(); Application.DoEvents(); Point hint = input.GetPositionFromCharIndex(0);
                            Check(Math.Abs(hint.Y + input.Font.Height / 2 - input.ClientSize.Height / 2) <= 4, "空提示未在正文区居中，字号 " + size + " origin=" + hint + " font=" + input.Font.Height + " editor=" + input.Bounds);
                            Snapshot(chat, "composer-" + size + "-" + theme); input.Text = "输入消息 / Hello"; Application.DoEvents(); Check(Math.Abs(input.GetPositionFromCharIndex(0).Y - hint.Y) <= 1, "输入前后跳位");
                        }
                        settings.ChatFontSize=12; chat.ApplyAppearance(); input.Clear(); input.Focus(); Application.DoEvents();
                        Size buttonSize=send.Size; int shortHeight=input.Height;
                        input.Text="请查收今天的设计稿。\nThe updated files are ready.\n明天上午再一起确认细节。\n第四行继续输入…"; Application.DoEvents();
                        Check(input.Height>shortHeight && input.FirstVisibleLine==0 && input.GetPositionFromCharIndex(0).Y>=0 && send.Size==buttonSize,"多行编辑挤压了工具栏或滚走首行");
                        Check(input.GetPositionFromCharIndex(input.TextLength-1).Y+input.Font.Height <= input.ClientSize.Height+1,"四行草稿被工具栏挤掉末行：正文="+input.Height+"，末行顶部="+input.GetPositionFromCharIndex(input.TextLength-1).Y+"，字高="+input.Font.Height);
                        using(var image=new Bitmap(card.Width,card.Height))
                        {
                            using(Graphics graphics=Graphics.FromImage(image)){IntPtr dc=graphics.GetHdc();try{Check(PrintWindow(card.Handle,dc,2),"输入卡片原生渲染失败");}finally{graphics.ReleaseHdc(dc);}}
                            image.Save(Path.Combine(output,"composer-card-"+theme+".png"),ImageFormat.Png);
                        }
                        string draft=input.Text; input.Select(2,3); Theme.Change(!dark,"slate"); Application.DoEvents();
                        cardFill = card.Fill;
                        Check(input.Text==draft && input.SelectionStart==2 && input.SelectionLength==3 && input.BackColor.ToArgb()==cardFill.ToArgb() && toolbar.BackColor.ToArgb()==cardFill.ToArgb(),"切换主题丢失草稿、选区或卡片底色");
                        Theme.Change(dark,"blue");
                        chat.ClientSize=new Size(218,440); Application.DoEvents();
                        Check(!sendHint.Visible && toolbar.ClientRectangle.Contains(send.Bounds) && toolbar.ClientRectangle.Contains(emoji.Bounds) && toolbar.ClientRectangle.Contains(attach.Bounds) && attach.Right<=send.Left,"窄窗口未优先保留三个操作按钮");
                        chat.ClientSize=new Size(900,560); Application.DoEvents(); Check(sendHint.Visible,"恢复宽度后未恢复发送提示");
                        input.Text = String.Join("\n", Enumerable.Range(1, 40).Select(i => "第 " + i + " 行 / multiline")); Application.DoEvents(); input.Select(input.TextLength, 0); input.ScrollToCaret(); Point end = input.GetPositionFromCharIndex(input.TextLength - 1); Check(end.Y >= 0 && end.Y < input.Height, "多行文本无法滚动到末尾"); input.Clear();
                    }
                });
            }
            Console.WriteLine("RESULT " + passed + " passed, " + failed + " failed"); return failed == 0 ? 0 : 1;
        }
        private static void Preview(string data)
        {
            string[] paths = new[] { Path.Combine(data, "共享资料"), Path.Combine(data, "Design assets") };
            foreach (string path in paths) { Directory.CreateDirectory(path); File.WriteAllText(Path.Combine(path, "阅读说明.txt"), "只用于多目录浏览兼容性验证。", new System.Text.UTF8Encoding(false)); }
            Directory.CreateDirectory(Path.Combine(data, "待添加 A")); Directory.CreateDirectory(Path.Combine(data, "待添加 B"));
            new ToolsPreferences(Path.Combine(data, "profile")).SaveFolders(paths, true, false);
            using (ToolsWindow window = new ToolsWindow(-1, true, Path.Combine(data, "profile")))
            using (System.Windows.Forms.Timer exit = new System.Windows.Forms.Timer { Interval = 600000 })
            {
                ToolsService service = (ToolsService)typeof(ToolsWindow).GetField("service", BindingFlags.NonPublic | BindingFlags.Instance).GetValue(window);
                File.WriteAllText(Path.Combine(output, "preview-server.json"), new System.Web.Script.Serialization.JavaScriptSerializer().Serialize(new { port = service.Port, share = service.ShareCode }), new System.Text.UTF8Encoding(false));
                exit.Tick += delegate { window.Close(); }; exit.Start(); Application.Run(window);
            }
        }
    }
}
