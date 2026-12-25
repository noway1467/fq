using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static partial class ToolsTests
    {
        private static void CheckStopPersistenceFailure(ToolsService service, string profile)
        {
            bool failed = false;
            using (File.OpenRead(Path.Combine(profile, "tools-settings.json")))
            {
                try { service.StopRemote(); }
                catch (IOException) { failed = true; }
            }
            Assert(failed && !service.RemoteEnabled, "设置写失败时应结束远控并报告保存错误");
            service.SuspendRemote();
            service.ResumeRemote();
            Assert(!service.RemoteEnabled, "设置写失败后锁屏、解锁重新开启了手动停止的远控");
        }

        private static void ExpiredRemoteRetiresTerminal(string root)
        {
            using (var terminal = new RemoteTerminal(() => true))
            using (var server = new ToolsService(0, true))
            {
                server.Terminal = terminal;
                server.ConfirmRemote = address => true;
                server.Share(root);
                server.AllowRemote();
                string cookie = Login(server, "remote");
                Assert(Request(server.Port, "/api/terminal", cookie, "{\"action\":\"open\"}", TokenHeader(cookie)).Code == 200,
                    "受控终端未打开");
                var flags = System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic;
                var session = typeof(ToolsService).GetField("terminalSession", flags).GetValue(server);
                int pid = (int)typeof(RemoteTerminal).GetField("processId", flags).GetValue(terminal);
                using (var child = Process.GetProcessById(pid))
                {
                    session.GetType().GetField("Last", flags).SetValue(session, -30001L);
                    Login(server, "share");
                    Assert(child.WaitForExit(2000), "回收过期会话时仍留下原终端进程");
                }
            }
        }
        private static void TerminalWaitForDesktop()
        {
            using (var entered = new ManualResetEventSlim())
            using (var release = new ManualResetEventSlim())
            using (var terminal = new RemoteTerminal(() => { entered.Set(); return release.Wait(5000); }))
            using (var server = new ToolsService(0, true))
            {
                server.Terminal = terminal;
                server.ConfirmRemote = address => true;
                server.AllowRemote();
                string cookie = Login(server, "remote");
                var open = Task.Run(() => {
                    try { return Request(server.Port, "/api/terminal", cookie,
                        "{\"action\":\"open\"}", TokenHeader(cookie)).Code; }
                    catch (EndOfStreamException) { return 0; }
                });
                try
                {
                    Assert(entered.Wait(2000), "终端未进入桌面检查");
                    var stop = Task.Run(() => {
                        bool active = server.RemoteActive;
                        server.SuspendRemote();
                        return active;
                    });
                    Assert(stop.Wait(2000) && stop.Result && !server.RemoteActive, "慢终端操作占用公共状态锁");
                }
                finally { release.Set(); }
                Assert(open.Wait(3000) && (open.Result == 0 || open.Result == 401), "旧会话恢复了终端");
            }
        }
        private static void TerminalCloseWhileReading()
        {
            using (var terminal = new RemoteTerminal(() => true))
            {
                const string owner = "isolated-session";
                object opened = terminal.Open(owner);
                int session = (int)opened.GetType().GetProperty("session").GetValue(opened, null);
                var flags = System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic;
                var writer = (StreamWriter)typeof(RemoteTerminal).GetField("inputWriter", flags).GetValue(terminal);
                object result = null;
                Exception error = null;
                var reader = new Thread(() => {
                    try { result = terminal.Read(owner, Int64.MaxValue, session, 500, () => true); }
                    catch (Exception e) { error = e; }
                });
                Task closing;
                lock (writer)
                {
                    reader.Start();
                    Assert(SpinWait.SpinUntil(() => (reader.ThreadState & System.Threading.ThreadState.WaitSleepJoin) != 0,
                        2000), "轮询没有进入等待");
                    closing = Task.Run(() => terminal.Close(owner));
                    Assert(reader.Join(2000) && error == null && result != null, "有效会话关闭终端后轮询失败：" + error);
                    Assert(!(bool)result.GetType().GetProperty("running").GetValue(result, null), "轮询仍认为终端运行中");
                    Assert(!closing.Wait(100), "并发写入尚未结束就释放了写端");
                }
                Assert(closing.Wait(2000), "写端释放后终端仍未关闭");
                terminal.Dispose();
                bool disposedRejected = false;
                try { terminal.Open(owner); }
                catch (ObjectDisposedException) { disposedRejected = true; }
                Assert(disposedRejected, "Disposed 终态后仍允许开启终端");
                bool readRejected = false;
                try { terminal.Read(owner, 0, 0, 10, () => true); }
                catch (ToolsHttp.HttpError e) { readRejected = e.Code == 401; }
                Assert(readRejected, "Disposed 终态后轮询未返回 401");
            }
        }

        private static void Desktop(string root)
        {
            using (Form form = new Form { Text = "飞Q隔离远控测试（不会操作其他软件）", StartPosition = FormStartPosition.CenterScreen, ClientSize = new Size(640, 400), TopMost = true })
            using (RichTextBox editor = new RichTextBox { Dock = DockStyle.Fill, Font = new Font("Microsoft YaHei UI", 16), AccessibleName = "远控测试输入框" })
            using (RemoteDesktop remote = new RemoteDesktop())
            {
                form.Controls.Add(editor); Exception failure = null;
                form.Shown += async delegate {
                    try {
                        editor.Focus(); await Task.Delay(500);
                        Assert(form.ContainsFocus && GetForegroundWindow() == form.Handle, "测试窗口不是前台窗口，已拒绝向其他软件输入");
                        Type native = typeof(RemoteDesktop).GetNestedType("NativeInput", System.Reflection.BindingFlags.NonPublic);
                        File.WriteAllText(Path.Combine(root, "desktop-layout.txt"), "size=" + System.Runtime.InteropServices.Marshal.SizeOf(native) + " union=" + System.Runtime.InteropServices.Marshal.OffsetOf(native, "Value"), new UTF8Encoding(false));
                        remote.Apply(new Dictionary<string, object> {
                            { "type", "text" }, { "text", "飞Q中文 Codex 测试\r第二行 😀\r\n第三行\n第四行" }
                        });
                        string expected = "飞Q中文 Codex 测试\n第二行 😀\n第三行\n第四行";
                        for (int attempt = 0; attempt < 30
                            && editor.Text.Replace("\r", "").Replace("\v", "\n") != expected; attempt++)
                            await Task.Delay(100);
                        File.WriteAllText(Path.Combine(root, "desktop-input-codepoints.txt"), String.Join(" ", editor.Text.Select(c => ((int)c).ToString("x4"))), new UTF8Encoding(false));
                        Assert(editor.Text.Replace("\r", "").Replace("\v", "\n")
                            == expected, "真实 SendInput 中文/CR/CRLF/LF 不一致");
                        foreach (string invalid in new[] { "a\0b", "a\vb" })
                        {
                            bool rejected = false;
                            try { remote.Apply(new Dictionary<string, object> { { "type", "text" }, { "text", invalid } }); }
                            catch (ToolsHttp.HttpError error) { rejected = error.Code == 400; }
                            Assert(rejected, "归一化放行了原来禁止的控制字符");
                        }
                        Assert(form.ContainsFocus && GetForegroundWindow() == form.Handle, "测试窗口失去焦点，已停止输入");
                        remote.Apply(new Dictionary<string, object> { { "type", "key" }, { "key", "selectall" } }); await Task.Delay(150);
                        Assert(editor.SelectionLength == editor.TextLength, "Ctrl+A 未到测试窗口");
                        editor.Select(editor.TextLength,0);
                        remote.Apply(new Dictionary<string,object>{{"type","chord"},{"key","a"},{"modifiers",new object[]{"ctrl"}}});await Task.Delay(150);
                        Assert(editor.SelectionLength==editor.TextLength,"新chord Ctrl+A未到测试窗口");
                        Point oldCursor = Cursor.Position;
                        try
                        {
                            Point target = editor.PointToScreen(new Point(12, 12));
                            Cursor.Position = target;
                            await Task.Delay(100);
                            foreach (string type in new[] { "drag", "click", "drag" })
                            {
                                Point cursor = Cursor.Position;
                                uint owner;
                                GetWindowThreadProcessId(WindowFromPoint(cursor), out owner);
                                Assert(GetForegroundWindow() == form.Handle && owner == (uint)Process.GetCurrentProcess().Id
                                    && editor.ClientRectangle.Contains(editor.PointToClient(cursor)),
                                    "鼠标目标不是隔离编辑器，前台=" + (GetForegroundWindow() == form.Handle)
                                    + "，本进程窗口=" + (owner == (uint)Process.GetCurrentProcess().Id)
                                    + "，请求=" + target + "，实际=" + cursor);
                                remote.Apply(new Dictionary<string, object> { { "type", type } });
                                await Task.Delay(80);
                                bool held = (Control.MouseButtons & MouseButtons.Left) != 0;
                                Assert(held == (type == "drag"), "鼠标左键状态错误：" + type);
                            }
                            Console.WriteLine("PASS 拖拽、左击、再次拖拽的实际左键状态");
                        }
                        finally { remote.Release(); Cursor.Position = oldCursor; }
                        byte[] frame = remote.Capture(); using (MemoryStream buffer = new MemoryStream(frame)) using (Image image = Image.FromStream(buffer)) Assert(image.Width > 0 && image.Width <= 1600, "真实桌面捕获无效");
                        using (Bitmap snapshot = new Bitmap(form.Width, form.Height)) { form.DrawToBitmap(snapshot, form.ClientRectangle); snapshot.Save(Path.Combine(root, "desktop-input.png")); }
                        Console.WriteLine("PASS actual SendInput Chinese / multiline / emoji / legacy and new chord Ctrl+A / desktop JPEG capture");
                    } catch (Exception e) { failure = e; }
                    finally { form.Close(); }
                };
                Application.Run(form); if (failure != null) { File.WriteAllText(Path.Combine(root, "desktop-error.txt"), failure.Message, new UTF8Encoding(false)); Console.WriteLine("FAIL desktop test; see desktop-error.txt"); Environment.ExitCode = 1; }
            }
        }
        private static void WheelDesktop(string root)
        {
            using (Form form = new Form { Text = "飞Q隔离滚轮测试", StartPosition = FormStartPosition.CenterScreen, ClientSize = new Size(640, 400), TopMost = true })
            using (RichTextBox editor = new RichTextBox { Dock = DockStyle.Fill, Font = new Font("Microsoft YaHei UI", 16), ReadOnly = true })
            using (ToolsService service = new ToolsService(0, true))
            using (RemoteDesktop remote = new RemoteDesktop())
            {
                editor.Lines = Enumerable.Range(1, 200).Select(i => "远程滚轮测试 / Scroll line " + i).ToArray();
                form.Controls.Add(editor); Exception failure = null; Point originalCursor = Cursor.Position;
                service.Input = remote.Apply; service.ReleaseInput = remote.Release;
                service.ConfirmRemote = address => true; service.AllowRemote();
                form.Shown += async delegate {
                    try {
                        editor.Focus(); editor.Select(0, 0); editor.ScrollToCaret(); await Task.Delay(300);
                        Assert(form.ContainsFocus && GetForegroundWindow() == form.Handle, "测试窗口不是前台，拒绝注入滚轮");
                        Cursor.Position = editor.PointToScreen(new Point(editor.Width / 2, editor.Height / 2));
                        string cookie = await Task.Run(() => Login(service, "remote"));
                        int initial = editor.GetCharIndexFromPosition(new Point(4, 4));
                        foreach (int delta in new[] { -360, 360 })
                        {
                            Assert(form.ContainsFocus && GetForegroundWindow() == form.Handle, "测试窗口失去焦点，停止滚轮输入");
                            Reply reply = await Task.Run(() => Request(service.Port, "/api/input", cookie, "{\"type\":\"wheel\",\"y\":" + delta + ",\"display\":0}", TokenHeader(cookie)));
                            Assert(reply.Code == 200, "滚轮 HTTP 请求失败"); await Task.Delay(300);
                            int current = editor.GetCharIndexFromPosition(new Point(4, 4));
                            Assert(delta < 0 ? current > initial : current < initial, "滚轮没有实际滚动或方向相反"); initial = current;
                        }
                        using (Bitmap snapshot = new Bitmap(form.Width, form.Height)) { form.DrawToBitmap(snapshot, new Rectangle(Point.Empty, form.Size)); snapshot.Save(Path.Combine(root, "wheel-desktop.png")); }
                        service.StopRemote();
                        Assert((await Task.Run(() => Request(service.Port, "/api/input", cookie, "{\"type\":\"wheel\",\"y\":120}", TokenHeader(cookie)))).Code == 401, "停止后仍接受滚轮");
                        Console.WriteLine("PASS loopback HTTP -> SendInput -> actual RichTextBox scroll down/up; stopped session rejected");
                    } catch (Exception error) { failure = error; }
                    finally { Cursor.Position = originalCursor; form.Close(); }
                };
                Application.Run(form);
                if (failure != null) { Console.WriteLine("FAIL wheel desktop: " + failure); Environment.ExitCode = 1; }
            }
        }
        private static void Render(string root)
        {
            foreach (bool dark in new[] { false, true })
            {
                Theme.Configure(dark, "blue");
                using (ToolsWindow window = new ToolsWindow(-1, true))
                {
                    window.ClientSize = new Size(640, 560); window.Show(); Application.DoEvents();
                    using (Bitmap image = new Bitmap(window.Width, window.Height)) { window.DrawToBitmap(image, new Rectangle(Point.Empty, image.Size)); CheckWindowBorder(image); image.Save(Path.Combine(root, "windows-tools-" + (dark ? "dark" : "light") + ".png")); }
                    window.MinimumSize = Size.Empty; window.ClientSize = new Size(540, 510); Application.DoEvents();
                    Panel body = window.Surface.Controls.OfType<Panel>().Single();
                    File.WriteAllText(Path.Combine(root, "windows-tools-layout.txt"), "client=" + body.ClientSize + " padding=" + body.Padding + " display=" + body.DisplayRectangle + "\n" + String.Join("\n", body.Controls.Cast<Control>().Select(c => c.GetType().Name + " " + c.Bounds + " margin=" + c.Margin)), new UTF8Encoding(false));
                    Assert(!body.HorizontalScroll.Visible, "共享窗口最小尺寸出现横向滚动条");
                    Assert(body is OverlayScrollPanel, "共享窗口未复用应用内自绘滚动容器");
                    OverlayScrollPanel scrollPanel = (OverlayScrollPanel)body;
                    Control scrollRail = window.Surface.Controls.Cast<Control>().Single(c => c.AccessibleRole == AccessibleRole.ScrollBar);
                    Assert(scrollPanel.CanWheelScroll && scrollRail.Visible, "共享窗口最小尺寸自绘滚动条未激活");
                    typeof(OverlayScrollPanel).GetMethod("ScrollTo", System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic)
                        .Invoke(scrollPanel, new object[] { 40.0 });
                    Assert(scrollPanel.AutoScrollPosition.Y < 0, "共享窗口自绘滚动容器滚动未生效");
                    typeof(OverlayScrollPanel).GetMethod("ScrollTo", System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic)
                        .Invoke(scrollPanel, new object[] { 0.0 });
                    using (Bitmap image = new Bitmap(window.Width, window.Height)) { window.DrawToBitmap(image, new Rectangle(Point.Empty, image.Size)); image.Save(Path.Combine(root, "windows-tools-minimum-" + (dark ? "dark" : "light") + ".png")); }
                    ToolsService service=(ToolsService)typeof(ToolsWindow).GetField("service",System.Reflection.BindingFlags.Instance|System.Reflection.BindingFlags.NonPublic).GetValue(window);
                    Button copyCodeBtn=(Button)typeof(ToolsWindow).GetField("copyCode",System.Reflection.BindingFlags.Instance|System.Reflection.BindingFlags.NonPublic).GetValue(window);
                    Button copyRemoteBtn=(Button)typeof(ToolsWindow).GetField("copyRemoteCode",System.Reflection.BindingFlags.Instance|System.Reflection.BindingFlags.NonPublic).GetValue(window);
                    Button forgetBtn=(Button)typeof(ToolsWindow).GetField("forget",System.Reflection.BindingFlags.Instance|System.Reflection.BindingFlags.NonPublic).GetValue(window);
                    Assert(!copyCodeBtn.Enabled && !copyRemoteBtn.Enabled && !forgetBtn.Enabled, "无连接码或无已配对设备时按钮未禁用");
                    service.Share(root);service.AllowRemote();typeof(ToolsWindow).GetMethod("UpdateState",System.Reflection.BindingFlags.Instance|System.Reflection.BindingFlags.NonPublic).Invoke(window,null);Application.DoEvents();
                    Assert(copyCodeBtn.Enabled && copyRemoteBtn.Enabled, "开启共享与远控后复制按钮未启用");
                    IDataObject oldClip = Clipboard.GetDataObject();
                    try
                    {
                        copyCodeBtn.PerformClick();
                        Assert(copyCodeBtn.Text == "已复制" && Clipboard.GetText() == service.ShareCode, "共享复制按钮未反馈已复制");
                        var shareCopyTimer = (System.Windows.Forms.Timer)typeof(ToolsWindow).GetField("shareCopyTimer", System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic).GetValue(window);
                        typeof(System.Windows.Forms.Timer).GetMethod("OnTick", System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic).Invoke(shareCopyTimer, new object[] { EventArgs.Empty });
                        Assert(copyCodeBtn.Text == "复制连接码", "共享复制按钮反馈未复原");
                        copyRemoteBtn.PerformClick();
                        Assert(copyRemoteBtn.Text == "已复制" && Clipboard.GetText() == service.RemoteCode, "远控复制按钮未反馈已复制");
                        var remoteCopyTimer = (System.Windows.Forms.Timer)typeof(ToolsWindow).GetField("remoteCopyTimer", System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic).GetValue(window);
                        typeof(System.Windows.Forms.Timer).GetMethod("OnTick", System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic).Invoke(remoteCopyTimer, new object[] { EventArgs.Empty });
                        Assert(copyRemoteBtn.Text == "复制连接码", "远控复制按钮反馈未复原");
                    }
                    finally { if (oldClip != null) Clipboard.SetDataObject(oldClip, true); }
                    foreach(string field in new[]{"codeCaption","shareCode","remoteCode"})
                    {
                        Label label=(Label)typeof(ToolsWindow).GetField(field,System.Reflection.BindingFlags.Instance|System.Reflection.BindingFlags.NonPublic).GetValue(window);
                        using(Graphics graphics=label.CreateGraphics())
                        {
                            Size required=TextRenderer.MeasureText(graphics,label.Text,label.Font,Size.Empty,TextFormatFlags.SingleLine|TextFormatFlags.NoPrefix);
                            Assert(label.ClientSize.Height>=required.Height+label.Padding.Vertical&&label.ClientSize.Width>=required.Width,"连接码文字被裁切 "+field+" actual="+label.ClientSize+" required="+required);
                        }
                    }
                    using(Bitmap image=new Bitmap(window.Width,window.Height)){window.DrawToBitmap(image,new Rectangle(Point.Empty,image.Size));image.Save(Path.Combine(root,"windows-tools-active-minimum-"+(dark?"dark":"light")+".png"));}
                    window.Close();
                }
                using (RemoteBanner banner = new RemoteBanner("192.168.100.123", () => { }))
                {
                    banner.Show(); Application.DoEvents();
                    using (Bitmap image = new Bitmap(banner.Width, banner.Height)) { banner.DrawToBitmap(image, new Rectangle(Point.Empty, image.Size)); CheckWindowBorder(image); image.Save(Path.Combine(root, "windows-banner-" + (dark ? "dark" : "light") + ".png")); }
                    banner.Close();
                }
            }
            Console.WriteLine("PASS Windows tools light/dark and minimum-size rendering");
        }
        private static void CheckWindowBorder(Bitmap image)
        {
            for(int x=0;x<image.Width;x++)Assert(image.GetPixel(x,0).ToArgb()==Color.Black.ToArgb()&&image.GetPixel(x,image.Height-1).ToArgb()==Color.Black.ToArgb(),"上下边框不是完整黑色实线");
            for(int y=0;y<image.Height;y++)Assert(image.GetPixel(0,y).ToArgb()==Color.Black.ToArgb()&&image.GetPixel(image.Width-1,y).ToArgb()==Color.Black.ToArgb(),"左右边框不是完整黑色实线");
            Assert(image.GetPixel(1,image.Height/2).ToArgb()!=Color.Black.ToArgb()&&image.GetPixel(image.Width-2,image.Height/2).ToArgb()!=Color.Black.ToArgb(),"边框超过1px");
        }
        private static void RenderShadow(string root)
        {
            using(Form backdrop=new Form{Text="飞Q窗口阴影验证",FormBorderStyle=FormBorderStyle.None,StartPosition=FormStartPosition.CenterScreen,ClientSize=new Size(900,620),BackColor=Color.FromArgb(235,235,235),TopMost=true})
            {
                Exception failure=null;
                backdrop.Shown+=async delegate{
                    try{
                        foreach(bool dark in new[]{false,true}){
                            Theme.Configure(dark,"blue");
                            using(ModernWindow window=new ModernWindow{Text="窗口边框与阴影",StartPosition=FormStartPosition.Manual,ClientSize=new Size(450,320),TopMost=true})
                            using(RemoteBanner banner=new RemoteBanner("隔离测试设备",()=>{})){
                                window.Location=backdrop.PointToScreen(new Point(60,60));window.Show(backdrop);
                                banner.Location=backdrop.PointToScreen(new Point(470,440));banner.Show(backdrop);await Task.Delay(400);
                                foreach(Point point in new[]{new Point(10,10),new Point(890,10),new Point(10,610),new Point(890,610),new Point(300,250),new Point(600,480)}){
                                    uint process;GetWindowThreadProcessId(WindowFromPoint(backdrop.PointToScreen(point)),out process);
                                    Assert(process==(uint)Process.GetCurrentProcess().Id,"隔离测试画面被其他程序遮挡，未采集桌面");
                                }
                                using(Bitmap capture=new Bitmap(backdrop.ClientSize.Width,backdrop.ClientSize.Height)){
                                    using(Graphics graphics=Graphics.FromImage(capture))graphics.CopyFromScreen(backdrop.PointToScreen(Point.Empty),Point.Empty,backdrop.ClientSize);
                                    capture.Save(Path.Combine(root,"window-shadow-"+(dark?"dark":"light")+".png"));
                                }
                            }
                        }
                        Console.WriteLine("PASS 系统合成阴影实际桌面截图");
                    }catch(Exception error){failure=error;}finally{backdrop.Close();}
                };
                Application.Run(backdrop);if(failure!=null){Console.WriteLine("FAIL shadow: "+failure);Environment.ExitCode=1;}
            }
        }
    }
}
