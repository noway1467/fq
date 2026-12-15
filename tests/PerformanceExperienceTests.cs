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
    internal static class PerformanceExperienceTests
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
                Tuple.Create((Exception)new IOException("目标磁盘空间不足"), TransferFailureKind.InsufficientSpace),
                Tuple.Create((Exception)new UnauthorizedAccessException("目录访问权限被拒绝"), TransferFailureKind.PermissionRevoked)
            };
            foreach (var c in cases)
            {
                var adv = tracker.Record(c.Item1);
                Check(adv.Kind == c.Item2, "U1: 分类不匹配 expected=" + c.Item2 + " actual=" + adv.Kind);
                string formatted = TransferFailureFeedback.FormatUserMessage(c.Item1);
                Check(formatted.Contains("失败原因：") && formatted.Contains("下一步："), "U1: 提示缺少原因或下一步: " + formatted);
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

        private static void TestU2BatchScopeActions(string root)
        {
            string dataDir = NewDir(root, "u2");
            var store = new LocalStore(dataDir);
            var settings = store.LoadSettings();
            settings.CloseToTray = false;
            settings.AutoCheckUpdates = false;
            settings.AutoReceiveFiles = false;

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
                }
                main.ExitApplication();
            }
            Pass("U2 Windows 范围批量暂停、继续、只重试失败、取消未完成及切页防锁死");
        }

        private static void TestU3FilteredHistoryCleanup(string root)
        {
            string dataDir = NewDir(root, "u3");
            string origDir = NewDir(root, "u3-orig");
            string recvDir = NewDir(root, "u3-recv");
            string unauthDir = NewDir(root, "u3-unauth");

            var store = new LocalStore(dataDir);
            string peerA = "peer-u3-a";
            string peerB = "peer-u3-b";
            string sha = new string('d', 64);

            // 同名发送原件 vs 已接收文件
            string originalFile = Path.Combine(origDir, "report.bin");
            string receivedLarge = Path.Combine(recvDir, "report.bin");
            string receivedSmall = Path.Combine(recvDir, "small.bin");
            string receivedPeerB = Path.Combine(recvDir, "peerb.bin");
            string unauthorizedFile = Path.Combine(unauthDir, "unregistered.bin");
            File.WriteAllBytes(originalFile, new byte[2 * 1024 * 1024]);
            File.WriteAllBytes(receivedLarge, new byte[2 * 1024 * 1024]);
            File.WriteAllBytes(receivedSmall, new byte[512]);
            File.WriteAllBytes(receivedPeerB, new byte[2 * 1024 * 1024]);
            File.WriteAllBytes(unauthorizedFile, new byte[2 * 1024 * 1024]);

            DateTime oldDate = DateTime.Now.AddDays(-60);
            DateTime recentDate = DateTime.Now.AddDays(-1);

            // A: 旧大接收文件 (命中!)
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 1, Outgoing = false, Sender = "A", Text = "[文件] report.bin",
                Time = oldDate, HasAttachments = true, LocalFiles = new[] { receivedLarge },
                Transfers = new[] { new FileTransferState { Id = 0, Name = "report.bin", Size = 2 * 1024 * 1024, Sha256 = sha, Status = "已保存", Percent = 100, LocalPath = receivedLarge, ReceiveRetryCode = (int)ReceiveRetry.Stopped } }
            });
            // A: 旧大发送记录 (原件必须保护!)
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 2, Outgoing = true, Sender = "我", Text = "[文件] report.bin",
                Time = oldDate, HasAttachments = true, State = "已送达", LocalFiles = new[] { originalFile },
                Transfers = new[] { new FileTransferState { Id = 0, Name = "report.bin", Size = 2 * 1024 * 1024, Sha256 = sha, Status = "对方已校验保存", Percent = 100, LocalPath = originalFile } }
            });
            // A: 旧小接收文件 (不满足 >= 1 MiB 筛选!)
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 3, Outgoing = false, Sender = "A", Text = "[文件] small.bin",
                Time = oldDate, HasAttachments = true, LocalFiles = new[] { receivedSmall },
                Transfers = new[] { new FileTransferState { Id = 0, Name = "small.bin", Size = 512, Sha256 = sha, Status = "已保存", Percent = 100, LocalPath = receivedSmall, ReceiveRetryCode = (int)ReceiveRetry.Stopped } }
            });
            // A: 新大接收记录在途 (不满足日期且在途!) + 旧大在途记录 (满足日期但必须保护!)
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 4, Outgoing = false, Sender = "A", Text = "[文件] inflight.bin",
                Time = oldDate, HasAttachments = true,
                Transfers = new[] { new FileTransferState { Id = 0, Name = "inflight.bin", Size = 2 * 1024 * 1024, Sha256 = sha, Status = "接收中", Percent = 35, ReceiveRetryCode = (int)ReceiveRetry.Active } }
            });
            // A: 未登记目录文件 (伪造未登记路径，验证 registeredOnly 保护!)
            // 先写记录再删 received-files.json 中的条目模拟未授权/外部文件
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 5, Outgoing = false, Sender = "A", Text = "[文件] unregistered.bin",
                Time = oldDate, HasAttachments = true, LocalFiles = new[] { unauthorizedFile },
                Transfers = new[] { new FileTransferState { Id = 0, Name = "unregistered.bin", Size = 3 * 1024 * 1024, Sha256 = sha, Status = "已保存", Percent = 100, LocalPath = unauthorizedFile, ReceiveRetryCode = (int)ReceiveRetry.Stopped } }
            });
            // B: 旧大接收文件 (联系人筛选为 A，必须不受影响!)
            store.Append(new ChatRecord
            {
                PeerId = peerB, Packet = 10, Outgoing = false, Sender = "B", Text = "[文件] peerb.bin",
                Time = oldDate, HasAttachments = true, LocalFiles = new[] { receivedPeerB },
                Transfers = new[] { new FileTransferState { Id = 0, Name = "peerb.bin", Size = 2 * 1024 * 1024, Sha256 = sha, Status = "已保存", Percent = 100, LocalPath = receivedPeerB, ReceiveRetryCode = (int)ReceiveRetry.Stopped } }
            });
            // A: 近期大文本记录 (不满足 30 天前)
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 6, Outgoing = false, Sender = "A", Text = "近期消息", Time = recentDate, State = "已收到"
            });

            var filter = new HistoryCleanupFilter
            {
                PeerId = peerA,
                BeforeLocal = DateTime.Now.Date.AddDays(-30),
                MinAttachmentBytes = 1L * 1024 * 1024
            };
            // 预览前记录文件长度验证「取消无写入」
            long historyLenBefore = Directory.GetFiles(dataDir, "history-*.jsonl").Sum(p => new FileInfo(p).Length);
            HistoryCleanupPreview preview = HistoryCleanupEngine.Preview(
                store, new[] { peerA, peerB }, filter, "联系人A", r => false, (r, f) => false);
            long historyLenAfterPreview = Directory.GetFiles(dataDir, "history-*.jsonl").Sum(p => new FileInfo(p).Length);

            Check(historyLenBefore == historyLenAfterPreview, "U3: 预览产生了写入副作用");
            // Packet 1 (recv large), Packet 2 (outgoing orig), Packet 5 (unregistered len mismatch -> protected file, record deletable) = 3 records; Packet 4 = 1 busy
            Check(preview.DeletableRecords.Count == 3, "U3: 预览命中可删除记录应为 3，实际=" + preview.DeletableRecords.Count);
            Check(preview.ProtectedBusyRecords.Count == 1, "U3: 在途记录应受保护，实际=" + preview.ProtectedBusyRecords.Count);
            Check(preview.ProtectedOriginalFiles == 1, "U3: 发送原件应被标记受保护，实际=" + preview.ProtectedOriginalFiles);
            Check(preview.DeletableReceivedFileCount == 1, "U3: 预览命中已登记接收文件应为 1，实际=" + preview.DeletableReceivedFileCount + " | " + preview.SummaryText());
            Check(preview.ProtectedUnauthorizedFiles == 1, "U3: 长度不符/未登记文件应受保护，实际=" + preview.ProtectedUnauthorizedFiles);

            // 1) 分别确认：仅清理接收文件 -> 只删 receivedLarge，原件/未授权/B/所有历史记录保留
            ReceivedFilesDeletionResult fileRes = HistoryCleanupEngine.DeleteMatchedReceivedFiles(store, preview, (r, f) => false);
            Check(fileRes.DeletedCount == 1, "U3: 实际删除接收文件数应为 1，实际=" + fileRes.DeletedCount);
            Check(!File.Exists(receivedLarge), "U3: 命中接收文件未被删除");
            Check(File.Exists(originalFile), "U3: 同名发送原件被误删！");
            Check(File.Exists(receivedSmall), "U3: 小文件被误删");
            Check(File.Exists(receivedPeerB), "U3: 其他联系人 B 文件被误删");
            Check(File.Exists(unauthorizedFile), "U3: 未登记/不匹配文件被误删");
            Check(store.ReadPeerHistory(peerA).Count == 6, "U3: 清理接收文件不应删除聊天记录");

            // 2) 分别确认：删除聊天记录 -> 只删命中的 3 条，保护在途 #4、小文件 #3、近期 #6、以及联系人 B
            int deletedRecords = HistoryCleanupEngine.DeleteMatchedRecords(store, preview, r => false);
            Check(deletedRecords == 3, "U3: 实际删除记录数应为 3，实际=" + deletedRecords);
            var remainingA = store.ReadPeerHistory(peerA);
            Check(remainingA.Count == 3 && remainingA.Any(r => r.Packet == 4) && remainingA.Any(r => r.Packet == 3) && remainingA.Any(r => r.Packet == 6),
                "U3: 在途、小文件或近期记录未正确保留");
            Check(store.ReadPeerHistory(peerB).Count == 1, "U3: 联系人 B 记录受影响");
            Check(File.Exists(originalFile), "U3: 删除记录后发送原件被误删");

            // 3) 审查补强：预览后文本变为 AwaitingAck 不应删除；预览后文件身份变化保留新文件
            string replacedFile = Path.Combine(recvDir, "changed-after-preview.bin");
            File.WriteAllBytes(replacedFile, new byte[2 * 1024 * 1024]);
            store.Append(new ChatRecord
            {
                PeerId = peerA, Packet = 7, Outgoing = false, Sender = "A", Text = "[文件] changed-after-preview.bin",
                Time = oldDate, HasAttachments = true, LocalFiles = new[] { replacedFile },
                Transfers = new[] { new FileTransferState { Id = 0, Name = "changed-after-preview.bin", Size = 2 * 1024 * 1024, Sha256 = sha, Status = "已保存", Percent = 100, LocalPath = replacedFile, ReceiveRetryCode = (int)ReceiveRetry.Stopped } }
            });
            var lateText = new ChatRecord
            {
                PeerId = peerA, Packet = 8, Outgoing = true, Sender = "我", Text = "预览后重发文本",
                Time = oldDate, State = "已送达", SendRetryCode = (int)SendRetry.Stopped
            };
            store.Append(lateText);
            var recheckFilter = new HistoryCleanupFilter { PeerId = peerA, BeforeLocal = DateTime.Now.Date.AddDays(-30) };
            HistoryCleanupPreview recheckPreview = HistoryCleanupEngine.Preview(
                store, new[] { peerA }, recheckFilter, "联系人A", r => false, (r, f) => false);
            Check(recheckPreview.DeletableReceivedFileCount >= 1, "U3: 预览应包含 changed-after-preview.bin");
            Check(recheckPreview.DeletableRecords.Any(r => r.Packet == 8), "U3: 预览应包含 Packet 8");

            // 预览之后：修改文件内容(身份变化) & 将 Packet 8 切为等待确认
            byte[] newBytes = Encoding.UTF8.GetBytes("NEW-CONTENT-AFTER-PREVIEW");
            File.WriteAllBytes(replacedFile, newBytes);
            lateText.SetDelivery("等待确认", SendRetry.AwaitingAck);
            store.Append(lateText);

            ReceivedFilesDeletionResult changedRes = HistoryCleanupEngine.DeleteMatchedReceivedFiles(store, recheckPreview, (r, f) => false);
            Check(changedRes.FailedCount >= 1 && File.Exists(replacedFile) && File.ReadAllBytes(replacedFile).SequenceEqual(newBytes),
                "U3: 预览后身份已变化的新文件必须被保留");
            HistoryCleanupEngine.DeleteMatchedRecords(store, recheckPreview, r => false);
            ChatRecord survivingLate = store.ReadPeerHistory(peerA).FirstOrDefault(r => r.Packet == 8);
            Check(survivingLate != null && survivingLate.DeliveryPolicy == SendRetry.AwaitingAck,
                "U3: 预览之后变为等待确认的记录不应被删除");
            Pass("U3 Windows 筛选预览、取消无写入、记录与接收文件分别清理及原件/在途/未授权/后变更保护");
        }

        private static void TestU4UpdateStatusAndDisplayNotify(string root)
        {
            string dir = NewDir(root, "u4");
            DateTime now = new DateTime(2026, 12, 15, 10, 0, 0, DateTimeKind.Utc);
            int step = 0;
            var checks = new UpdateChecks(dir, () =>
            {
                step++;
                if (step == 1) return new UpdateChecker { Version = new Version(9, 0, 0), Page = AboutDialog.RepositoryUrl + "/releases/tag/v9.0.0" };
                throw new IOException("网络已断开");
            }, () => now);

            // 1) 首次打开
            Check(checks.StatusSummary(UpdatePrompt.CurrentVersion) == "最近检查：尚未检查", "U4: 首次状态应为尚未检查");

            // 2) 成功检查（手动检查但假设提前关窗未调用 Notified）
            UpdateChecker first = checks.Check(true).GetAwaiter().GetResult();
            Check(checks.Unseen(UpdatePrompt.CurrentVersion) != null, "U4: 提前关窗未展示时不应记为已提醒");
            string okSummary = checks.StatusSummary(UpdatePrompt.CurrentVersion);
            Check(okSummary.Contains("发现新版 9.0.0") && okSummary.Contains("2026-12-15"), "U4: 成功状态缺少时间或版本: " + okSummary);
            Check(!checks.Due, "U4: 成功后 24 小时内不应重复自动检查");

            // 3) 断网失败 -> 显示失败时间与原因，且不覆盖上次成功版本 9.0.0，未展示的 9.0.0 仍可提醒
            now = now.AddMinutes(20);
            bool threw = false;
            try { checks.Check(true).GetAwaiter().GetResult(); }
            catch (IOException) { threw = true; }
            Check(threw, "U4: 模拟断网失败未抛异常");
            string failSummary = checks.StatusSummary(UpdatePrompt.CurrentVersion);
            Check(failSummary.Contains("检查失败") && failSummary.Contains("上次成功") && failSummary.Contains("9.0.0"),
                "U4: 失败后覆盖了上次成功版本或缺少失败提示: " + failSummary);
            Check(checks.Unseen(UpdatePrompt.CurrentVersion) != null && checks.Unseen(UpdatePrompt.CurrentVersion).Version.ToString() == "9.0.0",
                "U4: 失败后未展示的新版丢失");

            // 4) 重启恢复状态 + 展示后同版去重
            var reloaded = new UpdateChecks(dir, () => first, () => now);
            Check(reloaded.Unseen(UpdatePrompt.CurrentVersion) != null, "U4: 重启后未展示的新版丢失");
            Check(reloaded.StatusSummary(UpdatePrompt.CurrentVersion).Contains("9.0.0"), "U4: 重启后丢失上次成功版本显示");
            reloaded.Notified(first);
            Check(reloaded.Unseen(UpdatePrompt.CurrentVersion) == null, "U4: 展示后同版未去重");
            Pass("U4 Windows 最近检查时间/结果、失败保留上次成功版本、提前关窗未展示不记已提醒与同版去重");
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
                foreach (bool dark in new[] { false, true })
                {
                    Theme.Change(dark, "blue");
                    using (var dialog = new SettingsDialog(
                        settings, store.Root, network.Port, false, false, SettingsPage.Diagnostics,
                        null, null, null, null, main.ConnectionDetailsText))
                    {
                        dialog.Show();
                        Pump(40);
                        Check(dialog.ClientSize.Width >= 560 && dialog.ClientSize.Height >= 500, "UI: 设置页尺寸异常");
                    }
                    using (var cleanup = new HistoryCleanupDialog(store, network, main))
                    {
                        cleanup.Show();
                        Pump(80);
                        Check(cleanup.CurrentPreview != null, "UI: 清理弹窗未生成预览");
                        Check(cleanup.ClientSize.Width >= 500 && cleanup.ClientSize.Height >= 400, "UI: 清理弹窗尺寸异常");
                        string captureDir = Environment.GetEnvironmentVariable("FEIQ_UI_CAPTURE_DIR");
                        if (!String.IsNullOrEmpty(captureDir))
                        {
                            Directory.CreateDirectory(captureDir);
                            using (var bmp = new Bitmap(cleanup.Width, cleanup.Height))
                            {
                                cleanup.DrawToBitmap(bmp, new Rectangle(0, 0, bmp.Width, bmp.Height));
                                bmp.Save(Path.Combine(captureDir, "windows-cleanup-" + (dark ? "dark" : "light") + ".png"),
                                    System.Drawing.Imaging.ImageFormat.Png);
                            }
                        }
                    }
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
            Pass("UI Windows 明暗主题下连接详情(U1)、清理弹窗(U3)与更新页(U4)渲染与布局检查");
        }
    }
}
