using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static partial class ChatRegressionTests
    {
        private static int passed, failed;
        private static string root, output, selectedTest;
        [DllImport("user32.dll")] private static extern IntPtr SendMessage(IntPtr window, int message, IntPtr wparam, IntPtr lparam);
        [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern IntPtr SendMessage(IntPtr window, int message, IntPtr wparam, string text);
        [DllImport("user32.dll")] private static extern bool GetKeyboardState(byte[] keys);
        [DllImport("user32.dll")] private static extern bool SetKeyboardState(byte[] keys);
        [DllImport("user32.dll")] private static extern bool RegisterHotKey(IntPtr window, int id, uint modifiers, uint key);
        [DllImport("user32.dll")] private static extern bool UnregisterHotKey(IntPtr window, int id);
        [DllImport("user32.dll")] private static extern void keybd_event(byte key, byte scan, uint flags, UIntPtr extra);
        [StructLayout(LayoutKind.Sequential)] private struct GetTextOptions { internal uint Bytes, Flags, CodePage; internal IntPtr DefaultChar, UsedDefaultChar; }
        [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern IntPtr SendMessage(IntPtr window, int message, ref GetTextOptions options, System.Text.StringBuilder text);
        private static void Check(bool value, string message) { if (!value) throw new Exception(message); }
        private static void Run(string name, Action action) { if (selectedTest != null && selectedTest != name) return; try { action(); passed++; Console.WriteLine("PASS " + name); } catch (Exception error) { failed++; Console.WriteLine("FAIL " + name + ": " + error); } }
        private static object Field(object target, string name) { return target.GetType().GetField(name, BindingFlags.Instance | BindingFlags.NonPublic | BindingFlags.Public).GetValue(target); }
        private sealed class NativeReads : NativeWindow, IDisposable
        {
            internal int StreamOut;
            internal NativeReads(Control editor) { AssignHandle(editor.Handle); }
            protected override void WndProc(ref Message message) { if (message.Msg == 0x044A) StreamOut++; base.WndProc(ref message); }
            public void Dispose() { ReleaseHandle(); }
        }
        private static IEnumerable<Control> All(Control parent) { foreach (Control child in parent.Controls) { yield return child; foreach (Control nested in All(child)) yield return nested; } }
        private static void ShiftEnter(ChatEditor editor)
        {
            byte[] original = new byte[256]; Check(GetKeyboardState(original), "无法读取测试线程的键盘状态");
            byte[] shifted = (byte[])original.Clone(); shifted[16] = shifted[160] = 128; shifted[17] = shifted[18] = 0;
            try
            {
                Check(SetKeyboardState(shifted), "无法设置测试线程的 Shift 状态");
                SendMessage(editor.Handle, 0x0100, new IntPtr((int)Keys.Enter), new IntPtr(0x001C0001));
                SendMessage(editor.Handle, 0x0101, new IntPtr((int)Keys.Enter), new IntPtr(unchecked((int)0xC01C0001)));
            }
            finally { SetKeyboardState(original); }
            Application.DoEvents();
        }
        private static string NativeText(ChatEditor editor)
        {
            var text = new System.Text.StringBuilder(editor.TextLength + 1);
            var options = new GetTextOptions { Bytes = checked((uint)(editor.TextLength + 1) * 2), CodePage = 1200 };
            SendMessage(editor.Handle, 0x045E, ref options, text); return text.ToString();
        }
        private static Bitmap Render(Control control)
        {
            Bitmap image = new Bitmap(control.Width, control.Height); control.DrawToBitmap(image, new Rectangle(Point.Empty, image.Size)); return image;
        }
        private static string SaveClipboard()
        {
            for (int attempt = 0; attempt < 5; attempt++) { try { return Clipboard.ContainsText() ? Clipboard.GetText() : null; } catch (ExternalException) { System.Threading.Thread.Sleep(30); } }
            return null;
        }
        private static void RestoreClipboard(string text)
        {
            for (int attempt = 0; attempt < 5; attempt++) { try { if (text != null) Clipboard.SetText(text); else Clipboard.Clear(); return; } catch (ExternalException) { System.Threading.Thread.Sleep(30); } }
        }
        private static void SamePixels(Bitmap actual, Bitmap expected, string reason)
        {
            Check(actual.Size == expected.Size, reason + "：图片尺寸不同");
            for (int y = 0; y < actual.Height; y++) for (int x = 0; x < actual.Width; x++)
                if (actual.GetPixel(x, y) != expected.GetPixel(x, y)) throw new Exception(reason + "：像素不同 " + x + "," + y);
        }
        private static int RingPixels(BubbleHistory history, Rectangle preview, string snapshot)
        {
            using (var image = new Bitmap(history.Width, history.Height))
            {
                history.DrawToBitmap(image, history.ClientRectangle);
                if (snapshot != null) image.Save(Path.Combine(output, snapshot + ".png"), ImageFormat.Png);
                int centerX=preview.Left+preview.Width/2, centerY=preview.Top+preview.Height/2, white=0;
                int radius=(int)Math.Ceiling(25*history.DeviceDpi/96.0);
                for(int column=Math.Max(0,centerX-radius);column<Math.Min(image.Width,centerX+radius+1);column++)for(int row=Math.Max(0,centerY-radius);row<Math.Min(image.Height,centerY+radius+1);row++) {
                    Color pixel=image.GetPixel(column,row);if(pixel.R>235 && pixel.G>235 && pixel.B>235)white++;
                }
                return white;
            }
        }
        private static void CollapsedIncomingImages()
        {
            var store = new LocalStore(Path.Combine(root, "collapsed"));
            var settings = new AppSettings
            {
                AutoReceiveFiles = false, AutoCheckUpdates = false, Notifications = false,
                ReceiveFolder = Path.Combine(store.Root, "received")
            };
            var peer = new Peer
            {
                DeviceId = new string('6', 32), Endpoint = new IPEndPoint(IPAddress.Loopback, 24499),
                Login = "android", Nickname = "安卓 Android"
            };
            using (var node = new LanService(settings, 24498, true, "collapsed"))
            using (var main = new MainForm(node, store))
            {
                main.Show();
                main.OpenChat(peer);
                Application.DoEvents();
                var chat = main.ActiveChat;
                var history = (BubbleHistory)Field(chat, "history");
                main.WindowState = FormWindowState.Minimized;
                Application.DoEvents();
                Console.WriteLine("最小化时聊天区 " + history.ClientSize + "，动画开启=" + Motion.Enabled);
                var receive = typeof(MainForm).GetMethod("OnMessage", BindingFlags.Instance | BindingFlags.NonPublic);
                for (int packet = 1; packet <= 2; packet++)
                {
                    var message = new IncomingMessage
                    {
                        Peer = peer,
                        Record = new ChatRecord
                        {
                            PeerId = peer.Id, Sender = peer.Nickname, Packet = packet, Time = DateTime.Now,
                            Text = packet == 1 ? "先发文字" : "", State = "已收到"
                        }
                    };
                    if (packet == 2)
                    {
                        message.Files.Add(new Attachment
                            { Id = 0, Name = "照片.png", Size = 123, Sha256 = new string('a', 64) });
                        message.Files.Add(new Attachment
                            { Id = 1, Name = "photo.jpg", Size = 456, Sha256 = new string('b', 64) });
                    }
                    receive.Invoke(main, new object[] { message });
                    Application.DoEvents();
                }
                Check(chat.PendingFileCount == 2, "双图邀请没有完整进入接收队列");
                Check(store.History(peer.Id, 10).Single(row => row.Packet == 2).Transfers.Length == 2, "双图历史不完整");
                Check(((List<Rectangle>)Field(history, "bounds")).Count == history.Records.Length,
                    "最小化期间消息与气泡位置不同步");
                main.WindowState = FormWindowState.Normal;
                Application.DoEvents();
                history.Refresh();
                var hits = (List<Tuple<Rectangle, ChatRecord, int>>)Field(history, "fileHits");
                Check(history.Records.Length == 2 && hits.Where(hit => hit.Item2.Packet == 2)
                    .Select(hit => hit.Item3).SequenceEqual(new[] { 0, 1 }), "恢复后双图气泡或点击区域不完整");
                main.ExitApplication();
            }
            // 主窗最小化时系统可能保留 1 像素，另用实际控件覆盖高度归零的布局过程。
            using (var history = new BubbleHistory { Size = new Size(480, 0) })
            {
                history.CreateControl();
                Func<int, ChatRecord> message = packet => new ChatRecord
                {
                    Packet = packet, Text = "消息 Message " + packet, Time = DateTime.Today
                };
                history.SetRecords(Enumerable.Range(1, 30).Select(message));
                history.Height = 320;
                Check(-history.AutoScrollPosition.Y + 320 == history.AutoScrollMinSize.Height, "首次展开未到底部");
                history.Height = 0;
                history.Append(message(31));
                history.Height = 320;
                Check(-history.AutoScrollPosition.Y + 320 == history.AutoScrollMinSize.Height, "收起前在底部却未跟随新消息");

                history.AutoScrollPosition = new Point(0, 180);
                history.Height = 0;
                Check(history.IsHandleCreated && history.ClientSize.Height == 0, "聊天控件未实际收起到零高度");
                history.Append(message(32));
                history.Height = 320;
                int unseen = (int)Field(history, "unseen");
                Console.WriteLine("零高度收信后阅读偏移 " + -history.AutoScrollPosition.Y + "，新消息 " + unseen);
                Check(history.AutoScrollPosition.Y == -180 && unseen == 1, "零高度还原后丢失阅读位置或新消息计数");
            }
        }
        private static void MediaProgressStages()
        {
            string folder=Directory.CreateDirectory(Path.Combine(root,"media-progress")).FullName;
            string source=Path.Combine(folder,"进度 English.png");
            using(var image=new Bitmap(320,180)){using(var graphics=Graphics.FromImage(image))graphics.Clear(Color.FromArgb(55,75,95));image.Save(source,ImageFormat.Png);}
            foreach(bool dark in new[]{false,true})using(var host=new Form {ClientSize=new Size(510,640)})using(var history=new BubbleHistory {Dock=DockStyle.Fill})
            {
                Theme.Change(dark,"blue");host.Controls.Add(history);host.Show();Application.DoEvents();
                var waiting=new FileTransferState{Id=0,Name=Path.GetFileName(source),LocalPath=source,Size=455L*1048576,Status="等待对方接收"};
                var current=new FileTransferState{Id=1,Name=waiting.Name,LocalPath=source,Size=430L*1048576,Status="发送中",Percent=42,BytesPerSecond=1572864};
                var record=new ChatRecord{PeerId="media-progress",Packet=12,Text="",Sender="测试设备",Outgoing=true,Time=DateTime.Now,State="已送达",HasAttachments=true,Transfers=new[]{waiting,current}};
                history.SetRecords(new[]{record});history.Refresh();var previews=(Dictionary<string,Bitmap>)Field(history,"previews");
                var deadline=Stopwatch.StartNew();while(!previews.ContainsKey(source)&&deadline.ElapsedMilliseconds<5000){Application.DoEvents();System.Threading.Thread.Sleep(10);}
                Check(previews.ContainsKey(source)&&previews[source]!=null,"媒体预览未就绪");history.Refresh();
                var media=(List<Tuple<Rectangle,string>>)Field(history,"mediaHits");Check(media.Count==2,"双文件没有同时绘制");
                Rectangle first=media[0].Item1,second=media[1].Item1;
                Check(BubbleHistory.FileProgressLabel(waiting).StartsWith("0% · 等待对方接收") && RingPixels(history,first,null)==0,"ACK 或等待状态覆盖了实际进度");
                Check(BubbleHistory.FileProgressLabel(current).StartsWith("42% · 1.5 MB/s") && RingPixels(history,second,null)>10,"传输中的百分比、速率或进度环消失");
                current.SetOutgoingProgress(100,"已发送，等待校验保存",0);history.Delivery(record);history.Refresh();
                Check(BubbleHistory.FileProgressLabel(current).StartsWith("100% · 等待对方保存")
                    && !BubbleHistory.FileProgressLabel(current).Contains("/s")
                    && RingPixels(history, second, "progress-" + (dark ? "dark" : "light")) > 35,
                    "100% 等待确认时错画播放按钮、大小或假速度");
                current.SetOutgoingProgress(100,"对方已校验保存",0);history.Delivery(record);history.Refresh();
                Check(BubbleHistory.FileProgressLabel(current).StartsWith("100% · 对方已保存") && RingPixels(history,second,null)==0,"已确认保存仍在转圈或丢失最终进度");
                Check(!current.SetOutgoingProgress(27,"重新发送中",2048) && current.DisplayPercent==27 && current.Percent==100,"重收瞬时进度改写了原保存确认");
                var store=new LocalStore(Path.Combine(folder,dark?"dark":"light"));store.Append(record);
                var saved=store.History(record.PeerId,1).Single().Transfers[1];Check(saved.DisplayStatus()=="对方已校验保存"&&saved.DisplayPercent==100,"重启后出现伪造的活跃重收");
                Check(!current.SetOutgoingProgress(27,FileTransferState.ReplayInterrupted,0) && current.DisplayStatus()=="对方已校验保存" && current.DisplayPercent==100,"重收中断覆盖了原有完成态");
                current.SetOutgoingProgress(100,"已发送，等待校验保存",0);current.Session="previous";
                Check(!FileTransferState.ActiveStage(current.DisplayStatus()) && BubbleHistory.FileProgressLabel(current).Contains("保存未确认"),"历史等待确认被当作活跃或已保存");
                Check(FileTransferState.ActiveStage("正在校验") && !FileTransferState.ActiveStage("传输中断或保存确认未送达"),"校验和中断的活动状态混淆");
            }
        }
        private static void MissingMediaLayoutRegression()
        {
            string folder = Directory.CreateDirectory(Path.Combine(root, "missing-media-layout")).FullName;
            string path = Path.Combine(folder, "外部移走 中文 English.png");
            using (var image = new Bitmap(160, 420)) { using (Graphics graphics = Graphics.FromImage(image)) graphics.Clear(Color.SteelBlue); image.Save(path, ImageFormat.Png); }
            foreach (bool dark in new[] { false, true }) using (var host = new Form { ClientSize = new Size(650, 450) }) using (var history = new BubbleHistory { Dock = DockStyle.Fill })
            {
                Theme.Configure(dark, "blue"); host.Controls.Add(history); host.Show();
                var missing = new HashSet<string>(StringComparer.OrdinalIgnoreCase); history.IsPathMissing = local => missing.Contains(local);
                var record = new ChatRecord { PeerId = "media-missing", Packet = 1, Text = "", Time = DateTime.Now, Transfers = new[] { new FileTransferState { Id = 0, Name = Path.GetFileName(path), LocalPath = path, Size = 32768, Status = "已保存", Percent = 100 } } };
                ChatRecord[] rows = new[] { record }.Concat(Enumerable.Range(0, 40).Select(index => new ChatRecord { PeerId = record.PeerId, Packet = index + 2, Text = "正在阅读的旧消息 中文 English " + index, Time = DateTime.Now })).ToArray();
                history.SetRecords(rows); typeof(BubbleHistory).GetMethod("LoadPreview", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(history, new object[] { path });
                var clock = Stopwatch.StartNew(); while (!((Dictionary<string, Bitmap>)Field(history, "previews")).ContainsKey(path) && clock.ElapsedMilliseconds < 5000) { Application.DoEvents(); System.Threading.Thread.Sleep(10); }
                Check(((Dictionary<string, Bitmap>)Field(history, "previews")).ContainsKey(path), "媒体回归缩略图没有就绪");
                int mediaHeight = ((List<Rectangle>)Field(history, "bounds"))[0].Height;
                history.AutoScrollPosition = new Point(0, mediaHeight + 180); history.Refresh();
                MethodInfo top = typeof(BubbleHistory).GetMethod("TopAnchor", BindingFlags.Instance | BindingFlags.NonPublic); var before = (Tuple<ChatRecord, int>)top.Invoke(history, null);
                missing.Add(path); history.NotifyLocalFilesChanged(new[] { path }); history.Refresh(); var after = (Tuple<ChatRecord, int>)top.Invoke(history, null);
                Check(before.Item1 == after.Item1 && Math.Abs(before.Item2 - after.Item2) <= 1, "缺失媒体退回文件卡打断阅读位置");
                Check(((List<Rectangle>)Field(history, "bounds"))[0].Height < mediaHeight && !((Dictionary<string, Bitmap>)Field(history, "previews")).ContainsKey(path), "媒体缺失没有重排高度或清除缩略图");
                Check(history.FileProgressLabel(record, record.Transfers[0]) == "本机文件已删除 · 32.0 KB", "缺失媒体状态标签错误");
                missing.Remove(path); history.NotifyLocalFilesChanged(new[] { path }); history.Refresh(); after = (Tuple<ChatRecord, int>)top.Invoke(history, null);
                Check(before.Item1 == after.Item1 && Math.Abs(before.Item2 - after.Item2) <= 1 && history.EffectiveStatus(record, record.Transfers[0]) == "已保存", "媒体恢复打断阅读位置或未恢复状态");
                record.Transfers[0].LocalPath = "saved"; record.Transfers[0].Status = "已保存"; int queries = 0; history.IsPathMissing = local => { queries++; return true; };
                history.SetRecords(new[] { record }); history.Refresh(); Check(queries == 0 && history.FileProgressLabel(record, record.Transfers[0]).StartsWith("100% · 已保存"), "非绝对路径烟测占位符参与缺失检测");
                host.Close();
            }
            Theme.Configure(false, "blue");
        }
        private static void FirstContextMenuPlacement()
        {
            foreach (bool dark in new[] { false, true })
            using (var host = new Form { StartPosition = FormStartPosition.Manual, Bounds = new Rectangle(80, 80, 650, 600) })
            using (var history = new BubbleHistory { Dock = DockStyle.Fill })
            {
                Theme.Change(dark, "blue");
                history.DeleteRequested += selectedRecords => { };
                history.ForwardRequested += record => { };
                host.Top = Math.Max(0, Screen.PrimaryScreen.WorkingArea.Bottom - 650);
                host.Controls.Add(history); host.Show(); Application.DoEvents();
                string file = Path.Combine(root, "菜单 中文 English.txt"); File.WriteAllText(file, "菜单回归");
                var records = new[] {
                    new ChatRecord { Text = "首次右键 中文 English", Time = DateTime.Now },
                    new ChatRecord { Text = "附件", Time = DateTime.Now, HasAttachments = true, LocalFiles = new[] { file } },
                    new ChatRecord { Text = "", Time = DateTime.Now },
                    new ChatRecord { Text = new string('长', 400), Time = DateTime.Now }
                };
                history.SetRecords(records);
                Point anchor = history.PointToScreen(new Point(260, history.ClientSize.Height - 40));
                foreach (int index in new[] { 0, 1, 2, 3, 0, 1 })
                {
                    history.GetType().GetField("selected", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(history, index);
                    Rectangle first = Rectangle.Empty;
                    for (int attempt = 0; attempt < 2; attempt++)
                    {
                        SendMessage(history.Handle, 0x007B, history.Handle, new IntPtr((anchor.Y << 16) | (anchor.X & 0xFFFF)));
                        Application.DoEvents();
                        ContextMenuStrip menu = history.ContextMenuStrip;
                        Check(menu.Visible, "右键菜单未打开");
                        Console.WriteLine("MENU record=" + index + " attempt=" + attempt + " anchor=" + anchor + " bounds=" + menu.Bounds);
                        if (attempt == 0) first = menu.Bounds;
                        else Check(first == menu.Bounds, "首次菜单与第二次位置或尺寸不同：" + first + " / " + menu.Bounds);
                        using (Bitmap image = Render(menu)) image.Save(Path.Combine(output, "context-menu-" + dark + "-" + index + "-" + attempt + ".png"));
                        menu.Close();
                    }
                    if (index == 3) history.BeginSelection();
                }
                host.Close();
            }
        }
        private static void MainHotkeyRegression()
        {
            Keys hotkey = Keys.Control | Keys.Alt | Keys.F9;
            Check(MainForm.ValidMainWindowHotkey(hotkey) && !MainForm.ValidMainWindowHotkey(Keys.A) &&
                !MainForm.ValidMainWindowHotkey(Keys.Control | Keys.Alt | Keys.F12) &&
                !MainForm.ValidMainWindowHotkey(Keys.Control | Keys.Alt | Keys.Delete) &&
                !MainForm.ValidMainWindowHotkey(Keys.Control | Keys.KeyCode), "快捷键校验边界错误");
            var store = new LocalStore(Path.Combine(root, "hotkey"));
            AppSettings settings = store.LoadSettings();
            Check(settings.MainWindowHotkey == 0 && !settings.DiagnosticsEnabled, "缺字段默认值错误");
            settings.ReceiveFolder = Path.Combine(store.Root, "received"); settings.Notifications = false;
            Directory.CreateDirectory(settings.ReceiveFolder);
            foreach (bool dark in new[] { false, true })
            {
            Theme.Change(dark, "blue");
            using (var dialog = new SettingsDialog(settings, store.Root, 2425))
            {
                dialog.Show(); Application.DoEvents();
                TextBox input = All(dialog).OfType<TextBox>().Single(control => control.AccessibleName == "打开主窗口快捷键");
                input.Focus();
                Message message = Message.Create(input.Handle, 0x100, IntPtr.Zero, IntPtr.Zero);
                typeof(SettingsDialog).GetMethod("ProcessCmdKey", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(dialog, new object[] { message, hotkey });
                Check(input.Text.Contains("F9"), "组合键录入未显示");
                using (Bitmap image = Render(dialog)) image.Save(Path.Combine(output, "hotkey-settings-" + dark + ".png"));
                All(dialog).OfType<Button>().Single(button => button.Text == "保存").PerformClick();
                Check(dialog.Value.MainWindowHotkey == (int)hotkey && !dialog.Value.DiagnosticsEnabled, "设置未保存或误开启诊断");
                settings = dialog.Value; store.SaveSettings(settings);
            }
            }
            settings = store.LoadSettings();
            Check(settings.MainWindowHotkey == (int)hotkey, "重启丢失快捷键");
            using (var network = new LanService(settings, 24498, true, "hotkey"))
            using (var main = new MainForm(network, store))
            using (var other = new Form { Text = "快捷键回归焦点窗口" })
            {
                main.Show(); other.Show(); Application.DoEvents();
                Check((Keys)Field(main, "registeredMainHotkey") == hotkey, "启动未注册快捷键");
                Check(RegisterHotKey(other.Handle, 1201, 3, (uint)Keys.F10), "冲突测试组合被占用");
                try { Check(main.SetMainWindowHotkey(Keys.Control | Keys.Alt | Keys.F10) != null && (Keys)Field(main, "registeredMainHotkey") == hotkey, "注册冲突未保留旧组合"); }
                finally { UnregisterHotKey(other.Handle, 1201); }
                foreach (bool hidden in new[] { true, false })
                {
                    if (hidden) main.Hide(); else main.WindowState = FormWindowState.Minimized;
                    other.Activate(); Application.DoEvents();
                    keybd_event((byte)Keys.ControlKey, 0, 0, UIntPtr.Zero); keybd_event((byte)Keys.Menu, 0, 0, UIntPtr.Zero);
                    try { keybd_event((byte)Keys.F9, 0, 0, UIntPtr.Zero); keybd_event((byte)Keys.F9, 0, 2, UIntPtr.Zero); }
                    finally { keybd_event((byte)Keys.Menu, 0, 2, UIntPtr.Zero); keybd_event((byte)Keys.ControlKey, 0, 2, UIntPtr.Zero); }
                    var clock = Stopwatch.StartNew();
                    while ((!main.Visible || main.WindowState == FormWindowState.Minimized) && clock.ElapsedMilliseconds < 1500) { Application.DoEvents(); System.Threading.Thread.Sleep(10); }
                    Check(main.Visible && main.WindowState != FormWindowState.Minimized, "真实快捷键未恢复隐藏/最小化主窗");
                }
                Check(main.SetMainWindowHotkey(Keys.None) == null, "清除失败");
                Check(RegisterHotKey(other.Handle, 1202, 3, (uint)Keys.F9), "清除后未释放组合"); UnregisterHotKey(other.Handle, 1202);
                Check(main.SetMainWindowHotkey(hotkey) == null, "恢复组合失败");
                using (var timer = new Timer { Interval = 50 })
                {
                    timer.Tick += delegate {
                        SettingsDialog dialog = Application.OpenForms.OfType<SettingsDialog>().FirstOrDefault();
                        if (dialog == null) return;
                        timer.Stop();
                        Check((Keys)Field(main, "registeredMainHotkey") == Keys.None, "设置录入时未释放快捷键");
                        dialog.DialogResult = DialogResult.Cancel;
                    };
                    timer.Start(); main.OpenSettings();
                }
                Check((Keys)Field(main, "registeredMainHotkey") == hotkey, "取消设置未恢复快捷键");
                using (var timer = new Timer { Interval = 50 })
                {
                    timer.Tick += delegate {
                        SettingsDialog dialog = Application.OpenForms.OfType<SettingsDialog>().FirstOrDefault();
                        if (dialog == null) return;
                        timer.Stop();
                        All(dialog).OfType<TextBox>().Single(control => control.AccessibleName == "昵称").Text = "修改其他设置";
                        All(dialog).OfType<Button>().Single(button => button.Text == "保存").PerformClick();
                    };
                    timer.Start(); main.OpenSettings();
                }
                Check(store.LoadSettings().MainWindowHotkey == (int)hotkey && (Keys)Field(main, "registeredMainHotkey") == hotkey, "保存其他设置覆盖快捷键");
                main.ExitApplication(); Application.DoEvents();
                Check(RegisterHotKey(other.Handle, 1203, 3, (uint)Keys.F9), "退出后未释放组合"); UnregisterHotKey(other.Handle, 1203);
            }
        }
        private static void RelatedMenuPlacement()
        {
            var store = new LocalStore(Path.Combine(root, "other-menus"));
            var settings = new AppSettings { CloseToTray = false, Notifications = false,
                Conversations = new[] { new SavedConversation { Endpoint = "127.0.0.1:35497", Login = "menus", Nickname = "菜单测试" } } };
            using (var network = new LanService(settings, 35496, true, "menus"))
            using (var main = new MainForm(network, store))
            {
                main.Show(); main.OpenChat(network.Peers.Single()); Application.DoEvents();
                Button button = All(main.ActiveChat).OfType<Button>().Single(control => control.AccessibleName == "会话菜单");
                button.PerformClick(); Application.DoEvents();
                var menu = (ContextMenuStrip)Field(main.ActiveChat, "chatMenu");
                Rectangle first = menu.Bounds; menu.Close();
                button.PerformClick(); Application.DoEvents();
                Check(menu.Bounds == first, "会话菜单首次位置/尺寸不一致：" + first + " / " + menu.Bounds); menu.Close();
                foreach (string name in new[] { "mainMenu", "conversationMenu" })
                {
                    Rectangle original = Rectangle.Empty;
                    for (int attempt = 0; attempt < 2; attempt++)
                    {
                        if (name == "mainMenu") All(main).OfType<Button>().Single(control => control.AccessibleName == "菜单").PerformClick();
                        else main.ShowConversationMenu(network.Peers.Single());
                        Application.DoEvents();
                        var popup = (ContextMenuStrip)Field(main, name);
                        if (attempt == 0) original = popup.Bounds;
                        else Check(popup.Bounds == original, name + " 首次位置不一致");
                        popup.Close();
                    }
                }
                TextBox input = All(main).OfType<TextBox>().Single(control => control.AccessibleName == "查找联系人");
                Point anchor = input.PointToScreen(new Point(input.Width - 4, 4));
                SendMessage(input.Handle, 0x007B, input.Handle, new IntPtr((anchor.Y << 16) | (anchor.X & 0xFFFF)));
                Application.DoEvents(); Rectangle inputFirst = input.ContextMenuStrip.Bounds; input.ContextMenuStrip.Close();
                SendMessage(input.Handle, 0x007B, input.Handle, new IntPtr((anchor.Y << 16) | (anchor.X & 0xFFFF)));
                Application.DoEvents(); Check(input.ContextMenuStrip.Bounds == inputFirst, "输入框菜单首次位置不一致"); input.ContextMenuStrip.Close();
                main.ExitApplication();
            }
        }
        private static void MainHotkeyEdges()
        {
            Keys original = Keys.Control | Keys.Alt | Keys.F9, replacement = Keys.Control | Keys.Alt | Keys.F10;
            var store = new LocalStore(Path.Combine(root, "hotkey-edges"));
            var settings = new AppSettings { MainWindowHotkey = (int)original, DiagnosticsEnabled = true,
                Notifications = false, CloseToTray = false, ReceiveFolder = Path.Combine(store.Root, "received") };
            Directory.CreateDirectory(settings.ReceiveFolder); store.SaveSettings(settings);
            using (var holder = new Form())
            {
                holder.Show();
                Check(RegisterHotKey(holder.Handle, 1301, 3, (uint)Keys.F9), "测试组合已被外部占用");
                try
                {
                    using (var network = new LanService(settings, 35495, true, "hotkey-conflict"))
                    using (var main = new MainForm(network, store))
                    {
                        main.Show(); main.NetworkStarted(); Application.DoEvents();
                        Check(((Label)Field(main, "status")).Text.Contains("快捷键"), "启动冲突被在线人数覆盖");
                        main.ExitApplication();
                    }
                }
                finally { UnregisterHotKey(holder.Handle, 1301); }
            }
            using (var network = new LanService(settings, 35495, true, "hotkey-edges"))
            using (var main = new MainForm(network, store))
            {
                main.Show(); Application.DoEvents();
                Action<Action<SettingsDialog>> edit = action => {
                    Exception failure = null;
                    using (var timer = new Timer { Interval = 60 })
                    {
                        timer.Tick += delegate {
                            var dialog = Application.OpenForms.OfType<SettingsDialog>().FirstOrDefault();
                            if (dialog == null) return;
                            timer.Stop();
                            try { action(dialog); }
                            catch (Exception error) { failure = error; dialog.DialogResult = DialogResult.Cancel; }
                        };
                        timer.Start(); main.OpenSettings();
                    }
                    if (failure != null) throw failure;
                };
                edit(dialog => {
                    var input = All(dialog).OfType<TextBox>().Single(control => control.AccessibleName == "打开主窗口快捷键");
                    dialog.Activate(); input.Focus(); Application.DoEvents();
                    Check(input.Focused, "快捷键输入框没有取得焦点");
                    SendKeys.SendWait("^%{F10}"); Application.DoEvents();
                    Check(input.Text.Contains("F10") && input.Text.Contains("Ctrl") && input.Text.Contains("Alt"), "真实按键录入未保留组合：" + input.Text + " focus=" + input.Focused);
                    All(dialog).OfType<Button>().Single(button => button.Text == "保存").PerformClick();
                });
                Check(network.Settings.MainWindowHotkey == (int)replacement && store.LoadSettings().DiagnosticsEnabled, "替换快捷键丢失设置");
                using (var blockedFile = new FileStream(Path.Combine(store.Root, "settings.json.tmp"), FileMode.Create, FileAccess.ReadWrite, FileShare.None))
                {
                    edit(dialog => {
                        All(dialog).OfType<Button>().Single(button => button.AccessibleName == "清除主窗口快捷键").PerformClick();
                        All(dialog).OfType<Button>().Single(button => button.Text == "保存").PerformClick();
                    });
                    Check((Keys)Field(main, "registeredMainHotkey") == replacement && store.LoadSettings().MainWindowHotkey == (int)replacement, "写盘失败未恢复原快捷键");
                }
                edit(dialog => {
                    All(dialog).OfType<Button>().Single(button => button.AccessibleName == "清除主窗口快捷键").PerformClick();
                    All(dialog).OfType<Button>().Single(button => button.Text == "保存").PerformClick();
                });
                Check(store.LoadSettings().MainWindowHotkey == 0 && (Keys)Field(main, "registeredMainHotkey") == Keys.None, "清除未写盘或未释放");
                main.ExitApplication();
            }
            settings.MainWindowHotkey = Int32.MaxValue;
            using (var dialog = new SettingsDialog(settings, store.Root, 2425))
            {
                dialog.Show(); Application.DoEvents();
                All(dialog).OfType<Button>().Single(button => button.Text == "保存").PerformClick();
                Check(dialog.Value != null && dialog.Value.MainWindowHotkey == 0, "损坏的快捷键阻止保存其他设置");
            }
        }
        private static void SettingsHotkeyFailureAtomicity()
        {
            foreach(bool dark in new[]{false,true}) {
                Theme.Configure(dark,"blue");
                string folder=Path.Combine(root,"hotkey-atomic-"+dark);
                var settings=new AppSettings {Nickname="原昵称",ReceiveFolder=Path.Combine(folder,"received"),MainWindowHotkey=(int)(Keys.Control|Keys.Alt|Keys.F9),BatchFileLimit=200,PendingFileLimit=300};
                SettingsDialog dialog=null;AppSettings duringApply=null;int attempts=0;
                using(dialog=new SettingsDialog(settings,folder,2425,applyHotkey:keys=>{attempts++;duringApply=dialog.Value;return "快捷键已被其他程序占用";})) {
                    dialog.Show();Application.DoEvents();
                    All(dialog).OfType<TextBox>().Single(control=>control.AccessibleName=="昵称").Text="失败时的候选昵称";
                    All(dialog).OfType<TextBox>().Single(control=>control.AccessibleName=="单批文件上限（100–50000）").Text="400";
                    All(dialog).OfType<Button>().Single(button=>button.Text=="保存").PerformClick();
                    Check(attempts==1&&duringApply==null&&dialog.Value==null,"热键失败暴露了未提交候选配置");
                    Check(dialog.DialogResult==DialogResult.None&&dialog.Visible,"热键失败关闭了设置窗口");
                    Check(All(dialog).Single(control=>control.AccessibleName=="设置错误").Text.Contains("占用"),"冲突提示丢失");
                    All(dialog).OfType<Button>().Single(button=>button.Text=="取消").PerformClick();
                    Check(dialog.Value==null&&dialog.DialogResult==DialogResult.Cancel,"失败后取消仍留下候选配置");dialog.Close();
                }
                Check(settings.Nickname=="原昵称"&&settings.BatchFileLimit==200&&settings.PendingFileLimit==300,"失败或取消修改了原设置");
            }
        }
        private static void SettingsHotkeyRetryAtomicity()
        {
            foreach(bool dark in new[]{false,true}) {
                Theme.Configure(dark,"blue");string folder=Path.Combine(root,"hotkey-retry-"+dark);
                var settings=new AppSettings {Nickname="原昵称",ReceiveFolder=Path.Combine(folder,"received"),MainWindowHotkey=(int)(Keys.Control|Keys.Alt|Keys.F10),BatchFileLimit=200,PendingFileLimit=300};
                SettingsDialog dialog=null;int attempts=0;bool unpublished=true;AppSettings closing=null;Exception failure=null;
                using(dialog=new SettingsDialog(settings,folder,2425,applyHotkey:keys=>{attempts++;unpublished&=dialog.Value==null;return attempts==1?"快捷键已被其他程序占用":null;}))
                using(var timer=new Timer {Interval=40}) {
                    dialog.FormClosing+=delegate {if(dialog.DialogResult==DialogResult.OK)closing=dialog.Value;};
                    timer.Tick+=delegate {
                        timer.Stop();
                        try {
                            Button save=All(dialog).OfType<Button>().Single(button=>button.Text=="保存");save.PerformClick();
                            Check(dialog.Value==null&&dialog.DialogResult==DialogResult.None,"首次冲突已提交设置");
                            All(dialog).OfType<TextBox>().Single(control=>control.AccessibleName=="昵称").Text="重试后保存";
                            All(dialog).OfType<TextBox>().Single(control=>control.AccessibleName=="单批文件上限（100–50000）").Text="500";
                            All(dialog).OfType<TextBox>().Single(control=>control.AccessibleName=="待处理文件上限（100–50000）").Text="700";
                            save.PerformClick();
                            Check(dialog.DialogResult==DialogResult.OK,"第二次热键成功仍未提交："+All(dialog).Single(control=>control.AccessibleName=="设置错误").Text);
                        } catch(Exception error) {failure=error;dialog.DialogResult=DialogResult.Cancel;}
                    };
                    timer.Start();DialogResult result=dialog.ShowDialog();
                    if(failure!=null)throw failure;
                    Check(result==DialogResult.OK&&attempts==2&&unpublished,"热键验证之前发布了 Value");
                    Check(closing!=null&&ReferenceEquals(closing,dialog.Value)&&closing.Nickname=="重试后保存"&&closing.BatchFileLimit==500&&closing.PendingFileLimit==700&&closing.MainWindowHotkey==settings.MainWindowHotkey,"关闭时的候选配置不完整或仍是失败的旧值");
                    Check(settings.Nickname=="原昵称"&&settings.BatchFileLimit==200,"成功提交修改了传入的设置对象");
                }
            }
        }
        private static void StartupUpgradeEdges()
        {
            string folder = Path.Combine(root, "startup-upgrade"), links = Path.Combine(folder, "links");
            var store = new LocalStore(Path.Combine(folder, "profile"));
            var settings = new AppSettings { CloseToTray = false, Notifications = false, StartWithWindows = true, ReceiveFolder = Path.Combine(folder, "received"), DarkMode = true, Accent = "slate", GuestLifetimeMinutes = 120 };
            Directory.CreateDirectory(links); store.SaveSettings(settings);
            var startup = new WindowsStartup(links, Application.ExecutablePath, store.Root, 35493, true);
            byte[] foreign = System.Text.Encoding.UTF8.GetBytes("外部同名快捷方式");
            File.WriteAllBytes(startup.ShortcutPath, foreign);
            using (var network = new LanService(settings, 35493, true, "startup-upgrade"))
            using (var main = new MainForm(network, store, startup))
            {
                main.Show(); main.NetworkStarted(); Application.DoEvents();
                Check(((Label)Field(main, "status")).Text.Contains("开机自启动更新失败"), "迁移失败被在线状态覆盖");
                Check(File.ReadAllBytes(startup.ShortcutPath).SequenceEqual(foreign), "覆盖外部启动项");
                bool displayed = false;
                using (var timer = new Timer { Interval = 50 })
                {
                    timer.Tick += delegate {
                        var dialog = Application.OpenForms.OfType<SettingsDialog>().FirstOrDefault();
                        if (dialog == null) return;
                        timer.Stop(); displayed = All(dialog).OfType<ToggleSwitch>().Single(control => control.AccessibleName == "开机自启动").Checked;
                        dialog.DialogResult = DialogResult.Cancel;
                    };
                    timer.Start(); main.OpenSettings();
                }
                Check(displayed && store.LoadSettings().StartWithWindows, "迁移失败丢失原开启意愿");
                main.ExitApplication();
            }
            File.Delete(startup.ShortcutPath);
            settings.StartWithWindows = false;
            using (var network = new LanService(settings, 35493, true, "startup-disabled"))
            using (var main = new MainForm(network, store, startup))
                Check(!File.Exists(startup.ShortcutPath), "原来关闭却自动创建了启动项");
            string sends = Directory.CreateDirectory(Path.Combine(folder, "send-to")).FullName;
            string oldExe = Path.Combine(folder, "FeiQ-old.exe"), newExe = Application.ExecutablePath;
            File.Copy(newExe, oldExe);
            WindowsShare.Install(sends, newExe, store.Root, 35493, true);
            string sendLink = Path.Combine(sends, "飞Q.lnk");
            Check(!File.Exists(sendLink), "未安装发送到入口却自动创建");
            WindowsShare.Install(sends, oldExe, store.Root, 35493);
            File.Delete(oldExe);
            WindowsShare.Install(sends, newExe, store.Root, 35494, true);
            object shell = Activator.CreateInstance(Type.GetTypeFromProgID("WScript.Shell", true)), link = null;
            try
            {
                link = shell.GetType().InvokeMember("CreateShortcut", BindingFlags.InvokeMethod, null, shell, new object[] { sendLink });
                string target = (string)link.GetType().InvokeMember("TargetPath", BindingFlags.GetProperty, null, link, null);
                string arguments = (string)link.GetType().InvokeMember("Arguments", BindingFlags.GetProperty, null, link, null);
                Check(String.Equals(target, newExe, StringComparison.OrdinalIgnoreCase) && arguments.EndsWith("--port 35494 --send"), "发送到未迁移路径/端口");
            }
            finally { if (link != null) Marshal.FinalReleaseComObject(link); Marshal.FinalReleaseComObject(shell); }
            byte[] migrated = File.ReadAllBytes(sendLink);
            WindowsShare.Install(sends, newExe, Path.Combine(folder, "other-profile"), 35495, true);
            Check(migrated.SequenceEqual(File.ReadAllBytes(sendLink)), "迁移覆盖了其他资料目录的入口");
            WindowsShare.Install(sends, newExe, store.Root, 35494, true);
            Check(migrated.SequenceEqual(File.ReadAllBytes(sendLink)), "重复启动不必要地重写快捷方式");
        }
    }
}
