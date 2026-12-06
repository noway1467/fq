using System;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;
using FeiqLight;

internal static class SendPreparationRecoveryTests
{
    private static string output;
    private static void Check(bool value, string reason) { if (!value) throw new Exception(reason); }
    private static void Pump(Func<bool> done, string reason)
    {
        var elapsed = Stopwatch.StartNew();
        while (!done() && elapsed.ElapsedMilliseconds < 15000) { Application.DoEvents(); Thread.Sleep(10); }
        Check(done(), reason);
    }
    private static object Field(object target, string name)
    {
        return target.GetType().GetField(name, BindingFlags.Instance | BindingFlags.NonPublic).GetValue(target);
    }
    private static void Reset(LanService node)
    {
        typeof(LanService).GetMethod("ResetNetwork", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(node, null);
        Application.DoEvents();
    }
    private static BubbleHistory.Preparation[] Preparations(ChatForm chat)
    {
        return (BubbleHistory.Preparation[])Field(Field(chat, "history"), "preparations");
    }
    private sealed class Fixture : IDisposable
    {
        internal readonly LanService Local, Remote;
        internal readonly MainForm Main;
        internal readonly LocalStore Store;
        internal readonly Peer Target;
        internal readonly string Source;
        internal readonly ConcurrentQueue<IncomingMessage> Inbox = new ConcurrentQueue<IncomingMessage>();
        internal ChatForm Chat { get { return Main.ActiveChat; } }

        internal Fixture(string root)
        {
            Store = new LocalStore(root);
            Source = Path.Combine(root, "待发送 中文 English 长文件名.txt");
            File.WriteAllText(Source, "切网后继续发给同一个联系人 😀");
            Local = new LanService(new AppSettings { DeviceId = new string('1', 32), AutoRetryTransfers = true,
                AutoReceiveFiles = false, Notifications = false, CloseToTray = false },
                FeiqLight.Tests.LoopbackPorts.Chat(), true, "local");
            Remote = new LanService(new AppSettings { DeviceId = new string('2', 32), Nickname = "同一联系人 English",
                AutoReceiveFiles = false, Notifications = false }, FeiqLight.Tests.LoopbackPorts.Chat(), true, "remote");
            Local.ConfigureSecurity(Path.Combine(root, "a"), (name, code) => true);
            Remote.ConfigureSecurity(Path.Combine(root, "b"), (name, code) => true);
            Target = new Peer { DeviceId = Remote.Settings.DeviceId, Fingerprint = Remote.Security.Fingerprint,
                Login = "remote", Nickname = "同一联系人 English",
                Endpoint = new IPEndPoint(IPAddress.Loopback, FeiqLight.Tests.LoopbackPorts.Chat()) };
            Local.Security.EnsureTrusted(Target.DeviceId, Target.Fingerprint, Target.Nickname);
            Remote.Security.EnsureTrusted(Local.Settings.DeviceId, Local.Security.Fingerprint, "本机");
            Remote.MessageReceived += Inbox.Enqueue;
            Local.Start();
            Main = new MainForm(Local, Store);
            Main.ShowInTaskbar = false;
            Main.Show();
            Main.NetworkStarted();
            Main.OpenChat(Target);
        }

        internal void Send() { Check(Chat.ForwardContent("配文", new[] { Source }), "文件没有进入准备队列"); }
        internal void Online()
        {
            Remote.Start();
            Local.Probe(new IPEndPoint(IPAddress.Loopback, Remote.Port));
            Pump(() => Local.Peers.Any(p => p.DeviceId == Remote.Settings.DeviceId && p.Online), "联系人没有上线");
            Main.TriggerAutoRetry();
        }
        public void Dispose()
        {
            Main.ExitApplication();
            Main.Dispose();
            Local.Dispose();
            Remote.Dispose();
        }
    }

    private static void Recovery(string root)
    {
        foreach (bool dark in new[] { false, true })
        {
            Theme.Configure(dark, "blue");
            using (var f = new Fixture(Path.Combine(root, "resume-" + dark)))
            {
                f.Send();
                Check(Preparations(f.Chat).Single().Status == "等待上线自动发送", "离线等待文案不准确");
                Check(f.Store.History(f.Target.Id, 10).Count == 0, "准备阶段误写历史");
                f.Chat.Width = 400;
                Application.DoEvents();
                using (var image = new Bitmap(f.Main.Width, f.Main.Height))
                {
                    f.Main.DrawToBitmap(image, new Rectangle(Point.Empty, image.Size));
                    image.Save(Path.Combine(output, "waiting-" + (dark ? "dark" : "light") + ".png"));
                }
                Reset(f.Local);
                Check(f.Chat.HasPreparingSends, "切网丢失准备任务");
                f.Online();
                Pump(() => f.Inbox.Count == 1 && !f.Chat.HasPreparingSends, "上线后未自动恢复");
                IncomingMessage received;
                Check(f.Inbox.TryDequeue(out received), "文件邀请缺失");
                var download = f.Remote.ReceiveFileAsync(received.Peer, received.Record.Packet,
                    received.Files.Single(), Path.Combine(f.Store.Root, "received.txt"), null, CancellationToken.None);
                Pump(() => download.IsCompleted, "实际文件下载未结束");
                Check(File.ReadAllBytes(download.Result).SequenceEqual(File.ReadAllBytes(f.Source)), "文件内容不一致");
                f.Main.TriggerAutoRetry();
                Application.DoEvents();
                Check(f.Inbox.IsEmpty, "恢复重复发送");
            }
        }
    }

    private static void Cancel(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "cancel")))
        {
            f.Send();
            Preparations(f.Chat).Single().Cancel();
            Check(!f.Chat.HasPreparingSends && File.Exists(f.Source), "取消未结束任务或删除原文件");
            Reset(f.Local);
            f.Online();
            Application.DoEvents();
            Check(f.Inbox.IsEmpty, "取消任务切网后复活");
        }
    }

    private static void InFlight(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "inflight")))
        using (var entered = new ManualResetEventSlim())
        using (var release = new ManualResetEventSlim())
        {
            f.Online();
            var original = f.Local.HashOutgoingFile;
            f.Local.HashOutgoingFile = path => {
                entered.Set();
                Check(release.Wait(10000), "哈希夹具未释放");
                return original(path);
            };
            string folder = Path.Combine(f.Store.Root, "待发送目录");
            Directory.CreateDirectory(folder);
            File.Copy(f.Source, Path.Combine(folder, Path.GetFileName(f.Source)));
            Check(f.Chat.ForwardContent("配文", new[] { folder }), "文件夹未进入准备队列");
            Pump(() => entered.IsSet, "发送没有进入哈希阶段");
            Reset(f.Local);
            release.Set();
            f.Local.Probe(new IPEndPoint(IPAddress.Loopback, f.Remote.Port));
            Pump(() => f.Inbox.Count == 1 && !f.Chat.HasPreparingSends, "准备过程中切网未恢复");
            Check(f.Store.History(f.Target.Id, 10).Count(r => r.Outgoing) == 1, "重复写入文件消息");
        }
    }

    private static void StopRecovery(string root)
    {
        foreach (bool revoke in new[] { false, true })
        using (var f = new Fixture(Path.Combine(root, "stop-" + revoke)))
        {
            f.Send();
            f.Main.Hide();
            if (revoke) f.Local.ForgetSecurity(f.Target);
            else f.Local.Settings.AutoRetryTransfers = false;
            f.Main.TriggerAutoRetry();
            Pump(() => !f.Chat.HasPreparingSends, "关闭自动重试或撤信后仍在等待自动发送");
            f.Online();
            Application.DoEvents();
            Check(f.Inbox.IsEmpty && File.Exists(f.Source), "停止恢复后仍发出文件或删除原文件");
        }
    }

    private static void NoRePair(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "no-repair")))
        {
            f.Online();
            f.Local.ForgetSecurity(f.Target);
            f.Target.Endpoint = new IPEndPoint(IPAddress.Loopback, f.Remote.Port);
            bool rejected = false;
            try { f.Local.VerifyPeer(f.Target, CancellationToken.None, true); }
            catch (SecureIdentity.TrustException) { rejected = true; }
            Check(rejected && !f.Local.Security.IsTrusted(f.Target.DeviceId, f.Target.Fingerprint),
                "静默认证在撤信后重新配对");
        }
    }

    [STAThread] public static int Main(string[] args)
    {
        Console.OutputEncoding = System.Text.Encoding.UTF8;
        output = args[1];
        Directory.CreateDirectory(output);
        int failed = 0;
        Action<string, Action> run = (name, test) => {
            try { test(); Console.WriteLine("PASS " + name); }
            catch (Exception error) { failed++; Console.WriteLine("FAIL " + name + ": " + error); }
        };
        Application.EnableVisualStyles();
        run("离线切网自动恢复、更新地址、真实传文件及明暗等待状态", () => Recovery(args[0]));
        run("手动取消不恢复", () => Cancel(args[0]));
        run("准备过程中切网不重复提交", () => InFlight(args[0]));
        run("关闭自动重试及撤信不恢复", () => StopRecovery(args[0]));
        run("静默身份核验不重新配对", () => NoRePair(args[0]));
        Console.WriteLine("RESULT passed=" + (5 - failed) + " failed=" + failed);
        return failed == 0 ? 0 : 1;
    }
}
