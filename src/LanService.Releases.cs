using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Threading;
using System.Threading.Tasks;

namespace FeiqLight
{
    public sealed partial class LanService
    {
        private sealed class PendingRelease
        {
            internal string Key, DeviceId, Fingerprint, Body;
            internal Peer PeerHint;
            internal TimeSpan CreatedAt, LastAttempt;
            internal int Attempts, Sending, Transmitting;
            internal bool Done;
            internal Action Confirmed;
            internal bool IsPause { get { return Body.StartsWith("pause:", StringComparison.Ordinal); } }
        }
        private readonly Dictionary<string,PendingRelease> pendingReleases=new Dictionary<string,PendingRelease>();
        private static readonly int[] releaseRetrySeconds={2,4,8,15};

        private static string PausePrefix(long packet)
        {
            return "pause:" + packet.ToString(CultureInfo.InvariantCulture) + ":";
        }

        internal void NotifyReceivePaused(Peer peer, long packet, int fileId)
        {
            if (packet <= 0 || fileId < 0) return;
            QueueRelease(peer, PausePrefix(packet) + fileId.ToString(CultureInfo.InvariantCulture));
        }

        internal void CancelPendingPause(Peer peer, long packet, int? fileId)
        {
            string prefix = PausePrefix(packet);
            string body = fileId.HasValue ? prefix + fileId.Value.ToString(CultureInfo.InvariantCulture) : null;
            RemoveReleases(item => item.DeviceId == peer.DeviceId && item.Fingerprint == peer.Fingerprint
                && (body == null ? item.Body.StartsWith(prefix, StringComparison.Ordinal) : item.Body == body));
        }

        private bool ReleaseExpired(PendingRelease item)
        {
            return clock.Elapsed - item.CreatedAt >= TimeSpan.FromMinutes(item.IsPause ? 1 : 10);
        }

        private bool ReserveReleaseSlot(string body)
        {
            bool pause = body.StartsWith("pause:", StringComparison.Ordinal);
            if (pendingReleases.Count < 1024 && (!pause || pendingReleases.Values.Count(item => item.IsPause) < 64))
                return true;
            var oldest = pendingReleases.Values.Where(item => item.IsPause).OrderBy(item => item.CreatedAt).FirstOrDefault();
            if (oldest == null)
            {
                if (pause) return false;
                oldest = pendingReleases.Values.Where(item => item.Body.StartsWith("stored:", StringComparison.Ordinal))
                    .OrderBy(item => item.CreatedAt).FirstOrDefault();
                if (oldest == null && body.StartsWith("stored:", StringComparison.Ordinal)) return false;
                if (oldest == null) oldest = pendingReleases.Values.OrderBy(item => item.CreatedAt).First();
            }
            RemoveReleases(item => item == oldest);
            return true;
        }

