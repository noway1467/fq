using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    // 只保留最近一分钟的当前内容，不把剪贴板写入配置或历史。
    internal sealed class ClipboardSync : IDisposable
    {
        private readonly LanService network;
        private readonly LocalStore store;
        private readonly Action<string> status;
        private readonly System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 650 };
        private readonly HashSet<string> attempted = new HashSet<string>();
        private readonly HashSet<string> delivered = new HashSet<string>();
        private HashSet<string> online = new HashSet<string>();
        private uint sequence;
        private string pending;
        private string lastHash;
        private string offlineHash;
        private byte[] pendingImage;
        private bool lastReceived;
        private DateTime expires;
        private volatile int revision;
        private bool busy;
        private CancellationTokenSource sendingCancellation;
        private volatile bool disposed;

        [DllImport("user32.dll")]
        private static extern uint GetClipboardSequenceNumber();

        internal ClipboardSync(LanService network, LocalStore store, Action<string> status)
        {
            this.network = network;
            this.store = store;
            this.status = status;
            sequence = GetClipboardSequenceNumber();
            timer.Tick += delegate { Poll(); };
            timer.Start();
        }

        internal void SetEnabled(Peer peer, bool enabled)
        {
            if (enabled && !network.Security.IsTrusted(peer.DeviceId, peer.Fingerprint))
            {
                throw new IOException("请先与此设备完成配对，再开启同步。");
            }
            string key = peer.DeviceId + "|" + peer.Fingerprint;
            string[] previous = network.Settings.ClipboardSyncPeers;
            var selected = new HashSet<string>(previous ?? new string[0]);
            if (enabled) selected.Add(key);
            else selected.Remove(key);
            network.Settings.ClipboardSyncPeers = selected.ToArray();
            try
            {
                store.SaveSettings(network.Settings);
            }
            catch
            {
                network.Settings.ClipboardSyncPeers = previous;
                throw;
            }
            CancelSending();
            revision++;
            pending = null;
            pendingImage = null;
            attempted.Clear();
            delivered.Clear();
            lastHash = null;
            lastReceived = false;
            if (enabled) ReadCurrent();
            status(enabled
                ? "已开启与 " + peer.DisplayName + " 的剪贴板同步；对方也须开启同步"
                : "已关闭与 " + peer.DisplayName + " 的剪贴板同步");
        }

        internal void Received(string text)
        {
            // 远端写入不能再广播给原设备或第三台设备，避免环路。
            CancelSending();
            sequence = GetClipboardSequenceNumber();
            lastHash = "text:" + SecureIdentity.Hash(Encoding.UTF8.GetBytes(text));
            lastReceived = true;
            pending = null;
            pendingImage = null;
            revision++;
            attempted.Clear();
            delivered.Clear();
        }

        internal void ReceivedImage(byte[] png)
        {
            CancelSending();
            sequence = GetClipboardSequenceNumber();
            lastHash = "image:" + SecureIdentity.Hash(png);
            lastReceived = true;
            pending = null;
            pendingImage = null;
            revision++;
            attempted.Clear();
            delivered.Clear();
        }

        private void CancelSending()
        {
            if (sendingCancellation != null) sendingCancellation.Cancel();
        }

        private async void ReadCurrent()
        {
            int? asyncVersion = null;
            try
            {
                RemoteDesktop.EnsureDesktop();
                object encoded = Clipboard.ContainsData("PNG") ? Clipboard.GetData("PNG") : null;
                byte[] originalPng = encoded as byte[];
                if (originalPng == null)
                {
                    using (var pngStream = encoded as MemoryStream)
                    {
                        if (pngStream != null)
                        {
                            if (pngStream.Length > Protocol.MaxClipboardImageBytes)
                            {
                                throw new IOException("剪贴板图片超过 8 MiB，请用文件传输。");
                            }
                            originalPng = pngStream.ToArray();
                        }
                    }
                }
                if (originalPng != null)
                {
                    Protocol.ClipboardImage(originalPng);
                    sequence = GetClipboardSequenceNumber();
                    string imageHash = "image:" + SecureIdentity.Hash(originalPng);
                    if (imageHash == lastHash)
                    {
                        // 再次复制可补发本机未确认图片；远端写入不能因此回传。
                        if (lastReceived) return;
                        attempted.Clear();
                        pending = null;
                        pendingImage = originalPng;
                        expires = DateTime.UtcNow.AddMinutes(1);
                        return;
                    }
                    CancelSending();
                    lastHash = imageHash;
                    lastReceived = false;
                    pending = null;
                    pendingImage = originalPng;
                    revision++;
                    attempted.Clear();
                    delivered.Clear();
                    expires = DateTime.UtcNow.AddMinutes(1);
                    return;
                }
                if (Clipboard.ContainsImage())
                {
                    Bitmap image;
                    using (Image source = Clipboard.GetImage())
                    {
                        if (source == null) return;
                        Protocol.ClipboardImageDimensions(source.Width, source.Height);
                        image = new Bitmap(source);
                    }
                    uint captured = GetClipboardSequenceNumber();
                    sequence = captured;
                    CancelSending();
                    pending = null;
                    pendingImage = null;
                    int version = ++revision;
                    asyncVersion = version;
                    attempted.Clear();
                    byte[] png = await Task.Run(() =>
                    {
                        using (image) return ClipboardDelivery.ImagePng(image);
                    });
                    if (disposed || version != revision || captured != GetClipboardSequenceNumber()) return;
                    string imageHash = "image:" + SecureIdentity.Hash(png);
                    if (imageHash == lastHash && lastReceived) return;
                    if (imageHash != lastHash) delivered.Clear();
                    lastHash = imageHash;
                    lastReceived = false;
                    pendingImage = png;
                    expires = DateTime.UtcNow.AddMinutes(1);
                    return;
                }
                string text = Clipboard.ContainsText() ? Clipboard.GetText() : null;
                sequence = GetClipboardSequenceNumber();
                string hash = text == null ? null : "text:" + SecureIdentity.Hash(Encoding.UTF8.GetBytes(text));
                if (hash == lastHash)
                {
                    // 再次复制可补发本机未确认文本；远端写入不能因此回传，已确认设备保留在 delivered 中不重复推送。
                    if (lastReceived || String.IsNullOrEmpty(text)) return;
                    Protocol.ClipboardText(text);
                    attempted.Clear();
                    pendingImage = null;
                    pending = text;
                    expires = DateTime.UtcNow.AddMinutes(1);
                    return;
                }
                CancelSending();
                lastHash = hash;
                lastReceived = false;
                pending = null;
                pendingImage = null;
                revision++;
                attempted.Clear();
                delivered.Clear();
                if (String.IsNullOrEmpty(text)) return;
                Protocol.ClipboardText(text);
                pending = text;
                expires = DateTime.UtcNow.AddMinutes(1);
            }
            catch (ExternalException)
            {
                // 剪贴板短暂占用，下个轮询重试。
            }
            catch (ToolsHttp.HttpError)
            {
                if (!asyncVersion.HasValue || (!disposed && asyncVersion.Value == revision))
                {
                    CancelSending();
                    pending = null;
                    pendingImage = null;
                    revision++;
                }
            }
            catch (IOException error)
            {
                if (asyncVersion.HasValue && (disposed || asyncVersion.Value != revision)) return;
                CancelSending();
                pending = null;
                pendingImage = null;
                revision++;
                sequence = GetClipboardSequenceNumber();
                status("剪贴板未同步：" + error.Message);
            }
            catch (ArgumentException)
            {
                if (asyncVersion.HasValue && (disposed || asyncVersion.Value != revision)) return;
                CancelSending();
                pending = null;
                pendingImage = null;
                revision++;
                sequence = GetClipboardSequenceNumber();
                status("剪贴板图片不可读取，请重新复制");
            }
        }

        private async void Poll()
        {
            if (disposed) return;
            if ((network.Settings.ClipboardSyncPeers ?? new string[0]).Length == 0)
            {
                CancelSending();
                pending = null;
                pendingImage = null;
                sequence = GetClipboardSequenceNumber();
                return;
            }
            if (sequence != GetClipboardSequenceNumber()) ReadCurrent();
            if (DateTime.UtcNow >= expires)
            {
                pending = null;
                pendingImage = null;
            }
            if (pending == null && pendingImage == null) return;
            Peer[] peers = network.Peers
                .Where(peer => peer.Online &&
                    !peer.Hidden &&
                    network.ClipboardSyncEnabled(peer) &&
                    network.Security.IsTrusted(peer.DeviceId, peer.Fingerprint))
                .ToArray();
            var available = new HashSet<string>(peers.Select(peer => peer.DeviceId + "|" + peer.Fingerprint));
            foreach (string key in available.Except(online))
            {
                attempted.RemoveWhere(value => value.StartsWith(key + "|", StringComparison.Ordinal));
            }
            online = available;
            if (peers.Length == 0 && offlineHash != lastHash)
            {
                offlineHash = lastHash;
                status("剪贴板已暂存 1 分钟，对方上线后自动同步");
            }
            else if (peers.Length != 0) offlineHash = null;
            if (busy) return;
            string text = pending;
            byte[] image = pendingImage;
            string sentHash = lastHash;
            int version = revision;
            int epoch = network.TransportEpoch;
            busy = true;
            var cancellation = new CancellationTokenSource();
            sendingCancellation = cancellation;
            try
            {
                foreach (Peer peer in peers)
                {
                    string recipient = peer.DeviceId + "|" + peer.Fingerprint;
                    if (delivered.Contains(recipient)) continue;
                    string key = recipient + "|" + epoch;
                    if (!attempted.Add(key)) continue;
                    Func<bool> current = () => !disposed &&
                        revision == version &&
                        epoch == network.TransportEpoch &&
                        DateTime.UtcNow < expires &&
                        network.ClipboardSyncEnabled(peer);
                    if (!current()) break;
                    try
                    {
                        string result = await Task.Run(() => image == null
                            ? network.PushClipboard(peer, text, current, cancellation.Token)
                            : network.PushClipboardImage(peer, image, current, cancellation.Token));
                        // 成功接收不会因切网或同图再次复制失效；只重试未确认项，避免旧内容覆盖对端新复制的值。
                        if (!disposed && sentHash != null && lastHash == sentHash &&
                            (result == "OK" || result == "PENDING"))
                        {
                            delivered.Add(recipient);
                        }
                        if (current() && result != "OK")
                        {
                            status(peer.DisplayName + "：" + ClipboardDelivery.ResultText(result));
                        }
                    }
                    catch (OperationCanceledException) { }
                    catch (Exception error)
                    {
                        if (current()) status(peer.DisplayName + " 的剪贴板未同步：" + error.Message);
                    }
                    if (!current()) break;
                }
            }
            finally
            {
                sendingCancellation = null;
                cancellation.Dispose();
                busy = false;
            }
        }

        public void Dispose()
        {
            disposed = true;
            CancelSending();
            revision++;
            pending = null;
            pendingImage = null;
            timer.Dispose();
        }
    }
}
