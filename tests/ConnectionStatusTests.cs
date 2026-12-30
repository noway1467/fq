using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static class ConnectionStatusTests
    {
        private static string root, previews;
        private static string[] filters;
        private static readonly HashSet<string> matchedFilters = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        private static int passed, failed;
        private static void Check(bool condition, string message) { if (!condition) throw new Exception(message); }
        private static object Field(object owner, string name) { return owner.GetType().GetField(name, BindingFlags.Instance | BindingFlags.NonPublic).GetValue(owner); }
        private static void Pump(Func<bool> done, string message)
        {
            Stopwatch clock = Stopwatch.StartNew();
            while (!done() && clock.ElapsedMilliseconds < 8000) { Application.DoEvents(); Thread.Sleep(10); }
            Application.DoEvents(); Check(done(), message);
        }
        private static int FreePort()
        {
            return LoopbackPorts.Chat();
        }
        private static bool UnicastsIdle(LanService node)
        {
            lock (Field(node, "gate")) return ((System.Collections.IDictionary)Field(node, "unicasts")).Count == 0;
        }
        private static LanService Node(string folder, string name)
        {
            var settings = new AppSettings { Nickname = name, Notifications = false, DiagnosticsEnabled = true, ReceiveFolder = Path.Combine(folder, "received") };
            var node = new LanService(settings, FreePort(), true, name);
            node.HeartbeatRetry = TimeSpan.FromMilliseconds(200);
            node.HeartbeatIdle = TimeSpan.FromHours(1);
            node.ConfigureSecurity(folder, (peer, code) => true);
            node.Start(); return node;
        }
        private sealed class Pair : IDisposable
        {
            internal readonly LanService Receiver, Sender;
            internal readonly MainForm Main;
            internal readonly LocalStore Store;
            internal readonly ConcurrentQueue<string> Errors = new ConcurrentQueue<string>();
            internal readonly Peer Target, Back;
            internal readonly Label Status;
            internal int Received;
            internal Pair(string name)
            {
                string folder = Path.Combine(root, name);
                Store = new LocalStore(Path.Combine(folder, "receiver"));
                Receiver = Node(Store.Root, "Windows 状态检查");
                Sender = Node(Path.Combine(folder, "sender"), "Android VPN 长名称 / 测试设备");
                Main = new MainForm(Receiver, Store);
                Main.Show(); Main.NetworkStarted();
                Status = (Label)Field(Main, "status");
                Receiver.Error += Errors.Enqueue;
                Receiver.MessageReceived += message => Interlocked.Increment(ref Received);
                Sender.Probe(new IPEndPoint(IPAddress.Loopback, Receiver.Port));
                Pump(() => Receiver.Peers.Count == 1 && Sender.Peers.Count == 1, "发现未完成");
                Target = Sender.Peers.Single(); Back = Receiver.Peers.Single();
                Sender.VerifyPeer(Target);
                Pump(() => Idle() && Status.Text == "1 人在线 · 1 个会话", "在线状态未就绪：" + Status.Text);
            }
            internal bool Idle() { lock (Field(Receiver, "gate")) return ((HashSet<TcpClient>)Field(Receiver, "connections")).Count == 0; }
            public void Dispose() { Sender.Dispose(); Main.ExitApplication(); Main.Dispose(); Receiver.Dispose(); Application.DoEvents(); }
        }
        private static byte[] Hello(LanService node, string fingerprint)
        {
            return Protocol.Encode(0, node.Login, node.Host, Protocol.Entry | Protocol.Utf8, node.Settings.Nickname, node.Settings.Group, node.Settings.DeviceId, null, fingerprint);
        }
        private static SslStream Authenticate(Pair pair, TcpClient raw)
        {
            raw.Connect(IPAddress.Loopback, pair.Receiver.Port);
            raw.GetStream().Write(new byte[] { 70, 81, 50, 10 }, 0, 4);
            SslStream tls = pair.Sender.Security.Client(raw, pair.Receiver.Security.Fingerprint);
            tls.ReadTimeout = 5000; tls.WriteTimeout = 5000;
            SecureIdentity.WriteFrame(tls, Hello(pair.Sender, pair.Sender.Security.Fingerprint));
            SecureIdentity.ReadFrame(tls, 4096);
            SecureIdentity.WriteText(tls, "YES");
            Check(SecureIdentity.ReadText(tls, 16) == "YES", "真实 TLS 身份核对失败");
            return tls;
        }
        private static void Interrupt(Pair pair, bool reset)
        {
            using (TcpClient raw = new TcpClient())
            using (SslStream tls = Authenticate(pair, raw))
            {
                // 模拟切网关闭旧连接；正常同步和直连抢占后也会在业务头之前结束连接。
                if (reset) { raw.Client.LingerState = new LingerOption(true, 0); raw.Close(); }
            }
            Pump(pair.Idle, "中断的连接没有释放");
        }
        private static void Render(Pair pair, string name)
        {
            pair.Main.Refresh(); Application.DoEvents();
            using (Bitmap image = new Bitmap(pair.Main.Width, pair.Main.Height))
            {
                pair.Main.DrawToBitmap(image, new Rectangle(Point.Empty, image.Size));
                image.Save(Path.Combine(previews, name + ".png"), ImageFormat.Png);
            }
        }
        private static void Run(string name, Action test)
        {
            if (filters.Length > 0)
            {
                bool selected = false;
                foreach (string keyword in filters)
                {
                    if (name.IndexOf(keyword, StringComparison.OrdinalIgnoreCase) < 0) continue;
                    matchedFilters.Add(keyword);
                    selected = true;
                }
                if (!selected) return;
            }
            try { test(); passed++; Console.WriteLine("PASS " + name); }
            catch (Exception error) { failed++; Console.WriteLine("FAIL " + name + ": " + error); }
        }
        [STAThread]
        public static int Main(string[] args)
        {
            Console.OutputEncoding = Encoding.UTF8;
            Application.EnableVisualStyles(); Application.SetCompatibleTextRenderingDefault(false);
            WindowsFormsSynchronizationContext.AutoInstall = false;
            SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            root = Path.GetFullPath(args[0]); previews = Path.GetFullPath(args[1]);
            string filterText = args.Length > 2 ? args[2] : "";
            filters = String.IsNullOrWhiteSpace(filterText) ? new string[0] : filterText.Split('|')
                .Select(keyword => keyword.Trim()).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
            if (filters.Any(keyword => keyword.Length == 0))
            {
                Console.WriteLine("FAIL 测试筛选包含空关键词");
                return 1;
            }
            Directory.CreateDirectory(root); Directory.CreateDirectory(previews);
            Run("退出不等待忙碌发送锁，未确认消息落盘并释放连接", () => {
                using (Pair pair = new Pair("shutdown-busy"))
                using (var held = new ManualResetEventSlim())
                using (var release = new ManualResetEventSlim())
                {
                    pair.Sender.Dispose();
                    var listener = new TcpListener(IPAddress.Loopback, FreePort());
                    listener.Start();
                    Task blocker = null;
                    try
                    {
                        var target = new Peer {
                            Endpoint = (IPEndPoint)listener.LocalEndpoint, Login = pair.Back.Login,
                            DeviceId = pair.Back.DeviceId, Fingerprint = pair.Back.Fingerprint
                        };
                        ChatRecord waiting = pair.Receiver.SendMessage(target, "退出前未确认的原消息 中文 / English", null);
                        pair.Store.Append(waiting);
                        Pump(listener.Pending, "待确认消息未进入真实连接");
                        using (TcpClient stalled = listener.AcceptTcpClient())
                        {
                            blocker = Task.Run(() => {
                                lock (Field(pair.Receiver, "sendGate")) { held.Set(); release.Wait(1700); }
                            });
                            Check(held.Wait(2000), "退出测试发送锁没有就绪");
                            Stopwatch elapsed = Stopwatch.StartNew();
                            pair.Main.ExitApplication();
                            elapsed.Stop();
                            Check(elapsed.ElapsedMilliseconds < 500 && !blocker.IsCompleted,
                                "退出仍等待发送锁 " + elapsed.ElapsedMilliseconds + "ms");
                            Check(pair.Main.IsDisposed && !pair.Receiver.NetworkAvailable && pair.Idle(),
                                "退出未释放窗口或活跃连接");
                            Check(pair.Receiver.PendingMessageCount == 0, "退出残留待确认消息");
                            ChatRecord saved = new LocalStore(pair.Store.Root).History(target.Id, 10).Single();
                            Check(saved.Packet == waiting.Packet && saved.Text == waiting.Text
                                && saved.State == "已退出，未确认送达" && saved.DeliveryPolicy == SendRetry.Retryable,
                                "退出没有保存原号消息及可重试状态");
                            using (var rebound = new UdpClient(AddressFamily.InterNetwork))
                                rebound.Client.Bind(new IPEndPoint(IPAddress.Loopback, pair.Receiver.Port));
                            var reboundListener = new TcpListener(IPAddress.Loopback, pair.Receiver.Port);
                            reboundListener.Start();
                            reboundListener.Stop();
                            pair.Receiver.Dispose();
                            Console.WriteLine("METRIC 退出返回 " + elapsed.ElapsedMilliseconds
                                + "ms；发送锁仍被占用；原号消息已落盘；UDP/TCP 端口可重新绑定");
                        }
                    }
                    finally
                    {
                        release.Set();
                        if (blocker != null) Check(blocker.Wait(2000), "退出测试发送锁未释放");
                        listener.Stop();
                    }
                }
            });
            Run("发送锁空闲时退出仍通知旧端联系人", () => {
                using (LanService node = Node(Path.Combine(root, "shutdown-notice"), "退出通知检查"))
                using (var remote = new UdpClient(new IPEndPoint(IPAddress.Loopback, 0)))
                {
                    byte[] entry = Protocol.Encode(1, "legacy-exit", "loopback", Protocol.Entry | Protocol.Utf8,
                        "旧端联系人", null);
                    remote.Send(entry, entry.Length, new IPEndPoint(IPAddress.Loopback, node.Port));
                    Pump(() => node.Peers.Count == 1 && remote.Available > 0, "旧端联系人未发现");
                    IPEndPoint endpoint = new IPEndPoint(IPAddress.Any, 0);
                    remote.Receive(ref endpoint);
                    node.Dispose();
                    Pump(() => remote.Available > 0, "空闲退出未发送离线通知");
                    Packet exit;
                    Check(Protocol.TryParse(remote.Receive(ref endpoint), out exit) && exit.Mode == Protocol.Exit
                        && endpoint.Port == node.Port, "离线通知报文或源端口发生变化");
                }
            });
            Run("TLS 握手中断流不残留安全连接错误", () => {
                using (Pair pair = new Pair("handshake-eof"))
                {
                    using (TcpClient raw = new TcpClient())
                    {
                        raw.Connect(IPAddress.Loopback, pair.Receiver.Port);
                        raw.GetStream().Write(new byte[] { 70, 81, 50, 10 }, 0, 4);
                        Pump(() => !pair.Idle(), "握手请求没有被接受");
                        raw.Client.Shutdown(SocketShutdown.Send);
                        Pump(pair.Idle, "握手中断的连接没有释放");
                    }
                    Check(pair.Errors.IsEmpty && pair.Status.Text == "1 人在线 · 1 个会话", "握手 EOF 仍覆盖状态：" + pair.Status.Text);
                    Check(new Diagnostics(pair.Store.Root, () => true).Read().Contains("ConnectionInterrupted"), "握手中断未记录诊断");
                    Render(pair, "handshake-eof");
                }
            });
            Run("慢刷新：离线单播满载时合并定时与手动刷新，在线联系人仍能应答", () => {
                using (Pair pair = new Pair("refresh-overlap"))
                using (var promoted = new UdpClient(new IPEndPoint(IPAddress.Loopback, 0)))
                {
                    LanService node = pair.Receiver;
                    ((System.Threading.Timer)Field(node, "timer")).Dispose();
                    var blocked = new TaskCompletionSource<int>(TaskCreationOptions.RunContinuationsAsynchronously);
                    var counts = new ConcurrentDictionary<IPEndPoint, int>();
                    var originalSend = node.SendDatagram;
                    var late = (IPEndPoint)promoted.Client.LocalEndPoint;
                    int stalled = 0;
                    node.SendDatagram = (socket, bytes, target) => {
                        if (target.Equals(pair.Back.Endpoint)) return originalSend(socket, bytes, target);
                        counts.AddOrUpdate(target, 1, (key, previous) => previous + 1);
                        // 一路在返回 Task 之前卡住，其余在返回 Task 后挂起。
                        if (Interlocked.Exchange(ref stalled, 1) == 0 && !blocked.Task.Wait(8000))
                            throw new TimeoutException("驱动同步入口未释放");
                        return blocked.Task;
                    };
                    string[] history = Enumerable.Range(2, 23).Select(i => "127.0.0." + i + ":2425").Append(late.ToString()).ToArray();
                    node.Settings.KnownPeers = history;
                    node.RestoreHistoryContacts(new[] { new SavedConversation { Endpoint = history[0], Login = "offline" } });
                    var tick = typeof(LanService).GetMethod("Tick", BindingFlags.Instance | BindingFlags.NonPublic);
                    var last = typeof(LanService).GetField("lastRefresh", BindingFlags.Instance | BindingFlags.NonPublic);
                    var button = (Button)Field(pair.Main, "refresh");
                    try
                    {
                        Check(Task.Run(() => node.Refresh()).Wait(2000), "首次刷新等待了离线地址的发送结果");
                        Pump(() => counts.Count == 8, "同步阻塞占住了共用发送锁，其他地址无法提交");
                        int active = counts.Count;
                        Check(active > 0 && active < history.Length, "离线探测没有限制并发");
                        for (int i = 0; i < 20; i++)
                        {
                            last.SetValue(node, DateTime.MinValue);
                            tick.Invoke(node, new object[] { null });
                        }
                        TimeSpan seen = pair.Back.Seen;
                        Stopwatch elapsed = Stopwatch.StartNew();
                        button.PerformClick();
                        Pump(() => button.Enabled, "离线单播阻塞了手动刷新");
                        elapsed.Stop();
                        Check(elapsed.ElapsedMilliseconds < 1000 && !blocked.Task.IsCompleted, "手动刷新仍等待慢单播");
                        Pump(() => pair.Back.Seen > seen, "离线单播挤掉了在线联系人的真实应答");
                        Check(counts.Count == active && counts.Values.All(n => n == 1), "慢单播重复占用发送名额");
                        byte[] answer = Protocol.Encode(1, "promoted", "test", Protocol.AnswerEntry | Protocol.Utf8, "新上线", null);
                        promoted.Send(answer, answer.Length, new IPEndPoint(IPAddress.Loopback, node.Port));
                        Pump(() => node.Peers.Any(p => p.Online && p.Endpoint.Equals(late)), "排队联系人未通过回环上线");
                        node.Refresh();
                        Pump(() => counts.ContainsKey(late), "排队地址上线后仍被离线队列阻挡");
                        Console.WriteLine("METRIC 20 轮定时刷新，离线在途 " + active + "，手动刷新 " + elapsed.ElapsedMilliseconds + "ms");
                    }
                    finally { blocked.TrySetResult(1); }
                    Pump(() => UnicastsIdle(node), "单播名额释放后未排空");
                    Check(counts.Count == history.Length && counts.Values.All(n => n == 1), "有历史地址遗漏或重放积压探测");
                    Check(pair.Back.Online && pair.Errors.IsEmpty, "离线单播导致可信联系人掉线或报错");
                }
            });
            Run("慢刷新：心跳在途不误判离线，切网丢弃旧地址与迟到结果", () => {
                using (LanService node = Node(Path.Combine(root, "refresh-epoch"), "探测端"))
                using (var remote = new UdpClient(new IPEndPoint(IPAddress.Loopback, 0)))
                {
                    ((System.Threading.Timer)Field(node, "timer")).Dispose();
                    var errors = new ConcurrentQueue<string>();
                    node.Error += errors.Enqueue;
                    byte[] answer = Protocol.Encode(1, "old", "host", Protocol.AnswerEntry | Protocol.Utf8, "在线设备", null);
                    var local = new IPEndPoint(IPAddress.Loopback, node.Port);
                    remote.Send(answer, answer.Length, local);
                    Pump(() => node.Peers.Count == 1, "未收到回环在线证据");
                    Peer peer = node.Peers.Single();
                    var tick = typeof(LanService).GetMethod("Tick", BindingFlags.Instance | BindingFlags.NonPublic);
                    var reset = typeof(LanService).GetMethod("ResetNetwork", BindingFlags.Instance | BindingFlags.NonPublic);
                    var pending = new TaskCompletionSource<int>();
                    int attempts = 0;
                    node.SendDatagram = (socket, bytes, target) => {
                        Interlocked.Increment(ref attempts);
                        return pending.Task;
                    };
                    node.Revalidate();
                    Pump(() => Volatile.Read(ref attempts) == 1, "心跳发送没有启动");
                    for (int i = 0; i < 20; i++) tick.Invoke(node, new object[] { null });
                    Check(peer.Online && peer.Misses == 0 && attempts == 1, "未发完的心跳被重复计为失联");
                    TimeSpan seen = peer.Seen;
                    remote.Send(answer, answer.Length, local);
                    Pump(() => peer.Seen > seen, "未接收在途期间的应答");
                    pending.SetResult(1);
                    Pump(() => UnicastsIdle(node), "应答后的发送未结束");
                    Check(peer.Misses == 0 && peer.Online, "迟到完成覆盖了新应答");
                    pending = new TaskCompletionSource<int>();
                    node.Settings.KnownPeers = Enumerable.Range(2, 20).Select(i => "127.0.0." + i + ":2425").ToArray();
                    node.Revalidate();
                    tick.Invoke(node, new object[] { null });
                    Pump(() => Volatile.Read(ref attempts) == 10, "旧网队列未达到预期并发");
                    int beforeReset = attempts;
                    reset.Invoke(node, null);
                    node.Settings.KnownPeers = new string[0];
                    var current = new TaskCompletionSource<int>();
                    node.SendDatagram = (socket, bytes, target) => {
                        Interlocked.Increment(ref attempts);
                        return current.Task;
                    };
                    node.Refresh();
                    Pump(() => Volatile.Read(ref attempts) == beforeReset + 1, "切网后的探测未启动");
                    pending.SetException(new SocketException((int)SocketError.NetworkDown));
                    node.Refresh();
                    Check(attempts == beforeReset + 1 && errors.IsEmpty && !peer.Online && peer.Misses == 0,
                        "旧网络回调重发、误报错误或移除了新网络探测");
                    current.SetResult(1);
                    Pump(() => UnicastsIdle(node), "切网后的首次探测未结束");
                    node.Refresh();
                    Pump(() => Volatile.Read(ref attempts) == beforeReset + 2 && UnicastsIdle(node), "新网络复核未恢复");
                    Check(errors.IsEmpty, "旧代次的发送失败被报告到新网络");
                }
            });
            Run("慢刷新：持续发送异常的主机仍按真实尝试判离线，收到应答后恢复", () => {
                using (LanService node = Node(Path.Combine(root, "refresh-unreachable"), "回环"))
                using (var remote = new UdpClient(new IPEndPoint(IPAddress.Loopback, 0)))
                {
                    ((System.Threading.Timer)Field(node, "timer")).Dispose();
                    var tick = typeof(LanService).GetMethod("Tick", BindingFlags.Instance | BindingFlags.NonPublic);
                    byte[] answer = Protocol.Encode(1, "missing", "host", Protocol.AnswerEntry | Protocol.Utf8, "失联测试", null);
                    var local = new IPEndPoint(IPAddress.Loopback, node.Port);
                    remote.Send(answer, answer.Length, local);
                    Pump(() => node.Peers.Count == 1, "回环联系人未上线");
                    Peer peer = node.Peers.Single();
                    int attempts = 0;
                    node.SendDatagram = (socket, bytes, target) => {
                        var error = new SocketException((int)SocketError.HostUnreachable);
                        if (Interlocked.Increment(ref attempts) == 1) throw error;
                        return Task.FromException<int>(error);
                    };
                    node.HeartbeatIdle = TimeSpan.Zero;
                    for (int i = 0; i <= node.IdleMisses; i++)
                    {
                        peer.Probed = TimeSpan.FromDays(-1);
                        tick.Invoke(node, new object[] { null });
                        Pump(() => UnicastsIdle(node), "失败的发送未释放名额");
                        if (i < node.IdleMisses) Check(peer.Online && peer.Misses == i + 1, "复核次数与实际失败次数不一致");
                    }
                    Check(!peer.Online && attempts == node.IdleMisses, "主机持续不可达时仍显示在线");
                    remote.Send(answer, answer.Length, local);
                    Pump(() => peer.Online && peer.Misses == 0, "主机恢复回应后未上线");
                }
            });
            Run("慢刷新：异步失败释放名额，资料变更只补发最终值", () => {
                using (LanService node = Node(Path.Combine(root, "refresh-profile"), "旧昵称"))
                using (var remote = new UdpClient(new IPEndPoint(IPAddress.Loopback, 0)))
                {
                    ((System.Threading.Timer)Field(node, "timer")).Dispose();
                    string address = remote.Client.LocalEndPoint.ToString();
                    node.Settings.KnownPeers = new[] { address };
                    var errors = new ConcurrentQueue<string>();
                    node.Error += errors.Enqueue;
                    var pending = new TaskCompletionSource<int>(TaskCreationOptions.RunContinuationsAsynchronously);
                    var send = node.SendDatagram;
                    int attempts = 0;
                    node.SendDatagram = (socket, bytes, target) => {
                        if (Interlocked.Increment(ref attempts) == 1) return pending.Task;
                        return send(socket, bytes, target);
                    };
                    node.Refresh();
                    Pump(() => Volatile.Read(ref attempts) == 1, "旧资料尚未开始发送");
                    node.Settings.Nickname = "第一次改名";
                    node.Revalidate();
                    node.Settings.Nickname = "最终昵称";
                    node.Revalidate();
                    Check(attempts == 1, "旧发送未结束就并行发出了多份资料");
                    pending.SetException(new SocketException((int)SocketError.NoBufferSpaceAvailable));
                    Pump(() => UnicastsIdle(node) && remote.Available > 0 && errors.Count == 1,
                        "失败后没有报告错误或补发最新资料");
                    Packet packet;
                    var source = new IPEndPoint(IPAddress.Any, 0);
                    Check(Protocol.TryParse(remote.Receive(ref source), out packet) && packet.Mode == Protocol.Entry &&
                        packet.Body == "最终昵称" && source.Port == node.Port && attempts == 2, "合并刷新丢失最新资料或源端口");
                }
            });
            Run("慢刷新：维护回调不重入，忙时收到的切网信号下一拍处理", () => {
                using (LanService node = Node(Path.Combine(root, "refresh-timer"), "回环"))
                using (var entered = new ManualResetEventSlim())
                using (var release = new ManualResetEventSlim())
                {
                    ((System.Threading.Timer)Field(node, "timer")).Dispose();
                    var flags = BindingFlags.Instance | BindingFlags.NonPublic;
                    var tick = typeof(LanService).GetMethod("Tick", flags);
                    typeof(LanService).GetField("lastRefresh", flags).SetValue(node, DateTime.MinValue);
                    int timers = 0, changes = 0;
                    node.BeginRefreshTiming = source => {
                        if (source == RefreshSource.Timer && Interlocked.Increment(ref timers) == 1)
                        {
                            entered.Set();
                            release.Wait(4000);
                        }
                        if (source == RefreshSource.NetworkChange) Interlocked.Increment(ref changes);
                        return null;
                    };
                    Task first = Task.Run(() => tick.Invoke(node, new object[] { null }));
                    try
                    {
                        Check(entered.Wait(2000), "定时刷新未进入");
                        typeof(LanService).GetMethod("OnNetworkChanged", flags).Invoke(node, new object[] { null, EventArgs.Empty });
                        for (int i = 0; i < 20; i++) tick.Invoke(node, new object[] { null });
                        Check(!first.IsCompleted && timers == 1 && changes == 0, "维护回调重入");
                    }
                    finally
                    {
                        release.Set();
                        Check(first.Wait(2000), "定时刷新未退出");
                    }
                    tick.Invoke(node, new object[] { null });
                    tick.Invoke(node, new object[] { null });
                    Check(timers == 1 && changes == 1, "切网请求丢失或重复执行");
                }
            });
            Run("慢刷新不阻塞界面，连续点击和菜单入口共用一次请求", () => {
                using (Pair pair = new Pair("refresh-responsive"))
                using (var held = new ManualResetEventSlim())
                using (var release = new ManualResetEventSlim())
                {
                    // 用回环发送锁模拟系统网络阻塞，不扫描宿主网卡或等待真实设备。
                    Task blocker = Task.Run(() => { lock (Field(pair.Receiver, "sendGate")) { held.Set(); release.Wait(4000); } });
                    Check(held.Wait(2000), "测试发送锁没有就绪");
                    var button = (Button)Field(pair.Main, "refresh");
                    var journal = (Diagnostics)Field(pair.Main, "diagnostics");
                    int epoch = pair.Receiver.TransportEpoch;
                    MethodInfo refresh = typeof(MainForm).GetMethod("RefreshNetwork", BindingFlags.Instance | BindingFlags.NonPublic);
                    TimeSpan before = (TimeSpan)Field(pair.Receiver, "verifyFrom");
                    try
                    {
                        pair.Status.Text = "安全连接未完成：旧提示";
                        Stopwatch elapsed = Stopwatch.StartNew(); button.PerformClick(); elapsed.Stop();
                        Check(elapsed.ElapsedMilliseconds < 500, "刷新阻塞界面 " + elapsed.ElapsedMilliseconds + "ms");
                        Pump(() => (TimeSpan)Field(pair.Receiver, "verifyFrom") > before, "后台刷新未启动");
                        TimeSpan first = (TimeSpan)Field(pair.Receiver, "verifyFrom");
                        for (int i = 0; i < 30; i++) { button.PerformClick(); refresh.Invoke(pair.Main, null); }
                        bool responded = false; pair.Main.BeginInvoke((MethodInvoker)(() => responded = true));
                        Pump(() => responded, "刷新期间 UI 消息无法处理");
                        Check(!button.Enabled && (TimeSpan)Field(pair.Receiver, "verifyFrom") == first, "重复点击排入了新的刷新");
                        Pump(() => journal.Read().Contains("当前步骤 等待发送锁"), "在途诊断未定位到发送锁");
                        Stopwatch holdTime = Stopwatch.StartNew();
                        string snapshot = Path.Combine(previews, "refresh-running.txt");
                        Check(journal.Export(snapshot) && File.ReadAllText(snapshot).Contains("[手动刷新] 已耗时 "),
                            "刷新过程中无法导出当前阶段");
                        Console.WriteLine("METRIC 刷新点击返回 " + elapsed.ElapsedMilliseconds + "ms；30 次连续调用未新增刷新；UI 回调已执行");
                        Render(pair, "refresh-pending");
                        Pump(() => holdTime.ElapsedMilliseconds >= 500, "未覆盖慢刷新详细记录阈值");
                    }
                    finally { release.Set(); Check(blocker.Wait(2000), "测试发送锁未释放"); }
                    Pump(() => button.Enabled, "刷新完成后按钮未恢复");
                    Check(pair.Status.Text == "1 人在线 · 1 个会话", "刷新结束仍残留错误：" + pair.Status.Text);
                    string report = Path.Combine(previews, "refresh-complete.txt");
                    Check(journal.Export(report), "没有导出刷新记录");
                    string text = File.ReadAllText(report);
                    string entry = File.ReadAllLines(report).Single(line => line.Contains(" [手动刷新] "));
                    Check(entry.Contains("正常完成") && entry.Contains("联系人 1 | 在线 1") && entry.Contains("单播 1") &&
                        !entry.Contains(" 0ms") && !entry.Contains("错误码") && !entry.Contains("当前步骤") &&
                        !text.Contains("127.0.0.1") && !text.Contains(pair.Store.Root) &&
                        !text.Contains(pair.Back.Nickname) && !text.Contains(pair.Receiver.Settings.DeviceId), "刷新记录不完整或未脱敏");
                    Func<string, long> ms = name => long.Parse(System.Text.RegularExpressions.Regex.Match(
                        entry, name + " ([0-9]+)ms").Groups[1].Value);
                    Check(ms("等待发送锁") >= 500 && ms("总耗时") >= ms("等待发送锁"), "发送锁耗时未计入按钮等待");
                    Check(epoch == pair.Receiver.TransportEpoch && pair.Back.Online &&
                        pair.Receiver.Security.IsTrusted(pair.Back.DeviceId, pair.Back.Fingerprint), "记录诊断导致连接或信任丢失");
                    Console.WriteLine("METRIC " + entry);
                    Render(pair, "refresh-complete");
                    // 完成后允许下一次刷新，避免节流把入口永久锁死。
                    pair.Receiver.Settings.DiagnosticsEnabled = false;
                    before = (TimeSpan)Field(pair.Receiver, "verifyFrom"); button.PerformClick();
                    Pump(() => button.Enabled && (TimeSpan)Field(pair.Receiver, "verifyFrom") > before, "完成后不能再次刷新");
                    Check(journal.Read() == text, "关闭诊断后继续记录刷新");
                }
            });
            Run("慢刷新期间切换搜索仍展示进度，新的错误不会被联系人计数抢占", () => {
                using (Pair pair = new Pair("refresh-status"))
                using (var held = new ManualResetEventSlim())
                using (var release = new ManualResetEventSlim()) {
                    Task blocker = Task.Run(() => { lock (Field(pair.Receiver, "sendGate")) { held.Set(); release.Wait(6000); } });
                    Check(held.Wait(2000), "发送锁未就绪");
                    var button = (Button)Field(pair.Main, "refresh");
                    var search = (TextBox)Field(pair.Main, "search");
                    try {
                        button.PerformClick(); search.Text = "无匹配 / no match";
                        Check(!button.Enabled && pair.Status.Text == "正在刷新", "搜索抢占刷新进度：" + pair.Status.Text);
                        typeof(MainForm).GetMethod("OnError", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(pair.Main, new object[] { "刷新联系人失败：测试 IO 错误" });
                        Pump(() => pair.Status.Text.StartsWith("刷新联系人失败"), "未显示当前错误");
                        search.Clear();
                        Check(pair.Status.Text.StartsWith("刷新联系人失败"), "列表变化清除了当前错误");
                    } finally { release.Set(); Check(blocker.Wait(2000), "发送锁未释放"); }
                    Pump(() => button.Enabled, "刷新未完成");
                    Check(pair.Status.Text.StartsWith("刷新联系人失败"), "刷新收尾清除了当前错误");
                    button.PerformClick(); Pump(() => button.Enabled && pair.Status.Text == "1 人在线 · 1 个会话", "重试成功未恢复在线人数");
                }
            });
            foreach (bool reset in new[] { false, true })
            {
                string name = reset ? "reset-dark" : "eof-light";
                Run("已认证连接" + (reset ? "被重置" : "正常关闭") + "不覆盖在线状态", () => {
                    Theme.Change(reset, "blue");
                    using (Pair pair = new Pair(name))
                    {
                        Interrupt(pair, reset);
                        Render(pair, name);
                        Check(pair.Back.Online, "单条连接关闭误判联系人离线");
                        Check(pair.Status.Text == "1 人在线 · 1 个会话", "在线时残留连接错误：" + pair.Status.Text);
                        Check(pair.Errors.IsEmpty, "临时中断进入全局错误通道");
                        string diagnostics = new Diagnostics(pair.Store.Root, () => true).Read();
                        Check(diagnostics.Contains("ConnectionInterrupted"), "诊断没有记录连接中断");
                        TimeSpan seen = pair.Back.Seen;
                        pair.Receiver.Probe(new IPEndPoint(IPAddress.Loopback, pair.Sender.Port));
                        Pump(() => pair.Back.Seen > seen && pair.Idle() && pair.Status.Text == "1 人在线 · 1 个会话",
                            "探测后未收到新的在线证据或连接未释放");
                        Check(pair.Received == 0, "测试意外依赖业务消息恢复状态");
                        ChatRecord sent = pair.Sender.SendMessage(pair.Target, "中断后正常发送 中文 / English", null);
                        Pump(() => sent.State == "已送达" && pair.Received == 1, "中断后正常消息无法送达");
                    }
                });
            }
            Run("发现连接读取中被重置不覆盖在线状态", () => {
                using (Pair pair = new Pair("discovery-reset"))
                {
                    using (TcpClient raw = new TcpClient())
                    {
                        raw.Connect(IPAddress.Loopback, pair.Receiver.Port);
                        // 请求只送到帧长度，接收方阻塞读取正文时复现底层 SocketException。
                        byte[] prefix = { 70, 81, 68, 10, 0, 0, 4, 0 };
                        raw.GetStream().Write(prefix, 0, prefix.Length);
                        Pump(() => !pair.Idle(), "发现请求没有被接受");
                        raw.Client.LingerState = new LingerOption(true, 0);
                        raw.Close();
                    }
                    Pump(pair.Idle, "被重置的发现连接没有释放");
                    Check(pair.Errors.IsEmpty && pair.Status.Text == "1 人在线 · 1 个会话", "底层重置仍覆盖在线状态：" + pair.Status.Text);
                    Check(new Diagnostics(pair.Store.Root, () => true).Read().Contains("ConnectionInterrupted"), "重置未记入诊断");
                }
            });
            Run("非法安全报文仍显示真实错误", () => {
                using (Pair pair = new Pair("invalid-identity"))
                {
                    using (TcpClient raw = new TcpClient())
                    using (SslStream tls = Authenticate(pair, raw))
                    {
                        SecureIdentity.WriteText(tls, "V\n" + pair.Sender.Port);
                        SecureIdentity.WriteFrame(tls, Hello(pair.Sender, new string('f', 64)));
                        Pump(() => !pair.Errors.IsEmpty, "非法报文错误被隐藏");
                    }
                    Check(pair.Status.Text.Contains("报文身份与证书不一致"), "身份错误提示丢失：" + pair.Status.Text);
                    Check(!new Diagnostics(pair.Store.Root, () => true).Read().Contains("ConnectionInterrupted"), "身份错误被错误归类为临时断线");
                }
            });
            Run("真实离线与重启恢复更新状态且保留信任", () => {
                Theme.Change(false, "blue");
                using (Pair pair = new Pair("restart"))
                {
                    string senderRoot = Path.Combine(root, "restart", "sender"), fingerprint = pair.Sender.Security.Fingerprint;
                    string id = pair.Sender.Settings.DeviceId;
                    // 其它场景将空闲心跳延后1小时；本项须恢复短心跳，不能依赖未认证的UDP退出包。
                    pair.Receiver.HeartbeatIdle = TimeSpan.FromMilliseconds(100);
                    pair.Sender.Dispose();
                    Pump(() => !pair.Back.Online && pair.Status.Text == "0 人在线 · 1 个会话", "真实离线后仍显示在线");
                    Render(pair, "offline-light");
                    using (LanService restarted = Node(senderRoot, "Android VPN 长名称 / 测试设备"))
                    {
                        restarted.Settings.DeviceId = id;
                        restarted.Probe(new IPEndPoint(IPAddress.Loopback, pair.Receiver.Port));
                        Pump(() => pair.Back.Online && pair.Status.Text == "1 人在线 · 1 个会话", "无需发送消息的重启恢复失败");
                        Check(restarted.Security.Fingerprint == fingerprint && pair.Receiver.Security.IsTrusted(id, fingerprint), "恢复改变证书或丢失信任");
                    }
                }
            });
            string[] missing = filters.Where(keyword => !matchedFilters.Contains(keyword)).ToArray();
            foreach (string keyword in missing) Console.WriteLine("FAIL 测试筛选关键词未匹配：" + keyword);
            if (passed + failed == 0) Console.WriteLine("FAIL 没有执行任何测试");
            Console.WriteLine("RESULT " + passed + " passed, " + failed + " failed");
            return failed == 0 && passed > 0 && missing.Length == 0 ? 0 : 1;
        }
    }
}
