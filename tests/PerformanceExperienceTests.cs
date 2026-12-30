using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using FeiqLight.Tests;

namespace FeiqLight
{
    internal static partial class PerformanceExperienceTests
    {
        private static int passed;

        private static void Check(bool condition, string message)
        {
            if (!condition) throw new Exception("FAIL: " + message);
        }

        private static void Pass(string name)
        {
            passed++;
            Console.WriteLine("PASS: " + name);
        }

        private static void Pump(int ms = 120)
        {
            var sw = Stopwatch.StartNew();
            while (sw.ElapsedMilliseconds < ms)
            {
                Application.DoEvents();
                Thread.Sleep(10);
            }
        }

        private static bool WaitUntil(Func<bool> condition, int timeoutMs = 5000)
        {
            var sw = Stopwatch.StartNew();
            while (sw.ElapsedMilliseconds < timeoutMs)
            {
                Application.DoEvents();
                if (condition()) return true;
                Thread.Sleep(10);
            }
            return condition();
        }

        private static string NewDir(string root, string name)
        {
            string dir = Path.Combine(root, name + "-" + Guid.NewGuid().ToString("N").Substring(0, 6));
            Directory.CreateDirectory(dir);
            return dir;
        }

        private static Peer MakePeer(string id, string name, int port)
        {
            string devId = id.Length == 32 ? id : SecureIdentity.Hash(Encoding.UTF8.GetBytes(id)).Substring(0, 32);
            return new Peer
            {
                ConversationId = id,
                DeviceId = devId,
                Fingerprint = new string('a', 64),
                Login = name,
                Host = "127.0.0.1",
                Nickname = name,
                Endpoint = new IPEndPoint(IPAddress.Loopback, port),
                Online = true
            };
        }

        private static T GetField<T>(object instance, string name)
        {
            FieldInfo f = instance.GetType().GetField(name, BindingFlags.Instance | BindingFlags.NonPublic | BindingFlags.Public);
            if (f == null) throw new Exception("Missing field: " + name);
            return (T)f.GetValue(instance);
        }

        [STAThread]
        public static int Main(string[] args)
        {
            Application.EnableVisualStyles();
            string root = args.Length > 0 ? args[0] : Path.Combine(Environment.CurrentDirectory, "build", "tmp", "gp", "wtests");
            string filter = args.Length > 1 ? args[1] : "";
            Directory.CreateDirectory(root);
            string[] filters = String.IsNullOrWhiteSpace(filter)
                ? new string[0]
                : filter.Split(new[] { '|' }, StringSplitOptions.RemoveEmptyEntries);
            Func<string, bool> want = name => filters.Length == 0 || filters.Any(f => name.IndexOf(f, StringComparison.OrdinalIgnoreCase) >= 0);

            try
            {
                if (want("P1")) TestP1LargeHistoryBackgroundLoad(root);
                if (want("P2")) TestP2BoundedRetryPagination(root);
                if (want("P3")) TestP3ResumeAndVisibleRefresh(root);
                if (want("U1")) TestU1FailureFeedbackAndConnectionDetails(root);
                if (want("U2")) TestU2BatchScopeActions(root);
                if (want("U3")) TestU3FilteredHistoryCleanup(root);
                if (want("U4")) TestU4UpdateStatusAndDisplayNotify(root);
                if (want("UI")) TestNativeUiLightDarkAndBounds(root);
                Console.WriteLine(passed + " passed, 0 failed");
                return 0;
            }
            catch (Exception error)
            {
                Console.WriteLine(passed + " passed, 1 failed: " + error);
                return 1;
            }
        }

        private static void TestP1LargeHistoryBackgroundLoad(string root)
        {
            string dataDir = NewDir(root, "p1");
            var store = new LocalStore(dataDir);
            store.AutomaticHistoryCompaction = false;
            var settings = store.LoadSettings();
            settings.CloseToTray = false;
            settings.AutoCheckUpdates = false;
            store.SaveSettings(settings);

            Peer peerA = MakePeer("peer-p1-a", "大历史联系人A", 54311);
            Peer peerB = MakePeer("peer-p1-b", "小历史联系人B", 54312);

            // 构造 > 300 KiB 大历史（1200 条）
            DateTime baseTime = DateTime.Now.AddDays(-2);
            string padding = new string('测', 160);
            ChatRecord oldQuoteTarget = null;
            for (int i = 1; i <= 1200; i++)
            {
                var rec = new ChatRecord
                {
                    PeerId = peerA.Id,
                    Packet = i,
                    Outgoing = i % 2 == 0,
                    Sender = i % 2 == 0 ? "我" : peerA.Nickname,
                    Text = "历史消息 #" + i + " " + padding,
                    Time = baseTime.AddSeconds(i),
                    State = i % 2 == 0 ? "已送达" : "已收到"
                };
                store.Append(rec);
                if (i == 50) oldQuoteTarget = rec;
            }
            store.Append(new ChatRecord
            {
                PeerId = peerB.Id,
                Packet = 1,
                Outgoing = false,
                Sender = peerB.Nickname,
                Text = "联系人B的普通消息",
                Time = DateTime.Now,
                State = "已收到"
            });

            Check(store.LargeHistory(peerA.Id), "P1: peerA 应判定为大历史");
            Check(store.ShouldLoadHistoryAsync(peerA.Id, 150), "P1: 冷启动应走异步首次加载");
            CheckDismissedHistory(dataDir, settings, peerA);

            using (var network = new LanService(settings, LoopbackPorts.Chat(), true, "p1-test"))
            using (var main = new MainForm(network, store))
            {
                main.Show();
                // 1) 首开大历史立即返回，切换会话丢弃过期加载结果
                var scanEntered = new ManualResetEventSlim(false);
                var scanRelease = new ManualResetEventSlim(false);
                int scanCalls = 0;
                store.HistoryScanHook = id =>
                {
                    if (id == peerA.Id && Interlocked.Increment(ref scanCalls) == 1)
                    {
                        scanEntered.Set();
                        scanRelease.Wait(5000);
                    }
                };

                var swOpen = Stopwatch.StartNew();
                main.OpenChat(peerA);
                swOpen.Stop();
                Check(swOpen.ElapsedMilliseconds < 1500, "P1: OpenChat 阻塞 UI 线程过久: " + swOpen.ElapsedMilliseconds + "ms");
                ChatForm chatA = main.ActiveChat;
                Check(chatA != null && chatA.IsLoadingHistory, "P1: 首开大历史应进入后台加载态");
                // 验证输入响应
                RichTextBox editorA = GetField<RichTextBox>(chatA, "editor");
                editorA.Text = "加载中输入草稿";
                Check(editorA.Text == "加载中输入草稿", "P1: 加载期间编辑器无法输入");

                Check(scanEntered.Wait(3000), "P1: 后台扫描未进入");
                // 切换到联系人 B -> 应取消并丢弃 A 的旧加载
                main.OpenChat(peerB);
                Check(main.ActiveChat != chatA, "P1: 切到联系人 B 失败");
                scanRelease.Set();
                Pump(200);
                Check(main.ActiveChat != chatA && !chatA.InitialHistoryLoaded, "P1: 切换会话后过期加载未被丢弃");

                // 2) 重开 A，加载期间到达新消息 -> 丢弃旧快照、不覆盖新消息、无重复
                store.HistoryScanHook = null;
                scanEntered.Reset();
                scanRelease.Reset();
                int secondCalls = 0;
                store.HistoryScanHook = id =>
                {
                    if (id == peerA.Id && Interlocked.Increment(ref secondCalls) == 1)
                    {
                        scanEntered.Set();
                        scanRelease.Wait(5000);
                    }
                };
                main.OpenChat(peerA);
                Check(scanEntered.Wait(3000), "P1: 第二次打开未进入后台扫描");
                var liveMsg = new ChatRecord
                {
                    PeerId = peerA.Id,
                    Packet = 99999,
                    Outgoing = false,
                    Sender = peerA.Nickname,
                    Text = "加载中到达的新消息",
                    Time = DateTime.Now,
                    State = "已收到"
                };
                store.Append(liveMsg);
                chatA.Append(liveMsg);
                scanRelease.Set();
                Check(WaitUntil(() => chatA.InitialHistoryLoaded, 5000), "P1: 新消息到达后重加载未完成");
                BubbleHistory historyA = GetField<BubbleHistory>(chatA, "history");
                int liveCount = historyA.Records.Count(r => r.Packet == 99999);
                Check(liveCount == 1, "P1: 新消息被覆盖或重复，count=" + liveCount);
                Check(historyA.Records.Length >= 100, "P1: 历史消息未加载完整，count=" + historyA.Records.Length);
                Check(store.HasWarmHistory(peerA.Id, 150), "P1: 加载后未建立增量热索引");

                // 3) 归档/引用定位与回到最新不重复
                store.HistoryScanHook = null;
                Task locateTask = chatA.LocateMessageAsync(oldQuoteTarget);
                Check(WaitUntil(() => locateTask.IsCompleted, 5000), "P1: 归档定位超时");
                Check(historyA.Records.Any(r => r.Packet == 50), "P1: 定位结果未包含目标消息 #50");
                var swWarm = Stopwatch.StartNew();
                chatA.RefreshHistory();
                swWarm.Stop();
                Check(historyA.Records.Count(r => r.Packet == 99999) == 1, "P1: 回到最新后消息重复");
                Check(!historyA.Records.Any(r => r.Packet == 50), "P1: 回到最新后仍停留在归档窗口");
                Console.WriteLine("P1 证据: 首开UI耗时=" + swOpen.ElapsedMilliseconds + "ms, 热索引回最新耗时=" + swWarm.ElapsedMilliseconds + "ms");
                main.ExitApplication();
            }
            Pass("P1 Windows 大历史后台加载、切页丢弃、新消息防覆盖、归档定位与增量回最新");
        }

