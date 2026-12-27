using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static class UiInteractionTests
    {
        private static int passed, failed;
        private static string root, output;
        [DllImport("user32.dll")]
        private static extern int GetWindowLong(IntPtr window, int index);
        [DllImport("user32.dll")] private static extern IntPtr SendMessage(IntPtr window, int message, IntPtr wparam, IntPtr lparam);
        private static void Check(bool value, string message) { if (!value) throw new Exception(message); }
        private static void Run(string name, Action action) { try { action(); passed++; Console.WriteLine("PASS " + name); } catch (Exception error) { failed++; Console.WriteLine("FAIL " + name + ": " + error); } }
        private static IEnumerable<Control> All(Control parent) { yield return parent; foreach(Control child in parent.Controls) foreach(Control nested in All(child)) yield return nested; }
        private static int Port() { TcpListener listener=new TcpListener(IPAddress.Loopback,0); listener.Start(); int port=((IPEndPoint)listener.LocalEndpoint).Port; listener.Stop(); return port; }
        private static Peer Contact(string login) { return new Peer { Endpoint=new IPEndPoint(IPAddress.Loopback,24791),Login=login,Nickname=login=="peer"?"中文 English 很长的联系人昵称":"Second contact",Avatar="builtin:2" }; }
        private static LanService Node(LocalStore store) { return new LanService(new AppSettings {AutoReceiveFiles=false,Notifications=false,CloseToTray=false,ReceiveFolder=Path.Combine(store.Root,"received")},Port(),true,"ui-interaction"); }
        private static void Pump(int milliseconds) { Stopwatch timer=Stopwatch.StartNew(); do { Application.DoEvents(); Thread.Sleep(5); } while(timer.ElapsedMilliseconds<milliseconds); }
        private static void Mouse(Control control, int message, Point point) { SendMessage(control.Handle,message,new IntPtr(message==0x201?1:0),new IntPtr(unchecked((point.Y<<16)|(point.X&65535)))); }
        private static void Event(Control control, string name, EventArgs args) { control.GetType().GetMethod(name,BindingFlags.Instance|BindingFlags.NonPublic).Invoke(control,new object[]{args}); }
        private static void SetCursor(Control control) { SendMessage(control.Handle,0x20,control.Handle,new IntPtr(0x02000001)); }
        private static Bitmap Snapshot(Control control) { Bitmap image=new Bitmap(control.Width,control.Height); control.DrawToBitmap(image,new Rectangle(Point.Empty,image.Size)); return image; }
        private static void Render(Control control, string name) { using(Bitmap image=Snapshot(control))image.Save(Path.Combine(output,name+".png"),ImageFormat.Png); }
        private static void WaitForHistory(Func<bool> ready, string reason)
        {
            Stopwatch watch = Stopwatch.StartNew();
            while (!ready() && watch.ElapsedMilliseconds < 10000) Pump(10);
            Check(ready(), reason);
        }

        private static void Fill(MainForm main)
        {
            Peer peer=Contact("peer"); main.OpenChat(peer);
            All(main).OfType<ConversationList>().Single(c => c.AccessibleName == "会话列表").SetItems(new[] {
                new ConversationList.Item {Peer=peer,Preview="你：中文 English 😀 长消息预览",Unread=123,Time=DateTime.Now},
                new ConversationList.Item {Peer=Contact("second"),Preview="第二个联系人 · 离线",Time=DateTime.Now}
            });
            main.ActiveChat.Append(new ChatRecord {PeerId=peer.Id,Packet=1,Text="中文 English 界面交互检查\n头像可打开资料，标题及周围空白不触发。",Time=DateTime.Now});
            All(main).OfType<ChatEditor>().Single().Text="第一行草稿\nSecond line English";
        }
        private static int ProfileClicks(Control control)
        {
            int opened=0;
            using(System.Windows.Forms.Timer timer=new System.Windows.Forms.Timer {Interval=20}) {
                timer.Tick+=delegate { ContactProfileDialog dialog=Application.OpenForms.OfType<ContactProfileDialog>().FirstOrDefault(); if(dialog==null)return; opened++; dialog.Close(); };
                timer.Start(); Event(control,"OnClick",EventArgs.Empty); timer.Stop();
            }
            return opened;
        }
        [STAThread] public static int Main(string[] args)
        {
            root=Path.GetFullPath(args[0]); output=Path.GetFullPath(args[1]);
            Application.SetUnhandledExceptionMode(UnhandledExceptionMode.ThrowException); Application.EnableVisualStyles(); Application.SetCompatibleTextRenderingDefault(false);
            if(args.Length>2&&args[2]=="preview") {
                Theme.Configure(false,"rose"); LocalStore preview=new LocalStore(Path.Combine(root,"preview"));
                using(LanService node=Node(preview)) using(MainForm main=new MainForm(node,preview)) using(System.Windows.Forms.Timer timeout=new System.Windows.Forms.Timer {Interval=600000}) {
                    main.Text="飞Q · 界面交互验证（隔离资料）"; main.Shown+=delegate {Fill(main);}; timeout.Tick+=delegate {main.ExitApplication();}; timeout.Start(); Application.Run(main);
                }
                return 0;
            }
            Run("边缘光标不写入父窗口、不传染内部控件",()=>{
                using(ModernWindow window=new ModernWindow {ClientSize=new Size(640,480)}) {
                    Panel blank=new Panel {Dock=DockStyle.Fill}; Label label=new Label {Text="标题",Dock=DockStyle.Top}; TextBox text=new TextBox {Dock=DockStyle.Bottom}; Button button=Theme.Button("按钮",null,false);
                    window.Surface.Controls.Add(blank); blank.Controls.Add(label); blank.Controls.Add(text); blank.Controls.Add(button); window.Show(); Pump(20);
                    Mouse(window,0x200,new Point(window.Width-2,window.Height/2)); Check(Cursor.Current==Cursors.SizeWE,"边缘未显示水平缩放光标");
                    Check(window.Cursor==Cursors.Default&&blank.Cursor==Cursors.Default&&label.Cursor==Cursors.Default,"缩放光标被内部控件继承");
                    SetCursor(label); Check(Cursor.Current==Cursors.Default,"标题仍显示缩放光标");
                    SetCursor(text); Check(Cursor.Current==Cursors.IBeam,"文字输入光标被覆盖");
                    SetCursor(button); Check(Cursor.Current==Cursors.Hand,"按钮手形被覆盖");
                    Rectangle before=window.Bounds; Mouse(window,0x201,new Point(200,180)); Mouse(window,0x200,new Point(240,210)); Mouse(window,0x202,new Point(240,210)); Check(window.Bounds==before,"内部空白触发缩放");
                    window.Close();
                }
            });
            Run("聊天输入框首次绘制已聚焦，切换后保留草稿并释放临时合成", () =>
            {
                var store = new LocalStore(Path.Combine(root, "composer-frame"));
                using (LanService node = Node(store))
                using (var main = new MainForm(node, store))
                {
                    main.Show();
                    ChatHost host = All(main).OfType<ChatHost>().Single();
                    bool? focusedAtFirstPaint = null;
                    host.ControlAdded += delegate(object sender, ControlEventArgs added)
                    {
                        var editor = All(added.Control).OfType<ChatEditor>().Single();
                        editor.Parent.Paint += delegate
                        {
                            if (!focusedAtFirstPaint.HasValue) focusedAtFirstPaint = editor.Focused;
                        };
                    };
                    Peer peer = Contact("peer");
                    main.OpenChat(peer);
                    Check(focusedAtFirstPaint == true, "输入框首次显示仍是失焦状态");
                    var first = All(main.ActiveChat).OfType<ChatEditor>().Single();
                    first.Text = "草稿 English";
                    main.OpenChat(Contact("second"));
                    main.OpenChat(peer);
                    Check(first.Focused && first.Text == "草稿 English", "切回会话丢失焦点或草稿");
                    Check((GetWindowLong(host.Handle, -20) & 0x02000000) == 0, "输入框显示后仍占用临时合成");
                    main.ExitApplication();
                }
            });
            Run("聊天标题、状态及空白不打开资料，头像仍可打开",()=>{
                LocalStore store=new LocalStore(Path.Combine(root,"hit-target"));
                using(LanService node=Node(store)) using(MainForm main=new MainForm(node,store)) {
                    main.Show(); Fill(main); Pump(20);
                    Label name=All(main).OfType<Label>().Single(c=>c.AccessibleName=="聊天联系人昵称");
                    Label status=All(main).OfType<Label>().Single(c=>c.AccessibleName=="聊天联系人状态");
                    PictureBox avatar=All(main).OfType<PictureBox>().Single(c=>c.AccessibleName=="聊天联系人头像");
                    Check(ProfileClicks(name)==0,"点击昵称打开了资料"); Check(ProfileClicks(status)==0&&ProfileClicks(name.Parent)==0,"状态或标题空白打开了资料");
                    Check(ProfileClicks(avatar)==1,"头像不能打开资料"); Check(name.Cursor==Cursors.Default&&avatar.Cursor==Cursors.Hand,"头像和昵称光标未区分");
                    string draft=All(main.ActiveChat).OfType<ChatEditor>().Single().Text; main.OpenChat(Contact("second")); main.OpenChat(Contact("peer"));
                    Check(All(main.ActiveChat).OfType<ChatEditor>().Single().Text==draft,"切换会话丢失草稿"); main.ExitApplication();
                }
            });
            Run("按钮取消按压：失去捕获、禁用和隐藏都能结束反馈",()=>{
                using(Form form=new Form {ClientSize=new Size(300,180)}) using(RoundedButton button=(RoundedButton)Theme.Button("测试按钮",null,false)) {
                    form.Controls.Add(button); form.Show(); Pump(20);
                    FieldInfo pressed=typeof(RoundedButton).GetField("pressed",BindingFlags.Instance|BindingFlags.NonPublic);
                    foreach(string cancel in new[]{"capture","disabled","hidden"}) {
                        button.Enabled=true; button.Visible=true; button.Capture=true;
                        Event(button,"OnMouseDown",new MouseEventArgs(MouseButtons.Left,1,20,20,0));
                        if(cancel=="capture")button.Capture=false; else if(cancel=="disabled")button.Enabled=false; else button.Visible=false;
                        Check(!(bool)pressed.GetValue(button),"按压残留："+cancel);
                    }
                    button.Visible=true; button.Enabled=true; Pump(300); Render(form,"button-cancel"); form.Close();
                }
            });
            Run("按钮悬停往返连续，长按完成后停止重复重绘",()=>{
                using(Form form=new Form {ClientSize=new Size(300,180)}) using(RoundedButton button=(RoundedButton)Theme.Button("测试按钮",null,false)) {
                    form.Controls.Add(button); form.Show(); Pump(20);
                    Event(button,"OnMouseEnter",EventArgs.Empty); Pump(60); Event(button,"OnMouseLeave",EventArgs.Empty); Pump(30); Event(button,"OnMouseEnter",EventArgs.Empty); Pump(200);
                    Tween hover=(Tween)typeof(RoundedButton).GetField("hover",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(button); Check(hover.Value==1,"快速移入移出后悬停未落位");
                    button.Capture=true; Event(button,"OnMouseDown",new MouseEventArgs(MouseButtons.Left,1,20,20,0)); Pump(350);
                    Func<bool> rippleStep=(Func<bool>)typeof(RoundedButton).GetField("rippleStep",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(button);
                    Check(!rippleStep(),"长按稳定后仍持续刷新"); button.Capture=false; Pump(300); form.Close();
                }
            });
            Run("会话高亮平滑切换，快速反向与列表重排保持对应联系人",()=>{
                using(Form form=new Form {ClientSize=new Size(336,260)}) using(ConversationList list=new ConversationList {Dock=DockStyle.Fill}) {
                    form.Controls.Add(list); Peer a=Contact("peer"),b=Contact("second"); var items=new[]{new ConversationList.Item {Peer=a},new ConversationList.Item {Peer=b}};
                    list.SetItems(items); form.Show(); Pump(30); int activated=0; list.PeerActivated+=p=>activated++;
                    list.ActivatePeer(0); Check(list.SelectedId==a.Id&&activated==1,"动画延迟会话切换");
                    using(Bitmap first=Snapshot(list))if(Motion.Enabled)Check(first.GetPixel(10,30).ToArgb()!=Theme.Blue.ToArgb(),"选中背景直接跳变");
                    Pump(250); using(Bitmap last=Snapshot(list))Check(last.GetPixel(10,30).ToArgb()==Theme.Blue.ToArgb(),"选中背景未落位");
                    list.ActivatePeer(1); Pump(40); list.ActivatePeer(0); list.SetItems(items.Reverse()); Pump(250);
                    Check(list.SelectedId==a.Id&&activated==3,"重排改变选中会话或重复激活");
                    using(Bitmap last=Snapshot(list))Check(last.GetPixel(10,30).ToArgb()==Theme.Surface.ToArgb()&&last.GetPixel(10,98).ToArgb()==Theme.Blue.ToArgb(),"高亮跟随旧行号");
                    list.SetItems(new ConversationList.Item[0]); Pump(250); Render(form,"empty-list"); form.Close();
                }
            });
            Run("设置移除启动提示，开关取值与禁用状态保留",()=>{
                foreach(bool available in new[]{false,true}) using(SettingsDialog dialog=new SettingsDialog(new AppSettings { ReceiveFolder=Path.Combine(root,"settings-received") },Path.Combine(root,"settings"),24790,available,true)) {
                    dialog.Show(); Pump(30);
                    Check(!All(dialog).OfType<Label>().Any(c=>c.Text.Contains("无需管理员权限")||c.Text.Contains("系统禁用的启动项")||c.Text.Contains("当前运行环境无法配置系统启动项")),"仍显示启动提示");
                    ToggleSwitch startup=All(dialog).OfType<ToggleSwitch>().Single(c=>c.AccessibleName=="开机自启动"); Check(startup.Enabled==available,"启动开关可用状态改变");
                    if(available) { Check(startup.Checked,"现有启动开关状态丢失"); startup.Checked=false; }
                    Render(dialog,"settings-"+available); All(dialog).OfType<Button>().Single(b=>b.Text=="保存").PerformClick(); Check(dialog.Value!=null&&!dialog.Value.StartWithWindows,"保存后的启动项状态错误"); dialog.Close();
                }
            });
            Run("搜索框：提示与输入垂直居中，字体和高度变化后保持对齐",()=>{
                foreach(bool dark in new[]{false,true}) {
                    Theme.Configure(dark,"rose");
                    using(Form form=new Form {ClientSize=new Size(640,240)})using(SearchBox search=new SearchBox {Width=600,Height=58,Location=new Point(20,30)}) {
                        Theme.Apply(form);form.Controls.Add(search);search.Placeholder="搜索消息或文件名";form.Show();Pump(20);Render(form,"search-placeholder-"+dark);
                        foreach(int fontSize in new[]{9,12,15})using(Font font=new Font(Theme.Body.FontFamily,fontSize)) {
                            search.Input.Font=font;
                            foreach(int height in new[]{32,44,58,72}) {
                                search.Height=height;form.PerformLayout();
                                foreach(string text in new[]{"","666","中文 English 很长的搜索内容"}) {
                                    search.Input.Text=text;Pump(10);
                                    Check(Math.Abs(search.Input.Top+search.Input.Height/2.0-search.ClientSize.Height/2.0)<=1,"搜索正文未垂直居中：height="+height+" font="+fontSize+" input="+search.Input.Bounds);
                                    Check(search.Input.Left>=search.Padding.Left&&search.Input.Right<=search.Width-search.Padding.Right,"搜索正文覆盖图标或清除键");
                                }
                            }
                            search.Input.Font=Theme.Body;
                        }
                        search.Height=58;search.Input.Text="666";search.Input.Focus();Pump(220);Render(form,"search-text-"+dark);
                        using(Bitmap image=Snapshot(search)) {
                            Color top=image.GetPixel(image.Width/2,0),bottom=image.GetPixel(image.Width/2,image.Height-1),left=image.GetPixel(0,image.Height/2),right=image.GetPixel(image.Width-1,image.Height/2);
                            Check(Math.Abs(top.R-bottom.R)+Math.Abs(top.G-bottom.G)+Math.Abs(top.B-bottom.B)<=6,"聚焦搜索框上下描边不等粗或被裁切："+top+" / "+bottom);
                            Check(Math.Abs(left.R-right.R)+Math.Abs(left.G-right.G)+Math.Abs(left.B-right.B)<=6,"聚焦搜索框左右描边不等粗或被裁切："+left+" / "+right);
                        }
                        using(RoundedInput outlined=new RoundedInput {Outlined=true,Width=320,Height=46,Location=new Point(20,120)}) {
                            form.Controls.Add(outlined);outlined.Input.Focus();Pump(220);
                            using(Bitmap image=Snapshot(outlined)) {
                                for(int d=0;d<6;d++) {
                                    Color top=image.GetPixel(image.Width/2,d),bottom=image.GetPixel(image.Width/2,image.Height-1-d);
                                    Color left=image.GetPixel(d,image.Height/2),right=image.GetPixel(image.Width-1-d,image.Height/2);
                                    Check(Math.Abs(top.R-bottom.R)+Math.Abs(top.G-bottom.G)+Math.Abs(top.B-bottom.B)<=6,"描边输入框上下不对称("+d+")："+top+" / "+bottom);
                                    Check(Math.Abs(left.R-right.R)+Math.Abs(left.G-right.G)+Math.Abs(left.B-right.B)<=6,"描边输入框左右不对称("+d+")："+left+" / "+right);
                                }
                            }
                            form.Controls.Remove(outlined);
                        }
                        Event(search.Input,"OnKeyDown",new KeyEventArgs(Keys.Escape));Check(search.Input.TextLength==0,"Escape 清除搜索失效");form.Close();
                    }
                }
            });
            Run("连接确认：设备名、配对码与操作按钮分别显示", () =>
            {
                foreach (bool dark in new[] { false, true })
                {
                    Theme.Configure(dark, "blue");
                    string name = dark ? "工作室电脑 · Studio & Design / 二楼会议室的笔记本电脑" : "工作室电脑";
                    using (var dialog = ConfirmDialog.Pairing(name, "AB12 34CD 56EF 7890", dark))
                    {
                        dialog.Show();
                        Pump(50);
                        var code = All(dialog).OfType<Label>().Single(v => v.AccessibleName == "配对码");
                        var identity = All(dialog).OfType<Label>().Single(v => v.AccessibleName == "对方设备");
                        Check(identity.Text == name && code.Text == "AB12 34CD 56EF 7890", "设备名或配对码不完整");
                        Check(code.Width >= TextRenderer.MeasureText(code.Text, code.Font).Width, "配对码被裁切");
                        Check(identity.PointToScreen(new Point(0, identity.Height)).Y <= code.PointToScreen(Point.Empty).Y,
                            "设备名和配对码重叠");
                        Render(dialog, "pairing-" + dark);
                        All(dialog).OfType<Button>().Single(b => b.Text == "取消").PerformClick();
                        Check(dialog.DialogResult == DialogResult.Cancel, "取消时不应信任设备");
                    }
                }
            });
            Run("聊天记录窗口：兼容旧宽高，仅移动、写入失败重试与最大化跨重启恢复", () =>
            {
                var store = new LocalStore(Path.Combine(root, "history-placement"));
                Rectangle area = Screen.PrimaryScreen.WorkingArea;
                var size = new Size(Math.Min(760, area.Width - 64), Math.Min(570, area.Height - 64));
                var wanted = new Rectangle(area.Left + 25, area.Top + 26, size.Width, size.Height);
                Peer peer = Contact("peer");
                using (var node = Node(store))
                using (var main = new MainForm(node, store))
                {
                    node.Settings.HistoryWindow = new WindowPlacement { Width = size.Width, Height = size.Height };
                    main.Show();
                    main.OpenHistory(peer);
                    HistoryDialog dialog = Application.OpenForms.OfType<HistoryDialog>().Single();
                    Check(dialog.Size == size && dialog.Location != Point.Empty, "旧版仅宽高配置没有居中恢复");
                    dialog.Location = wanted.Location;
                    Pump(650);
                    WindowPlacement saved = store.LoadSettings().HistoryWindow;
                    Check(saved.HasPosition && saved.X == wanted.X && saved.Y == wanted.Y, "仅移动没有自动保存");
                    string blocked = Path.Combine(store.Root, "settings.json.tmp");
                    WindowPlacement committed = node.Settings.HistoryWindow;
                    using (File.Open(blocked, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                    {
                        wanted.Offset(5, 7);
                        dialog.Location = wanted.Location;
                        Pump(650);
                        Check(node.Settings.HistoryWindow == committed && store.LoadSettings().HistoryWindow.X == saved.X,
                            "写入失败后覆盖了已提交的位置");
                    }
                    dialog.Close();
                    Check(store.LoadSettings().HistoryWindow.X == wanted.X, "关闭时没有补存失败的位置");
                    main.OpenHistory(peer);
                    dialog = Application.OpenForms.OfType<HistoryDialog>().Single();
                    Check(dialog.Bounds == wanted, "重开丢失普通窗口位置");
                    dialog.WindowState = FormWindowState.Maximized;
                    dialog.WindowState = FormWindowState.Minimized;
                    dialog.Close();
                    main.ExitApplication();
                }
                using (var node = new LanService(store.LoadSettings(), Port(), true, "history-restart"))
                using (var main = new MainForm(node, store))
                {
                    main.Show();
                    main.OpenHistory(peer);
                    var dialog = Application.OpenForms.OfType<HistoryDialog>().Single();
                    Check(dialog.WindowState == FormWindowState.Maximized, "重启丢失最大化状态");
                    dialog.WindowState = FormWindowState.Normal;
                    Check(dialog.Bounds == wanted, "最大化还原位置错误：" + dialog.Bounds);
                    main.OpenHistory(Contact("second"));
                    var second = Application.OpenForms.OfType<HistoryDialog>().Single(w => w != dialog);
                    dialog.Location = new Point(wanted.X + 2, wanted.Y + 1);
                    second.Bounds = new Rectangle(area.Location, new Size(size.Width + 10, size.Height + 10));
                    Rectangle last = second.Bounds;
                    main.ExitApplication();
                    WindowPlacement saved = store.LoadSettings().HistoryWindow;
                    Check(!saved.Maximized && new Rectangle(saved.X, saved.Y, saved.Width, saved.Height) == last,
                        "退出时旧会话覆盖了最后一次移动或缩放");
                }
            });
            Run("聊天记录窗口：四边等粗、同色且标题分隔线完整",()=>{
                foreach(bool dark in new[]{false,true}) {
                    Theme.Configure(dark,"blue");LocalStore store=new LocalStore(Path.Combine(root,"border-"+dark));
                    using(HistoryDialog dialog=new HistoryDialog(store,Contact("peer"))) {
                        dialog.Show();Pump(30);
                        foreach(Size size in new[]{dialog.MinimumSize,new Size(760,720)}) {
                            dialog.Size=size;dialog.Refresh();Render(dialog,"window-border-"+dark+"-"+size.Width);
                            using(Bitmap image=Snapshot(dialog)) {
                                Color top=image.GetPixel(image.Width/2,0),left=image.GetPixel(0,image.Height/2),right=image.GetPixel(image.Width-1,image.Height/2),bottom=image.GetPixel(image.Width/2,image.Height-1);
                                Check(top.ToArgb()==left.ToArgb()&&left.ToArgb()==right.ToArgb()&&right.ToArgb()==bottom.ToArgb(),"窗口四边颜色或位置不一致");
                                Check(top.ToArgb()!=Theme.Surface.ToArgb(),"边框与背景无法区分");
                                Check(image.GetPixel(image.Width/2,1).ToArgb()!=top.ToArgb()&&image.GetPixel(1,image.Height/2).ToArgb()!=top.ToArgb()&&image.GetPixel(image.Width-2,image.Height/2).ToArgb()!=top.ToArgb()&&image.GetPixel(image.Width/2,image.Height-2).ToArgb()!=top.ToArgb(),"窗口边框粗细不一致或超过一像素");
                                TableLayoutPanel chrome=(TableLayoutPanel)typeof(ModernWindow).GetField("chrome",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(dialog);Point location=dialog.PointToClient(chrome.PointToScreen(Point.Empty));int y=location.Y+chrome.Height-1;
                                Check(image.GetPixel(location.X+8,y).ToArgb()==image.GetPixel(location.X+chrome.Width-8,y).ToArgb(),"标题分隔线在窗口按钮下断开");
                            }
                        }
                        dialog.Close();
                    }
                }
            });
            Run("搜索结果点击定位旧消息，同号收发分开且保留草稿",()=>{
                LocalStore store=new LocalStore(Path.Combine(root,"search-navigation"));Peer peer=Contact("peer");
                ChatRecord[] records=Enumerable.Range(0,360).Select(index=>new ChatRecord {PeerId=peer.Id,Packet=index/2+1,Outgoing=index%2==0,Time=DateTime.Now.AddMinutes(index-360),State="已送达",Text=index==40||index==41?"定位目标关键词":("上下文消息 "+index)}).ToArray();
                foreach(ChatRecord record in records)store.Append(record);
                using(LanService node=Node(store))using(MainForm main=new MainForm(node,store)) {
                    main.Show();main.OpenChat(peer);Pump(30);ChatEditor editor=All(main.ActiveChat).OfType<ChatEditor>().Single();editor.Text="搜索定位保留的草稿";
                    foreach(ChatRecord expected in records.Where(record=>record.Packet==21)) {
                        Button open = All(main.ActiveChat).OfType<Button>().Single(b => b.AccessibleName == "聊天记录");
                        open.PerformClick();
                        HistoryDialog dialog = Application.OpenForms.OfType<HistoryDialog>().Single();
                        Check(dialog.ShowInTaskbar && !dialog.Modal && dialog.Owner == null && main.Enabled,
                            "历史窗口没有独立进入任务栏");
                        All(dialog).OfType<Button>().Single(b => b.AccessibleName == "最小化").PerformClick();
                        Pump(50);
                        Check(dialog.WindowState == FormWindowState.Minimized, "未进入系统最小化状态");
                        open.PerformClick();
                        Check(dialog.WindowState == FormWindowState.Normal &&
                            Application.OpenForms.OfType<HistoryDialog>().Single() == dialog, "重复打开没有还原原窗口");
                        main.OpenHistory(peer, "定位目标关键词");
                        main.OpenChat(Contact("second"));
                        main.WindowState = FormWindowState.Minimized;
                        BubbleHistory results = All(dialog).OfType<BubbleHistory>().Single();
                        WaitForHistory(() => results.Enabled && results.HighlightText == "定位目标关键词" && results.Records.Length == 2,
                            "搜索结果没有完成加载");
                        results.Refresh();
                        int index = Array.FindIndex(results.Records, r => r.Packet == expected.Packet && r.Outgoing == expected.Outgoing);
                        var areas = (List<Rectangle>)typeof(BubbleHistory).GetField("bounds",
                            BindingFlags.Instance | BindingFlags.NonPublic).GetValue(results);
                        Point point = new Point(areas[index].Left + 12, areas[index].Top + results.AutoScrollPosition.Y + 12);
                        Mouse(results, 0x201, point);
                        Mouse(results, 0x202, point);
                        Pump(40);
                        Check(!dialog.IsDisposed && dialog.Visible && main.WindowState != FormWindowState.Minimized, "定位后未保持历史窗口或未返回主窗口");
                        Check(dialog.LocatedRecord != null && dialog.LocatedRecord.Outgoing == expected.Outgoing, "定位方向错误");
                        BubbleHistory history=All(main.ActiveChat).OfType<BubbleHistory>().Single();
                        ChatRecord located=(ChatRecord)typeof(BubbleHistory).GetProperty("SelectedRecord",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history,null);
                        Check(located!=null&&located.Packet==expected.Packet&&located.Outgoing==expected.Outgoing,"定位跳错消息或收发方向");
                        int selected=(int)typeof(BubbleHistory).GetField("selected",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);
                        Rectangle target=((List<Rectangle>)typeof(BubbleHistory).GetField("bounds",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history))[selected];target.Offset(history.AutoScrollPosition);
                        Check(target.IntersectsWith(history.ClientRectangle),"目标没有出现在聊天视口");Check(history.Text.Contains("上下文消息 359"),"定位丢失了后面的聊天上下文");
                        Check(editor.Text=="搜索定位保留的草稿","定位改写草稿");Render(main,"search-navigation-"+expected.Outgoing);
                    }
                    foreach (HistoryDialog opened in Application.OpenForms.OfType<HistoryDialog>().ToArray()) opened.Close();
                    ChatRecord wrongPeer=new ChatRecord {PeerId="other",Packet=21};Check(!main.ActiveChat.LocateMessage(wrongPeer),"跨会话相同编号被错误定位");
                    using(HistoryDialog pages=new HistoryDialog(store,peer)) {
                        pages.Show();Pump(50);
                        Label count=All(pages).OfType<Label>().Single(label=>label.AccessibleName=="聊天记录搜索结果");
                        WaitForHistory(() => count.Text.Contains("第 1 / 4 页"), "没有显示当前页与总页数");
                        Button last = All(pages).OfType<Button>().Single(button => button.Text == "末页");
                        last.PerformClick();
                        WaitForHistory(() => !last.Enabled && count.Text.Contains("第 4 / 4 页"), "末页没有直达最早记录");
                        All(pages).OfType<Button>().Single(button=>button.AccessibleName=="第 3 页").PerformClick();
                        WaitForHistory(() => count.Text.Contains("第 3 / 4 页"), "点击页码没有直达第 3 页");
                        Check(last.Enabled, "离开末页后按钮仍不可用");
                        TextBox destination=All(pages).OfType<TextBox>().Single(control=>control.AccessibleName=="跳转页码");destination.Text="4";
                        All(pages).OfType<Button>().Single(button=>button.Text=="跳转").PerformClick();
                        WaitForHistory(() => count.Text.Contains("第 4 / 4 页"), "输入页码没有直达末页");
                        pages.Size=pages.MinimumSize;Pump(30);Render(pages,"numbered-history-pages");
                        TextBox searchBox = All(pages).OfType<TextBox>().Single(control => control.AccessibleName == "搜索聊天记录");
                        searchBox.Text = "上下文消息";
                        destination.Text = "2";
                        All(pages).OfType<Button>().Single(button => button.Text == "跳转").PerformClick();
                        WaitForHistory(() => count.Text.Contains("第 2 / 4 页"), "输入关键词后立即跳转未到达第 2 页");
                        Pump(240);
                        Check(count.Text.Contains("第 2 / 4 页"), "跳转后未停止搜索防抖，被回弹到第 1 页");
                        searchBox.Text = "上下文";
                        All(pages).OfType<Button>().Single(button => button.AccessibleName == "第 3 页").PerformClick();
                        WaitForHistory(() => count.Text.Contains("第 3 / 4 页"), "输入关键词后立即点页码未到达第 3 页");
                        Pump(240);
                        Check(count.Text.Contains("第 3 / 4 页"), "点击页码后未停止搜索防抖，被回弹到第 1 页");
                        searchBox.Text = "定位目标关键词";
                        WaitForHistory(() => count.Text.Contains("第 1 / 1 页"), "更换关键词后没有回到第 1 页");
                        pages.Close();
                    }
                    for(int number=1000;number<1600;number++)store.Append(new ChatRecord {PeerId=peer.Id,Packet=number,Text=new string('a',7400),State="已收到"});
                    ChatRecord oldest=records.First();
                    var matches=store.ReadArchive(peer.Id,"定位目标关键词",0,null,System.Threading.CancellationToken.None);
                    Check(matches.Total==2 && matches.Records.Count==2,"超过 4 MiB 的历史正文未被搜索");
                    var second=store.ReadArchive(peer.Id,"",1,null,System.Threading.CancellationToken.None);
                    Check(second.Records.Count==100 && second.Records.Last().Packet==1499,"历史翻页重复或漏掉消息");
                    Check(main.ActiveChat.LocateMessage(oldest),"超出最近 500 条的搜索结果不能定位");
                    Button latest=All(main.ActiveChat).OfType<Button>().Single(button=>button.Text=="回到最新消息");Check(latest.Visible,"缺少回到最新消息入口");
                    latest.PerformClick();Check(!latest.Visible,"回到最新消息没有离开旧上下文");
                    store.DeleteRecords(peer.Id,new[]{oldest});Check(!main.ActiveChat.LocateMessage(oldest),"已删除的旧记录被搜索快照复活");
                    main.ExitApplication();Check(store.LoadDraft(peer.Id)=="搜索定位保留的草稿","退出未保留草稿");
                }
            });
            Run("会话菜单「管理会话」：级联子菜单保持主菜单展开、同步置顶与主题且保留联系人右键", () =>
            {
                Theme.Configure(false, "blue");
                LocalStore store = new LocalStore(Path.Combine(root, "chat-manage-submenu"));
                using (LanService node = Node(store))
                using (MainForm main = new MainForm(node, store))
                {
                    Peer peer = Contact("peer");
                    main.Show();
                    main.OpenChat(peer);
                    Pump(30);
                    Button menuButton = All(main.ActiveChat).OfType<Button>()
                        .Single(c => c.AccessibleName == "会话菜单");
                    menuButton.PerformClick();
                    Pump(30);

                    ContextMenuStrip chatMenu = (ContextMenuStrip)typeof(ChatForm)
                        .GetField("chatMenu", BindingFlags.Instance | BindingFlags.NonPublic)
                        .GetValue(main.ActiveChat);
                    Check(chatMenu != null && chatMenu.Visible, "会话菜单未打开");
                    ToolStripMenuItem manage = chatMenu.Items.OfType<ToolStripMenuItem>()
                        .Single(item => item.Text == "管理会话");
                    Check(manage.HasDropDownItems, "管理会话不是级联子菜单");
                    Check(
                        manage.DropDownItems.Cast<ToolStripItem>().Select(i => i.Text)
                            .SequenceEqual(new[] { "设置备注", "置顶会话", "清空聊天记录", "删除联系人" }),
                        "管理会话子菜单项集合不完整");
                    var manageMenu = (ToolStripDropDownMenu)manage.DropDown;
                    Check(
                        manageMenu.Renderer == chatMenu.Renderer && manageMenu.ShowImageMargin,
                        "管理会话子菜单未复用渲染器或图标栏");
                    Check(
                        manageMenu.BackColor == Theme.Surface && manageMenu.ForeColor == Theme.Ink,
                        "管理会话子菜单初始主题色未同步");
                    Check(
                        Theme.DestructiveMenu("清空聊天记录") && Theme.DestructiveMenu("删除联系人") &&
                        Theme.DestructiveMenu("撤销设备信任") && Theme.DestructiveMenu("Revoke Trust"),
                        "危险操作未保留红字规则");
                    Check(Theme.MenuGlyph("关联旧会话") == "history" && Theme.MenuGlyph("Merge Old Chat") == "history",
                        "关联旧会话菜单图标缺失");

                    float scale;
                    using (Graphics g = Graphics.FromHwnd(IntPtr.Zero))
                    {
                        scale = g.DpiX / 96F;
                        Check(
                            Theme.MenuTextLeft(chatMenu, scale) +
                                TextRenderer.MeasureText(g, manage.Text, chatMenu.Font, Size.Empty, TextFormatFlags.SingleLine).Width +
                                Theme.MenuTrailing(manage, scale) <= manage.Width,
                            "主菜单「管理会话」文字与右箭头间距不足");

                        Point manageCenter = new Point(
                            manage.Bounds.Left + manage.Bounds.Width / 2,
                            manage.Bounds.Top + manage.Bounds.Height / 2);
                        Mouse(chatMenu, 0x201, manageCenter);
                        Mouse(chatMenu, 0x202, manageCenter);
                        Pump(40);
                        Check(chatMenu.Visible && manageMenu.Visible, "点击「管理会话」后主菜单被收回或子菜单未展开");
                        Render(manageMenu, "manage-light");
                        foreach (ToolStripMenuItem sub in manage.DropDownItems)
                        {
                            Check(
                                Theme.MenuTextLeft(manageMenu, scale) +
                                    TextRenderer.MeasureText(g, sub.Text, manageMenu.Font, Size.Empty, TextFormatFlags.SingleLine).Width +
                                    Theme.MenuTrailing(sub, scale) <= sub.Width,
                                "管理会话子菜单文字被裁切：" + sub.Text);
                        }
                    }
                    Rectangle firstChatBounds = chatMenu.Bounds;
                    Size firstSubSize = manageMenu.Size;

                    manage.DropDownItems[1].PerformClick();
                    Pump(30);
                    Check(peer.Pinned, "管理会话子菜单置顶会话未生效");
                    chatMenu.Close();

                    menuButton.PerformClick();
                    Pump(30);
                    Check(chatMenu.Bounds == firstChatBounds, "再次打开会话菜单尺寸/位置偏移");
                    manage.PerformClick();
                    Pump(30);
                    Check(chatMenu.Visible && manageMenu.Visible, "展开子菜单时主菜单未保持展开");
                    Check(
                        chatMenu.Items[1].Text == "取消置顶" && manage.DropDownItems[1].Text == "取消置顶",
                        "置顶状态变更后主菜单或子菜单文案未同步");
                    Check(manageMenu.Size == firstSubSize, "再次展开管理会话子菜单尺寸偏移");
                    manage.DropDownItems[1].PerformClick();
                    Pump(30);
                    Check(!peer.Pinned, "管理会话子菜单取消置顶未生效");
                    chatMenu.Close();

                    Theme.Change(true, "blue");
                    Pump(20);
                    menuButton.PerformClick();
                    Pump(30);
                    manage.ShowDropDown();
                    Pump(30);
                    Check(
                        chatMenu.Visible && manageMenu.Visible &&
                            manageMenu.BackColor == Theme.Surface && manageMenu.ForeColor == Theme.Ink,
                        "切换深色主题后缓存的子菜单未刷新配色");
                    Render(manageMenu, "manage-dark");
                    chatMenu.Close();

                    main.ShowConversationMenu(peer);
                    Pump(20);
                    ContextMenuStrip conversationMenu = (ContextMenuStrip)typeof(MainForm)
                        .GetField("conversationMenu", BindingFlags.Instance | BindingFlags.NonPublic)
                        .GetValue(main);
                    string[] rightClickTexts = conversationMenu.Items.Cast<ToolStripItem>()
                        .Where(i => !(i is ToolStripSeparator))
                        .Select(i => i.Text)
                        .ToArray();
                    foreach (string expected in new[]
                    {
                        "设置备注", "置顶会话", "关联旧会话", "浏览共享文件",
                        "控制 Android 手机", "清空聊天记录", "删除联系人"
                    })
                    {
                        Check(rightClickTexts.Contains(expected), "联系人右键菜单缺少项：" + expected);
                    }
                    conversationMenu.Close();

                    main.ShowConversationMenu(peer, true);
                    Pump(20);
                    Check(
                        conversationMenu.Items.Cast<ToolStripItem>().Select(i => i.Text)
                            .SequenceEqual(new[] { "设置备注", "置顶会话", "清空聊天记录", "删除联系人" }),
                        "ShowConversationMenu(peer, true) 兼容入口行为被破坏");
                    conversationMenu.Close();
                    Theme.Configure(false, "blue");
                    main.ExitApplication();
                }
            });
            foreach(bool dark in new[]{false,true}) Run("渲染与布局："+(dark?"深色":"浅色")+"、最小/常用/最大化与空数据",()=>{
                Theme.Configure(dark,"rose"); LocalStore store=new LocalStore(Path.Combine(root,"render-"+dark));
                using(LanService node=Node(store)) using(MainForm main=new MainForm(node,store)) {
                    main.Show(); Fill(main); Pump(300);
                    foreach(Size size in new[]{main.MinimumSize,new Size(1120,760)}) {
                        main.Size=size; Pump(80); ChatEditor editor=All(main).OfType<ChatEditor>().Single(); Check(editor.Width>100&&editor.Text=="第一行草稿\nSecond line English","布局挤占输入框或改变草稿");
                        Check(All(main).Where(c=>c.AccessibleName=="聊天联系人昵称"||c.AccessibleName=="聊天联系人头像").All(c=>c.Parent.ClientRectangle.Contains(c.Bounds)),"标题或头像超出布局"); Render(main,"main-"+dark+"-"+size.Width);
                    }
                    main.WindowState=FormWindowState.Maximized; Pump(80); Render(main,"main-"+dark+"-maximized"); main.WindowState=FormWindowState.Normal;
                    main.CloseChat(main.ActiveChat);
                    All(main).OfType<ConversationList>().Single(c => c.AccessibleName == "会话列表")
                        .SetItems(new ConversationList.Item[0]);
                    Pump(250);
                    Render(main, "main-" + dark + "-empty");
                    main.ExitApplication();
                }
            });
            Run("超宽待发附件条保护同屏图片，缩窄后回收离屏缓存", () =>
            {
                string folder = Path.Combine(root, "wide-strip");
                Directory.CreateDirectory(folder);
                string[] images = Enumerable.Range(0, 51).Select(i => Path.Combine(folder, i + ".png")).ToArray();
                using (var image = new Bitmap(32, 32))
                {
                    foreach (string path in images) image.Save(path, ImageFormat.Png);
                }
                using (var strip = new AttachmentQueueStrip { Size = new Size(20000, 44) })
                {
                    strip.SetItems(images, false);
                    Check(strip.ClientRectangle.Contains(strip.GetChipBounds(50)), "末张图片未进入视口");
                    var clock = Stopwatch.StartNew();
                    while (strip.PendingThumbnailCount > 0 && clock.ElapsedMilliseconds < 8000) Pump(10);
                    Check(strip.PendingThumbnailCount == 0 && strip.CachedThumbnailCount == images.Length,
                        "超宽窗口同屏缩略图反复解码或丢失");
                    strip.Width = 320;
                    Check(strip.CachedThumbnailCount == 48 && strip.PendingThumbnailCount == 0, "缩窄后未按预算回收缓存");
                }
            });
            Run("P1 快捷键、侧栏提示/未读角标/草稿标识与全局搜索动态高度", () =>
            {
                Theme.Configure(false, "blue");
                LocalStore store = new LocalStore(Path.Combine(root, "p1-shortcuts-sidebar"));
                Peer peerA = Contact("alpha");
                Peer peerB = Contact("beta");
                store.Append(new ChatRecord { PeerId = peerA.Id, Packet = 1, Text = "第一条历史消息", Sender = peerA.DisplayName, Time = DateTime.Now.AddMinutes(-2), State = "已收到" });
                store.Append(new ChatRecord { PeerId = peerB.Id, Packet = 2, Text = "第二条历史消息", Sender = peerB.DisplayName, Time = DateTime.Now.AddMinutes(-1), State = "已收到" });
                using (LanService node = Node(store))
                using (MainForm main = new MainForm(node, store))
                {
                    var peersField = (Dictionary<string, Peer>)typeof(LanService).GetField("peers", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(node);
                    peersField[peerA.Id] = peerA;
                    peersField[peerB.Id] = peerB;
                    var unreadMap = (Dictionary<string, int>)typeof(MainForm).GetField("unread", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(main);
                    unreadMap[peerA.Id] = 2;
                    unreadMap[peerB.Id] = 3;
                    main.Show();
                    main.NetworkStarted();
                    Pump(50);

                    Label statusLabel = (Label)typeof(MainForm).GetField("status", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(main);
                    ToolTip homeTips = (ToolTip)typeof(MainForm).GetField("homeTips", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(main);
                    Check(homeTips.GetToolTip(statusLabel) == statusLabel.Text && !String.IsNullOrEmpty(statusLabel.Text), "侧栏状态提示未同步到 ToolTip");

                    var filterButtons = (List<RoundedButton>)typeof(MainForm).GetField("filters", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(main);
                    Check(filterButtons[1].Badge == 5, "未读标签数字角标未汇总未读数：" + filterButtons[1].Badge);

                    main.OpenChat(peerA);
                    Pump(40);
                    Check(filterButtons[1].Badge == 3, "打开会话清未读后角标未更新：" + filterButtons[1].Badge);

                    ChatEditor editor = All(main.ActiveChat).OfType<ChatEditor>().Single();
                    editor.Text = "未发送草稿内容";
                    main.ActiveChat.SaveDraft();
                    Pump(40);
                    ConversationList convList = All(main).OfType<ConversationList>().Single(c => c.AccessibleName == "会话列表");
                    Check(convList.Items.Single(i => i.Peer.Id == peerA.Id).Draft == "未发送草稿内容", "会话列表未同步草稿标识");
                    string fullDraft = new string('文', 159) + "😀\n第二行";
                    editor.Text = fullDraft;
                    main.ActiveChat.SaveDraft();
                    Check(convList.Items.Single(i => i.Peer.Id == peerA.Id).Draft == new string('文', 159) &&
                        store.LoadDraft(peerA.Id) == fullDraft, "长草稿预览截断表情或影响完整正文");
                    editor.Clear();
                    main.ActiveChat.SaveDraft();
                    Pump(40);
                    Check(String.IsNullOrEmpty(convList.Items.Single(i => i.Peer.Id == peerA.Id).Draft), "清空草稿后会话列表未移除草稿标识");

                    Func<Form, Keys, bool> press = (form, key) =>
                    {
                        Message m = new Message();
                        object[] argsArr = new object[] { m, key };
                        return (bool)form.GetType().GetMethod("ProcessCmdKey", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(form, argsArr);
                    };

                    TextBox mainSearch = (TextBox)typeof(MainForm).GetField("search", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(main);
                    Check(press(main, Keys.Control | Keys.F) && mainSearch.Focused, "Ctrl+F 未聚焦侧栏搜索框");

                    main.Size = main.MinimumSize;
                    Pump(50);
                    mainSearch.Text = "历史";
                    Pump(60);
                    Control globalSearch = (Control)typeof(MainForm).GetField("globalSearch", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(main);
                    Check(globalSearch.Visible && globalSearch.Height <= (int)Math.Ceiling(globalSearch.Parent.ClientSize.Height * 0.55) + 2,
                        "最小窗口下全局搜索高度未动态夹限：" + globalSearch.Height + " / " + globalSearch.Parent.ClientSize.Height);

                    BubbleHistory chatHistory = All(main.ActiveChat).OfType<BubbleHistory>().Single();
                    chatHistory.BeginSelection();
                    typeof(ChatForm).GetMethod("SetReply", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(main.ActiveChat, new object[] { new ChatRecord { PeerId = peerA.Id, Packet = 1, Text = "引用测试", Sender = peerA.DisplayName } });
                    Check(chatHistory.SelectionMode, "测试未进入多选");
                    Check(press(main, Keys.Escape) && !chatHistory.SelectionMode, "Esc 未优先退出消息多选");
                    Check(typeof(ChatForm).GetField("replyTarget", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(main.ActiveChat) != null, "多选退出时误清了引用");
                    Check(press(main, Keys.Escape) && typeof(ChatForm).GetField("replyTarget", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(main.ActiveChat) == null, "Esc 未次优取消引用回复");
                    Check(mainSearch.TextLength > 0, "取消引用时误清了主搜索框");
                    Check(press(main, Keys.Escape) && mainSearch.TextLength == 0, "Esc 未清空主搜索框");
                    typeof(ChatForm).GetMethod("SetReply", BindingFlags.Instance | BindingFlags.NonPublic)
                        .Invoke(main.ActiveChat, new object[] { new ChatRecord { PeerId = peerA.Id, Packet = 1, Text = "引用测试", Sender = peerA.DisplayName } });
                    Check(press(main, Keys.Control | Keys.F) && mainSearch.Focused, "二次 Ctrl+F 未聚焦侧栏搜索框");
                    mainSearch.Text = "历史";
                    Pump(30);
                    Check(press(main, Keys.Escape) && mainSearch.TextLength == 0, "搜索框聚焦时 Esc 未优先清空搜索词");
                    Check(typeof(ChatForm).GetField("replyTarget", BindingFlags.Instance | BindingFlags.NonPublic)
                        .GetValue(main.ActiveChat) != null, "搜索框聚焦按 Esc 时误清了引用回复");
                    Check(press(main, Keys.Escape) && typeof(ChatForm).GetField("replyTarget", BindingFlags.Instance | BindingFlags.NonPublic)
                        .GetValue(main.ActiveChat) == null, "清空搜索框后再次按 Esc 未取消引用回复");

                    string beforePeerId = main.ActiveChat.PeerId;
                    Check(press(main, Keys.Alt | Keys.Down) && main.ActiveChat.PeerId != beforePeerId, "Alt+Down 未切换下一会话");
                    Check(press(main, Keys.Alt | Keys.Up) && main.ActiveChat.PeerId == beforePeerId, "Alt+Up 未切回上一会话");

                    Check(press(main, Keys.Control | Keys.Shift | Keys.F), "Ctrl+Shift+F 未打开当前会话聊天记录");
                    HistoryDialog historyDialog = Application.OpenForms.OfType<HistoryDialog>().Single();
                    TextBox historyInput = All(historyDialog).OfType<TextBox>().Single(c => c.AccessibleName == "搜索聊天记录");
                    Check(press(historyDialog, Keys.Control | Keys.F) && historyInput.Focused, "历史窗 Ctrl+F 未聚焦搜索框");
                    historyInput.Text = "第一条";
                    Pump(220);
                    try
                    {
                        I18n.Configure("en");
                        main.ApplyLanguage();
                        Check(historyDialog.Text.StartsWith("History · ") && historyInput.Text == "第一条" &&
                            All(historyDialog).OfType<Label>().Any(label => label.Text == "All · 1 match · Page 1 / 1"),
                            "已打开的历史窗口切语时未保留搜索或未刷新结果");
                    }
                    finally
                    {
                        I18n.Configure("zh");
                        main.ApplyLanguage();
                    }
                    Check(press(historyDialog, Keys.Escape) && historyInput.TextLength == 0 && !historyDialog.IsDisposed, "历史窗 Esc 未先清空搜索词");
                    Check(press(historyDialog, Keys.Escape) && historyDialog.IsDisposed, "历史窗搜索为空时 Esc 未关闭窗口");
                    main.ExitApplication();
                }
            });
            Console.WriteLine("UI INTERACTION: "+passed+" passed, "+failed+" failed; animations="+Motion.Enabled); return failed==0?0:1;
        }
    }
}
