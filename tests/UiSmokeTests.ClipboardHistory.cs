using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static partial class UiSmokeTests
    {
        private static void CheckClipboardRetry(string directory)
        {
            IDataObject original = CaptureClipboard();
            string folder = Path.Combine(directory, "clipboard-text-retry");
            var store = new LocalStore(folder);
            try
            {
                using (var a = new LanService(new AppSettings { Notifications = false }, Port(), true, "text-retry-a"))
                using (var b = new LanService(new AppSettings { Notifications = false }, Port(), true, "text-retry-b"))
                using (var owner = new Form())
                {
                    owner.Show();
                    a.ConfigureSecurity(Path.Combine(folder, "a"), (name, code) => true);
                    b.ConfigureSecurity(Path.Combine(folder, "b"), (name, code) => true);
                    a.Start();
                    b.Start();
                    a.Probe(new IPEndPoint(IPAddress.Loopback, b.Port));
                    Pump(() => a.Peers.Count == 1 && b.Peers.Count == 1, "文本重传节点未发现");
                    Peer peer = a.Peers.Single();
                    a.VerifyPeer(peer);
                    Peer reverse = b.Peers.Single();
                    b.VerifyPeer(reverse);
                    b.Settings.ClipboardSyncPeers = new[] { reverse.DeviceId + "|" + reverse.Fingerprint };
                    Clipboard.Clear();
                    int attempts = 0, delivered = 0;
                    using (var sync = new ClipboardSync(a, store, message => { }))
                    {
                        b.ReceiveClipboard = (sender, text, authorized) =>
                        {
                            if (!authorized()) return "REJECTED";
                            if (Interlocked.Increment(ref attempts) == 1) return "BUSY";
                            Interlocked.Increment(ref delivered);
                            return "OK";
                        };
                        const BindingFlags flags = BindingFlags.Instance | BindingFlags.NonPublic;
                        var poll = typeof(ClipboardSync).GetMethod("Poll", flags);
                        var busy = typeof(ClipboardSync).GetField("busy", flags);
                        Action sample = () => poll.Invoke(sync, null);
                        Action wait = () => Pump(() => !(bool)busy.GetValue(sync), "等待剪贴板投递结束超时");
                        sync.SetEnabled(peer, true);
                        const string value = "繁忙补发文本 中文😀";
                        Clipboard.SetText(value);
                        sample();
                        wait();
                        Check(attempts == 1 && delivered == 0, "繁忙响应被误记为已确认");
                        Clipboard.SetText(value);
                        sample();
                        wait();
                        Check(delivered == 1, "再次复制相同文本未补发未确认对端");
                        Clipboard.Clear();
                        sample();
                        Clipboard.SetText(value);
                        sample();
                        wait();
                        Check(attempts == 2 && delivered == 1, "短暂读空后重复投递已确认文本");
                        Clipboard.SetText("远端文本不回传");
                        sync.Received("远端文本不回传");
                        Clipboard.Clear();
                        sample();
                        Clipboard.SetText("远端文本不回传");
                        sample();
                        wait();
                        Check(attempts == 2, "远端写入的相同文本被回传");
                        peer.Online = false;
                        Clipboard.SetText("超时补发文本");
                        sample();
                        typeof(ClipboardSync).GetField("expires", flags).SetValue(sync, DateTime.UtcNow.AddMinutes(-1));
                        sample();
                        peer.Online = true;
                        sample();
                        wait();
                        Check(delivered == 1, "已超时文本不应在未重复制时自动发送");
                        Clipboard.SetText("超时补发文本");
                        sample();
                        wait();
                        Check(delivered == 2, "超时后再次复制相同文本未重新同步");
                        reverse.Hidden = true;
                        b.Settings.AllowLanClipboardPush = true;
                        Check(a.PushClipboard(peer, "隐藏联系人推送") == "DISABLED", "旧全局授权绕过了隐藏联系人保护");
                        byte[] image = Convert.FromBase64String(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aWQAAAABJRU5ErkJggg==");
                        Check(a.PushClipboardImage(peer, image) == "DISABLED", "隐藏联系人仍可写入图片");
                        reverse.Hidden = false;
                        b.ReceiveClipboard = (sender, text, authorized) =>
                        {
                            reverse.Hidden = true;
                            return authorized() ? "OK" : "REJECTED";
                        };
                        Check(a.PushClipboard(peer, "接收中删除联系人") == "REJECTED", "迟到回调未重新核对联系人");
                    }
                }
            }
            finally
            {
                if (original != null) Clipboard.SetDataObject(original, true, 10, 100);
                else Clipboard.Clear();
            }
        }

        private static void CheckHistoryMenu(MainForm main, ChatForm chat, Peer peer, List<ToolStripDropDown> ownedMenus)
        {
            main.OpenChat(peer);
            ToolStripDropDown first = null;
            for (int i = 0; i < 3; i++)
            {
                Find<Button>(chat, "会话菜单").PerformClick();
                ToolStripDropDown current = OpenMenu();
                if (first == null)
                {
                    first = current;
                    ownedMenus.Add(first);
                }
                else Check(first == current, "会话菜单未复用");
                Check(!current.Items.Cast<ToolStripItem>().Any(item => item.Text == "聊天记录"), "重复入口");
                current.Close();
                Find<Button>(chat, "聊天记录").PerformClick();
                var dialog = Application.OpenForms.OfType<HistoryDialog>().Single();
                Check(!first.IsDisposed && !dialog.Modal && dialog.ShowInTaskbar, "历史窗口或菜单状态异常");
                dialog.Close();
            }
            Find<Button>(chat, "会话菜单").PerformClick();
            ClickMenu(OpenMenu(), "关闭会话");
            Check(!chat.Visible && !first.IsDisposed, "收起会话错误释放了菜单");
            main.OpenChat(peer);
            Find<Button>(chat, "会话菜单").PerformClick();
            Check(first == OpenMenu(), "恢复会话没有复用菜单");
            first.Close();
        }
    }
}
