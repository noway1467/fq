using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net.Sockets;
using System.Threading.Tasks;

namespace FeiqLight
{
    // 主窗口持有监听器，传输窗口仅编辑新分享或查看其中一条。
    internal sealed class GuestShares : IDisposable
    {
        private readonly MainForm main;
        private readonly LanService network;
        private readonly string folder;
        private readonly object gate = new object();
        private readonly List<GuestLink> opened = new List<GuestLink>();
        private int revision;
        private bool disposed;
        internal string Notice { get; private set; }
        internal event Action Changed;

        internal GuestShares(MainForm main, LanService network, string root)
        {
            this.main = main;
            this.network = network;
            folder = Path.Combine(root, "guest-links");
            network.NetworkReset += Suspend;
        }

        internal GuestLink[] Active()
        {
            lock (gate) return opened.Where(item => item.Server.Active).ToArray();
        }

        internal GuestLink Create(IEnumerable<SendBatch.Item> files, string address)
        {
            int expected;
            lock (gate) expected = revision;
            string identity;
            if (!GuestNetwork.Current(network).TryGetValue(address, out identity))
                throw new IOException("无法确认当前局域网，请刷新地址后重试");
            AppSettings settings = network.Settings;
            var link = new GuestLink
            {
                Address = address, Network = identity, Token = ToolsService.RandomToken(32),
                Destination = settings.ReceiveFolder, Upload = settings.GuestAllowUpload, Text = settings.GuestAllowText,
                Minutes = settings.GuestLifetimeMinutes, Unit = settings.GuestLifetimeUnit
            };
            Open(link, files, expected);
            return link;
        }

        private void Open(GuestLink link, IEnumerable<SendBatch.Item> files, int expected)
        {
            var server = new GuestTransfer(files, link.Destination, link.Upload, network.LoopbackOnly,
                link.Minutes, link.Text, link);
            try
            {
                server.Received = (path, name) => main.Ui(() =>
                {
                    main.GuestReceived(path, name);
                    Notify();
                });
                lock (gate)
                {
                    if (disposed || revision != expected) throw new IOException("网络已切换，请稍后重试");
                    if (link.StoragePath == null) link.Save(folder);
                    link.Server = server;
                    opened.Insert(0, link);
                    server.Expired = () => main.Ui(() => ForgetExpired(link));
                    server.Publish();
                }
            }
            catch
            {
                server.Dispose();
                throw;
            }
        }

        private void ForgetExpired(GuestLink link)
        {
            lock (gate)
            {
                if (!opened.Remove(link)) return;
                try { File.Delete(link.StoragePath); }
                catch (Exception error) { Notice = "到期记录清理失败：" + error.Message; }
            }
            Notify();
        }

        internal void End(GuestTransfer server, GuestTransfer.StopReason reason)
        {
            lock (gate)
            {
                var link = opened.Find(item => item.Server == server);
                if (link == null) return;
                // 撤销持久授权后再从列表移除，写盘失败时仍可重试。
                File.Delete(link.StoragePath);
                opened.Remove(link);
                server.RequestEnd(reason);
            }
            Task.Run(() =>
            {
                server.End(reason);
                main.Ui(() =>
                {
                    if (server.CleanupError != null) Notice = server.CleanupError;
                    Notify();
                });
            });
        }

        private void Notify()
        {
            Action changed = Changed;
            if (changed != null) changed();
        }

        internal void Restore()
        {
            if (!Directory.Exists(folder) || !network.NetworkAvailable) return;
            int expected;
            lock (gate) expected = ++revision;
            Task.Run(() =>
            {
                string notice = null;
                try
                {
                    var addresses = GuestNetwork.Current(network);
                    foreach (string path in Directory.GetFiles(folder, "*.link"))
                    {
                        try
                        {
                            lock (gate)
                            {
                                if (disposed || expected != revision) return;
                                if (opened.Any(item => item.StoragePath == path)) continue;
                            }
                            GuestLink link = GuestLink.Read(path);
                            if (link.UntilTicks != 0 && link.UntilTicks <= DateTime.UtcNow.Ticks)
                            {
                                File.Delete(path);
                                continue;
                            }
                            string identity;
                            if (!addresses.TryGetValue(link.Address, out identity) || identity != link.Network)
                            {
                                notice = "有分享已暂停，等待原局域网和地址恢复";
                                continue;
                            }
                            var files = link.Files.Select(file => new SendBatch.Item
                            {
                                Path = file.Path, Relative = file.Relative
                            });
                            Open(link, files, expected);
                        }
                        catch (SocketException) { notice = "分享端口不可用，请释放原端口后重试"; }
                        catch (Exception error) { notice = "有分享未恢复：" + error.Message; }
                    }
                }
                catch (Exception error) { notice = "无法恢复临时分享：" + error.Message; }
                main.Ui(() =>
                {
                    lock (gate) if (disposed || expected != revision) return;
                    Notice = notice;
                    Notify();
                });
            });
        }

        private void Suspend()
        {
            GuestLink[] previous;
            int expected;
            lock (gate)
            {
                expected = ++revision;
                previous = opened.ToArray();
                opened.Clear();
                foreach (var link in previous) link.Server.RequestEnd(GuestTransfer.StopReason.Network);
            }
            main.Ui(Notify);
            Task.Run(() =>
            {
                foreach (var link in previous) link.Server.End(GuestTransfer.StopReason.Network);
                main.Ui(() =>
                {
                    lock (gate) if (disposed || expected != revision) return;
                    Notify();
                    Restore();
                });
            });
        }

        public void Dispose()
        {
            network.NetworkReset -= Suspend;
            GuestLink[] previous;
            lock (gate)
            {
                disposed = true;
                previous = opened.ToArray();
                opened.Clear();
            }
            foreach (var link in previous) link.Server.Dispose();
        }
    }
}