        private void RemoveReleases(Func<PendingRelease,bool> remove)
        {
            lock(gate)foreach(PendingRelease item in pendingReleases.Values.Where(remove).ToArray()) {
                item.Done=true;pendingReleases.Remove(item.Key);
            }
        }
        private Peer ReleaseTarget(PendingRelease item,bool allowHint)
        {
            Peer target=peers.Values.FirstOrDefault(peer=>peer.Online&&peer.DeviceId==item.DeviceId&&peer.Fingerprint==item.Fingerprint);
            if(target==null&&allowHint)target=item.PeerHint;
            if(target==null||LoopbackOnly&&!IPAddress.IsLoopback(target.Endpoint.Address)||!LoopbackOnly&&LanNetwork.Route(links,target.Endpoint.Address)==null)return null;
            return new Peer {Endpoint=new IPEndPoint(target.Endpoint.Address,target.Endpoint.Port),DeviceId=item.DeviceId,Fingerprint=item.Fingerprint,
                Login=target.Login,Nickname=target.DisplayName};
        }
        private void QueueRelease(Peer peer, string body, Action confirmed = null, string noticeKey = null)
        {
            PendingRelease item;
            Peer target;
            int epoch;
            lock(gate) {
                if(disposed||Security==null||!Security.IsTrusted(peer.DeviceId,peer.Fingerprint))return;
                RemoveReleases(ReleaseExpired);
                string key = peer.DeviceId + ":" + peer.Fingerprint + ":" + body
                    + (noticeKey == null ? "" : ":" + noticeKey);
                if (pendingReleases.ContainsKey(key) || !ReserveReleaseSlot(body)) return;
                item=new PendingRelease {Key=key,DeviceId=peer.DeviceId,Fingerprint=peer.Fingerprint,Body=body,CreatedAt=clock.Elapsed,
                    PeerHint=peer.Endpoint==null?null:new Peer {Endpoint=new IPEndPoint(peer.Endpoint.Address,peer.Endpoint.Port),DeviceId=peer.DeviceId,Fingerprint=peer.Fingerprint,
                        Login=peer.Login,Nickname=peer.DisplayName}};
                item.Confirmed = confirmed;
                pendingReleases.Add(key, item);
                target = ReleaseTarget(item, true);
                epoch = transportEpoch;
            }
            if (target != null) AttemptRelease(item, target, epoch);
            else if(Char.IsDigit(body[0])||body.StartsWith("reject:",StringComparison.Ordinal))Report("已本地拒收，待网络恢复后自动同步给对方。");
            Task.Delay(300).ContinueWith(_ => {
                lock (gate)
                {
                    if (!item.Done) ScheduleSync(ReleaseTarget(item, false));
                }
            }, TaskScheduler.Default);
        }
        private void RetryReleases()
        {
            lock(gate) {
                RemoveReleases(item => ReleaseExpired(item) || !Security.IsTrusted(item.DeviceId, item.Fingerprint));
                foreach(PendingRelease item in pendingReleases.Values.ToArray()) {
                    if(item.Done||item.Sending!=0||item.Attempts >= (item.IsPause ? 2 : 5) || item.Attempts>0&&
                        clock.Elapsed-item.LastAttempt<TimeSpan.FromSeconds(releaseRetrySeconds[item.Attempts-1]))continue;
                    Peer target=ReleaseTarget(item,false);
                    if (target != null) AttemptRelease(item, target, transportEpoch);
                }
            }
        }
        private void AttemptRelease(PendingRelease item, Peer peer, int epoch)
        {
            lock(gate) {
                if (disposed || epoch != transportEpoch || item.Done || Interlocked.CompareExchange(ref item.Sending, 1, 0) != 0) return;
                item.Attempts++;item.LastAttempt=clock.Elapsed;
            }
            Task.Run(()=>{
                try { DeliverRelease(peer, item.Body, item, epoch); }
                catch(Exception error) {
                    if(!(error is IOException||error is SocketException||error is ObjectDisposedException||error is System.Security.Authentication.AuthenticationException||error is AggregateException))throw;
                    if(item.Attempts==1&&(Char.IsDigit(item.Body[0])||item.Body.StartsWith("reject:",StringComparison.Ordinal)))Report("已本地拒收，待网络恢复后自动同步给对方。");
                }
                finally {Interlocked.Exchange(ref item.Sending,0);}
            });
        }
        private void DeliverRelease(Peer peer, string body, PendingRelease item, int epoch)
        {
            RequireSecurePeer(peer.DeviceId,peer.Fingerprint);
            lock (gate)
            {
                if (disposed || epoch != transportEpoch || !Security.IsTrusted(peer.DeviceId, peer.Fingerprint)
                    || item != null && item.Done) return;
            }
            TcpClient connection=null;Timer deadline=null;
            bool claimed=false;
            try {
                // 拨号与握手不占通知投递权，反方向的 S 可立即带走通知；整个直连尝试限 3 秒。
                using(TcpClient client=connection=SecureConnect(peer.Endpoint,c=>{
                    RegisterConnectionFingerprint(c,peer.Fingerprint);
                    deadline=new Timer(_=>c.Close(),null,3000,Timeout.Infinite);
                }))
                using(SslStream stream=Security.Client(client,peer.Fingerprint)) {
                    Packet remote=AuthenticateSecureClient(stream,peer.DeviceId,peer.Fingerprint,peer.DisplayName);
                    lock(gate) {
                        if (disposed || epoch != transportEpoch || !Security.IsTrusted(peer.DeviceId, peer.Fingerprint)
                            || item != null && (item.Done || ReleaseExpired(item)
                                || Interlocked.CompareExchange(ref item.Transmitting, 1, 0) != 0)) return;
                        claimed=item!=null;
                    }
                    SecureIdentity.WriteText(stream,"M\n"+Port);SecureIdentity.WriteFrame(stream,Encode(Protocol.ReleaseFiles,body,null));
                    if(SecureIdentity.ReadText(stream,16)!="OK")throw new IOException("文件通知未送达。");
                    if (item != null) CompleteRelease(item);
                    UpsertInEpoch(remote, peer.Endpoint, true, epoch);
                }
            } finally {
                if(deadline!=null)deadline.Dispose();
                if(claimed)Interlocked.Exchange(ref item.Transmitting,0);
                if(connection!=null)ReleaseConnection(connection);
            }
        }
        private void SyncReleases(SslStream stream,string deviceId,string fingerprint)
        {
            PendingRelease[] due;
            lock(gate) {
                RemoveReleases(ReleaseExpired);
                due=pendingReleases.Values.Where(item=>item.DeviceId==deviceId&&item.Fingerprint==fingerprint).OrderBy(item=>item.CreatedAt).ToArray();
            }
            foreach(PendingRelease item in due) {
                lock (gate)
                    if (item.Done || ReleaseExpired(item) || !Security.IsTrusted(deviceId, fingerprint)
                        || Interlocked.CompareExchange(ref item.Transmitting, 1, 0) != 0) continue;
                try {
                    SecureIdentity.WriteText(stream,"M");SecureIdentity.WriteFrame(stream,Encode(Protocol.ReleaseFiles,item.Body,null));
                    if(SecureIdentity.ReadText(stream,16)!="OK")throw new IOException("文件通知同步未确认。");
                    CompleteRelease(item);
                } finally {Interlocked.Exchange(ref item.Transmitting,0);}
            }
        }

        private void CompleteRelease(PendingRelease item)
        {
            lock (gate) if (item.Done) return;
            // 磁盘清理在网络锁外完成，失败时保留原通知供下一次确认重试。
            if (item.Confirmed != null) item.Confirmed();
            RemoveReleases(value => value == item);
        }
    }
}
