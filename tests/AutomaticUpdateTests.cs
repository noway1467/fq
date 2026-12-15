using System;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static class AutomaticUpdateTests
    {
        private static int passed;
        private static void Check(bool condition, string message)
        {
            if (!condition) throw new Exception(message);
        }
        private static void Pass(string message)
        {
            passed++;
            Console.WriteLine("PASS " + message);
        }
        private static UpdateChecker Release(string version)
        {
            return new UpdateChecker { Version = new Version(version), Page = AboutDialog.RepositoryUrl + "/releases/tag/v" + version };
        }
        private static void Pump(int milliseconds)
        {
            var watch = System.Diagnostics.Stopwatch.StartNew();
            while (watch.ElapsedMilliseconds < milliseconds)
            {
                Application.DoEvents();
                Thread.Sleep(10);
            }
        }
        private static string DirectoryFor(string root, string name)
        {
            string path = Path.Combine(root, name);
            Directory.CreateDirectory(path);
            return path;
        }
        [STAThread] private static int Main(string[] args)
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            string root = Path.GetFullPath(args[0]);
            Directory.CreateDirectory(root);
            try
            {
                var store = new LocalStore(DirectoryFor(root, "settings"));
                AppSettings settings = store.LoadSettings();
                settings.ReceiveFolder = DirectoryFor(root, "received");
                if (args.Length < 2 || args[1] != "ui")
                {
                Check(new AppSettings().AutoCheckUpdates, "新配置未默认开启");
                Check(new JavaScriptSerializer().Deserialize<AppSettings>("{\"Nickname\":\"旧配置\"}")
                    .AutoCheckUpdates, "旧配置缺键未默认开启");
                settings.ReceiveFolder = DirectoryFor(root, "received");
                settings.AutoCheckUpdates = false;
                store.SaveSettings(settings);
                settings = store.LoadSettings();
                settings.Nickname = "普通设置保存";
                store.SaveSettings(settings);
                Check(!store.LoadSettings().AutoCheckUpdates, "保存其他设置覆盖开关");
                using (var dialog = new SettingsDialog(settings, store.Root, 2425, initialPage:SettingsPage.About))
                {
                    dialog.Show();
                    var toggle = (ToggleSwitch)typeof(SettingsDialog).GetField("autoCheckUpdates",
                        BindingFlags.Instance | BindingFlags.NonPublic).GetValue(dialog);
                    Check(!toggle.Checked, "关于页未回显关闭");
                    toggle.Checked = true;
                    ((Button)dialog.AcceptButton).PerformClick();
                    Check(dialog.Value != null && dialog.Value.AutoCheckUpdates, "保存未带上开关");
                    store.SaveSettings(dialog.Value);
                    dialog.Close();
                }
                Check(store.LoadSettings().AutoCheckUpdates, "重新开启未持久化");
                Pass("缺键默认、关闭、保存其他设置、重新开启和重新读取");

                DateTime now = new DateTime(2026, 12, 7, 0, 0, 0, DateTimeKind.Utc);
                string sessionPath = DirectoryFor(root, "shared");
                int calls = 0;
                using (var release = new ManualResetEventSlim(false))
                {
                    var checks = new UpdateChecks(sessionPath, () =>
                    {
                        Interlocked.Increment(ref calls);
                        Check(release.Wait(5000), "夹具未释放");
                        return Release("9.0.0");
                    }, () => now);
                    int revBefore = checks.ManualRevision;
                    Task<UpdateChecker> automatic = checks.Check(false);
                    Task<UpdateChecker> manual = checks.Check(true);
                    Check(ReferenceEquals(automatic, manual), "手动与自动重复请求");
                    Check(checks.ManualRevision > revBefore, "手动接管未推进代数");
                    release.Set();
                    UpdateChecker taken = manual.GetAwaiter().GetResult();
                    Check(calls == 1, "手动接管重复发起网络请求");
                    Check(checks.Unseen(UpdatePrompt.CurrentVersion) != null, "未展示结果被提前记为已提醒");
                    checks.Notified(taken);
                    Check(checks.Unseen(UpdatePrompt.CurrentVersion) == null, "已展示版本未去重");
                    Check(!checks.Due, "成功后仍立即重复检查");
                    Check(checks.StatusSummary(UpdatePrompt.CurrentVersion).Contains("9.0.0"), "更新页未显示最近检查版本");
                }
                Check(!new UpdateChecks(sessionPath, () => Release("9.0.0"), () => now).Due, "重启丢失频率记录");
                Pass("并发手动接管、未展示不记已提醒、一次请求、重启保留24小时频率");

                string unseenPath = DirectoryFor(root, "unseen");
                var unseen = new UpdateChecks(unseenPath, () => Release("9.0.0"), () => now);
                unseen.Check(false).GetAwaiter().GetResult();
                unseen = new UpdateChecks(unseenPath, () => Release("9.0.0"), () => now);
                UpdateChecker fresh = unseen.Unseen(UpdatePrompt.CurrentVersion);
                Check(fresh != null, "后台完成的结果在重新打开时丢失");
                unseen.Notified(fresh);
                now = now.AddDays(1);
                Check(unseen.Due, "24小时后不再检查");
                unseen.Check(false).GetAwaiter().GetResult();
                Check(unseen.Unseen(UpdatePrompt.CurrentVersion) == null, "同版再次提醒");
                now = now.AddDays(-2);
                Check(unseen.Due, "时钟回拨永久阻止更新");
                Pass("后台结果保留、同版去重、24小时与时钟回拨");

                var failed = new UpdateChecks(DirectoryFor(root, "failure"), () => { throw new IOException("离线"); }, () => now);
                try { failed.Check(false).GetAwaiter().GetResult(); }
                catch (IOException) { }
                Check(!failed.Due, "失败未冷却");
                now = now.AddMinutes(15);
                Check(failed.Due, "15分钟后无法恢复检查");
                Pass("失败冷却后允许重试");
                }

                settings = store.LoadSettings();
                settings.CloseToTray = false;
                settings.AutoCheckUpdates = true;
                using (var network = new LanService(settings, 54250, true, "auto-update-test"))
                using (var main = new MainForm(network, store))
                using (var release = new ManualResetEventSlim(false))
                using (var entered = new ManualResetEventSlim(false))
                {
                    int requests = 0;
                    main.Updates = new UpdateChecks(DirectoryFor(root, "ui"), () =>
                    {
                        Interlocked.Increment(ref requests);
                        entered.Set();
                        Check(release.Wait(10000), "UI夹具未释放");
                        return Release("9.0.0");
                    });
                    main.Show();
                    main.Activate();
                    Console.WriteLine("窗口检查：Visible=" + main.Visible + ", Enabled=" + main.Enabled
                        + ", Active=" + (Form.ActiveForm == main) + ", Focus=" + main.ContainsFocus
                        + ", Timer=" + ((System.Windows.Forms.Timer)typeof(MainForm).GetField("updateTimer",
                            BindingFlags.Instance | BindingFlags.NonPublic).GetValue(main)).Enabled);
                    Pump(1000);
                    Check(requests == 0, "自动检查挤入首屏启动");
                    Pump(4600);
                    Check(entered.IsSet && requests == 1, "前台5秒后未触发检查：Active="
                        + (Form.ActiveForm == main) + ", Focus=" + main.ContainsFocus + ", requests=" + requests);
                    settings.AutoCheckUpdates = false;
                    typeof(MainForm).GetMethod("ScheduleUpdateCheck", BindingFlags.Instance | BindingFlags.NonPublic)
                        .Invoke(main, null);
                    release.Set();
                    Pump(300);
                    Check(Application.OpenForms.Count == 1, "关闭开关后仍弹迟到更新");
                    Check(main.Updates.Unseen(UpdatePrompt.CurrentVersion) != null, "夹具没有完成新版请求");
                    main.Hide();
                    settings.AutoCheckUpdates = true;
                    Pump(5200);
                    Check(requests == 1 && Application.OpenForms.Count == 1, "隐藏窗口仍重复检查或弹窗");
                    main.ExitApplication();
                }
                Pass("真实窗口延迟5秒、关闭开关拦截迟到结果、隐藏不轮询");
                Console.WriteLine(passed + " passed, 0 failed");
                return 0;
            }
            catch (Exception error)
            {
                Console.WriteLine(passed + " passed, 1 failed: " + error);
                return 1;
            }
        }
    }
}
