using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Globalization;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static class ResizePerformanceTests
    {
        private static int passed, failed;
        private static string output, label;
        private static string testFilter = "";
        [DllImport("user32.dll")] private static extern IntPtr SendMessage(IntPtr window,int message,IntPtr wparam,IntPtr lparam);
        [DllImport("user32.dll")] private static extern bool ShowWindow(IntPtr window, int command);
        [DllImport("user32.dll")] private static extern int GetWindowLong(IntPtr window,int index);
        [DllImport("user32.dll")] private static extern int SetWindowLong(IntPtr window,int index,int value);
        [DllImport("dwmapi.dll")]
        private static extern int DwmGetWindowAttribute(IntPtr window, int attribute, out int value, int size);
        private static IEnumerable<Control> All(Control parent) { yield return parent; foreach(Control child in parent.Controls) foreach(Control nested in All(child)) yield return nested; }
        private static void Check(bool value,string message) { if(!value)throw new Exception(message); }
        private static void Run(string name, Action action)
        {
            if (testFilter.Length > 0 && name.IndexOf(testFilter, StringComparison.OrdinalIgnoreCase) < 0) return;
            try
            {
                action();
                passed++;
                Console.WriteLine("PASS " + name);
            }
            catch (Exception error)
            {
                failed++;
                Console.WriteLine("FAIL " + name + ": " + error);
            }
        }
        private static void Pump(int milliseconds) { Stopwatch watch=Stopwatch.StartNew(); do {Application.DoEvents();Thread.Sleep(5);}while(watch.ElapsedMilliseconds<milliseconds); }
        private static void Render(Control control,string name) { using(Bitmap image=new Bitmap(control.Width,control.Height)){control.DrawToBitmap(image,new Rectangle(Point.Empty,image.Size));image.Save(Path.Combine(output,label+"-"+name+".png"),ImageFormat.Png);} }
        private sealed class PaintProbe : NativeWindow,IDisposable
        {
            internal readonly string Name;
            internal double Milliseconds;
            internal PaintProbe(Control control) {Name=control.GetType().Name+":"+control.AccessibleName;AssignHandle(control.Handle);}
            protected override void WndProc(ref Message message) {
                if(message.Msg!=0x000F){base.WndProc(ref message);return;}
                Stopwatch watch=Stopwatch.StartNew();base.WndProc(ref message);Milliseconds+=watch.Elapsed.TotalMilliseconds;
            }
            public void Dispose(){ReleaseHandle();}
        }
        private sealed class SyntheticDragFilter : IMessageFilter
        {
            // SendMessage 注入的拖动使用固定坐标；泵消息时忽略真实桌面指针产生的额外移动。
            public bool PreFilterMessage(ref Message message) { return message.Msg==0x0200; }
        }
        private static ChatRecord[] Records(int count)
        {
            return Enumerable.Range(0,count).Select(index=>new ChatRecord {PeerId="resize",Packet=index+1,Outgoing=index%2==0,Sender="测试",Time=new DateTime(2026,11,17,9,0,0).AddMinutes(index),State="已送达",Text=index+" 中文 English 对话内容 😀 https://example.test/messages/"+index+"?resize=continuous\n边框连续拖动时正文重新换行，保留原来的阅读位置和输入草稿。"}).ToArray();
        }
        private static void Measure(ModernWindow window,string name)
        {
            window.Show();Pump(100);window.Refresh();
            int paints=0,resizes=0;BubbleHistory history=All(window).OfType<BubbleHistory>().FirstOrDefault();
            if(history!=null)history.SizeChanged+=delegate{resizes++;};
            foreach(Control control in All(window))control.Paint+=delegate{paints++;};
            List<double> layout=new List<double>(),paint=new List<double>();Size original=window.Size;
            PaintProbe[] probes=All(window).Where(control=>control.Visible&&control.IsHandleCreated).Select(control=>new PaintProbe(control)).ToArray();
            for(int index=0;index<12;index++) {
                Stopwatch clock=Stopwatch.StartNew();window.Size=new Size(original.Width-12-index*8,original.Height-3-index*3);layout.Add(clock.Elapsed.TotalMilliseconds);
                clock.Restart();ModernWindow.RedrawLayout(window);paint.Add(clock.Elapsed.TotalMilliseconds);
            }
            Console.WriteLine("METRIC "+name+" layout_avg_ms="+layout.Average().ToString("F2")+" paint_avg_ms="+paint.Average().ToString("F2")+" max_frame_ms="+layout.Zip(paint,(first,second)=>first+second).Max().ToString("F2")+" history_resizes="+resizes+" paints="+paints);
            foreach(PaintProbe probe in probes.OrderByDescending(value=>value.Milliseconds).Take(4))Console.WriteLine("PAINT "+name+" "+probe.Name+" avg_ms="+(probe.Milliseconds/12).ToString("F2"));
            foreach(PaintProbe probe in probes)probe.Dispose();
            Render(window,name);
        }
        private static void Mouse(Control control,int message,Point screen,bool pressed = true)
        {
            Point point=control.PointToClient(screen);SendMessage(control.Handle,message,new IntPtr(message==0x202||!pressed?0:1),new IntPtr(unchecked((point.Y<<16)|(point.X&65535))));
        }
        private sealed class ResizeStateWindow : ModernWindow
        {
            internal int FullInvalidations, Paints, CreatedHandles;
            internal uint StyleRefreshFlags { get; private set; }
            private bool destroyingTestHandle;
            [StructLayout(LayoutKind.Sequential)] private struct WindowPosition
            {
                internal IntPtr Window, InsertAfter;
                internal int X, Y, Width, Height;
                internal uint Flags;
            }
            protected override void OnInvalidated(InvalidateEventArgs e) { if(e.InvalidRect==ClientRectangle)FullInvalidations++;base.OnInvalidated(e); }
            protected override void OnPaint(PaintEventArgs e) { Paints++;base.OnPaint(e); }
            protected override void OnHandleCreated(EventArgs e) { CreatedHandles++;base.OnHandleCreated(e); }
            protected override void OnMouseCaptureChanged(EventArgs e) { if(!destroyingTestHandle)base.OnMouseCaptureChanged(e); }
            protected override void WndProc(ref Message message)
            {
                if(message.Msg==0x0047) {
                    WindowPosition position=(WindowPosition)Marshal.PtrToStructure(message.LParam,typeof(WindowPosition));
                    if((position.Flags&0x0020)!=0)StyleRefreshFlags=position.Flags;
                }
                base.WndProc(ref message);
            }
            internal void DeactivateForTest() { OnDeactivate(EventArgs.Empty); }
            internal void PressResizeForTest(Point point) { OnMouseDown(new MouseEventArgs(MouseButtons.Left,1,point.X,point.Y,0)); }
            internal void DestroyForTest()
            {
                // 句柄兜底不能依赖另一次失捕获通知；模拟销毁时该通知未送达的路径。
                destroyingTestHandle=true;
                try { DestroyHandle(); } finally { destroyingTestHandle=false; }
            }
            internal void ResetPaintCounts() { FullInvalidations=Paints=0;StyleRefreshFlags=0; }
        }
        private static object ResizeField(ModernWindow window,string name)
        {
            return typeof(ModernWindow).GetField(name,BindingFlags.Instance|BindingFlags.NonPublic).GetValue(window);
        }
        private static Point BeginResize(ModernWindow window)
        {
            Point start=window.PointToScreen(new Point(window.ClientSize.Width-2,window.ClientSize.Height-2));
            Mouse(window,0x0201,start);
            Check(window.Capture&&ModernWindow.IsResizing(window),"未取得缩放捕获");
            return start;
        }
        private static void QueueTestResize(ModernWindow window,Point start)
        {
            // 固定为尚未到帧间隔，避免测试宿主耗时决定是否进入待执行分支。
            typeof(ModernWindow).GetField("resizeFrameAt",BindingFlags.Instance|BindingFlags.NonPublic).SetValue(window,Motion.Now+1000);
            Mouse(window,0x0200,new Point(start.X+20,start.Y+10));
            Check((bool)ResizeField(window,"resizePending"),"未排入延迟缩放");
        }
        private static void ResizeCaptureAcquisition()
        {
            using(ResizeStateWindow window=new ResizeStateWindow {ClientSize=new Size(680,480)})
            using(Button holder=new Button {Text="捕获占用",Location=new Point(20,20)}) {
                window.Surface.Controls.Add(holder);window.Show();Pump(20);holder.Capture=true;
                Check(holder.Capture,"捕获占用夹具失败");
                bool destroyed=false,composedBeforeCapture=false;
                holder.MouseCaptureChanged+=delegate {
                    if(holder.Capture||destroyed)return;
                    destroyed=true;composedBeforeCapture=(GetWindowLong(window.Handle,-20)&0x02000000)!=0;
                    // 捕获转交同步通知原持有者；通知期间销毁目标句柄，取得捕获的调用返回后已无法继续拖动。
                    window.DestroyForTest();
                };
                // 原生 WM_LBUTTONDOWN 会在分发前自动捕获；直接调用回调才能核验其自身的捕获顺序和失败分支。
                window.PressResizeForTest(new Point(window.ClientSize.Width-2,window.ClientSize.Height-2));
                Check(destroyed&&!window.Capture,"未模拟取得捕获时目标句柄销毁");
                Check(!composedBeforeCapture,"取得捕获之前已启用缩放合成");
                Check(!ModernWindow.IsResizing(window)&&!(bool)ResizeField(window,"composedResize"),"捕获失败残留缩放状态");
                holder.Capture=false;window.Close();
            }
        }
        private static void ResizeCompositionCleanup()
        {
            using(ResizeStateWindow window=new ResizeStateWindow {ClientSize=new Size(680,480)}) {
                window.Show();Pump(20);Point start=BeginResize(window);
                Check((GetWindowLong(window.Handle,-20)&0x02000000)!=0&&(bool)ResizeField(window,"composedResize"),"拖动期间未启用本次合成");
                int style=GetWindowLong(window.Handle,-20)|0x00000010;
                SetWindowLong(window.Handle,-20,style);window.ResetPaintCounts();
                Mouse(window,0x0202,start);
                Check(!window.Capture&&!ModernWindow.IsResizing(window)&&!(bool)ResizeField(window,"composedResize"),"松手未复位缩放状态");
                Check(GetWindowLong(window.Handle,-20)==(style&~0x02000000),"撤销合成覆盖了其他扩展样式");
                Console.WriteLine("RESIZE CLEANUP invalidate="+window.FullInvalidations+" paint="+window.Paints+" flags=0x"+window.StyleRefreshFlags.ToString("X"));
                Check(window.FullInvalidations==1&&window.Paints==1,"松手重复重绘：invalidate="+window.FullInvalidations+" paint="+window.Paints);
                Check((window.StyleRefreshFlags&0x0037)==0x0037,"撤销合成未轻量刷新样式缓存");
                SetWindowLong(window.Handle,-20,GetWindowLong(window.Handle,-20)|0x02000000);
                start=BeginResize(window);Mouse(window,0x0202,start);
                Check((GetWindowLong(window.Handle,-20)&0x02000000)!=0&&!(bool)ResizeField(window,"composedResize"),"撤销了本次未添加的合成位");
                window.Close();
            }
        }
        private static void ResizeDeactivationCleanup()
        {
            using(ResizeStateWindow window=new ResizeStateWindow {ClientSize=new Size(680,480)}) {
                window.Show();Pump(20);Point start=BeginResize(window);QueueTestResize(window,start);
                Size size=window.Size;window.ResetPaintCounts();window.DeactivateForTest();
                Check(!window.Capture&&!ModernWindow.IsResizing(window)&&!(bool)ResizeField(window,"composedResize"),"失活残留捕获或合成状态");
                Check(!(bool)ResizeField(window,"resizePending")&&!((System.Windows.Forms.Timer)ResizeField(window,"resizeTimer")).Enabled,"失活未取消待执行缩放");
                Check((GetWindowLong(window.Handle,-20)&0x02000000)==0,"失活未撤销合成样式");
                Check(window.FullInvalidations==1,"失活重复重绘："+window.FullInvalidations);
                window.ResetPaintCounts();window.DeactivateForTest();Pump(40);
                Check(window.Size==size&&window.FullInvalidations==0,"重复失活又执行缩放或全量重绘");window.Close();
            }
        }
        private static void ResizeHandleDestructionCleanup()
        {
            using(ResizeStateWindow window=new ResizeStateWindow {ClientSize=new Size(680,480)}) {
                window.Show();Pump(20);Point start=BeginResize(window);QueueTestResize(window,start);
                int created=window.CreatedHandles;window.DestroyForTest();
                Check(!window.IsHandleCreated&&window.CreatedHandles==created,"销毁清理意外重建了窗口句柄");
                Check(!ModernWindow.IsResizing(window)&&!(bool)ResizeField(window,"composedResize"),"销毁句柄后残留缩放状态");
                Check(!(bool)ResizeField(window,"resizePending")&&!((System.Windows.Forms.Timer)ResizeField(window,"resizeTimer")).Enabled,"销毁句柄后仍有待执行缩放");
            }
        }
        private static void SliderCaptureCleanup()
        {
            foreach(bool dark in new[]{false,true}) {
                Theme.Configure(dark,"blue");
                using(ModernWindow window=new ModernWindow {ClientSize=new Size(680,480)})
                using(ThemedSlider slider=new ThemedSlider {Minimum=0,Maximum=100,Value=20,Width=300,Location=new Point(24,30)})
                using(Button holder=new Button {Text="抢占捕获",Location=new Point(24,100)}) {
                    window.Surface.Controls.Add(slider);window.Surface.Controls.Add(holder);window.Show();Pump(20);
                    Check(typeof(ThemedSlider).BaseType==typeof(TrackBar),"滑杆丢失 TrackBar 契约");
                    foreach(bool steal in new[]{false,true}) {
                        Mouse(slider,0x0201,slider.PointToScreen(new Point(70,slider.Height/2)));
                        Check(slider.Capture,"滑杆未取得拖动捕获");
                        Mouse(slider,0x0200,slider.PointToScreen(new Point(220,slider.Height/2)));
                        Check(slider.Value>60,"滑杆拖动未改值");
                        if(steal)holder.Capture=true;else slider.Capture=false;
                        Check(!slider.Capture,"未释放滑杆捕获");
                        int value=slider.Value,changes=0;EventHandler changed=delegate {changes++;};slider.ValueChanged+=changed;
                        Mouse(slider,0x0200,slider.PointToScreen(new Point(285,slider.Height/2)),false);
                        slider.ValueChanged-=changed;
                        Check(slider.Value==value&&changes==0,"失捕获后的无按键移动仍改值");holder.Capture=false;
                    }
                    Mouse(slider,0x0201,slider.PointToScreen(new Point(50,slider.Height/2)));
                    Mouse(slider,0x0202,slider.PointToScreen(new Point(50,slider.Height/2)));
                    int final=slider.Value;Mouse(slider,0x0200,slider.PointToScreen(new Point(285,slider.Height/2)),false);
                    Check(final<30&&slider.Value==final,"重新拖动或松手后的状态错误");Render(window,"slider-capture-"+dark);window.Close();
                }
            }
        }
        private static void WallpaperScales()
        {
            float[] scales={0F,-1F,Single.NaN,Single.PositiveInfinity,Single.NegativeInfinity,Single.Epsilon,Single.MaxValue};
            int cases=0;
            foreach(bool dark in new[]{false,true}) {
                Theme.Configure(dark,"blue");
                foreach(string pattern in new[]{"lines","orbits","grid","aurora"}) for(int index=0;index<scales.Length;index++) {
                    float scale=scales[index];
                    float expected=scale==Single.Epsilon?.25F:scale==Single.MaxValue?8F:1F;
                    Console.WriteLine("WALLPAPER "+dark+" "+pattern+" scale="+scale.ToString("R",CultureInfo.InvariantCulture));
                    using(Bitmap reference=ChatWallpaper.Render(new Size(96+index,64),pattern,null,expected))
                    using(Bitmap actual=ChatWallpaper.Render(reference.Size,pattern,null,scale)) {
                        for(int y=0;y<actual.Height;y++)for(int x=0;x<actual.Width;x++)Check(actual.GetPixel(x,y)==reference.GetPixel(x,y),"Render 未使用安全缩放："+pattern+"/"+scale);
                        // 每种输入用不同宽度并先画拖动帧，确保命中直接绘制分支；随后再核验缓存绘制。
                        foreach(bool resizing in new[]{true,false})using(Bitmap drawn=new Bitmap(reference.Width+24,88))using(Graphics graphics=Graphics.FromImage(drawn)) {
                            graphics.Clear(Color.Magenta);ChatWallpaper.Draw(graphics,new Rectangle(new Point(12,12),reference.Size),pattern,null,scale,resizing);
                            Check(drawn.GetPixel(0,0)==Color.FromArgb(Color.Magenta.ToArgb()),"Draw 超出目标区域");
                            for(int y=0;y<reference.Height;y++)for(int x=0;x<reference.Width;x++)Check(drawn.GetPixel(x+12,y+12)==reference.GetPixel(x,y),"Draw 未使用安全缩放："+pattern+"/"+scale+"/"+resizing);
                            cases++;
                        }
                        cases++;
                        if(scale==0F)actual.Save(Path.Combine(output,label+"-wallpaper-safe-"+pattern+"-"+dark+".png"),ImageFormat.Png);
                    }
                    if(pattern=="orbits")Check(((Bitmap)typeof(ChatWallpaper).GetField("doodleTile",BindingFlags.Static|BindingFlags.NonPublic).GetValue(null)).Width>=64,"涂鸦平铺 cell 小于 16");
                }
            }
            Console.WriteLine("WALLPAPER CASES: "+cases);
        }
        private static void WallpaperScaleSafety()
        {
            // 旧实现的零步长会死循环；独立测试进程设时限，避免卡住整个回归入口。
            var start=new ProcessStartInfo(Application.ExecutablePath,"\""+output+"\" \""+output+"\" "+label+" wallpaper-worker") {
                UseShellExecute=false,CreateNoWindow=true,WindowStyle=ProcessWindowStyle.Hidden,RedirectStandardOutput=true,RedirectStandardError=true,
                StandardOutputEncoding=System.Text.Encoding.UTF8,StandardErrorEncoding=System.Text.Encoding.UTF8
            };
            using(Process worker=Process.Start(start)) {
                var text=worker.StandardOutput.ReadToEndAsync();var error=worker.StandardError.ReadToEndAsync();
                if(!worker.WaitForExit(15000)) {worker.Kill();worker.WaitForExit();Console.Write(text.Result);throw new Exception("壁纸渲染超过 15 秒，已结束本轮测试进程");}
                Console.Write(text.Result);Check(worker.ExitCode==0,"壁纸安全渲染失败："+error.Result);
            }
        }
        private static void RunStabilityTests()
        {
            Run("主窗、副窗和浮条从任务栏及代码恢复时完整绘制后显现", () =>
            {
                var store = new LocalStore(Path.Combine(Path.GetTempPath(), "restore-ui"));
                foreach (bool dark in new[] { false, true })
                {
                    Theme.Configure(dark, "blue");
                    using (var network = new LanService(new AppSettings
                        { CloseToTray = false, DarkMode = dark, FollowSystemTheme = false }, 24878, true, "restore-ui"))
                    using (var main = new MainForm(network, store))
                    using (var secondary = new ModernWindow())
                    using (var banner = new RemoteBanner("127.0.0.1", () => { }))
                    foreach (FirstFrameForm window in new FirstFrameForm[] { main, secondary, banner })
                    {
                        window.Show();
                        Pump(30);
                        bool checking = false, protectedPaint = false;
                        int paints = 0;
                        window.Paint += delegate
                        {
                            if (!checking) return;
                            paints++;
                            int cloak;
                            int result = DwmGetWindowAttribute(window.Handle, 14, out cloak, sizeof(int));
                            protectedPaint |= (result == 0 && cloak != 0) ||
                                (GetWindowLong(window.Handle, -20) & 0x02000000) != 0;
                        };
                        foreach (FormWindowState target in window == banner
                            ? new[] { FormWindowState.Normal }
                            : new[] { FormWindowState.Normal, FormWindowState.Maximized })
                        foreach (bool taskbar in new[] { true, false })
                        {
                            window.WindowState = target;
                            window.WindowState = FormWindowState.Minimized;
                            Pump(30);
                            checking = true;
                            protectedPaint = false;
                            paints = 0;
                            if (taskbar) SendMessage(window.Handle, 0x0112, new IntPtr(0xf120), IntPtr.Zero);
                            else window.WindowState = target;
                            checking = false;
                            string name = window.GetType().Name + " taskbar=" + taskbar + " target=" + target;
                            Check(window.WindowState == target, name + " 未还原");
                            Check(paints > 0 && protectedPaint, name + " 还原时未保护整帧绘制");
                            int cloak;
                            int result = DwmGetWindowAttribute(window.Handle, 14, out cloak, sizeof(int));
                            Check(result != 0 || cloak == 0, name + " 还原后仍被隐藏");
                            Check((GetWindowLong(window.Handle, -20) & 0x02000000) == 0, name + " 遗留合成样式");
                        }
                        Render(window, "restored-" + window.GetType().Name + "-" + dark);
                    }
                }
            });
            Run("任务栏连续点击最小化还原、ShowWindow 恢复与最大化切换均提前保护且不遗留隐藏", () =>
            {
                using (var window = new ResizeStateWindow { ClientSize = new Size(760, 520) })
                {
                    window.Show();
                    Pump(30);
                    // 连续 3 轮 最小化 -> 还原（分别覆盖 SC_RESTORE 与不经 WM_SYSCOMMAND 的 ShowWindow(SW_RESTORE)）
                    for (int round = 0; round < 3; round++)
                    {
                        SendMessage(window.Handle, 0x0112, new IntPtr(0xF020), IntPtr.Zero);
                        Pump(20);
                        Check(window.WindowState == FormWindowState.Minimized, "第 " + round + " 轮未最小化");
                        bool cloakedAtPosChanged = false;
                        bool checkingPos = true;
                        EventHandler onResize = delegate
                        {
                            if (!checkingPos) return;
                            int value;
                            int hr = DwmGetWindowAttribute(window.Handle, 14, out value, sizeof(int));
                            cloakedAtPosChanged |= (hr == 0 && value != 0) ||
                                (GetWindowLong(window.Handle, -20) & 0x02000000) != 0;
                        };
                        window.Resize += onResize;
                        try
                        {
                            if (round % 2 == 0) SendMessage(window.Handle, 0x0112, new IntPtr(0xF120), IntPtr.Zero);
                            else ShowWindow(window.Handle, 9);
                        }
                        finally
                        {
                            checkingPos = false;
                            window.Resize -= onResize;
                        }
                        Check(window.WindowState == FormWindowState.Normal, "第 " + round + " 轮未还原");
                        Check(cloakedAtPosChanged, "第 " + round + " 轮在 Resize/PosChanged 前未提前保护");
                        int cloak;
                        int status = DwmGetWindowAttribute(window.Handle, 14, out cloak, sizeof(int));
                        Check(status != 0 || cloak == 0, "第 " + round + " 轮还原后残留 DWM 隐藏");
                        Check((GetWindowLong(window.Handle, -20) & 0x02000000) == 0, "第 " + round + " 轮遗留合成样式");
                    }
                    // SIZE_MAXSHOW(3)/SIZE_MAXHIDE(4) 不应破坏本窗状态，随后最大化与还原仍受保护
                    SendMessage(window.Handle, 0x0005, new IntPtr(3), IntPtr.Zero);
                    SendMessage(window.Handle, 0x0005, new IntPtr(4), IntPtr.Zero);
                    bool protectedMax = false;
                    PaintEventHandler checkMax = delegate
                    {
                        int value;
                        int hr = DwmGetWindowAttribute(window.Handle, 14, out value, sizeof(int));
                        protectedMax |= (hr == 0 && value != 0) ||
                            (GetWindowLong(window.Handle, -20) & 0x02000000) != 0;
                    };
                    window.Paint += checkMax;
                    try
                    {
                        SendMessage(window.Handle, 0x0112, new IntPtr(0xF030), IntPtr.Zero);
                        Check(window.WindowState == FormWindowState.Maximized, "SC_MAXIMIZE 未最大化");
                        Check(protectedMax, "最大化切换未保护整帧绘制");
                        protectedMax = false;
                        SendMessage(window.Handle, 0x0112, new IntPtr(0xF120), IntPtr.Zero);
                        Check(window.WindowState == FormWindowState.Normal, "从最大化 SC_RESTORE 未还原");
                        Check(protectedMax, "从最大化还原未保护整帧绘制");
                    }
                    finally
                    {
                        window.Paint -= checkMax;
                    }
                    int finalCloak;
                    int finalStatus = DwmGetWindowAttribute(window.Handle, 14, out finalCloak, sizeof(int));
                    Check(finalStatus != 0 || finalCloak == 0, "最大化切换后残留 DWM 隐藏");
                    Check((GetWindowLong(window.Handle, -20) & 0x02000000) == 0, "最大化切换后遗留合成样式");
                }
            });
            Run("限速单位在窄设置窗及明暗主题中完整显示", () =>
            {
                foreach (bool dark in new[] { false, true })
                {
                    Theme.Configure(dark, "blue");
                    using (var settings = new SettingsDialog(new AppSettings(), Path.GetTempPath(), 2425,
                        false, false, SettingsPage.Files))
                    {
                        settings.Show();
                        settings.Size = settings.MinimumSize;
                        var unit = All(settings).OfType<Button>().Single(c => c.AccessibleName == "下载限速单位");
                        foreach (string value in new[] { "KB/s", "MB/s" })
                        {
                            unit.Text = value;
                            using (Graphics graphics = unit.CreateGraphics())
                            {
                                int width = TextRenderer.MeasureText(graphics, value, unit.Font, Size.Empty,
                                    TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix).Width;
                                Check(width + 38 * graphics.DpiX / 96F <= unit.Width, "限速单位文字空间不足");
                            }
                            Render(unit.Parent, "speed-" + value.Substring(0, 2) + "-" + dark);
                        }
                    }
                }
            });
            Run("Load 内模态子窗不会随父窗首帧一起隐藏", () =>
            {
                bool childVisible = false;
                using (var owner = new ModernWindow())
                {
                    owner.Load += delegate
                    {
                        using (var child = new ModernWindow())
                        using (var timer = new System.Windows.Forms.Timer { Interval = 50 })
                        {
                            int ticks = 0;
                            timer.Tick += delegate
                            {
                                if (++ticks < 6) return;
                                timer.Stop();
                                int cloak;
                                int result = DwmGetWindowAttribute(child.Handle, 14, out cloak, sizeof(int));
                                childVisible = child.Visible && (result != 0 || cloak == 0);
                                child.Close();
                            };
                            timer.Start();
                            child.ShowDialog(owner);
                        }
                    };
                    owner.Show();
                    Check(childVisible, "Load 内的模态子窗被 DWM 持续隐藏，无法操作");
                    int ownerCloak;
                    int status = DwmGetWindowAttribute(owner.Handle, 14, out ownerCloak, sizeof(int));
                    Check(status != 0 || ownerCloak == 0, "Load 返回后父窗未释放隐藏状态");
                }
            });
            Run("副窗首次打开和重新显示时整树绘制完成且释放临时合成", () =>
            {
                using (var window = new ModernWindow())
                using (var child = new Panel { Dock = DockStyle.Fill })
                {
                    window.Surface.Controls.Add(child);
                    int paints = 0;
                    child.Paint += delegate { paints++; };
                    window.Show();
                    Check(paints > 0, "首次 Show 返回时子控件仍未绘制");
                    window.Hide();
                    child.Invalidate();
                    int before = paints;
                    window.Show();
                    Check(paints > before, "再次显示时未刷新子控件");
                    Check((GetWindowLong(window.Handle, -20) & 0x02000000) == 0, "首帧后仍占用合成样式");
                }
            });
            Run("缩放捕获失败不启用合成",ResizeCaptureAcquisition);
            Run("缩放合成仅撤销本次样式且松手不重复重绘",ResizeCompositionCleanup);
            Run("失活清除缩放捕获、合成与待执行帧",ResizeDeactivationCleanup);
            Run("销毁句柄清除缩放状态且不重建句柄",ResizeHandleDestructionCleanup);
            Run("滑杆失捕获后的无按键移动不改值",SliderCaptureCleanup);
            Run("壁纸非法与极端 scale 的渲染、缓存和拖动入口",WallpaperScaleSafety);
        }
        // 保留原逐字算法作对照，核验优化后的换行、组合字符、链接和高亮位置。
        private static List<MessageLayout.Run> Reference(string text,Font font,int maxWidth,string query,out Size size)
        {
            const TextFormatFlags flags=TextFormatFlags.NoPadding|TextFormatFlags.NoPrefix|TextFormatFlags.SingleLine;
            bool[] highlighted=new bool[text.Length];
            if(!String.IsNullOrEmpty(query))for(int from=0;from<text.Length;) {
                int match=text.IndexOf(query,from,StringComparison.OrdinalIgnoreCase);if(match<0)break;
                for(int index=match;index<match+query.Length;index++)highlighted[index]=true;from=match+query.Length;
            }
            int line=TextRenderer.MeasureText("国Ag",font,Size.Empty,flags).Height+2,x=0,y=0,width=0,linkIndex=0;
            List<MessageLinks.Link> links=MessageLinks.Find(text);List<MessageLayout.Run> runs=new List<MessageLayout.Run>();MessageLayout.Run run=null;
            for(int offset=0;offset<text.Length;) {
                int start=offset;string part;bool emoji=ColorEmoji.Match(text,offset,out part);
                if(!emoji){part=StringInfo.GetNextTextElement(text,offset);int next=offset+part.Length;while(next<text.Length&&text[next]=='\u200d'&&next+1<text.Length){string joined=StringInfo.GetNextTextElement(text,next+1);part+="\u200d"+joined;next+=1+joined.Length;}}
                offset+=part.Length;if(part=="\r")continue;if(part=="\n"||part=="\r\n"){x=0;y+=line;run=null;continue;}if(part=="\t")part="    ";
                while(linkIndex<links.Count&&start>=links[linkIndex].Start+links[linkIndex].Length)linkIndex++;
                string url=linkIndex<links.Count&&start>=links[linkIndex].Start?links[linkIndex].Url:null;bool highlight=highlighted[start];
                if(emoji&&url==null){if(x+line>maxWidth&&x>0){x=0;y+=line;}runs.Add(new MessageLayout.Run {Text=part,Emoji=true,Highlight=highlight,Bounds=new Rectangle(x,y,line,line)});x+=line;width=Math.Max(width,x);run=null;continue;}
                if(run==null||run.Url!=url||run.Highlight!=highlight){run=new MessageLayout.Run {Text="",Url=url,Highlight=highlight,Bounds=new Rectangle(x,y,0,line)};runs.Add(run);}
                int measured=TextRenderer.MeasureText(run.Text+part,font,Size.Empty,flags).Width;
                if(run.Bounds.X+measured>maxWidth&&x>0){x=0;y+=line;if(run.Text.Length>0){run=new MessageLayout.Run {Text="",Url=url,Highlight=highlight,Bounds=new Rectangle(0,y,0,line)};runs.Add(run);}else run.Bounds=new Rectangle(0,y,0,line);measured=TextRenderer.MeasureText(part,font,Size.Empty,flags).Width;}
                run.Text+=part;run.Bounds=new Rectangle(run.Bounds.X,y,measured,line);x=run.Bounds.Right;width=Math.Max(width,x);
            }
            size=new Size(width,y+line);return runs;
        }
        private static void CheckLayout(string text,string query)
        {
            MessageLayout cached=new MessageLayout(text,Theme.Body,400,query);
            foreach(int width in new[]{45,120,400,119,121,400}) {
                MessageLayout actual=cached.Reflow(width);Size expectedSize;List<MessageLayout.Run> expected=Reference(text,Theme.Body,width,query,out expectedSize);
                Check(expectedSize==new Size(actual.Width,actual.Height),"重排尺寸不同："+width+" "+text);
                Check(expected.Count==actual.Runs.Count,"绘制段数不同："+width+" "+text);
                for(int index=0;index<expected.Count;index++) {MessageLayout.Run first=expected[index],second=actual.Runs[index];Check(first.Text==second.Text&&first.Url==second.Url&&first.Bounds==second.Bounds&&first.Emoji==second.Emoji&&first.Highlight==second.Highlight,"换行或样式位置不同："+width+"/"+index+" "+text);}
                cached=actual;
            }
        }
        [STAThread] public static int Main(string[] args)
        {
            if (args.Length > 4) testFilter = args[4];
            Console.OutputEncoding=new System.Text.UTF8Encoding(false);
            string root=Path.GetFullPath(args[0]);output=Path.GetFullPath(args[1]);label=args[2];
            Application.SetUnhandledExceptionMode(UnhandledExceptionMode.ThrowException);Application.EnableVisualStyles();Application.SetCompatibleTextRenderingDefault(false);Theme.Configure(false,"rose");
            if(args.Length>3&&(args[3]=="stability"||args[3]=="wallpaper-worker")) {
                if(args[3]=="wallpaper-worker")Run("壁纸 scale 渲染矩阵",WallpaperScales);else RunStabilityTests();
                Console.WriteLine("RESIZE STABILITY: "+passed+" passed, "+failed+" failed");
                if (passed + failed == 0) Console.WriteLine("FAIL 筛选未匹配任何用例：" + testFilter);
                return failed == 0 && passed > 0 ? 0 : 1;
            }
            LocalStore store=new LocalStore(root);Peer peer=new Peer {Endpoint=new IPEndPoint(IPAddress.Loopback,24879),Login="resize",Nickname="中文 English 缩放测试"};
            using(LanService node=new LanService(new AppSettings {Notifications=false,CloseToTray=false,AutoReceiveFiles=false,ChatBackground="orbits"},24878,true,"resize-performance"))using(MainForm main=new MainForm(node,store)) {
                main.Show();main.OpenChat(peer);main.Size=new Size(1020,720);
                BubbleHistory history=All(main.ActiveChat).OfType<BubbleHistory>().Single();history.SetRecords(Records(150));
                ChatEditor editor=All(main.ActiveChat).OfType<ChatEditor>().Single();editor.Text="第一行草稿\nSecond line English";
                Measure(main,"chat-150");main.ExitApplication();
            }
            using(HistoryDialog dialog=new HistoryDialog(store,peer)) {
                dialog.Show();All(dialog).OfType<BubbleHistory>().Single().SetRecords(Records(500),"中文");Measure(dialog,"history-500");dialog.Close();
            }
            using(MessageTextDialog dialog=new MessageTextDialog(String.Join("\n",Records(150).Select(record=>record.Text)))){Measure(dialog,"full-text");dialog.Close();}
            if(args.Length>3&&args[3]=="measure")return 0;
            if(args.Length<=3||args[3]!="related")RunStabilityTests();
            Run("缓存重排与逐字参考算法一致",()=>{
                foreach(string text in new[]{"", "中文 English 😀 https://example.test/long-path?x=12&size=400\n第二行", "xx ABCabc 😊\nabc", "组合 e\u0301 👨‍👩‍👧‍👦 🇨🇳 中文\r\n末尾\n", "汉字\tEnglish\t emoji 😄", "العربية हिन्दी ไทย AV fi office 12345",new string('长',220)+" 😀", "https://example.test/😀a/longlink 中文 https://second.test/abc"}) CheckLayout(text,"abc");
            });
            Run("重排性能：同批正文、同组宽度对比",()=>{
                ChatRecord[] sample=Records(40);MessageLayout[] cached=sample.Select(record=>new MessageLayout(record.Text,Theme.Body,440,"中文")).ToArray();
                Stopwatch watch=Stopwatch.StartNew();
                foreach(int width in new[]{430,422,414,406,398,390})for(int index=0;index<sample.Length;index++){Size size;Reference(sample[index].Text,Theme.Body,width,"中文",out size);}
                double original=watch.Elapsed.TotalMilliseconds;watch.Restart();
                foreach(int width in new[]{430,422,414,406,398,390})for(int index=0;index<sample.Length;index++)cached[index]=cached[index].Reflow(width);
                Console.WriteLine("METRIC same_text_reflow reference_ms="+original.ToString("F2")+" optimized_ms="+watch.Elapsed.TotalMilliseconds.ToString("F2"));
            });
            Run("连续拖动合并布局，松手尺寸精确落位",()=>{
                using(ModernWindow window=new ModernWindow {ClientSize=new Size(680,480)}) {
                    window.Show();Pump(20);Rectangle initial=window.Bounds;int resizeCount=0;window.SizeChanged+=delegate{resizeCount++;};
                    Point start=window.PointToScreen(new Point(window.Width-2,window.Height-2));Mouse(window,0x201,start);
                    for(int index=1;index<=120;index++)Mouse(window,0x200,new Point(start.X+index,start.Y+index/2));
                    Mouse(window,0x202,new Point(start.X+120,start.Y+60));
                    Check(window.Size==new Size(initial.Width+120,initial.Height+60),"松手后尺寸未精确落位");
                    Check(resizeCount<60,"120 次鼠标移动仍逐次执行布局："+resizeCount);window.Close();
                }
            });
            Run("停住鼠标补齐最后一帧，失去捕获与隐藏取消延迟缩放",()=>{
                var filter=new SyntheticDragFilter();Application.AddMessageFilter(filter);
                try {
                using(ModernWindow window=new ModernWindow {ClientSize=new Size(680,480)}) {
                    window.Show();Pump(30);Point start=window.PointToScreen(new Point(window.Width-2,window.Height-2));Size original=window.Size;
                    Mouse(window,0x201,start);Mouse(window,0x200,new Point(start.X+4,start.Y+2));Mouse(window,0x200,new Point(start.X+20,start.Y+10));
                    Pump(100);Check(window.Size==new Size(original.Width+20,original.Height+10),"鼠标停住时最后一帧未提交："+window.Size+" capture="+window.Capture);
                    Mouse(window,0x200,new Point(start.X+30,start.Y+15));window.Capture=false;Size cancelled=window.Size;Pump(80);Check(window.Size==cancelled&&!ModernWindow.IsResizing(window),"丢失捕获后仍有延迟缩放");
                    start=window.PointToScreen(new Point(window.Width-2,window.Height-2));Mouse(window,0x201,start);Mouse(window,0x200,new Point(start.X+8,start.Y+4));window.Hide();cancelled=window.Size;Pump(80);Check(window.Size==cancelled,"隐藏后仍缩放");window.Close();
                }
                } finally {Application.RemoveMessageFilter(filter);}
            });
            Run("聊天缩放保留阅读锚点、草稿和清晰终态背景",()=>{
                // 与“停住鼠标补齐最后一帧”相同，泵消息期间丢弃真实桌面指针投递的移动；
                // 否则拖动捕获中会混入真实光标位置，窗口瞬间缩到最小再弹回，锚点随之变化，结果取决于测试机光标和窗口落点。
                var filter=new SyntheticDragFilter();Application.AddMessageFilter(filter);
                try {
                foreach(bool dark in new[]{false,true}) {
                    Theme.Configure(dark,"rose");LocalStore data=new LocalStore(Path.Combine(root,"reading-"+dark));
                    using(LanService node=new LanService(new AppSettings {Notifications=false,CloseToTray=false,ChatBackground="orbits"},24878,true,"reading"))using(MainForm main=new MainForm(node,data)) {
                        main.Show();main.OpenChat(peer);BubbleHistory history=All(main.ActiveChat).OfType<BubbleHistory>().Single();history.SetRecords(Records(150));Pump(40);
                        ChatEditor editor=All(main.ActiveChat).OfType<ChatEditor>().Single();editor.Text="缩放保留的草稿\nSecond line";
                        history.AutoScrollPosition=new Point(0,history.AutoScrollMinSize.Height/2);Pump(30);
                        MethodInfo anchorMethod=typeof(BubbleHistory).GetMethod("TopAnchor",BindingFlags.Instance|BindingFlags.NonPublic);
                        var before=(Tuple<ChatRecord,int>)anchorMethod.Invoke(history,null);
                        Point start=main.PointToScreen(new Point(main.Width-2,main.Height-2));Mouse(main,0x201,start);
                        for(int index=1;index<=8;index++){Mouse(main,0x200,new Point(start.X-index*16,start.Y-index*6));Pump(20);}
                        Mouse(main,0x202,new Point(start.X-128,start.Y-48));Pump(40);
                        var after=(Tuple<ChatRecord,int>)anchorMethod.Invoke(history,null);
                        Check(before.Item1==after.Item1&&Math.Abs(before.Item2-after.Item2)<=1,"缩放改变了正在阅读的消息位置");Check(editor.Text=="缩放保留的草稿\nSecond line","缩放改动草稿");Check(!ModernWindow.IsResizing(history),"松手后仍使用临时背景");
                        Render(main,"drag-final-"+dark);main.WindowState=FormWindowState.Maximized;Pump(30);main.WindowState=FormWindowState.Normal;Pump(30);main.ExitApplication();
                    }
                }
                } finally {Application.RemoveMessageFilter(filter);}
            });
            Console.WriteLine("RESIZE PERFORMANCE: "+passed+" passed, "+failed+" failed");return failed==0?0:1;
        }
    }
}
