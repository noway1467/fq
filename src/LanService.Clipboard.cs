using System;
using System.IO;
using System.Linq;
using System.Net.Security;
using System.Net.Sockets;
using System.Text;
using System.Threading;

namespace FeiqLight
{
    public sealed partial class LanService
    {
        public Func<Peer, string, Func<bool>, string> ReceiveClipboard;
        public Func<Peer, byte[], Func<bool>, string> ReceiveClipboardImage;

        internal bool ClipboardSyncEnabled(Peer peer)
        {
            return peer != null && !ClipboardPeerHidden(peer) &&
                SecureIdentity.ValidFingerprint(peer.Fingerprint) &&
                Array.IndexOf(
                    Settings.ClipboardSyncPeers ?? new string[0],
                    peer.DeviceId + "|" + peer.Fingerprint) >= 0;
        }

        private bool ClipboardPeerHidden(Peer peer)
        {
            lock (gate) return peer.Hidden || peers.Values.Any(known => known.Hidden
                && known.DeviceId == peer.DeviceId && known.Fingerprint == peer.Fingerprint);
        }

        public string PushClipboard(
            Peer peer,
            string text,
            Func<bool> current = null,
            CancellationToken cancellation = default(CancellationToken))
        {
            Protocol.ClipboardText(text);
            RequireSecurePeer(peer.DeviceId, peer.Fingerprint);
            if (!Security.IsTrusted(peer.DeviceId, peer.Fingerprint))
            {
                throw new IOException("请先与此设备完成配对。");
            }
            using (TcpClient client = SecurePeerConnect(peer, cancellation))
            using (cancellation.Register(() => client.Close()))
            try
            {
                using (SslStream stream = Security.Client(client, peer.Fingerprint))
                {
                    AuthenticateSecureClient(stream, peer.DeviceId, peer.Fingerprint, peer.DisplayName, true, true);
                    if (current != null && !current()) throw new OperationCanceledException();
                    SecureIdentity.WriteText(stream, "C\n" + Port);
                    SecureIdentity.WriteFrame(stream, new UTF8Encoding(false, true).GetBytes(text));
                    stream.ReadTimeout = 6000;
                    try { return SecureIdentity.ReadText(stream, 32); }
                    catch (EndOfStreamException) {
                        throw new IOException("对方版本不支持剪贴板同步，请更新对方飞Q");
                    }
                }
            }
            finally
            {
                ReleaseConnection(client);
            }
        }

        private string AcceptClipboard(Packet identity, RequestInput input)
        {
            byte[] bytes = SecureIdentity.ReadFrame(input, 16384);
            var peer = new Peer
            {
                DeviceId = identity.DeviceId,
                Fingerprint = identity.Fingerprint,
                Nickname = identity.Body
            };
            if (ClipboardPeerHidden(peer) || !Settings.AllowLanClipboardPush && !ClipboardSyncEnabled(peer)) return "DISABLED";
            string text;
            try
            {
                text = new UTF8Encoding(false, true).GetString(bytes);
                Protocol.ClipboardText(text);
            }
            catch (DecoderFallbackException) { return ClipboardResult(identity, "INVALID"); }
            catch (IOException) { return ClipboardResult(identity, "INVALID"); }
            int epoch = TransportEpoch;
            Func<bool> authorized = () => !disposed &&
                epoch == TransportEpoch &&
                !ClipboardPeerHidden(peer) &&
                (Settings.AllowLanClipboardPush || ClipboardSyncEnabled(peer)) &&
                Security.IsTrusted(identity.DeviceId, identity.Fingerprint);
            Func<Peer, string, Func<bool>, string> receive = ReceiveClipboard;
            if (!authorized()) return "REJECTED";
            return ClipboardResult(identity, receive == null ? "UNAVAILABLE" : receive(peer, text, authorized));
        }

