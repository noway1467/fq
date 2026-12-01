using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using FeiqLight;

internal static class StartupSmoke
{
    private delegate bool WindowVisitor(IntPtr window, IntPtr parameter);
    [DllImport("user32.dll")] private static extern bool EnumWindows(WindowVisitor visitor, IntPtr parameter);
    [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(IntPtr window, out uint process);
    [DllImport("user32.dll")] private static extern bool IsWindowVisible(IntPtr window);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] private static extern int GetWindowText(IntPtr window, StringBuilder text, int capacity);
    [DllImport("user32.dll")] private static extern bool PostMessage(IntPtr window, uint message, IntPtr wParam, IntPtr lParam);
    private static bool AnyVisible(Process process)
    {
        bool visible=false;EnumWindows((window,unused)=>{uint id;GetWindowThreadProcessId(window,out id);if(id==process.Id&&IsWindowVisible(window))visible=true;return true;},IntPtr.Zero);return visible;
    }
    private static void Close(Process process)
    {
        if(process==null||process.HasExited)return;
        EnumWindows((window,unused)=>{uint id;GetWindowThreadProcessId(window,out id);if(id==process.Id){StringBuilder text=new StringBuilder(256);GetWindowText(window,text,text.Capacity);if(text.ToString()=="飞Q")PostMessage(window,0x0010,IntPtr.Zero,IntPtr.Zero);}return true;},IntPtr.Zero);
        if(!process.WaitForExit(5000))throw new IOException("测试进程未正常退出，保留隔离资料；PID="+process.Id);
    }
    private static void Require(bool condition,string message) { if(!condition)throw new Exception(message); }
    [STAThread]
    private static int Main(string[] args)
    {
        Console.OutputEncoding=Encoding.UTF8;
        Application.EnableVisualStyles(); Application.SetCompatibleTextRenderingDefault(false);
        string executable=Path.GetFullPath(args[0]),data=Path.GetFullPath(args[1]);
        string root=Path.Combine(data,"startup-"+Guid.NewGuid().ToString("N").Substring(0,12));
        Process process=null,duplicate=null;
        try
        {
            Directory.CreateDirectory(root);
            int port=FeiqLight.Tests.LoopbackPorts.Chat();
            LocalStore store=new LocalStore(Path.Combine(root,"资料 with spaces"));
            AppSettings settings=new AppSettings { Port=port,Nickname="自启动真实烟测",CloseToTray=false,Notifications=false,ReceiveFolder=Path.Combine(root,"received") };
            string oldExecutable=Path.Combine(root,"FeiQ-previous.exe");
            File.Copy(args.Length>2?Path.GetFullPath(args[2]):executable,oldExecutable);
            WindowsStartup oldStartup=new WindowsStartup(Path.Combine(root,"startup-links"),oldExecutable,store.Root,port,true);
            settings.StartWithWindows=true;settings.DarkMode=true;settings.Accent="slate";settings.AutoReceiveFiles=false;settings.BatchFileLimit=321;settings.GuestLifetimeMinutes=180;
            oldStartup.SaveSettings(store,store.LoadSettings(),settings);
            File.Delete(oldExecutable);
            WindowsStartup startup=new WindowsStartup(Path.Combine(root,"startup-links"),executable,store.Root,port,true);
            Require(!startup.IsEnabled,"迁移前快捷方式已经指向新包，夹具无效");
            byte[] originalSettings=File.ReadAllBytes(Path.Combine(store.Root,"settings.json"));
            using(LanService network=new LanService(store.LoadSettings(),port,true,"startup-upgrade"))
            using(MainForm main=new MainForm(network,store,startup,true))
            {
                Require(startup.IsEnabled,"首次运行新版未自动迁移旧快捷方式");
                Require(originalSettings.SequenceEqual(File.ReadAllBytes(Path.Combine(store.Root,"settings.json"))),"快捷方式迁移重写了原配置");
            }
            Console.WriteLine("PASS 升级自动迁移自启动：旧包已移除、链接指向新包、原配置字节不变");
            int originalPort=port;
            for(int launch=0;launch<2;launch++)
            {
                if(launch==1) {
                    port=FeiqLight.Tests.LoopbackPorts.Chat();
                    settings=store.LoadSettings();settings.Port=port;store.SaveSettings(settings);
                }
                ProcessStartInfo start=launch==0?new ProcessStartInfo(startup.ShortcutPath){UseShellExecute=true}:new ProcessStartInfo(executable,"--autostart --loopback --port "+originalPort+" --profile \""+store.Root+"\""){UseShellExecute=false,WindowStyle=ProcessWindowStyle.Hidden};
                process=Process.Start(start);
                Require(process!=null,"启动未返回进程句柄");
                using(UdpClient socket=new UdpClient(new IPEndPoint(IPAddress.Loopback,0)))
                {
                    socket.Client.ReceiveTimeout=200;bool ready=false;Stopwatch timer=Stopwatch.StartNew();
                    while(!ready&&timer.ElapsedMilliseconds<10000)
                    {
                        Require(!process.HasExited,"自启动进程提前退出");
                        byte[] query=Protocol.Encode(123,"startup-smoke","loopback",Protocol.Entry|Protocol.Utf8|Protocol.CapUtf8,"烟测",null);
                        socket.Send(query,query.Length,new IPEndPoint(IPAddress.Loopback,port));
                        try { IPEndPoint remote=new IPEndPoint(IPAddress.Any,0);Packet packet;byte[] response=socket.Receive(ref remote);ready=remote.Port==port&&Protocol.TryParse(response,out packet)&&packet.Body==settings.Nickname; }
                        catch(SocketException) { Thread.Sleep(50); }
                    }
                    Require(ready,"EXE 未使用已保存的隔离端口回应 UDP");
                    Require(!AnyVisible(process),"自启动仍显示主窗口或错误弹窗");
                    duplicate=Process.Start(new ProcessStartInfo(startup.ShortcutPath){UseShellExecute=true});
                    Require(duplicate!=null&&duplicate.WaitForExit(5000)&&duplicate.ExitCode==0,"重复自启动没有静默退出");
                    Require(!process.HasExited,"重复启动影响了原实例");
                }
                Close(process);process.Dispose();process=null;duplicate.Dispose();duplicate=null;
                AppSettings retained=store.LoadSettings();
                Require(retained.StartWithWindows&&retained.DarkMode&&retained.Accent=="slate"&&!retained.AutoReceiveFiles&&retained.BatchFileLimit==321&&retained.GuestLifetimeMinutes==180,"新版启动后丢失原配置");
                Console.WriteLine("PASS "+(launch==0?"真实快捷方式使用保存端口":"更换保存端口后兼容旧快捷方式参数")+"："+port);
            }
            startup.SetEnabled(false);Require(!File.Exists(startup.ShortcutPath),"关闭后启动项仍存在");
            Console.WriteLine("STARTUP PASS: real .lnk -> packaged EXE; quoted Chinese/space profile; loopback UDP; no visible window; duplicate exits silently; normal close; own link removed.");
            return 0;
        }
        catch(Exception e){Console.WriteLine("STARTUP FAIL: "+e);return 1;}
        finally
        {
            try { Close(duplicate);Close(process); }
            finally
            {
                bool stopped=(process==null||process.HasExited)&&(duplicate==null||duplicate.HasExited);
                if(process!=null)process.Dispose();if(duplicate!=null)duplicate.Dispose();
                string absolute=Path.GetFullPath(root),prefix=data.TrimEnd(Path.DirectorySeparatorChar)+Path.DirectorySeparatorChar;
                if(stopped&&absolute.StartsWith(prefix,StringComparison.OrdinalIgnoreCase)&&Directory.Exists(absolute))Directory.Delete(absolute,true);
            }
        }
    }
}
