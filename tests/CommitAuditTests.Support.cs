using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static partial class CommitAuditTests
    {
        private static void Check(bool value, string reason) { if(!value) throw new Exception(reason); }
        private static object PrivateField(object target, string name) { return Field(target, name); }
        private static IEnumerable<Control> All(Control parent)
        {
            foreach (Control child in parent.Controls)
            {
                yield return child;
                foreach (Control item in All(child)) yield return item;
            }
        }
        private static Button Button(Control parent, string text)
        {
            return All(parent).OfType<Button>().Single(b => b.Text.TrimStart('✓', ' ') == text);
        }
        private static void Appearance(SettingsDialog dialog)
        {
            All(dialog).OfType<Button>().Single(b => b.AccessibleName == "设置标签：外观").PerformClick();
            Application.DoEvents();
        }
        private static AppSettings Settings(string name)
        {
            return new AppSettings { Nickname = name, Notifications = false, AutoReceiveFiles = false,
                ReceiveFolder = Path.Combine(root, "received") };
        }
        private static void CheckWithdrawnOffers(string folder, params long[] packets)
        {
            string json = File.ReadAllText(Path.Combine(folder, "transfer-offers.json"), Encoding.UTF8);
            var serializer = new System.Web.Script.Serialization.JavaScriptSerializer();
            var offers = serializer.Deserialize<LanService.StoredOffer[]>(json);
            foreach (long packet in packets)
            {
                var items = offers.Where(item => item.Key.StartsWith(packet + ":", StringComparison.Ordinal)).ToArray();
                Check(items.Length == 1 && items[0].TransferState == "已取消发送", "撤销标记缺失或仍有有效邀请");
            }
        }
        private static void Await(Task task, int timeoutMs = 5000)
        {
            Stopwatch clock=Stopwatch.StartNew();
            while (!task.IsCompleted && clock.ElapsedMilliseconds < timeoutMs)
            {
                Application.DoEvents();
                Thread.Sleep(5);
            }
            Check(task.IsCompleted, "异步操作没有结束");
            task.GetAwaiter().GetResult();
            Application.DoEvents();
        }
        private static int FreePort()
        {
            return LoopbackPorts.Chat();
        }
        private static void Pump(Func<bool> done, string reason, int timeoutMs = 8000)
        {
            Stopwatch clock = Stopwatch.StartNew();
            while (!done() && clock.ElapsedMilliseconds < timeoutMs)
            {
                Application.DoEvents();
                Thread.Sleep(15);
            }
            Check(done(), reason);
        }
        private static bool DeleteWithConfirm(MainForm main, Peer peer, ChatRecord[] records)
        {
            bool confirmed = false;
            using (System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 20 })
            {
                timer.Tick += delegate {
                    ConfirmDialog confirm = Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault();
                    if (confirm != null && !confirmed)
                    {
                        confirmed = true;
                        Button(confirm, "删除").PerformClick();
                    }
                    NoticeDialog notice = Application.OpenForms.OfType<NoticeDialog>().FirstOrDefault();
                    if (notice != null)
                    {
                        var lines = All(notice).OfType<TextBoxBase>().Select(box => box.Text);
                        Console.WriteLine("DETAIL 删除提示：" + notice.Text + " " + String.Join(" ", lines));
                        Button(notice, "确定").PerformClick();
                    }
                };
                timer.Start();
                bool result = main.DeleteMessages(peer, records);
                return result && confirmed;
            }
        }
        private static bool DeleteBlockedByNotice(MainForm main, Peer peer, ChatRecord[] records)
        {
            bool noticed = false;
            using (System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 20 })
            {
                timer.Tick += delegate {
                    NoticeDialog notice = Application.OpenForms.OfType<NoticeDialog>().FirstOrDefault();
                    if (notice != null)
                    {
                        noticed = true;
                        timer.Stop();
                        Button(notice, "确定").PerformClick();
                    }
                    ConfirmDialog confirm = Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault();
                    if (confirm != null)
                    {
                        timer.Stop();
                        Button(confirm, "取消").PerformClick();
                    }
                };
                timer.Start();
                bool deleted = main.DeleteMessages(peer, records);
                return !deleted && noticed;
            }
        }
        private static void Run(string name, Action test)
        {
            try
            {
                test();
                passed++;
                Console.WriteLine("PASS " + name);
            }
            catch (Exception error)
            {
                failed++;
                Console.WriteLine("FAIL " + name + ": " + error);
            }
        }
    }
}