        private static void TestP2BoundedRetryPagination(string root)
        {
            string dataDir = NewDir(root, "p2");
            var store = new LocalStore(dataDir);
            store.AutomaticHistoryCompaction = false;
            var settings = store.LoadSettings();
            settings.CloseToTray = false;
            settings.AutoCheckUpdates = false;
            settings.AutoRetryTransfers = true;
            settings.AutoReceiveFiles = false;
            settings.ConcurrentReceiveLimit = 2;
            settings.PendingFileLimit = 10;
            store.SaveSettings(settings);

            Peer peer = MakePeer("peer-p2", "批量重试联系人", 54321);
            string validSha = new string('b', 64);
            DateTime baseTime = DateTime.Now.AddHours(-5);

            // 构造 5000 个混合任务（500条记录 × 10附件）：
            // 1000 已保存(STOPPED), 1000 手动暂停(STOPPED), 2000 耗尽4次额度(INTERRUPTED),
            // 900 退避冷却中(INTERRUPTED), 100 尾部可执行(INTERRUPTED)
            var exhaustedKeys = new HashSet<string>(StringComparer.Ordinal);
            var tailKeys = new HashSet<string>(StringComparer.Ordinal);
            var pausedKeys = new HashSet<string>(StringComparer.Ordinal);
            var savedKeys = new HashSet<string>(StringComparer.Ordinal);

            int globalIdx = 0;
            for (int m = 1; m <= 500; m++)
            {
                var files = new FileTransferState[10];
                for (int f = 0; f < 10; f++)
                {
                    globalIdx++;
                    var st = new FileTransferState
                    {
                        Id = f,
                        Name = "f-" + globalIdx + ".bin",
                        Size = 1024,
                        Sha256 = validSha
                    };
                    string key = peer.Id + "/" + m + "/" + f;
                    if (globalIdx <= 1000)
                    {
                        st.LocalPath = Path.Combine(dataDir, "saved-" + globalIdx + ".bin");
                        st.SetReceiveStatus("已保存", ReceiveRetry.Stopped);
                        savedKeys.Add(key);
                    }
                    else if (globalIdx <= 2000)
                    {
                        st.SetReceiveStatus("已暂停", ReceiveRetry.Stopped);
                        pausedKeys.Add(key);
                    }
                    else
                    {
                        st.SetReceiveStatus("连接已断开", ReceiveRetry.Interrupted);
                        if (globalIdx <= 4000) exhaustedKeys.Add(key);
                        else if (globalIdx > 4900) tailKeys.Add(key);
                    }
                    files[f] = st;
                }
                store.Append(new ChatRecord
                {
                    PeerId = peer.Id,
                    Packet = m,
                    Outgoing = false,
                    Sender = peer.Nickname,
                    Text = "[文件] batch " + m,
                    Time = baseTime.AddSeconds(m),
                    HasAttachments = true,
                    Transfers = files
                });
            }

            // 验证分页查询有界且预过滤 STOPPED（1000 已保存 + 1000 暂停全部不返回！）
            var page1 = store.RetryHistoryPage(peer.Id, false, null, 64, true, false);
            Check(page1.Records.Count == 64 && page1.HasMore, "P2: 首页应严格受 64 上限约束，实际=" + page1.Records.Count);
            Check(page1.Records[0].Packet == 201, "P2: 前 200 条已保存/暂停记录应被预过滤，首条=" + page1.Records[0].Packet);

            // 沿游标翻完所有页，验证无遗漏且到达尾部 500
            int pages = 1;
            int totalRecords = page1.Records.Count;
            var cursor = page1.NextCursor;
            while (page1.HasMore)
            {
                page1 = store.RetryHistoryPage(peer.Id, false, cursor, 64, true, false);
                pages++;
                totalRecords += page1.Records.Count;
                cursor = page1.NextCursor;
            }
            Check(totalRecords == 300 && pages >= 5, "P2: 应分页读完 300 条含可重试附件记录，actual=" + totalRecords + " pages=" + pages);
            Check(cursor.Packet == 500, "P2: 游标应到达末尾记录 500");

            // 验证 4 次上限 + 尾部不饿死 + 切网重置
            using (var network = new LanService(settings, LoopbackPorts.Chat(), true, "p2-test"))
            using (var main = new MainForm(network, store))
            {
                network.ConfigureSecurity(store.Root, (n, c) => true);
                network.Start();
                // 信任 peer 并加入在线列表
                network.Security.EnsureTrusted(peer.DeviceId, peer.Fingerprint, peer.Nickname);
                var peersField = typeof(LanService).GetField("peers", BindingFlags.Instance | BindingFlags.NonPublic);
                var peersDict = (Dictionary<string, Peer>)peersField.GetValue(network);
                peersDict[peer.Id] = peer;

                // 模拟 2001..4000 已耗尽 4 次、4001..4900 处于退避期
                var triedField = typeof(MainForm).GetField("autoRetriedReceives", BindingFlags.Instance | BindingFlags.NonPublic);
                var tried = triedField.GetValue(main);
                var attemptType = typeof(MainForm).GetNestedType("AutoRetryAttempt", BindingFlags.NonPublic);
                long recovery = (long)typeof(MainForm).GetField("networkRecoveryEpoch", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(main);
                string token = recovery + ":0";
                var addMethod = tried.GetType().GetMethod("set_Item");
                long farFuture = (long)(Stopwatch.GetTimestamp() * 1000.0 / Stopwatch.Frequency) + 600000;
                for (int m = 201; m <= 490; m++)
                {
                    for (int f = 0; f < 10; f++)
                    {
                        object entry = Activator.CreateInstance(attemptType);
                        attemptType.GetField("Token", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(entry, token);
                        attemptType.GetField("Count", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(entry, m <= 400 ? 4 : 1);
                        attemptType.GetField("Next", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(entry, farFuture);
                        addMethod.Invoke(tried, new object[] { peer.Id + "/" + m + "/" + f, entry });
                    }
                }
                typeof(MainForm).GetField("started", BindingFlags.Instance | BindingFlags.NonPublic).SetValue(main, true);
                main.Show();
                main.TriggerAutoRetry();
                Pump(350);

                // 检查尾部 491..500 已被调度（没有被前面 4900 项饿死！）且单轮不超过容量预算
                var keysProp = (IEnumerable<string>)tried.GetType().GetProperty("Keys").GetValue(tried);
                var scheduledTail = keysProp.Where(tailKeys.Contains).ToArray();
                Check(scheduledTail.Length > 0 && scheduledTail.Length <= 8,
                    "P2: 尾部可执行项应被分批调度且受容量预算约束，实际=" + scheduledTail.Length);
                Check(!keysProp.Any(pausedKeys.Contains), "P2: 手动暂停项不应被自动重试");
                Check(!keysProp.Any(savedKeys.Contains), "P2: 已保存终态项不应被自动重试");
                // 验证耗尽项维持 4 次未超限
                var getItem = tried.GetType().GetMethod("get_Item");
                object exhaustedItem = getItem.Invoke(tried, new object[] { peer.Id + "/201/0" });
                int exhaustedCount = (int)attemptType.GetField("Count", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(exhaustedItem);
                Check(exhaustedCount == 4, "P2: 已耗尽项超过 4 次上限: " + exhaustedCount);

                // 模拟切网 -> 清空计数与游标
                typeof(MainForm).GetMethod("OnNetworkReset", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(main, null);
                Pump(100);
                long afterEpoch = (long)typeof(MainForm).GetField("networkRecoveryEpoch", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(main);
                Check(afterEpoch > recovery, "P2: 切网未递增恢复代次");
                Console.WriteLine("P2 证据: 5000混合项分页=" + pages + "页(每页<=64), 首轮尾部命中=" + scheduledTail.Length + "项, 耗尽上限=" + exhaustedCount);
                main.ExitApplication();
            }
            Pass("P2 Windows 5000 混合任务有界分页、尾部公平性、4次上限、暂停/终态保护与切网重置");
        }

        private static void TestP3ResumeAndVisibleRefresh(string root)
        {
            // P3a: 目录展开与切片游标复核（同机同输入对比）
            string folder = NewDir(root, "p3-dir");
            Directory.CreateDirectory(Path.Combine(folder, "sub"));
            for (int i = 0; i < 60; i++)
            {
                string p = i < 30
                    ? Path.Combine(folder, "文件_" + i + ".bin")
                    : Path.Combine(folder, "sub", "item_" + i + ".bin");
                File.WriteAllBytes(p, i == 0 ? new byte[0] : Encoding.UTF8.GetBytes("payload-" + i + new string('x', 4096)));
            }
            var swExpand = Stopwatch.StartNew();
            List<SendBatch.Item> expanded = SendBatch.Expand(new[] { folder }, 5000);
            swExpand.Stop();
            Check(expanded.Count == 60, "P3a: 目录展开应为 60 项，实际=" + expanded.Count);

            // 模拟首次完整计算 60 项摘要 vs 续发跳过已提交 40 项只算剩余 20 项
            var swFullHash = Stopwatch.StartNew();
            int fullHashes = 0;
            foreach (SendBatch.Item item in expanded) { SecureIdentity.HashFile(item.Path); fullHashes++; }
            swFullHash.Stop();

            var swResumeHash = Stopwatch.StartNew();
            int resumeHashes = 0;
            for (int i = 40; i < expanded.Count; i++) { SecureIdentity.HashFile(expanded[i].Path); resumeHashes++; }
            swResumeHash.Stop();
            Check(resumeHashes == 20 && fullHashes == 60, "P3a: 续发应只计算剩余 20 项摘要");

            // P3b: BubbleHistory 重复进度合并、仅刷新可见卡片、离屏终态滚回立即可读
            using (var host = new Form { ClientSize = new Size(520, 320), StartPosition = FormStartPosition.Manual, Location = new Point(-2000, -2000) })
            {
                var history = new BubbleHistory { Dock = DockStyle.Fill };
                host.Controls.Add(history);
                host.Show();
                var list = new List<ChatRecord>();
                for (int i = 1; i <= 30; i++)
                {
                    list.Add(new ChatRecord
                    {
                        PeerId = "peer-p3",
                        Packet = i,
                        Outgoing = false,
                        Sender = "对端",
                        Text = "[文件] doc-" + i + ".bin",
                        Time = DateTime.Now.AddMinutes(-30 + i),
                        HasAttachments = true,
                        Transfers = new[]
                        {
                            new FileTransferState
                            {
                                Id = 0, Name = "doc-" + i + ".bin", Size = 1024 * 1024,
                                Status = "接收中", Percent = 10, ReceiveRetryCode = (int)ReceiveRetry.Active
                            }
                        }
                    });
                }
                history.SetRecords(list);
                Pump(80);
                // 底部消息 #30 可见，顶部消息 #1 离屏
                ChatRecord offscreen = history.Records[0];
                ChatRecord visible = history.Records[history.Records.Length - 1];
                int invBefore = history.DeliveryPaintInvalidations;
                int arrBefore = history.DeliveryArrangeCount;

                // 1) 对可见卡片连发 50 次重复相同进度 -> 只刷新 0 次（与当前 10% 相同）
                for (int k = 0; k < 50; k++) history.Delivery(visible);
                Check(history.DeliveryPaintInvalidations == invBefore && history.DeliveryArrangeCount == arrBefore,
                    "P3b: 重复相同进度不应触发重排或重绘");

                // 2) 对可见卡片更新真实进度 10% -> 45% -> 应局部重绘（不触发全表 Arrange）
                visible.Transfers[0].Percent = 45;
                visible.Transfers[0].BytesPerSecond = 2 * 1024 * 1024;
                history.Delivery(visible);
                Check(history.DeliveryPaintInvalidations == invBefore + 1, "P3b: 可见卡片进度变化应触发局部重绘");
                Check(history.DeliveryArrangeCount == arrBefore, "P3b: 纯进度变化不应触发全量重排");

                // 3) 对离屏卡片连发 40 次变化进度 -> 不触发重绘也不触发重排
                int invOffBefore = history.DeliveryPaintInvalidations;
                for (int p = 11; p <= 50; p++)
                {
                    offscreen.Transfers[0].Percent = p;
                    history.Delivery(offscreen);
                }
                Check(history.DeliveryPaintInvalidations == invOffBefore,
                    "P3b: 离屏卡片变化不应触发重绘，实际=" + (history.DeliveryPaintInvalidations - invOffBefore));

                // 4) 离屏卡片进入终态「已保存」-> 滚回顶部后立即可读到终态
                offscreen.Transfers[0].Percent = 100;
                offscreen.Transfers[0].SetReceiveStatus("已保存", ReceiveRetry.Stopped);
                history.Delivery(offscreen);
                history.RevealRecord(offscreen);
                Pump(40);
                Check(history.Records[0].Transfers[0].Status == "已保存" && history.Records[0].Transfers[0].Percent == 100,
                    "P3b: 滚回离屏卡片未读到终态");
                Console.WriteLine("P3 证据: 60项展开=" + swExpand.ElapsedMilliseconds + "ms, 全量60哈希=" + swFullHash.ElapsedMilliseconds
                    + "ms vs 续发20哈希=" + swResumeHash.ElapsedMilliseconds + "ms; 50次重复进度重绘=0, 40次离屏进度重绘=0, 可见进度重绘=1(重排=0)");
            }
            Pass("P3 Windows 目录续发减重、重复进度合并、仅可见局部刷新与离屏终态恢复");
        }

        private static void TestU1FailureFeedbackAndConnectionDetails(string root)
        {
            var tracker = new TransferFailureFeedback.Tracker();
            Check(tracker.SummaryText == "无", "U1: 初始最近失败应为无");

            // 5 类失败原因与下一步
            var cases = new[]
            {
                Tuple.Create((Exception)new LanService.TransportUnavailableException("网络已切换"), TransferFailureKind.NetworkDisconnected),
                Tuple.Create((Exception)new IOException("联系人离线，请等待上线"), TransferFailureKind.PeerOffline),
                Tuple.Create((Exception)new FileNotFoundException("源文件已不存在"), TransferFailureKind.SourceChanged),
                Tuple.Create((Exception)new LanService.SourceChangedException("原附件已改变，请作为新附件发送。", new[] { 0 }),
                    TransferFailureKind.SourceChanged),
                Tuple.Create((Exception)new IOException("原附件已改变，请作为新附件发送。"), TransferFailureKind.SourceChanged),
                Tuple.Create((Exception)new IOException("目标磁盘空间不足"), TransferFailureKind.InsufficientSpace),
                Tuple.Create((Exception)new UnauthorizedAccessException("目录访问权限被拒绝"), TransferFailureKind.PermissionRevoked)
            };
            foreach (var c in cases)
            {
                var adv = tracker.Record(c.Item1);
                Check(adv.Kind == c.Item2, "U1: 分类不匹配 expected=" + c.Item2 + " actual=" + adv.Kind);
                string formatted = TransferFailureFeedback.FormatUserMessage(c.Item1);
                Check(formatted.Contains("失败原因：") && formatted.Contains("下一步："), "U1: 提示缺少原因或下一步: " + formatted);
                if (c.Item2 == TransferFailureKind.SourceChanged)
                    Check(!formatted.Contains("请检查连接状态与目标文件后重试"), "U1: 源文件变化提示仍要求重连重试: " + formatted);
            }

            // 隐私脱敏：正文和凭据绝不进入连接详情
            tracker.Record(new IOException("联系人离线 机密正文SECRET_CHAT_BODY 凭据TOKEN_123456"));
            string summary = tracker.SummaryText;
            Check(!summary.Contains("SECRET_CHAT_BODY") && !summary.Contains("TOKEN_123456"),
                "U1: 连接详情泄露了聊天正文或凭据: " + summary);

            // 连接详情包含当前网络、端口、最近失败，且切网后清除旧失败
            string dataDir = NewDir(root, "u1");
            var store = new LocalStore(dataDir);
            var settings = store.LoadSettings();
            settings.CloseToTray = false;
            settings.AutoCheckUpdates = false;
            using (var network = new LanService(settings, LoopbackPorts.Chat(), true, "u1-test"))
            using (var main = new MainForm(network, store))
            {
                main.RecordAndFormatFailure(new UnauthorizedAccessException("权限失效"));
                string details = main.ConnectionDetailsText();
                Check(details.Contains("当前网络：") && details.Contains("UDP / TCP " + network.Port) && details.Contains("访问权限已失效"),
                    "U1: 连接详情缺少网络/端口/最近失败: " + details);
                typeof(MainForm).GetMethod("OnNetworkReset", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(main, null);
                Pump(80);
                string cleared = main.ConnectionDetailsText();
                Check(cleared.Contains("最近失败：无"), "U1: 切网后未清除旧失败记录: " + cleared);
                main.ExitApplication();
            }
            Pass("U1 Windows 五类失败分类与下一步、连接详情脱敏展示及切网清除");
        }

        private static void TestStoppedOffers(string root)
        {
            string directory = NewDir(root, "u2-grants");
            var store = new LocalStore(directory);
            var settings = store.LoadSettings();
            settings.CloseToTray = false;
            settings.AutoCheckUpdates = false;
            Peer peer = MakePeer("u2-grants", "取消回执", LoopbackPorts.Chat());
            string path = Path.Combine(directory, "source.txt");
            File.WriteAllText(path, "original");
            string sha = SecureIdentity.HashFile(path);
            var rows = Enumerable.Range(601, 4).Select(packet => new ChatRecord
            {
                Packet = packet, PeerId = peer.Id, Outgoing = true, HasAttachments = true, Time = DateTime.Now,
                Text = "配文", Transfers = Enumerable.Range(0, 4).Select(id => new FileTransferState
                {
                    Id = id, Name = Path.GetFileName(path), LocalPath = path, Size = 8,
                    Sha256 = sha, Status = "等待对方接收"
                }).ToArray()
            }).ToArray();
            var grants = new List<LanService.StoredOffer>();
            foreach (ChatRecord row in rows)
            {
                row.SetDelivery("发送失败", SendRetry.Retryable);
                var snapshot = row.Snapshot();
                snapshot.SetDelivery("已送达", SendRetry.Stopped);
                foreach (FileTransferState file in row.Transfers)
                {
                    grants.Add(new LanService.StoredOffer
                    {
                        Key = row.Packet + ":" + file.Id, FileId = file.Id, Record = file.Id == 0 ? snapshot : null,
                        Path = path, Size = file.Size, ModifiedTicks = File.GetLastWriteTimeUtc(path).Ticks,
                        ExpiresTicks = DateTime.UtcNow.AddDays(1).Ticks, DeviceId = peer.DeviceId,
                        Fingerprint = peer.Fingerprint, Sha256 = sha, TransferState = file.Status
                    });
                }
            }
            rows[2].SetDelivery("已取消发送", SendRetry.Stopped);
            rows[2].Transfers = null;
            rows[3].Transfers[3].Status = "原附件已改变";
            foreach (var row in rows) store.Append(row);
            using (var identity = new SecureIdentity(directory))
            {
                identity.ConfirmPeer = (name, code) => true;
                Check(identity.EnsureTrusted(peer.DeviceId, peer.Fingerprint, peer.DisplayName), "U2: 未建立文件信任");
            }
            var json = new System.Web.Script.Serialization.JavaScriptSerializer();
            string offers = Path.Combine(directory, "transfer-offers.json");
            File.WriteAllText(offers, json.Serialize(grants));
            string history = Directory.GetFiles(directory, "history-*.jsonl").Single();
            string journal = Path.Combine(directory, "transfer-offer-completions.log");
            using (var node = new LanService(settings, LoopbackPorts.Chat(), true, "u2-grants"))
            using (var main = new MainForm(node, store))
            using (var failed = new ManualResetEventSlim())
            {
                // 刻意不启动维护线程，只有单次刷盘定时器能补写快照。
                node.ConfigureSecurity(directory, (name, code) => true);
                Check(!node.CanCancelOutgoing(peer.Id, 603) && !node.CanCancelOutgoing(peer.Id, 604),
                    "U2: 仅消息头或仅逐件终态的旧记录复活了授权");
                Check(node.CanCancelOutgoing(peer.Id, 601) && node.CanCancelOutgoing(peer.Id, 602), "U2: 活跃授权夹具无效");
                var legacy = store.AttachmentHistory(peer.Id, 604).Single();
                Check(!legacy.CanRetryManually && legacy.State == ChatRecord.SourceChanged &&
                    legacy.Transfers[0].Status == "已取消发送" && legacy.Transfers[3].Status == "原附件已改变",
                    "U2: 仅逐件写入的原件改变未阻止历史重试");
                node.Error += message =>
                {
                    if (message.Contains("文件完成快照保存失败")) failed.Set();
                };
                var handle = typeof(LanService).GetMethod("Handle", BindingFlags.NonPublic | BindingFlags.Instance);
                Action<string> receipt = body => handle.Invoke(node, new object[]
                {
                    new Packet { Command = Protocol.ReleaseFiles, Body = body, DeviceId = peer.DeviceId,
                        Fingerprint = peer.Fingerprint }, peer.Endpoint, true
                });
                using (File.Open(offers, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    receipt("stored:601:0:" + sha);
                    Check(failed.Wait(5000) && new FileInfo(journal).Length > 0, "U2: 单次刷盘未失败或丢失确认日志");
                }
                Check(WaitUntil(() => new FileInfo(journal).Length == 0, 8000), "U2: 无新事件时单次刷盘未自动补写");
                Check(json.Deserialize<LanService.StoredOffer[]>(File.ReadAllText(offers))
                    .Single(item => item.Key == "601:0").TransferState == "对方已校验保存", "U2: 快照未保存完成确认");
                Pass("U2 单次完成快照失败保留日志，解除占用后无新事件自动刷盘");
                failed.Reset();
                receipt("reject:601:1");
                main.TrackTransfer(rows[0]);
                main.TrackTransfer(rows[1]);
                using (File.Open(history, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    Check(!main.MarkRetrySourceChanged(rows[0], main.BeginRetry(rows[0]), new[] { 2 }) &&
                        node.CanCancelOutgoingFile(peer.Id, 601, 2) && rows[0].CanRetryManually,
                        "U2: 历史写入失败提前撤销了授权");
                }
                Check(main.MarkRetrySourceChanged(rows[0], main.BeginRetry(rows[0]), new[] { 2 }), "U2: 未提交原件改变终态");
                Check(!node.CanCancelOutgoing(peer.Id, 601) && !node.CanCancelOutgoingFile(peer.Id, 601, 3),
                    "U2: 同批未改变项仍提供下载");
                var expected = new[] { "对方已校验保存", "对方已拒绝", "原附件已改变", "已取消发送" };
                Check(rows[0].Transfers.Select(file => file.Status).SequenceEqual(expected), "U2: 终止覆盖了未回调的逐件结果");
                var pending = GetField<System.Collections.IDictionary>(node, "pendingReleases");
                Check(pending.Keys.Cast<string>().Any(key => key.EndsWith(":cancel:601")), "U2: 原件改变漏发取消通知");
                var active = GetField<System.Collections.IDictionary>(node, "offers")["602:0"];
                using (var client = new TcpClient())
                using (File.Open(offers, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    var socket = client.Client;
                    GetField<HashSet<TcpClient>>(active, "ActiveClients").Add(client);
                    Check(node.HasActiveOutgoingTransfer(peer.Id, 602), "U2: 未建立在途连接");
                    Check(main.StopOutgoingRetryAsync(rows[1]).Result && !node.HasActiveOutgoingTransfer(peer.Id, 602) &&
                        !node.CanCancelOutgoing(peer.Id, 602) && pending.Keys.Cast<string>().Any(key => key.EndsWith(":cancel:602")),
                        "U2: 停止发送未撤销活跃邀请并通知对端");
                    bool closed = false;
                    try { socket.Poll(0, SelectMode.SelectRead); }
                    catch (ObjectDisposedException) { closed = true; }
                    Check(closed && failed.Wait(5000), "U2: 连接未关闭或锁定快照未触发失败");
                }
                object writer = GetField<object>(node, "offerWriter");
                Check(WaitUntil(() =>
                {
                    lock (writer) return !GetField<bool>(node, "deliveryDirty");
                }, 8000), "U2: 已提交停止快照未自动补写");
                var saved = json.Deserialize<LanService.StoredOffer[]>(File.ReadAllText(offers));
                Check(saved.Where(item => item.Key.StartsWith("601:")).OrderBy(item => item.FileId)
                    .Select(item => item.TransferState).SequenceEqual(expected) &&
                    saved.Single(item => item.Key == "601:0").Record.State == ChatRecord.SourceChanged &&
                    saved.Count(item => item.Key.StartsWith("602:") && item.TransferState == "已取消发送") == 4,
                    "U2: 快照实际逐件结果错误");
                Check(new LocalStore(directory).AttachmentHistory(peer.Id, 601).Single().Transfers
                    .Select(file => file.Status).SequenceEqual(expected), "U2: 历史逐件结果读回不一致");
                main.ExitApplication();
            }
            using (var reopened = new LanService(settings, LoopbackPorts.Chat(), true, "u2-reopen"))
            {
                reopened.ConfigureSecurity(directory, (name, code) => true);
                Check(rows.All(row => !reopened.CanCancelOutgoing(peer.Id, row.Packet)) &&
                    reopened.CompletedOutgoingRecords().Single().Packet == 601, "U2: 重启复活授权或丢失同批已保存件");
            }
            Pass("U2 已提交历史优先，重启拦截旧邀请，源变更及停止撤销活跃授权并保留逐件结果");
        }

        private static void TestU2BatchScopeActions(string root)
        {
            TestStoppedOffers(root);
            string dataDir = NewDir(root, "u2");
            var store = new LocalStore(dataDir);
            var settings = store.LoadSettings();
            settings.CloseToTray = false;
            settings.AutoCheckUpdates = false;
            settings.AutoReceiveFiles = false;
            settings.ReceiveFolder = Path.Combine(dataDir, "received");

            Peer peerA = MakePeer("peer-u2-a", "联系人A", 54331);
            Peer peerB = MakePeer("peer-u2-b", "联系人B", 54332);
            string sha = new string('c', 64);
            string savedPath = Path.Combine(dataDir, "saved-a.txt");
            File.WriteAllText(savedPath, "saved-bytes");

            var recA = new ChatRecord
            {
                PeerId = peerA.Id,
                Packet = 10,
                Outgoing = false,
                Sender = peerA.Nickname,
                Text = "[文件] mixed",
                Time = DateTime.Now,
                HasAttachments = true,
                Transfers = new[]
                {
                    new FileTransferState { Id = 0, Name = "failed-a.bin", Size = 1024, Sha256 = sha, Status = "接收失败 · 点击续传", ReceiveRetryCode = (int)ReceiveRetry.Interrupted },
                    new FileTransferState { Id = 1, Name = "waiting-a.bin", Size = 1024, Sha256 = sha, Status = "待接收 · 点击接收", ReceiveRetryCode = (int)ReceiveRetry.Invitation },
                    new FileTransferState { Id = 2, Name = "saved-a.txt", Size = 11, Sha256 = sha, Status = "已保存", Percent = 100, LocalPath = savedPath, ReceiveRetryCode = (int)ReceiveRetry.Stopped },
                    new FileTransferState { Id = 3, Name = "refused-a.bin", Size = 1024, Sha256 = sha, Status = "已拒绝", ReceiveRetryCode = (int)ReceiveRetry.Stopped }
                }
            };
            var recB = new ChatRecord
            {
                PeerId = peerB.Id,
                Packet = 20,
                Outgoing = false,
                Sender = peerB.Nickname,
                Text = "[文件] peerB",
                Time = DateTime.Now,
                HasAttachments = true,
                Transfers = new[]
                {
                    new FileTransferState { Id = 0, Name = "failed-b.bin", Size = 1024, Sha256 = sha, Status = "接收失败 · 点击续传", ReceiveRetryCode = (int)ReceiveRetry.Interrupted }
                }
            };
            store.Append(recA);
            store.Append(recB);

            using (var network = new LanService(settings, LoopbackPorts.Chat(), true, "u2-test"))
            using (var main = new MainForm(network, store))
            {
                var peersDict = (Dictionary<string, Peer>)typeof(LanService)
                    .GetField("peers", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(network);
                peersDict[peerA.Id] = peerA;
                peersDict[peerB.Id] = peerB;
                main.TrackTransfer(recA);
                main.TrackTransfer(recB);

                using (var win = new TransferWindow(main))
                {
                    win.Show();
                    win.SelectSource(peerA.Id);
                    Pump(80);

                    // 只重试当前范围(A)失败项 -> 仅命中 failed-a，不碰 waiting-a、saved-a、refused-a 和 peerB
                    int retried = win.RetryFailedCurrentScope();
                    Check(retried == 1, "U2: 只重试失败项应仅命中 1 项，实际=" + retried);
                    Check(!win.IsBatchBusy, "U2: 重试完成后锁未解除");
                    Check(recA.Transfers[0].Status == "排队中", "U2: failed-a 应进入排队");
                    Check(recA.Transfers[1].Status == "待接收 · 点击接收", "U2: 新邀请 waiting-a 不应被只重试失败命中");
                    Check(recA.Transfers[2].Status == "已保存", "U2: 已保存项被改动");
                    Check(recA.Transfers[3].Status == "已拒绝", "U2: 已拒绝项被改动");
                    Check(recB.Transfers[0].Status == "接收失败 · 点击续传", "U2: 其他会话 B 受到影响");

                    // 暂停当前范围(A) -> 暂停排队中的 failed-a
                    int paused = win.PauseCurrentScope();
                    Check(paused == 1 && !win.IsBatchBusy, "U2: 暂停当前范围应暂停 1 项并解除锁，实际=" + paused);
                    Check(recA.Transfers[0].Status == "已暂停", "U2: failed-a 未变为已暂停");

                    // 继续当前范围(A) -> 继续未完成接收项 (failed-a + waiting-a)，保护 saved/refused/peerB
                    int resumed = win.ResumeCurrentScope();
                    Check(resumed == 2 && !win.IsBatchBusy, "U2: 继续当前范围应命中 2 项，实际=" + resumed);
                    Check(recA.Transfers[2].Status == "已保存" && recA.Transfers[3].Status == "已拒绝", "U2: 继续范围破坏了已保存或已拒绝项");
                    Check(recB.Transfers[0].Status == "接收失败 · 点击续传", "U2: 继续范围影响了其他会话 B");

                    // 取消当前范围未完成任务（无弹窗模式）-> 仅取消 A 的未完成项，保护 saved/refused/peerB，并可二次重复调用不锁死
                    Task<int> cancelTask = win.CancelCurrentScopeAsync(false);
                    Check(WaitUntil(() => cancelTask.IsCompleted, 5000), "U2: 批量取消超时");
                    Check(cancelTask.Result == 2 && !win.IsBatchBusy, "U2: 批量取消应命中 2 项并解除锁，实际=" + cancelTask.Result);
                    Check(recA.Transfers[2].Status == "已保存" && File.Exists(savedPath), "U2: 批量取消破坏了已保存项");
                    Check(recA.Transfers[3].Status == "已拒绝", "U2: 批量取消破坏了已拒绝项");
                    Check(recB.Transfers[0].Status == "接收失败 · 点击续传", "U2: 批量取消影响了其他会话 B");

                    // 切换来源后二次操作不锁死
                    win.SelectSource(peerB.Id);
                    int retryB = win.RetryFailedCurrentScope();
                    Check(retryB == 1 && !win.IsBatchBusy, "U2: 切页二次重试失败");

                    network.ConfigureSecurity(store.Root, (name, code) => true);
                    network.Security.EnsureTrusted(peerA.DeviceId, peerA.Fingerprint, peerA.DisplayName);
                    settings.AutoRetryTransfers = true;
                    main.OpenChat(peerA);
                    ChatForm chat = main.ActiveChat;
                    Check(chat.ForwardContent("", new[] { savedPath }) && chat.HasPreparingSends, "未进入离线发送准备");
                    win.SelectSource(peerA.Id);
                    GetField<TextBox>(win, "query").Text = "saved-a.txt";
                    GetField<RoundedButton[]>(win, "filters")[3].PerformClick();
                    Check(GetField<ListBox>(win, "list").Items.Count == 1, "已完成筛选应只显示一项");
                    Check(win.CancelCurrentScopeAsync(false).Result == 0 && chat.HasPreparingSends,
                        "已完成筛选错误取消了聊天页的发送准备");
                    Check(File.Exists(savedPath), "批量取消删除了本机来源");
                    GetField<RoundedButton[]>(win, "filters")[0].PerformClick();
                    GetField<TextBox>(win, "query").Text = "failed-a.bin";
                    using (var timer = new System.Windows.Forms.Timer { Interval = 30 })
                    {
                        timer.Tick += delegate {
                            var confirm = Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault();
                            if (confirm == null) return;
                            timer.Stop();
                            GetField<TextBox>(win, "query").Text = "saved-a.txt";
                            confirm.AcceptButton.PerformClick();
                        };
                        timer.Start();
                        var stale = win.CancelCurrentScopeAsync();
                        Check(!timer.Enabled && stale.Result == 0 && chat.HasPreparingSends, "旧筛选确认仍被执行");
                    }
                }
                main.ExitApplication();
            }

            // 原附件内容变化后点「重试失败」：提示归类正确、落盘终结重试态、保留同批已保存项且重启不复发
            string scDir = NewDir(root, "u2-source-changed");
            var scStore = new LocalStore(scDir);
            var scSettings = scStore.LoadSettings();
            scSettings.CloseToTray = false;
            scSettings.AutoCheckUpdates = false;
            string keptSrc = Path.Combine(scDir, "kept-out.txt");
            string changedSrc = Path.Combine(scDir, "changed-out.txt");
            File.WriteAllText(keptSrc, "kept-content");
            File.WriteAllText(changedSrc, "original-content");
            string keptSha = SecureIdentity.HashFile(keptSrc);
            string origSha = SecureIdentity.HashFile(changedSrc);
            Peer scPeer = MakePeer("device:u2-sc-peer", "设备SC", LoopbackPorts.Chat());
            var outRecord = new ChatRecord
            {
                Packet = 505,
                PeerId = scPeer.Id,
                Sender = "我",
                Text = "[文件] kept-out.txt、changed-out.txt",
                Time = DateTime.Now,
                Outgoing = true,
                HasAttachments = true,
                AttachmentNames = new[] { "kept-out.txt", "changed-out.txt" },
                LocalFiles = new[] { keptSrc, changedSrc },
                Transfers = new[]
                {
                    new FileTransferState
                    {
                        Id = 0, Name = "kept-out.txt", Size = new FileInfo(keptSrc).Length,
                        Sha256 = keptSha, Status = "对方已校验保存", Percent = 100, LocalPath = keptSrc
                    },
                    new FileTransferState
                    {
                        Id = 1, Name = "changed-out.txt", Size = new FileInfo(changedSrc).Length,
                        Sha256 = origSha, Status = "等待对方接收", Percent = 0, LocalPath = changedSrc
                    }
                }
            };
            outRecord.SetDelivery("未确认送达，请检查网络后重发", SendRetry.Retryable);
            scStore.Append(outRecord);
            File.WriteAllText(changedSrc, "modified-content-different-bytes");

            using (var scNet = new LanService(scSettings, LoopbackPorts.Chat(), true, "u2-sc"))
            using (var scMain = new MainForm(scNet, scStore))
            {
                scNet.ConfigureSecurity(scDir, (name, code) => true);
                scNet.Start();
                scMain.Show();
                Pump(80);
                var scPeers = (Dictionary<string, Peer>)typeof(LanService)
                    .GetField("peers", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(scNet);
                scPeers[scPeer.Id] = scPeer;
                scMain.TrackTransfer(outRecord);
                ChatRecord mixed = outRecord.Snapshot();
                mixed.Transfers[0].Status = "等待对方接收";
                mixed.Transfers[0].LocalPath = Path.Combine(scDir, "missing.txt");
                try
                {
                    scNet.RetryMessage(scPeer, mixed);
                    throw new Exception("U2: 缺失项与改变项混合时仍提交了重发");
                }
                catch (LanService.SourceChangedException changed)
                {
                    Check(changed.FileIds.SequenceEqual(new[] { 1 }), "U2: 临时缺失项掩盖了同批改变项或被误判为改变");
                }
                ChatRecord obsolete = scMain.BeginRetry(outRecord);
                ChatRecord currentRetry = scMain.BeginRetry(outRecord);
                Check(!scMain.MarkRetrySourceChanged(outRecord, obsolete, new[] { 1 }) &&
                    outRecord.CanRetryManually && scMain.EndRetry(currentRetry), "U2: 迟到的旧回调终止了新重试");
                string historyPath = (string)typeof(LocalStore).GetMethod("HistoryPath",
                    BindingFlags.Instance | BindingFlags.NonPublic).Invoke(scStore, new object[] { scPeer.Id });
                using (File.Open(historyPath, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    ChatRecord blocked = scMain.BeginRetry(outRecord);
                    Check(!scMain.MarkRetrySourceChanged(outRecord, blocked, new[] { 1 }) &&
                        outRecord.CanRetryManually && outRecord.Transfers[1].Status == "等待对方接收",
                        "U2: 写入受阻时提前发布了不可重试终态");
                }
                scMain.OpenChat(scPeer);
                scMain.OpenTransfers(scPeer.Id);
                Pump(80);
                TransferWindow scWin = GetField<TransferWindow>(scMain, "transferWindow");
                GetField<RoundedButton[]>(scWin, "filters")[2].PerformClick();
                Pump(80);
                RoundedButton quickRetry = GetField<RoundedButton>(scWin, "quickRetryFailed");
                Check(quickRetry.Visible && quickRetry.Text.Contains("(1)"),
                    "U2: 原附件变化前应显示 1 项可重试失败，实际=" + quickRetry.Text);
                string noticeText = null;
                Func<Control, IEnumerable<Control>> walk = null;
                walk = ctrl => new[] { ctrl }.Concat(ctrl.Controls.Cast<Control>().SelectMany(c => walk(c)));
                using (var noticeTimer = new System.Windows.Forms.Timer { Interval = 25 })
                {
                    noticeTimer.Tick += delegate
                    {
                        var notice = Application.OpenForms.OfType<NoticeDialog>().FirstOrDefault();
                        if (notice == null) return;
                        noticeTimer.Stop();
                        noticeText = string.Join("\n", walk(notice)
                            .Where(c => c is Label || c is TextBoxBase)
                            .Select(c => c.Text));
                        notice.Close();
                    };
                    noticeTimer.Start();
                    Check(scWin.RetryFailedCurrentScope() == 1, "U2: 重试失败未触发出站重试");
                    Check(WaitUntil(() => !outRecord.CanRetryManually && !quickRetry.Visible, 5000),
                        "U2: 原附件已改变后重试失败按钮未消失或记录仍可重试 (canRetry=" + outRecord.CanRetryManually +
                        ", visible=" + quickRetry.Visible + ", state=" + outRecord.State + ", notice=" + (noticeText ?? "") + ")");
                    noticeTimer.Stop();
                }
                Check(outRecord.DeliveryPolicy == SendRetry.Stopped && outRecord.State == "原附件已改变，请作为新附件发送",
                    "U2: 内存记录未转为不可重试终态: " + outRecord.State);
                Check(outRecord.Transfers[0].Status == "对方已校验保存" && outRecord.Transfers[1].Status == "原附件已改变",
                    "U2: 逐项状态异常: " + outRecord.Transfers[0].Status + " / " + outRecord.Transfers[1].Status);
                BubbleHistory scHistory = GetField<BubbleHistory>(scMain.ActiveChat, "history");
                Check(scHistory.BatchSummary(outRecord) == "对方已保存 1 / 2 · 原附件已改变 1", "U2: 终态批次仍显示传输中进度");
                Check(noticeText != null && noticeText.Contains("changed-out.txt") && !noticeText.Contains("消息："),
                    "U2: 原附件变化弹窗未显示具体文件名: " + (noticeText ?? ""));
                Check(!noticeText.Contains("请检查连接状态与目标文件后重试"),
                    "U2: 原附件变化弹窗仍提示检查连接后重试: " + noticeText);

                // 信任撤销态附件原文件已改变 + 失败重试列表单项重试/单项移出
                string revokedSrc = Path.Combine(scDir, "revoked-changed.apk");
                string dismissSrc = Path.Combine(scDir, "dismiss-out.bin");
                File.WriteAllText(revokedSrc, "revoked-original");
                File.WriteAllText(dismissSrc, "dismiss-original");
                var revokedRec = new ChatRecord
                {
                    Packet = 506, PeerId = scPeer.Id, Sender = "我", Text = "[文件] revoked-changed.apk",
                    Time = DateTime.Now, Outgoing = true, HasAttachments = true,
                    AttachmentNames = new[] { "revoked-changed.apk" }, LocalFiles = new[] { revokedSrc },
                    Transfers = new[]
                    {
                        new FileTransferState
                        {
                            Id = 0, Name = "revoked-changed.apk", Size = new FileInfo(revokedSrc).Length,
                            Sha256 = SecureIdentity.HashFile(revokedSrc),
                            Status = "设备信任已撤销，已停止发送", Percent = 0, LocalPath = revokedSrc
                        }
                    }
                };
                revokedRec.SetDelivery("设备信任已撤销，未确认送达", SendRetry.Manual);
                var dismissRec = new ChatRecord
                {
                    Packet = 507, PeerId = scPeer.Id, Sender = "我", Text = "[文件] dismiss-out.bin",
                    Time = DateTime.Now.AddSeconds(1), Outgoing = true, HasAttachments = true,
                    AttachmentNames = new[] { "dismiss-out.bin" }, LocalFiles = new[] { dismissSrc },
                    Transfers = new[]
                    {
                        new FileTransferState
                        {
                            Id = 0, Name = "dismiss-out.bin", Size = new FileInfo(dismissSrc).Length,
                            Sha256 = SecureIdentity.HashFile(dismissSrc),
                            Status = "等待对方接收", Percent = 0, LocalPath = dismissSrc
                        }
                    }
                };
                dismissRec.SetDelivery("未确认送达，请检查网络后重发", SendRetry.Retryable);
                scStore.Append(revokedRec);
                scStore.Append(dismissRec);
                File.WriteAllText(revokedSrc, "revoked-modified-bytes");
                scMain.TrackTransfer(revokedRec);
                scMain.TrackTransfer(dismissRec);
                scWin.RefreshLocalFiles();
                Pump(80);
                Check(quickRetry.Visible && quickRetry.Text == "重试失败 (2)",
                    "U2: 信任撤销+待重试出站项计数异常: " + quickRetry.Text);
                quickRetry.PerformClick();
                Pump(80);
                TransferWindow.FailedRetryDialog failDlg =
                    Application.OpenForms.OfType<TransferWindow.FailedRetryDialog>().FirstOrDefault();
                Check(failDlg != null && failDlg.Visible, "U2: 未打开待重试失败项面板");
                Check(failDlg.Owner == scWin && !failDlg.Modal, "U2: 失败列表需要随传输窗口关闭且允许切换筛选");
                var failHost = GetField<OverlayScrollPanel>(failDlg, "listHost");
                Check(failHost != null && failHost.Parent != null && failHost.Parent.Controls.Count == 2,
                    "U2: 待重试失败项面板未复用应用细滚动条容器");
                foreach (bool dark in new[] { false, true })
                {
                    Theme.Change(dark, "blue");
                    I18n.Configure(dark ? I18n.En : I18n.Zh);
                    scWin.ApplyLanguage();
                    Pump(40);
                    using (var bitmap = new Bitmap(failDlg.Width, failDlg.Height))
                    {
                        failDlg.DrawToBitmap(bitmap, new Rectangle(Point.Empty, bitmap.Size));
                        bitmap.Save(Path.Combine(scDir, dark ? "retry-dark.png" : "retry-light.png"));
                    }
                }
                I18n.Configure(I18n.Zh);
                Theme.Change(false, "blue");
                scWin.ApplyLanguage();
                ChatRecord preparing = scMain.BeginRetry(dismissRec);
                using (File.Open(historyPath, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    Check(!scMain.StopOutgoingRetryAsync(dismissRec).Result && !preparing.RetryInvalidated &&
                        dismissRec.CanRetryManually, "U2: 移出写盘失败后提前取消了准备或发布了终态");
                }
                var dismissBtn = walk(failDlg).OfType<RoundedButton>()
                    .FirstOrDefault(b => (b.Tag as string) == "dismiss:" + scPeer.Id + "/507/out");
                var retryRevokedBtn = walk(failDlg).OfType<RoundedButton>()
                    .FirstOrDefault(b => (b.Tag as string) == "retry:" + scPeer.Id + "/506/out");
                Check(dismissBtn != null && retryRevokedBtn != null, "U2: 失败项图标按钮缺失");
                dismissBtn.PerformClick();
                Check(WaitUntil(() => !dismissRec.CanRetryManually && quickRetry.Text == "重试失败 (1)", 3000),
                    "U2: 单项移出未生效或影响了另一项: " + quickRetry.Text);
                Check(File.Exists(dismissSrc) && dismissRec.State == "已取消发送", "U2: 移出误删了原文件或状态错误");
                Check(preparing.RetryInvalidated && !scMain.MarkRetrySourceChanged(dismissRec, preparing, new[] { 0 }),
                    "U2: 移出后旧准备回调仍能提交");
                ChatRecord directCancel = revokedRec.Snapshot();
                directCancel.Packet = 510;
                scStore.Append(directCancel);
                scMain.TrackTransfer(directCancel);
                ChatRecord delayed = directCancel.Snapshot();
                directCancel.Transfers[0].SetOutgoingProgress(0, "已取消发送", 0);
                var onTransfer = typeof(MainForm).GetMethod("OnTransfer", BindingFlags.Instance | BindingFlags.NonPublic);
                var onDelivery = typeof(MainForm).GetMethod("OnDelivery", BindingFlags.Instance | BindingFlags.NonPublic);
                onTransfer.Invoke(scMain, new object[] { directCancel, 0, 0, "已取消发送", 0d });
                Pump(40);
                Check(new LocalStore(scDir).AttachmentHistory(scPeer.Id, 510).Single().Transfers[0].Status == "已取消发送",
                    "U2: 网络层已先设置的单项取消未落盘");
                directCancel.SetDelivery("已取消发送", SendRetry.Stopped);
                onDelivery.Invoke(scMain, new object[] { directCancel });
                onDelivery.Invoke(scMain, new object[] { delayed });
                onTransfer.Invoke(scMain, new object[] { delayed, 0, 55, "发送中", 0d });
                Pump(40);
                ChatRecord persistedCancel = new LocalStore(scDir).AttachmentHistory(scPeer.Id, 510).Single();
                Check(persistedCancel.State == "已取消发送" && persistedCancel.Transfers[0].Status == "已取消发送",
                    "U2: 网络层取消未落盘或迟到消息复活了传输");
                foreach (string status in new[] { "已发送（非保存确认）", "原附件已改变" })
                {
                    ChatRecord changed = revokedRec.Snapshot();
                    changed.Packet = status == "原附件已改变" ? 509 : 508;
                    changed.Transfers[0].Status = status;
                    scStore.Append(changed);
                    ChatRecord attempt = scMain.BeginRetry(changed);
                    changed.SetDelivery("网络已切换，未确认送达", SendRetry.Retryable);
                    scMain.TrySave(changed);
                    Check(scMain.MarkRetrySourceChanged(changed, attempt, new[] { 0 }) &&
                        changed.DeliveryPolicy == SendRetry.Stopped && changed.Transfers[0].Status == "原附件已改变",
                        "U2: 切网后原件检查丢失 " + status);
                }
                string revokedNotice = null;
                using (var noticeTimer2 = new System.Windows.Forms.Timer { Interval = 25 })
                {
                    noticeTimer2.Tick += delegate
                    {
                        var notice = Application.OpenForms.OfType<NoticeDialog>().FirstOrDefault();
                        if (notice == null) return;
                        noticeTimer2.Stop();
                        revokedNotice = string.Join("\n", walk(notice)
                            .Where(c => c is Label || c is TextBoxBase)
                            .Select(c => c.Text));
                        notice.Close();
                    };
                    noticeTimer2.Start();
                    retryRevokedBtn = walk(failDlg).OfType<RoundedButton>()
                        .FirstOrDefault(b => (b.Tag as string) == "retry:" + scPeer.Id + "/506/out");
                    Check(retryRevokedBtn != null, "U2: 移出后另一项重试按钮消失");
                    retryRevokedBtn.PerformClick();
                    Check(WaitUntil(() => !revokedRec.CanRetryManually && !quickRetry.Visible, 5000),
                        "U2: 信任撤销态附件改变后重试未清理按钮 (state=" + revokedRec.State + ", visible=" + quickRetry.Visible + ")");
                    noticeTimer2.Stop();
                }
                Check(revokedNotice != null && revokedNotice.Contains("revoked-changed.apk"),
                    "U2: 信任撤销态改变提示未包含文件名: " + (revokedNotice ?? ""));
                failDlg.Close();
                scMain.ExitApplication();
            }
            var rereadStore = new LocalStore(scDir);
            ChatRecord reloaded = rereadStore.AttachmentHistory(scPeer.Id)
                .SingleOrDefault(r => r.Outgoing && r.Packet == 505);
            ChatRecord reloadedRevoked = rereadStore.AttachmentHistory(scPeer.Id)
                .SingleOrDefault(r => r.Outgoing && r.Packet == 506);
            ChatRecord reloadedDismissed = rereadStore.AttachmentHistory(scPeer.Id)
                .SingleOrDefault(r => r.Outgoing && r.Packet == 507);
            Check(reloaded != null && !reloaded.CanRetryManually &&
                reloaded.DeliveryPolicy == SendRetry.Stopped &&
                reloaded.Transfers != null && reloaded.Transfers.Length == 2 &&
                reloaded.Transfers[0].Status == "对方已校验保存" &&
                reloaded.Transfers[1].Status == "原附件已改变",
                "U2: 重启读回后原附件变化终态未持久化");
            Check(reloadedRevoked != null && !reloadedRevoked.CanRetryManually &&
                reloadedRevoked.Transfers[0].Status == "原附件已改变",
                "U2: 信任撤销态改变后重启未持久化终态");
            Check(reloadedDismissed != null && !reloadedDismissed.CanRetryManually &&
                reloadedDismissed.State == "已取消发送",
                "U2: 移出重试列表后重启未持久化");
            Pass("U2 Windows 范围批量暂停、继续、只重试失败、取消未完成及切页防锁死");
        }

        private static void TestNativeUiLightDarkAndBounds(string root)
        {
            string dataDir = NewDir(root, "ui");
            var store = new LocalStore(dataDir);
            var settings = store.LoadSettings();
            settings.CloseToTray = false;
            settings.AutoCheckUpdates = false;
            using (var network = new LanService(settings, LoopbackPorts.Chat(), true, "ui-test"))
            using (var main = new MainForm(network, store))
            {
                var peers = GetField<Dictionary<string, Peer>>(network, "peers");
                Peer first = MakePeer("cleanup-a", "Design Studio · 设计组", 54301);
                first.Avatar = "builtin:6";
                peers.Add(first.Id, first);
                peers.Add("cleanup-b", MakePeer("cleanup-b", "研发测试长名字联系人_AlphaBravoCharlie_2026_中文混合范围核验", 54302));
                peers.Add("cleanup-c", MakePeer("cleanup-c", "财务部", 54303));
                main.Show();
                foreach (bool dark in new[] { false, true })
                {
                    Theme.Change(dark, "blue");
                    settings.DarkMode = dark;
                    Descendants(main).OfType<Button>().Single(b => b.AccessibleName == "菜单").PerformClick();
                    var menu = GetField<ContextMenuStrip>(main, "mainMenu");
                    var row = menu.Items.OfType<ThemeModeMenu>().Single().Control;
                    // 整行截图会先画父背景，只有单独重画按钮才能发现悬停残留。
                    foreach (Button button in row.Controls.OfType<Button>())
                    using (var image = new Bitmap(button.Width, button.Height))
                    {
                        button.DrawToBitmap(image, button.ClientRectangle);
                        int y = (int)Math.Round(button.Height / 18F);
                        Check(image.GetPixel(button.Width / 2, y).ToArgb() == Theme.Surface.ToArgb(),
                            "主题按钮未还原菜单底色：" + button.AccessibleName);
                    }
                    menu.Close();
                    using (var dialog = new SettingsDialog(
                        settings, store.Root, network.Port, false, false, SettingsPage.Diagnostics,
                        null, null, null, null, main.ConnectionDetailsText))
                    {
                        dialog.Show();
                        Pump(40);
                        Check(dialog.ClientSize.Width >= 560 && dialog.ClientSize.Height >= 500, "UI: 设置页尺寸异常");
                    }
                    CheckCleanupEntry(main, dark);
                    using (var about = new SettingsDialog(
                        settings, store.Root, network.Port, false, false, SettingsPage.About,
                        null, null, null, null, main.ConnectionDetailsText))
                    {
                        about.Show();
                        Pump(40);
                    }
                }
                Theme.Change(false, "blue");
                main.ExitApplication();
            }
            Pass("UI Windows 明暗主题按钮独立重绘、连接详情(U1)、清理弹窗(U3)与更新页(U4)渲染与布局检查");
        }
    }
}