        public string PushClipboardImage(
            Peer peer,
            byte[] png,
            Func<bool> current = null,
            CancellationToken cancellation = default(CancellationToken))
        {
            Protocol.ClipboardImage(png);
            RequireSecurePeer(peer.DeviceId, peer.Fingerprint);
            if (!Security.IsTrusted(peer.DeviceId, peer.Fingerprint))
            {
                throw new IOException("请先与此设备完成配对。");
            }
            using (TcpClient client = SecurePeerConnect(peer, cancellation))
            using (cancellation.Register(() => client.Close()))
            try
            {
                using (SslStream stream = Security.Client(client, peer.Fingerprint))
                {
                    Packet remote = AuthenticateSecureClient(
                        stream, peer.DeviceId, peer.Fingerprint, peer.DisplayName, true, true);
                    if (!remote.ClipboardImages)
                    {
                        throw new IOException("对方版本不支持图片剪贴板同步，请更新对方飞Q");
                    }
                    if (!MoveConnection(client, ConnectionClass.Data)) throw new ConnectionCapacityException();
                    if (current != null && !current()) throw new OperationCanceledException();
                    stream.ReadTimeout = 15000;
                    stream.WriteTimeout = 15000;
                    SecureIdentity.WriteText(stream, "I\n" + Port);
                    string result = SecureIdentity.ReadText(stream, 32);
                    if (result != "READY") return result;
                    if (current != null && !current()) throw new OperationCanceledException();
                    SecureIdentity.WriteFrame(stream, png, Protocol.MaxClipboardImageBytes);
                    // 大图写完再确认内容仍然有效；撤回的半成品不能交给接收端执行。
                    if (current != null && !current()) throw new OperationCanceledException();
                    cancellation.ThrowIfCancellationRequested();
                    SecureIdentity.WriteText(stream, "APPLY");
                    return SecureIdentity.ReadText(stream, 32);
                }
            }
            catch (EndOfStreamException)
            {
                throw new IOException("对方版本不支持剪贴板同步，请更新对方飞Q");
            }
            finally
            {
                ReleaseConnection(client);
            }
        }

        private string AcceptClipboardImage(Packet identity, RequestInput input, Stream stream)
        {
            var peer = new Peer
            {
                DeviceId = identity.DeviceId,
                Fingerprint = identity.Fingerprint,
                Nickname = identity.Body
            };
            if (ClipboardPeerHidden(peer) || !Settings.AllowLanClipboardPush && !ClipboardSyncEnabled(peer)) return "DISABLED";
            int epoch = TransportEpoch;
            Func<bool> authorized = () => !disposed &&
                epoch == TransportEpoch &&
                !ClipboardPeerHidden(peer) &&
                (Settings.AllowLanClipboardPush || ClipboardSyncEnabled(peer)) &&
                Security.IsTrusted(identity.DeviceId, identity.Fingerprint);
            Func<Peer, byte[], Func<bool>, string> receive = ReceiveClipboardImage;
            if (!authorized()) return "REJECTED";
            if (receive == null) return ClipboardResult(identity, "UNAVAILABLE");
            SecureIdentity.WriteText(stream, "READY");
            input.Begin(15000);
            byte[] png = SecureIdentity.ReadFrame(input, Protocol.MaxClipboardImageBytes);
            try { Protocol.ClipboardImage(png); }
            catch (IOException) { return ClipboardResult(identity, "INVALID"); }
            input.Begin(5000);
            if (SecureIdentity.ReadText(input, 32) != "APPLY") return "REJECTED";
            return ClipboardResult(identity, authorized() ? receive(peer, png, authorized) : "REJECTED");
        }

        private static string ClipboardResult(Packet identity, string result)
        {
            bool detailed = result == "LOCKED" || result == "NOTIFY_DISABLED"
                || result == "INVALID" || result == "UNAVAILABLE";
            return detailed && !identity.ClipboardReasons ? "REJECTED" : result;
        }
    }
}
