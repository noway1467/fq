using System;
using System.IO;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Linq;
using System.Windows.Forms;

namespace FeiqLight
{
    internal static class Program
    {
        [STAThread]
        private static void Main(string[] args)
        {
            Application.EnableVisualStyles(); Application.SetCompatibleTextRenderingDefault(false);
            try
            {
                int? requestedPort = null; bool loopback = false, autoStart = false, plainToolsForTests = false;
                string root = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "FeiqLight"), name = null, peerAddress = null;
                string[] shared=null;
                for (int i = 0; i < args.Length; i++)
                {
                    if (args[i] == "--loopback") loopback = true;
                    else if(args[i]=="--test-plain-tools")plainToolsForTests=true;
                    else if (args[i] == "--autostart") autoStart = true;
                    else if (args[i] == "--port" && i + 1 < args.Length) requestedPort = Int32.Parse(args[++i]);
                    else if (args[i] == "--profile" && i + 1 < args.Length) root = args[++i];
                    else if (args[i] == "--name" && i + 1 < args.Length) name = args[++i];
                    else if (args[i] == "--peer" && i + 1 < args.Length) peerAddress = args[++i];
                    else if(args[i]=="--send"){shared=args.Skip(i+1).ToArray();break;}
                    else throw new ArgumentException("未知参数：" + args[i]);
                }
                if (requestedPort.HasValue && (requestedPort.Value < 1024 || requestedPort.Value > 65535)) throw new ArgumentException("端口须为 1024–65535。");
                if(plainToolsForTests&&!loopback)throw new ArgumentException("明文工具测试入口只能与 --loopback 一起使用。");
                bool created;
                if(shared!=null)WindowsShare.Enqueue(root,shared);
                string profileKey;
                using (SHA256 sha = SHA256.Create()) profileKey = BitConverter.ToString(sha.ComputeHash(Encoding.UTF8.GetBytes(Path.GetFullPath(root).TrimEnd(Path.DirectorySeparatorChar).ToUpperInvariant()))).Replace("-", "");
                using (Mutex profileLock = new Mutex(true, "Local\\FeiqLight-Profile-" + profileKey, out created))
                {
                    if (!created) { if (!autoStart&&shared==null) Notice("已在运行", "此资料目录已被占用，请从托盘打开现有窗口。多实例请使用不同的 --profile 目录。"); return; }
                    LocalStore store = new LocalStore(root); AppSettings settings = store.LoadSettings();
                    int port = requestedPort.HasValue && (!(autoStart || shared != null) || !settings.HasConfiguredPort) ? requestedPort.Value : settings.Port;
                    settings.Port = port;
                    bool portCreated;
                    using (Mutex instance = new Mutex(true, "Local\\FeiqLight-Port-" + port, out portCreated))
                    {
                        if (!portCreated) { if (!autoStart&&shared==null) Notice("已在运行", "此端口已被占用，请从托盘打开现有窗口。"); return; }
                        // 身份先落盘再广播，异常退出也不会在下次启动变成新设备。
                        store.SaveSettings(settings);
                        I18n.Configure(settings.Language);
                        Theme.Configure(settings.FollowSystemTheme ? Theme.SystemDark : settings.DarkMode,settings.Accent);
                        if (!String.IsNullOrWhiteSpace(name)) settings.Nickname = name;
                        string startupFolder = Environment.GetFolderPath(Environment.SpecialFolder.Startup);
                        WindowsStartup startup = loopback || String.IsNullOrWhiteSpace(startupFolder) ? null : new WindowsStartup(startupFolder, Application.ExecutablePath, store.Root, port, false);
                        using (LanService network = new LanService(settings, port, loopback, loopback ? "test-" + port : null))
                        using (MainForm main = new MainForm(network, store, startup, autoStart))
                        {
                            network.RestoreHistoryContacts(store.ImportedConversations());
                            main.PlainToolsForTests=plainToolsForTests;
                            try
                            {
                                // 通信生命周期不依赖窗口 Shown；隐藏启动或托盘运行也必须在线。
                                main.PrepareNetworkCallbacks();
                                network.ConfigureSecurity(store.Root, main.ConfirmSecurity);
                                network.Start();
                                if (peerAddress != null) network.Probe(AddressDialog.Parse(peerAddress, port));
                            }
                            catch (Exception e)
                            {
                                new Diagnostics(store.Root,()=>settings.DiagnosticsEnabled).Record(DiagnosticEvent.NetworkError);
                                Notice("连接失败", e.Message + "\n\n请检查端口 " + port + " 是否被占用。");
                                return;
                            }
                            main.NetworkStarted();
                            main.Shown += delegate { main.NetworkStarted(); };
                            if (!loopback)
                            {
                                try { WindowsShare.Install(Environment.GetFolderPath(Environment.SpecialFolder.SendTo), Application.ExecutablePath, store.Root, port, true); }
                                catch (Exception error) { main.FileReceiveStatus("发送到入口更新失败：" + error.Message); }
                            }
                            Application.Run(main);
                        }
                        instance.ReleaseMutex();
                    }
                    profileLock.ReleaseMutex();
                }
            }
            catch (Exception e) { Notice("启动失败", e.Message); }
        }
        private static void Notice(string title, string text) { using (NoticeDialog dialog = new NoticeDialog(I18n.T(title), I18n.Dynamic(text))) dialog.ShowDialog(); }
    }
}
