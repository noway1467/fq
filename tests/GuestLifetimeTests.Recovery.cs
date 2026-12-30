using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Threading;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static partial class GuestLifetimeTests
    {
        private static Button FindButton(Control root, string text)
        {
            foreach (Control child in root.Controls)
            {
                var btn = child as Button;
                if (btn != null && btn.Visible && btn.Text == text) return btn;
                var nested = FindButton(child, text);
                if (nested != null) return nested;
            }
            return null;
        }

        private static bool HasButton(Control root, string text)
        {
            return FindButton(root, text) != null;
        }

        private static void CheckPendingRestore(LocalStore store, AppSettings settings, string first, string second)
        {
            using (var node = new LanService(settings, FreePort(), true, "rec-pending"))
            using (var main = new MainForm(node, store))
            using (var entered = new ManualResetEventSlim())
            using (var release = new ManualResetEventSlim())
            {
                main.Show();
                main.PrepareNetworkCallbacks();
                node.Start();
                GuestShares shares = main.GuestShares;
                int secondOpened = 0;
                shares.BeforePublishHook = path =>
                {
                    if (path == second) Interlocked.Increment(ref secondOpened);
                    if (path != first) return;
                    entered.Set();
                    if (!release.Wait(10000)) throw new TimeoutException("单条分享发布等待超时");
                };
                var suspend = typeof(GuestShares).GetMethod("Suspend", BindingFlags.Instance | BindingFlags.NonPublic);
                try
                {
                    shares.Retry(first);
                    Check(entered.Wait(5000), "单条分享未进入发布屏障");
                    shares.Restore();
                    shares.Restore();
                    Check(shares.IsRetrying(first) && !shares.IsBatchRestoring, "单条未结束就启动了全量恢复");
                    release.Set();
                    WaitUntil(() => !shares.IsRestoring && shares.Active().Length == 2, "全量恢复丢失，另一条分享未开放");
                    Check(secondOpened == 1 && shares.Active().Any(link => link.StoragePath == second), "补跑重复开放或漏开第二条");

                    GuestNetwork.OverrideLookup = _ => new Dictionary<string, string>();
                    suspend.Invoke(shares, null);
                    WaitUntil(() => !shares.IsRestoring && shares.Suspended().Length == 2, "切网未暂停原分享");
                    entered.Reset();
                    release.Reset();
                    GuestNetwork.OverrideLookup = null;
                    shares.Retry(first);
                    Check(entered.Wait(5000), "切网前重试未进入发布屏障");
                    shares.Restore();
                    int scans = 0;
                    GuestNetwork.OverrideLookup = _ =>
                    {
                        Interlocked.Increment(ref scans);
                        return new Dictionary<string, string>();
                    };
                    suspend.Invoke(shares, null);
                    Check(!Field<bool>(shares, "restorePending"), "切网继承了旧的补跑请求");
                    release.Set();
                    WaitUntil(() => Volatile.Read(ref scans) > 0 && !shares.IsRestoring, "新一代全量恢复没有结束");
                    Check(scans == 1 && shares.Active().Length == 0 && shares.Suspended().Length == 2,
                        "旧代重试跨网络发布或重复触发补跑");
                    Console.WriteLine("G05 单条重试后合并补跑一次，切网丢弃旧代请求");
                }
                finally
                {
                    release.Set();
                    GuestNetwork.OverrideLookup = null;
                    main.ExitApplication();
                }
            }
        }

        private static void CheckRecoveryAndPendingList(string root, string output)
        {
            var store = new LocalStore(Path.Combine(root, "recovery-suite"));
            string inbox = Path.Combine(root, "recovery-inbox");
            Directory.CreateDirectory(inbox);
            string fileA = Path.Combine(root, "分享A-English长名称.txt");
            byte[] bytesA = Encoding.UTF8.GetBytes("guest-a-fixed-payload-2026");
            File.WriteAllBytes(fileA, bytesA);

            var settings = new AppSettings
            {
                CloseToTray = false,
                Notifications = false,
                ReceiveFolder = inbox,
                GuestLifetimeMinutes = 120,
                GuestLifetimeUnit = AppSettings.GuestUnitHours,
                GuestAllowUpload = false,
                GuestAllowText = true
            };

            string urlA = null, urlB = null;
            int portB = 0;
            string pathA = null, pathB = null;

            // 1. 准备 A（2h 文件+文本）和 B（不过期上传）
            using (var node = new LanService(settings, FreePort(), true, "rec-prep"))
            using (var main = new MainForm(node, store))
            {
                main.Show();
                main.PrepareNetworkCallbacks();
                node.Start();
                main.NetworkStarted();
                var linkA = main.GuestShares.Create(new[] { new SendBatch.Item { Path = fileA } }, "127.0.0.1");
                urlA = linkA.Server.Url("127.0.0.1");
                pathA = linkA.StoragePath;

                settings.GuestLifetimeMinutes = 0;
                settings.GuestLifetimeUnit = AppSettings.GuestUnitNever;
                settings.GuestAllowUpload = true;
                settings.GuestAllowText = false;
                var linkB = main.GuestShares.Create(new SendBatch.Item[0], "127.0.0.1");
                urlB = linkB.Server.Url("127.0.0.1");
                portB = linkB.Port;
                pathB = linkB.StoragePath;
                main.ExitApplication();
            }

            CheckPendingRestore(store, settings, pathA, pathB);
            // 2. G02 + U01：独立占用 B 原端口再重启，默认列表仅 A，待恢复仅 B，释放后按原链接恢复一次
            var blocker = new TcpListener(IPAddress.Loopback, portB);
            blocker.Start();
            try
            {
                Theme.Configure(false, "blue");
                using (var node = new LanService(settings, FreePort(), true, "rec-g02"))
                using (var main = new MainForm(node, store))
                {
                    main.Show();
                    main.PrepareNetworkCallbacks();
                    node.Start();
                    main.NetworkStarted();
                    WaitUntil(() => !main.GuestShares.IsRestoring
                        && main.GuestShares.Active().Length == 1
                        && main.GuestShares.Suspended().Length == 1, "G02 端口占用恢复状态未就绪");
                    var active = main.GuestShares.Active();
                    Check(active[0].Server.Url(active[0].Address) == urlA, "G02 开放项不是 A");
                    Check(Get(active[0].Server, active[0].Token).Contains("分享A"), "G02 A 不可访问");

                    main.OpenGuest();
                    var win = Field<GuestWindow>(main, "guestWindow");
                    Check(Field<Button>(win, "sharesButton").Text == "分享列表 · 1", "G02 主窗开放数量错误");
                    Check(Field<Button>(win, "pendingButton").Visible
                        && Field<Button>(win, "pendingButton").Text == "待恢复 · 1", "G02 待恢复入口缺失");
                    Click(win, "sharesButton");
                    var list = Field<Form>(win, "shareList");
                    Check(list.Text == "分享列表 · 1", "G02 列表标题数量不等于开放监听数");
                    var listRows = Field<Panel>(list, "rows");
                    Check(listRows.Controls.Count == 1, "G02 默认列表混入了待恢复项");
                    Snapshot(list, Path.Combine(output, "g02-active-light.png"));

                    // 进入待恢复视图
                    Field<Button>(list, "modeToggle").PerformClick();
                    Application.DoEvents();
                    Check(list.Text == "待恢复分享 · 1", "G02 待恢复标题错误");
                    Check(listRows.Controls.Count == 1, "G02 待恢复列表行数错误");
                    var pendingRow = listRows.Controls[0];
                    Check(pendingRow.Controls[0].Text.Contains(portB.ToString()), "G02 待恢复未显示原端口");
                    Check(pendingRow.Controls[1].Text.Contains("占用"), "G02 待恢复原因不含占用提示");
                    Check(HasButton(pendingRow, "重试恢复") && HasButton(pendingRow, "结束分享"), "G02 缺少重试或结束按钮");
                    Check(!HasButton(pendingRow, "复制链接") && !HasButton(pendingRow, "查看详情"), "G02 待恢复误提供复制或详情");
                    Snapshot(list, Path.Combine(output, "g02-pending-light.png"));

                    // 占用期间重试不换端口
                    FindButton(listRows, "重试恢复").PerformClick();
                    Application.DoEvents();
                    // 恢复线程先释放忙状态，随后才经 BeginInvoke 重建列表按钮。
                    WaitUntil(() => !main.GuestShares.IsRestoring && HasButton(listRows, "重试恢复"),
                        "G02 占用重试完成后未恢复按钮");
                    Check(main.GuestShares.Active().Length == 1 && main.GuestShares.Suspended().Length == 1,
                        "G02 端口仍占用时状态异常");

                    // 释放端口后重试，B 按原链接恢复一次
                    blocker.Stop();
                    blocker = null;
                    FindButton(listRows.Controls[0], "重试恢复").PerformClick();
                    Application.DoEvents();
                    WaitUntil(() => !main.GuestShares.IsRestoring && main.GuestShares.Active().Length == 2 &&
                        !Field<Button>(win, "pendingButton").Visible,
                        "G02 释放端口后未能恢复 B");
                    Check(main.GuestShares.Suspended().Length == 0, "G02 恢复后仍残留待恢复");
                    var restoredB = main.GuestShares.Active().Single(l => l.Port == portB);
                    Check(restoredB.Server.Url(restoredB.Address) == urlB, "G02 B 恢复后链接改变");

                    // G04：开放项撤销失败 -> 列表内错误条可见，定时刷新不抹去，解锁后重试成功
                    Field<Button>(list, "modeToggle").PerformClick();
                    Application.DoEvents();
                    using (File.Open(pathA, FileMode.Open, FileAccess.Read, FileShare.Read))
                    {
                        var rowA = listRows.Controls.Cast<Control>().Single(c => c.Tag == active[0]);
                        FindButton(rowA, "结束分享").PerformClick();
                        Application.DoEvents();
                        var banner = Field<Panel>(list, "errorBanner");
                        var errText = Field<Label>(list, "errorLabel").Text;
                        Check(banner.Visible && errText.Contains("分享未结束"), "G04 开放项撤销失败未在列表内显示错误");
                        // 触发一次定时刷新，错误条仍需保留可读
                        typeof(System.Windows.Forms.Timer).GetMethod("OnTick", BindingFlags.Instance | BindingFlags.NonPublic)
                            .Invoke(Field<System.Windows.Forms.Timer>(list, "refresh"), new object[] { EventArgs.Empty });
                        Application.DoEvents();
                        Check(banner.Visible && Field<Label>(list, "errorLabel").Text == errText, "G04 定时刷新抹去了列表错误提示");
                        Check(main.GuestShares.Active().Any(l => l.StoragePath == pathA), "G04 撤销失败后开放项丢失");
                        Snapshot(list, Path.Combine(output, "g04-error-light.png"));
                    }
                    // 解锁后重试结束 A，错误清除，B 不受影响
                    var rowA2 = listRows.Controls.Cast<Control>().Single(c => c.Tag == active[0]);
                    FindButton(rowA2, "结束分享").PerformClick();
                    Application.DoEvents();
                    Check(!Field<Panel>(list, "errorBanner").Visible, "G04 结束成功后未清除列表错误提示");
                    Check(!File.Exists(pathA) && main.GuestShares.Active().Length == 1, "G04 A 未撤销或误关 B");

                    list.Close();
                    win.Close();
                    main.ExitApplication();
                }
            }
            finally
            {
                if (blocker != null) blocker.Stop();
            }

            // 3. G03 + G04(待恢复撤销失败) + G05(读后发布前撤销竞态) + G06(过期+损坏+有效+暂停中到期)
            // 先重建 A（文件会被改）和保留 B（网络身份不匹配）
            string fileC = Path.Combine(root, "分享C-校验变化.txt");
            File.WriteAllText(fileC, "before-change");
            string pathC = null;
            using (var node = new LanService(settings, FreePort(), true, "rec-g03-prep"))
            using (var main = new MainForm(node, store))
            {
                main.Show();
                main.PrepareNetworkCallbacks();
                node.Start();
                main.NetworkStarted();
                settings.GuestLifetimeMinutes = 60;
                settings.GuestLifetimeUnit = AppSettings.GuestUnitMinutes;
                settings.GuestAllowUpload = false;
                settings.GuestAllowText = true;
                var linkC = main.GuestShares.Create(new[] { new SendBatch.Item { Path = fileC } }, "127.0.0.1");
                pathC = linkC.StoragePath;
                main.ExitApplication();
            }
            // 修改 C 的文件使文件校验失败，并额外保存一条原网络身份不同的暂停记录 netDiffPath（与 B 区分，B 留给 G05）
            File.WriteAllText(fileC, "changed-content-size-different");
            string linksDir = Path.Combine(store.Root, "guest-links");
            var netDiffLink = new GuestLink
            {
                Address = "127.0.0.1",
                Network = "other-network-profile",
                Token = ToolsService.RandomToken(32),
                Port = FreePort(),
                Destination = inbox,
                Upload = true,
                Text = false,
                Minutes = 0,
                Unit = AppSettings.GuestUnitNever,
                UntilTicks = 0,
                Files = new GuestLink.Source[0]
            };
            netDiffLink.Save(linksDir);
            string netDiffPath = netDiffLink.StoragePath;
            string corruptPath = Path.Combine(linksDir, Guid.NewGuid().ToString("N") + ".link");
            File.WriteAllBytes(corruptPath, Encoding.UTF8.GetBytes("not-dpapi-corrupted-record"));
            // 创建一条已过期记录
            var expiredLink = new GuestLink
            {
                Address = "127.0.0.1",
                Network = "loopback",
                Token = ToolsService.RandomToken(32),
                Port = FreePort(),
                Destination = inbox,
                Upload = true,
                Text = false,
                Minutes = 1,
                Unit = AppSettings.GuestUnitMinutes,
                UntilTicks = DateTime.UtcNow.AddMinutes(-5).Ticks,
                Files = new GuestLink.Source[0]
            };
            expiredLink.Save(linksDir);
            string expiredPath = expiredLink.StoragePath;

            Theme.Configure(true, "blue");
            using (var node = new LanService(settings, FreePort(), true, "rec-g03"))
            using (var main = new MainForm(node, store))
            {
                main.Show();
                main.PrepareNetworkCallbacks();
                node.Start();
                main.NetworkStarted();
                WaitUntil(() => !main.GuestShares.IsRestoring, "G03/G06 混合恢复未完成");
                Check(!File.Exists(expiredPath), "G06 已过期记录未自动清理");
                Check(main.GuestShares.Active().Length == 1
                    && string.Equals(main.GuestShares.Active()[0].StoragePath, pathB, StringComparison.OrdinalIgnoreCase),
                    "G06 正常记录 B 未按原链接恢复");
                var pending = main.GuestShares.Suspended();
                Check(pending.Length == 3, "G03/G06 应有 3 条不同原因的待恢复/损坏记录，实际=" + pending.Length);
                var itemNet = pending.Single(x => string.Equals(x.StoragePath, netDiffPath, StringComparison.OrdinalIgnoreCase));
                var itemC = pending.Single(x => string.Equals(x.StoragePath, pathC, StringComparison.OrdinalIgnoreCase));
                var itemBad = pending.Single(x => string.Equals(x.StoragePath, corruptPath, StringComparison.OrdinalIgnoreCase));
                Check(itemNet.Reason.Contains("局域网") && itemNet.Reason.Contains(netDiffLink.Address),
                    "G03 网络不匹配时未指明原地址：" + itemNet.Reason);
                Check(itemC.Reason.Contains("更改") || itemC.Reason.Contains("替换"), "G03 文件变化原因未独立显示：" + itemC.Reason);
                Check(itemNet.Reason != itemC.Reason, "G03 两条待恢复记录原因未独立");
                Check(itemBad.Corrupted && !itemBad.CanRetryAt(DateTime.UtcNow.Ticks), "G06 损坏项不应允许重试");

                main.OpenGuest();
                var win = Field<GuestWindow>(main, "guestWindow");
                Click(win, "pendingButton");
                var list = Field<Form>(win, "shareList");
                Snapshot(list, Path.Combine(output, "g03-g06-pending-dark.png"));

                // G06：损坏项仅提供清理记录，无重试/复制/详情
                var rowsPanel = Field<Panel>(list, "rows");
                var badRow = rowsPanel.Controls.Cast<Control>().Single(c => c.Tag == itemBad);
                Check(!HasButton(badRow, "重试恢复") && HasButton(badRow, "清理记录"), "G06 损坏项按钮错误");
                // G04：待恢复/损坏项撤销失败可见错误，解锁后成功
                using (File.Open(corruptPath, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    FindButton(badRow, "清理记录").PerformClick();
                    Application.DoEvents();
                    Check(Field<Panel>(list, "errorBanner").Visible, "G04 待恢复项清理失败未显示列表内错误");
                    Check(File.Exists(corruptPath), "G04 锁定时不应删除文件");
                }
                var badRowAfter = rowsPanel.Controls.Cast<Control>()
                    .Single(c => c.Tag is SuspendedGuestShare && ((SuspendedGuestShare)c.Tag).Corrupted);
                FindButton(badRowAfter, "清理记录").PerformClick();
                Application.DoEvents();
                Check(!File.Exists(corruptPath) && !Field<Panel>(list, "errorBanner").Visible, "G04 解锁清理坏记录失败");

                // 结束 C，保留 netDiffPath；同时确认只有暂停项时仍可新建
                main.GuestShares.EndSuspended(pathC);
                Check(!File.Exists(pathC) && main.GuestShares.Suspended().Length == 1, "G03 结束 C 后网络不匹配项应保留");
                // 同一地址上的不同网络保持暂停，系统重新识别原网络后按旧链接恢复。
                main.GuestShares.Retry(netDiffPath);
                WaitUntil(() => !main.GuestShares.IsRestoring && HasButton(rowsPanel, "重试恢复"),
                    "G03 异网重试后未恢复按钮");
                Check(main.GuestShares.Suspended().Length == 1, "G03 异网同地址误恢复");
                GuestNetwork.OverrideLookup = _ => new Dictionary<string, string>
                {
                    { netDiffLink.Address, netDiffLink.Network }
                };
                try
                {
                    var row = rowsPanel.Controls.Cast<Control>().Single(c => c.Tag is SuspendedGuestShare);
                    FindButton(row, "重试恢复").PerformClick();
                    WaitUntil(() => !main.GuestShares.IsRestoring, "G03 切回原网络重试未完成");
                    var recovered = main.GuestShares.Active().Single(link => link.StoragePath == netDiffPath);
                    Check(recovered.Port == netDiffLink.Port && recovered.Token == netDiffLink.Token
                        && Get(recovered.Server, netDiffLink.Token).Contains("upload"), "G03 原链接不可访问");
                }
                finally
                {
                    GuestNetwork.OverrideLookup = null;
                }
                main.GuestShares.EndSuspended(netDiffPath);
                Check(!File.Exists(netDiffPath) && main.GuestShares.Suspended().Length == 0, "G03 结束全部待恢复后未清空");
                list.Close();
                win.Close();
                main.ExitApplication();
            }

            // 4. G05：读取并绑定后、发布前暂停恢复任务，主线程撤销目标项，放行后不得复活且原端口释放
            using (var node = new LanService(settings, FreePort(), true, "rec-g05"))
            using (var main = new MainForm(node, store))
            {
                main.Show();
                main.PrepareNetworkCallbacks();
                node.Start();
                // 手动控制恢复时机：先创建一条非目标分享 D 保持活跃，再卡住对 B 的恢复
                var linkD = main.GuestShares.Create(new SendBatch.Item[0], "127.0.0.1");
                var entered = new ManualResetEventSlim(false);
                var release = new ManualResetEventSlim(false);
                main.GuestShares.BeforePublishHook = path =>
                {
                    if (string.Equals(path, pathB, StringComparison.OrdinalIgnoreCase))
                    {
                        entered.Set();
                        release.Wait(5000);
                    }
                };
                main.GuestShares.Retry(pathB);
                // 连续重复点击重试应被去重
                main.GuestShares.Retry(pathB);
                Check(entered.Wait(5000), "G05 未进入发布前屏障");
                main.GuestShares.EndSuspended(pathB);
                release.Set();
                WaitUntil(() => !main.GuestShares.IsRestoring, "G05 旧恢复任务未退出");
                Check(!File.Exists(pathB), "G05 目标记录未删除");
                Check(!main.GuestShares.Active().Any(l => l.Port == portB), "G05 旧任务复活了已撤销分享");
                Check(main.GuestShares.Suspended().Length == 0, "G05 旧任务残留了已撤销暂停项");
                Check(linkD.Server.Active, "G05 非目标分享 D 受影响");
                // 验证 B 原端口已经真正释放
                var verifyPort = new TcpListener(IPAddress.Loopback, portB);
                verifyPort.Start();
                verifyPort.Stop();
                // 恢复刚发布但列表尚未刷新时，旧行的结束操作仍须撤掉同一条正在开放的分享。
                main.GuestShares.EndSuspended(linkD.StoragePath);
                Check(!linkD.Server.Active && !File.Exists(linkD.StoragePath), "G05 撤销只删除了记录，监听仍开放");
                WaitUntil(() => linkD.Server.CleanupComplete, "G05 已撤销监听未关闭");
                var releasedPort = new TcpListener(IPAddress.Loopback, linkD.Port);
                releasedPort.Start();
                releasedPort.Stop();
                Check(main.GuestShares.Active().Length == 0 && main.GuestShares.Suspended().Length == 0
                    && main.GuestShares.Notice == null, "G03 清空后仍残留状态或错误");
                main.ExitApplication();
            }

            // 5. G06（暂停中的有限分享到期后重试，仅允许清理，不能续命）
            var soonExpired = new GuestLink
            {
                Address = "127.0.0.1",
                Network = "other-profile-for-pause",
                Token = ToolsService.RandomToken(32),
                Port = FreePort(),
                Destination = inbox,
                Upload = true,
                Text = false,
                Minutes = 1,
                Unit = AppSettings.GuestUnitMinutes,
                UntilTicks = DateTime.UtcNow.AddMinutes(1).Ticks,
                Files = new GuestLink.Source[0]
            };
            soonExpired.Save(linksDir);
            string soonPath = soonExpired.StoragePath;
            using (var node = new LanService(settings, FreePort(), true, "rec-g06-exp"))
            using (var main = new MainForm(node, store))
            {
                DateTime deadline = new DateTime(soonExpired.UntilTicks, DateTimeKind.Utc);
                main.GuestShares.UtcNow = () => deadline.AddSeconds(-1);
                main.Show();
                main.PrepareNetworkCallbacks();
                node.Start();
                main.NetworkStarted();
                WaitUntil(() => !main.GuestShares.IsRestoring, "G06 暂停有限分享未完成扫描");
                Check(main.GuestShares.Suspended().Single().CanRetryAt(deadline.Ticks - 1), "G06 到期前应可重试");
                main.GuestShares.UtcNow = () => deadline;
                var projected = main.GuestShares.Suspended();
                Check(projected.Length == 1 && projected[0].Expired && !projected[0].CanRetryAt(deadline.Ticks),
                    "G06 暂停中的有限分享到期后未即时转为仅清理状态");
                // 锁定文件时触发重试，应保留已到期清理失败入口而非续命
                using (File.Open(soonPath, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    main.GuestShares.Retry(soonPath);
                    WaitUntil(() => !main.GuestShares.IsRestoring, "G06 到期重试未完成");
                    Check(main.GuestShares.Active().Length == 0, "G06 到期记录被续命开放");
                    Check(main.GuestShares.Suspended().Length == 1 && main.GuestShares.Suspended()[0].Expired,
                        "G06 到期清理失败未保留可重试入口");
                }
                main.GuestShares.EndSuspended(soonPath);
                Check(!File.Exists(soonPath) && main.GuestShares.Suspended().Length == 0, "G06 解锁后到期记录清理失败");
                main.ExitApplication();
            }
            Console.WriteLine("PASS G02/G03/G04/G05/G06 待恢复管理、端口占用、撤销失败、发布前竞态与坏/过期记录");
        }

        private static void CheckDetailExitAndEmptyPaint(string root, string output)
        {
            var store = new LocalStore(Path.Combine(root, "w01-w02"));
            string inbox = Path.Combine(root, "w01-inbox");
            Directory.CreateDirectory(inbox);
            string sampleFile = Path.Combine(root, "旧详情文件.txt");
            File.WriteAllText(sampleFile, "old-detail-file");

            // W01：默认 2 小时、上传关、文本开；打开参数不同的旧详情 B（不过期、上传开、文本关、带文件），结束后回填默认值
            var settings = new AppSettings
            {
                CloseToTray = false,
                Notifications = false,
                ReceiveFolder = inbox,
                GuestLifetimeMinutes = 120,
                GuestLifetimeUnit = AppSettings.GuestUnitHours,
                GuestAllowUpload = false,
                GuestAllowText = true,
                GuestPreferredAddress = "127.0.0.1"
            };
            store.SaveSettings(settings);
            Theme.Configure(false, "blue");

            using (var node = new LanService(settings, FreePort(), true, "w01-w02"))
            using (var main = new MainForm(node, store))
            {
                main.Show();
                main.PrepareNetworkCallbacks();
                node.Start();
                main.NetworkStarted();

                // 先建一条与默认值完全不同的分享 B（通过临时构造设置，再恢复 settings）
                settings.GuestLifetimeMinutes = 0;
                settings.GuestLifetimeUnit = AppSettings.GuestUnitNever;
                settings.GuestAllowUpload = true;
                settings.GuestAllowText = false;
                var linkB = main.GuestShares.Create(new[] { new SendBatch.Item { Path = sampleFile } }, "127.0.0.1");

                // 恢复默认设置（2h、上传关、文本开）
                settings.GuestLifetimeMinutes = 120;
                settings.GuestLifetimeUnit = AppSettings.GuestUnitHours;
                settings.GuestAllowUpload = false;
                settings.GuestAllowText = true;
                store.SaveSettings(settings);

                main.OpenGuest();
                var win = Field<GuestWindow>(main, "guestWindow");
                typeof(GuestWindow).GetMethod("ViewShare", BindingFlags.Instance | BindingFlags.NonPublic)
                    .Invoke(win, new object[] { linkB });
                Application.DoEvents();
                Check(Field<ListBox>(win, "files").Items.Count == 1, "W01 打开旧详情未显示其文件");
                Check(Field<TextBox>(win, "lifetime").ReadOnly, "W01 旧详情应为不过期只读");

                // 结束该详情 -> 立即回填默认参数、清空旧详情文件
                Click(win, "start");
                WaitUntil(() => Field<GuestTransfer>(win, "session") == null, "W01 结束旧详情未完成");
                Check(!Field<ToggleSwitch>(win, "upload").Checked, "W01 退出详情未恢复上传默认关闭");
                Check(Field<ToggleSwitch>(win, "allowText").Checked, "W01 退出详情未恢复文本默认开启");
                Check(!Field<TextBox>(win, "lifetime").ReadOnly && Field<TextBox>(win, "lifetime").Text == "2",
                    "W01 退出详情未恢复 2 小时输入框");
                Check(Field<RoundedButton>(win, "lifetimeUnitButton").Text == "小时", "W01 退出详情未恢复小时单位");
                Check(Field<ListBox>(win, "files").Items.Count == 0, "W01 退出旧详情把历史文件带入了新分享");

                // 立刻只改一个开关（关闭文本）并核对仅该开关变化，不把旧详情的上传开写入设置
                Field<ToggleSwitch>(win, "allowText").Checked = false;
                Application.DoEvents();
                AppSettings afterToggle = store.LoadSettings();
                Check(!afterToggle.GuestAllowUpload && !afterToggle.GuestAllowText
                    && afterToggle.GuestLifetimeMinutes == 120
                    && afterToggle.GuestLifetimeUnit == AppSettings.GuestUnitHours,
                    "W01 退出详情后改开关污染了其他默认设置");

                // 验证：新建页正在编辑选了文件时，结束另一条分享不会重置当前编辑状态
                var otherShare = main.GuestShares.Create(new[] { new SendBatch.Item { Path = sampleFile } }, "127.0.0.1");
                typeof(GuestWindow).GetMethod("AddFiles", BindingFlags.Instance | BindingFlags.NonPublic)
                    .Invoke(win, new object[] { new[] { sampleFile } });
                Check(Field<ListBox>(win, "files").Items.Count == 1, "W01 新建页选文件失败");
                main.GuestShares.End(otherShare.Server, GuestTransfer.StopReason.Manual);
                Application.DoEvents();
                Check(Field<ListBox>(win, "files").Items.Count == 1, "W01 结束其他条目重置了当前编辑文件");

                // W02：在两条零文件且都允许文本的详情之间往返，不调整窗口，立刻重绘正确空态文案
                typeof(GuestWindow).GetMethod("ClearFiles", BindingFlags.Instance | BindingFlags.NonPublic)
                    .Invoke(win, null);
                settings.GuestAllowUpload = true;
                settings.GuestAllowText = true;
                var uploadAndText = main.GuestShares.Create(new SendBatch.Item[0], "127.0.0.1");
                settings.GuestAllowUpload = false;
                settings.GuestAllowText = true;
                var textOnly = main.GuestShares.Create(new SendBatch.Item[0], "127.0.0.1");

                // 标记已有已收文件入口，确认切回新建后保留
                typeof(GuestWindow).GetField("hasReceivedFiles", BindingFlags.Instance | BindingFlags.NonPublic)
                    .SetValue(win, true);
                var viewShare = typeof(GuestWindow).GetMethod("ViewShare", BindingFlags.Instance | BindingFlags.NonPublic);
                var emptyPanel = Field<Panel>(win, "emptyPanel");
                Size fixedSize = win.Size;

                foreach (bool dark in new[] { false, true })
                {
                    Theme.Configure(dark, "blue");
                    string suffix = dark ? "dark" : "light";
                    viewShare.Invoke(win, new object[] { uploadAndText });
                    Application.DoEvents();
                    Check(win.Size == fixedSize, "W02 窗口尺寸被改变");
                    Check(win.EmptyFilesCaption() == "接收文件与文本互传"
                        && emptyPanel.AccessibleName == "接收文件与文本互传", "W02 上传+文本空态文案错误");
                    string snap1 = Path.Combine(output, "w02-upload-text-" + suffix + ".png");
                    Snapshot(win, snap1);

                    viewShare.Invoke(win, new object[] { textOnly });
                    Application.DoEvents();
                    Check(win.Size == fixedSize, "W02 窗口尺寸被改变");
                    Check(win.EmptyFilesCaption() == "文本互传"
                        && emptyPanel.AccessibleName == "文本互传", "W02 仅文本空态文案未立刻切换");
                    string snap2 = Path.Combine(output, "w02-text-only-" + suffix + ".png");
                    Snapshot(win, snap2);

                    // 像素对比确认空态区域真实重绘，未停留在上一条画面
                    using (var bmp1 = new Bitmap(snap1))
                    using (var bmp2 = new Bitmap(snap2))
                    {
                        bool diff = false;
                        int cxStart = Math.Max(0, emptyPanel.Width / 4);
                        int cxEnd = Math.Min(bmp1.Width, emptyPanel.Width * 3 / 4);
                        int cyStart = Math.Max(0, bmp1.Height / 3);
                        int cyEnd = Math.Min(bmp1.Height, bmp1.Height * 2 / 3);
                        for (int y = cyStart; y < cyEnd && !diff; y += 2)
                        {
                            for (int x = cxStart; x < cxEnd; x += 2)
                            {
                                if (bmp1.GetPixel(x, y) != bmp2.GetPixel(x, y)) { diff = true; break; }
                            }
                        }
                        Check(diff, "W02 零文件同文本开关切换后空态画面未实际重绘");
                    }
                }

                // 返回新建页，恢复选文件提示且保留已收文件入口
                viewShare.Invoke(win, new object[] { null });
                Application.DoEvents();
                Check(win.EmptyFilesCaption() == "点击添加或拖入文件", "W02 返回新建未恢复选文件提示");
                Check(Field<Button>(win, "openTasks").Visible, "W02 返回新建丢失已收文件入口");

                main.GuestShares.End(uploadAndText.Server, GuestTransfer.StopReason.Manual);
                main.GuestShares.End(textOnly.Server, GuestTransfer.StopReason.Manual);
                win.Close();
                main.ExitApplication();
            }
            Console.WriteLine("PASS W01/W02 详情退出恢复默认参数、编辑隔离与空态即时重绘");
        }

        private static void CheckNetworkIdentityBoundaries(string root)
        {
            Guid validAdapter = Guid.NewGuid();
            Guid noProfileAdapter = Guid.NewGuid();
            Guid profileA = Guid.NewGuid();
            Guid profileB = Guid.NewGuid();

            IPAddress mask = IPAddress.Parse("255.255.255.0");
            var links = new[]
            {
                new LanNetwork.Link { Address = IPAddress.Parse("192.168.10.1"), Mask = mask, AdapterId = "not-a-valid-guid" },
                new LanNetwork.Link { Address = IPAddress.Parse("192.168.10.2"), Mask = mask, AdapterId = null },
                new LanNetwork.Link { Address = IPAddress.Parse("192.168.10.3"), Mask = mask, AdapterId = noProfileAdapter.ToString("B") },
                new LanNetwork.Link { Address = IPAddress.Parse("192.168.10.4"), Mask = mask, AdapterId = validAdapter.ToString("B") }
            };
            var profilesA = new[]
            {
                new KeyValuePair<Guid, Guid>(noProfileAdapter, Guid.Empty),
                new KeyValuePair<Guid, Guid>(validAdapter, profileA)
            };
            var resolvedA = GuestNetwork.Resolve(links, profilesA);
            Check(resolvedA.Count == 1 && resolvedA.ContainsKey("192.168.10.4"), "W03 异常网卡阻断了正常网卡或未隔离无 Profile 项");
            Check(resolvedA["192.168.10.4"] == validAdapter + "/" + profileA + "/255.255.255.0", "W03 正常网卡身份格式异常");

            // 同地址不同 Profile 产生不同身份
            var resolvedB = GuestNetwork.Resolve(links, new[] { new KeyValuePair<Guid, Guid>(validAdapter, profileB) });
            Check(resolvedB["192.168.10.4"] != resolvedA["192.168.10.4"], "W03 同地址不同 Profile 误判为同一网络");

            // NLM 失败返回空映射时，新建和创建均拒绝未知身份
            var resolvedFail = GuestNetwork.Resolve(links, new KeyValuePair<Guid, Guid>[0]);
            Check(resolvedFail.Count == 0, "W03 NLM 失败时不应信任未知网络");

            var store = new LocalStore(Path.Combine(root, "w03-nlm"));
            var settings = new AppSettings
            {
                CloseToTray = false, Notifications = false, ReceiveFolder = Path.Combine(root, "w03-inbox"),
                GuestAllowText = true
            };
            GuestNetwork.OverrideLookup = _ => new Dictionary<string, string>();
            try
            {
                using (var node = new LanService(settings, FreePort(), true, "w03-nlm"))
                using (var main = new MainForm(node, store))
                {
                    main.Show();
                    main.PrepareNetworkCallbacks();
                    node.Start();
                    main.OpenGuest();
                    var win = Field<GuestWindow>(main, "guestWindow");
                    Click(win, "start");
                    string msg = Field<Label>(win, "state").Text;
                    Check(Field<GuestTransfer>(win, "session") == null && msg.Length > 0, "W03 NLM 失败时允许开启了分享");
                    bool threw = false;
                    try { main.GuestShares.Create(new SendBatch.Item[0], "127.0.0.1"); }
                    catch (IOException error) { threw = error.Message.Contains("刷新地址") || error.Message.Contains("切换网络"); }
                    Check(threw, "W03 Create 缺少明确刷新/切换指引");
                    win.Close();
                    main.ExitApplication();
                }
            }
            finally
            {
                GuestNetwork.OverrideLookup = null;
            }
            Console.WriteLine("PASS W03 隔离网卡快照容错、不同 Profile 隔离与 NLM 失败拒绝");
        }
    }
}
