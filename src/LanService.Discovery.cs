using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Net.Security;
using System.Security.Cryptography;
using System.Threading;
using System.Threading.Tasks;

namespace FeiqLight
{
    public sealed partial class LanService
    {
        public static List<IPAddress> LocalIPv4()
        {
            return LanNetwork.Scan().Select(l=>l.Address).Distinct().ToList();
        }
        private static HashSet<IPAddress> CurrentAddresses() { HashSet<IPAddress> result = new HashSet<IPAddress>(LocalIPv4()); result.Add(IPAddress.Loopback); return result; }

        private byte[] WithPort(byte[] bytes)
        {
            byte[] suffix = System.Text.Encoding.ASCII.GetBytes("FQPORT=" + Port + "\0");
            byte[] wire = new byte[bytes.Length + suffix.Length];
            Buffer.BlockCopy(bytes, 0, wire, 0, bytes.Length);
            Buffer.BlockCopy(suffix, 0, wire, bytes.Length, suffix.Length);
            return wire;
        }
        private sealed class ProbeCooldown { internal int Failures;internal TimeSpan Next; }
        private readonly Dictionary<IPEndPoint,ProbeCooldown> probeCooldowns=new Dictionary<IPEndPoint,ProbeCooldown>();
        private readonly SemaphoreSlim coldProbeSlots=new SemaphoreSlim(2,2);
        private readonly object refreshGate = new object();
        private int maintenanceRunning;

        private byte[] DiscoveryPacket()
        {
            return Encode(Protocol.Entry | Protocol.CapUtf8 | Protocol.FileAttach,
                Protocol.Field(Settings.Nickname), Protocol.Field(Settings.Group));
        }

        private bool CanProbe(List<LanNetwork.Link> routes, IPEndPoint endpoint)
        {
            return LoopbackOnly ? IPAddress.IsLoopback(endpoint.Address) : LanNetwork.Route(routes, endpoint.Address) != null;
        }

        public void Probe(IPEndPoint endpoint)
        {
            if (endpoint.Address.AddressFamily != AddressFamily.InterNetwork) throw new ArgumentException("目前仅支持 IPv4。");
            int epoch = TransportEpoch;
            bool allowed = CanProbe(links, endpoint);
            try { Send(DiscoveryPacket(), endpoint); }
            finally
            {
                if (allowed) QueueTcpProbe(endpoint, true, epoch);
            }
        }

        private void QueueTcpProbe(IPEndPoint endpoint, bool urgent, int epoch)
        {
            if (tcp == null || HeartbeatRetry < TimeSpan.FromSeconds(1)) return;
            lock (gate)
            {
                if (disposed || epoch != transportEpoch) return;
                if (urgent) probeCooldowns.Remove(endpoint);
                ProbeCooldown cooldown;
                if (pendingTcpTargets.Count >= 256) return;
                if (probeCooldowns.TryGetValue(endpoint, out cooldown) && clock.Elapsed < cooldown.Next) return;
                pendingTcpTargets.Add(endpoint);
            }
            ScheduleTcpFallback();
        }

        private void RefreshAutomatic(RefreshSource source)
        {
            RefreshTiming timing = BeginRefreshTiming == null ? null : BeginRefreshTiming(source);
            try
            {
                if (source == RefreshSource.NetworkChange) RevalidateWithTiming(timing);
                else Refresh(source != RefreshSource.Timer, timing);
            }
            catch (Exception error)
            {
                if (timing != null) timing.Error(error);
                throw;
            }
            finally
            {
                if (timing != null) timing.Finish();
            }
        }

        public void Refresh() { Refresh(true, null); }
        private void Refresh(bool urgent, RefreshTiming timing)
        {
            lock (refreshGate)
            {
                if (!disposed) RefreshLinksAndPeers(urgent, timing);
            }
        }

        private void RefreshLinksAndPeers(bool urgent, RefreshTiming timing)
        {
            // 切换网络后本机地址会变，先更新自身过滤再广播，避免把自己的新地址当成联系人。
            lastRefresh = DateTime.UtcNow;
            if (!LoopbackOnly)
            {
                if (timing != null) timing.Step(RefreshPhase.Scan);
                List<LanNetwork.Link> next = NetworkLinks();
                string key = LanNetwork.Key(next);
                bool reset = networkKey != null && networkKey != key;
                if (timing != null)
                {
                    timing.Links = next.Count;
                    timing.Step(RefreshPhase.PublishWait);
                }
                lock (sendGate)
                {
                    if (disposed) return;
                    if (timing != null) timing.Step(RefreshPhase.ApplyLinks);
                    links = next;
                    networkKey = key;
                }
                localAddresses = new HashSet<IPAddress>(next.Select(l => l.Address));
                localAddresses.Add(IPAddress.Loopback);
                if (reset)
                {
                    if (timing != null) timing.Step(RefreshPhase.Reset);
                    ResetNetwork();
                }
                if (timing != null) timing.Step(RefreshPhase.Broadcast);
                foreach (IPAddress address in next.Select(l=>l.Broadcast).Distinct())
                {
                    if (timing != null) timing.Broadcasts++;
                    try { Send(DiscoveryPacket(), new IPEndPoint(address, Port), timing, true); }
                    catch (SocketException e)
                    {
                        if (timing != null) timing.Error(e);
                        Report("广播失败：" + e.Message);
                    }
                    if (timing != null) timing.Step(RefreshPhase.Broadcast);
                }
            }
            // 单播补充广播；只有收到真实报文才置为在线，不把历史地址伪装成在线联系人。
            int epoch;
            List<LanNetwork.Link> routes;
            if (timing != null) timing.Step(RefreshPhase.SendWait);
            lock (sendGate)
            {
                if (disposed) return;
                routes = links;
                epoch = TransportEpoch;
            }
            if (timing != null) timing.Step(RefreshPhase.Targets);
            List<Peer> known = Peers;
            var online = new HashSet<IPEndPoint>(known.Where(p => p.Online).Select(p => p.Endpoint));
            if (timing != null)
            {
                timing.Peers = known.Count;
                timing.Online = known.Count(peer => peer.Online);
            }
            IEnumerable<IPEndPoint> targets = known.Select(p => p.Endpoint)
                .Concat(AppSettings.NormalizeKnownPeers(Settings.KnownPeers).Select(AppSettings.ParseKnownPeer)).Distinct();
            if (timing != null) timing.Step(RefreshPhase.UnicastUdp);
            foreach (IPEndPoint target in targets)
            {
                if (!CanProbe(routes, target)) continue;
                if (timing != null) timing.Unicasts++;
                QueueUnicast(target, epoch, online.Contains(target), urgent, null);
            }
        }
        private void ResetNetwork()
        {
            if(Security!=null)Security.CancelConfirmations();
            List<Pending> interrupted;
            lock(offerWriter){
            FlushOfferCompletions();
            lock(gate) {
                foreach(Peer peer in peers.Values){peer.Online=false;peer.Misses=0;peer.NextSync=null;}
                interrupted=pending.Values.ToList();pending.Clear();
                foreach(TcpClient client in connections.ToArray()){client.Close();ReleaseConnection(client);}
                foreach(PendingDownload pd in pendingDownloads){pd.Ready.Set();pd.Done.Set();}pendingDownloads.Clear();
                CancelReverseRequests();
                ClearUnicasts();
                pendingTcpTargets.Clear();
                probeCooldowns.Clear();
            }}
            foreach (Pending item in interrupted) Complete(item.Record, "网络已切换，未确认送达", SendRetry.Retryable);
            Action reset=NetworkReset;if(reset!=null)reset();Changed();
        }
        // 网络切换或用户刷新时立即复核：仍能回应的联系人保持在线，失联者约 6 秒内离线。
        public void Revalidate() { RevalidateWithTiming(null); }
        internal void RevalidateWithTiming(RefreshTiming timing)
        {
            if (timing != null) timing.Step(RefreshPhase.Verify);
            lock (gate)
            {
                verifyFrom = clock.Elapsed;
                foreach (Peer peer in peers.Values)
                    if (peer.Misses == 0) peer.Probed = verifyFrom - HeartbeatRetry;
            }
            Refresh(true, timing);
        }
        // 系统地址通知常成批到达，只记标记，由每秒维护合并处理。
        private void OnNetworkChanged(object sender, EventArgs e) { Interlocked.Exchange(ref networkDirty, 1); }
        private Peer Upsert(Packet packet, IPEndPoint endpoint, bool authenticated=false)
        {
            return UpsertInEpoch(packet, endpoint, authenticated, TransportEpoch);
        }

        private Peer VerifyInEpoch(Packet packet, IPEndPoint endpoint, int epoch)
        {
            Peer peer = UpsertInEpoch(packet, endpoint, true, epoch);
            if (epoch != TransportEpoch) throw new TransportUnavailableException("身份核验期间网络已切换。");
            return peer;
        }

        private Peer UpsertInEpoch(Packet packet, IPEndPoint endpoint, bool authenticated, int epoch)
        {
            string legacyId = endpoint + "/" + packet.Login; Peer peer;
            bool entry = packet.Mode == Protocol.Entry || packet.Mode == Protocol.AnswerEntry || packet.Mode == Protocol.Absence;
            lock (gate)
            {
                // 旧连接的 ACK 仍有效，只有本代连接可以发布地址和在线状态。
                if (disposed || epoch != transportEpoch) return null;
                peer = packet.DeviceId == null ? null : peers.Values.FirstOrDefault(p => p.DeviceId == packet.DeviceId);
                string pin=Security==null?null:Security.TrustedFingerprint(packet.DeviceId);
                if(authenticated&&pin==null || pin!=null&&packet.Fingerprint!=pin)return null;
                if(pin!=null&&!authenticated) {
                    if(!entry)return null;
                    if(peer!=null&&peer.Avatar!=packet.Avatar&&packet.Avatar!=null&&peer.AvatarDigest!=null&&SecureIdentity.Hash(System.Text.Encoding.UTF8.GetBytes(packet.Avatar))==peer.AvatarDigest) {
                        peer.Avatar=packet.Avatar;Changed();
                    }
                    var candidate=new Peer {DeviceId=packet.DeviceId,Fingerprint=pin,Endpoint=endpoint,Avatar=packet.Avatar,Utf8=true};
                    ScheduleSync(candidate,peer!=null&&!peer.Endpoint.Equals(endpoint));
                    return candidate;
                }
                // 仅升级端点和登录名均匹配、且尚无稳定身份的旧会话，不按昵称猜测设备。
                if (peer == null) peer = peers.Values.FirstOrDefault(p => p.Endpoint.Equals(endpoint) && p.Login == packet.Login && (packet.DeviceId == null
                    || p.DeviceId == null || p.DeviceId == packet.DeviceId));
                // 旧格式可按地址匹配联系人，但省略身份不能绕过该会话已经保存的证书。
                if (Security != null && peer != null && Security.TrustedFingerprint(peer.DeviceId) != null &&
                    (packet.DeviceId != peer.DeviceId || packet.Fingerprint != Security.TrustedFingerprint(peer.DeviceId))) return null;
                if (peer == null)
                {
                    if (peers.Count >= 2000) return null;
                    peer = new Peer {
                        ConversationId = packet.DeviceId == null ? legacyId : "device:" + packet.DeviceId, DeviceId = packet.DeviceId, Endpoint = endpoint,
                            Login = packet.Login, Host = packet.Host, Nickname = packet.Login, Group = "我的局域网"
                    };
                    peers[peer.Id] = peer;
                }
                peer.ConversationId = peer.Id; peer.DeviceId = packet.DeviceId ?? peer.DeviceId;
                if(entry||packet.Fingerprint!=null)peer.Fingerprint=packet.Fingerprint;
                peer.Endpoint = endpoint; peer.Login = packet.Login; peer.Host = packet.Host;
                if (entry)
                {
                    if(authenticated)peer.AvatarDigest=packet.AvatarDigest;
                    if(packet.Avatar != null) peer.Avatar = packet.Avatar;
                    peer.Nickname = String.IsNullOrWhiteSpace(packet.Body) ? packet.Login : Protocol.Prefix(packet.Body, 128);
                    if (authenticated || !String.IsNullOrWhiteSpace(packet.Extra) || String.IsNullOrEmpty(peer.Group))
                        peer.Group = String.IsNullOrWhiteSpace(packet.Extra) ? "我的局域网" : Protocol.Prefix(packet.Extra, 128);
                }
                peer.Utf8 = peer.Utf8 || (packet.Command & (Protocol.Utf8 | Protocol.CapUtf8)) != 0;
                peer.Online = packet.Mode != Protocol.Exit; peer.LastSeen = DateTime.UtcNow; peer.Seen = clock.Elapsed; peer.Misses = 0;
            }
            Changed(); return peer;
        }
        private bool IsSelf(Packet packet, IPEndPoint remote)
        {
            return (Settings.DeviceId != null && packet.DeviceId == Settings.DeviceId) || ((packet.ReplyPort > 0 ? packet.ReplyPort : remote.Port) == Port
                && localAddresses.Contains(remote.Address) && packet.Login == Login && packet.Host == Host);
        }

        private void Tick(object ignored)
        {
            // 周期计时器允许回调重入。上一轮未结束时跳过本拍，切网标记保留到实际处理。
            if (disposed || Interlocked.CompareExchange(ref maintenanceRunning, 1, 0) != 0) return;
            try
            {
                TimeSpan maintenance=clock.Elapsed;
                if(!LoopbackOnly&&maintenance-lastMaintenance>TimeSpan.FromSeconds(30)){
                    ResetNetwork();
                    Interlocked.Exchange(ref networkDirty,1);
                }
                lastMaintenance=maintenance;
                List<Pending> failed = new List<Pending>();
                List<Peer> probes = new List<Peer>();
                List<Peer> syncTargets = new List<Peer>();
                List<Peer> idleTargets = new List<Peer>();
                var expired=new List<Tuple<Offer,long,int>>();
                bool changed = false;
                int epoch;
                lock (gate)
                {
                    epoch = transportEpoch;
                    DateTime now = DateTime.UtcNow; TimeSpan elapsed = clock.Elapsed;
                    foreach (Pending item in pending.Values.ToList())
                    {
                        if (item.Canceled || item.Sending!=0 || item.Transmitting!=0 || item.Delivered || (now - item.Last).TotalSeconds < 2) continue;
                        if (item.Attempts >= 4) {
                            pending.Remove(item.Record.Packet);
                            item.Record.SetDelivery("未确认送达，请检查网络后重发", SendRetry.Retryable);
                            failed.Add(item);
                        }
                    }
                    foreach (string key in seen.Where(p => (now - p.Value).TotalMinutes > 10).Select(p => p.Key).ToList()) seen.Remove(key);
                    foreach (var entry in offers.Where(pair=>pair.Value.Expires<now&&pair.Value.ActiveClients.Count==0).ToArray()) {
                        Offer offer=entry.Value;offer.Canceled=true;offers.Remove(entry.Key);
                        if(!IsOfferCompleted(offer))expired.Add(Tuple.Create(offer,++offer.ProgressVersion,offer.Percent));
                    }
                    // 切网不会发送退出通知；只按实际发出且未获回应的探测判离线，计时器延后不会误判。
                    foreach (Peer peer in peers.Values)
                    {
                        if (!peer.Online)
                        {
                            if (elapsed - peer.Probed >= HeartbeatRetry) probes.Add(peer);
                            continue;
                        }
                        if (Security != null && HeartbeatRetry >= TimeSpan.FromSeconds(1) && peer.DeviceId != null && peer.Fingerprint != null
                            && Security.IsTrusted(peer.DeviceId, peer.Fingerprint)) {
                            if(pending.Values.Any(item=>item.DeviceId==peer.DeviceId)||pendingDownloads.Any(item=>item.DeviceId==peer.DeviceId)||
                                pendingReleases.Values.Any(item=>item.DeviceId==peer.DeviceId)||reverseRequests.Values.Any(item=>item.DeviceId==peer.DeviceId))syncTargets.Add(peer);
                            else if(IdleSyncDue(peer,elapsed))idleTargets.Add(peer);
                        }
                        bool verify = peer.Seen < verifyFrom;
                        if ((!verify && elapsed - peer.Seen < HeartbeatIdle) || elapsed - peer.Probed < HeartbeatRetry) continue;
                        if (peer.Misses >= (verify ? VerifyMisses : IdleMisses)) { peer.Online = false; peer.Misses = 0; changed = true; }
                        else probes.Add(peer);
                    }
                }
                foreach(var entry in expired)Transfer(entry.Item1,entry.Item2,entry.Item3,"邀请已过期，请重新发送");
                SchedulePending();
                foreach (Peer peer in probes)
                {
                    IPEndPoint target = peer.Endpoint;
                    if (CanProbe(links, target)) QueueUnicast(target, epoch, peer.Online, false, peer);
                }
                foreach (Peer target in syncTargets) ScheduleSyncInEpoch(target, epoch);
                foreach (Peer target in idleTargets) ScheduleSyncInEpoch(target, epoch, false, true);
                RetryReleases();
                foreach (Pending item in failed) NotifyDelivery(item.Record);
                if (changed) Changed();
                if (!Monitor.TryEnter(refreshGate)) return;
                try
                {
                    if (Interlocked.Exchange(ref networkDirty, 0) != 0) RefreshAutomatic(RefreshSource.NetworkChange);
                    else if ((DateTime.UtcNow - lastRefresh).TotalSeconds >= 30) RefreshAutomatic(RefreshSource.Timer);
                }
                finally { Monitor.Exit(refreshGate); }
            }
            catch (ObjectDisposedException) { }
            catch (Exception e) { Report("网络维护失败：" + e.Message); }
            finally { Volatile.Write(ref maintenanceRunning, 0); }
        }
        internal static bool IdleSyncDue(Peer peer,TimeSpan now) {
            if(!peer.NextSync.HasValue)peer.NextSync=now+TimeSpan.FromSeconds((peer.DeviceId.GetHashCode()&Int32.MaxValue)%3);
            return now>=peer.NextSync.Value;
        }
        private void ScheduleTcpFallback()
        {
            if (disposed || tcp == null || Interlocked.CompareExchange(ref tcpFallbackScheduled, 1, 0) != 0) return;
            Task.Delay(150).ContinueWith(_ => RunTcpFallback(), TaskScheduler.Default);
        }
        private void RunTcpFallback()
        {
            Interlocked.Exchange(ref tcpFallbackScheduled, 0);
            if (disposed || tcp == null) return;
            List<IPEndPoint> batch = new List<IPEndPoint>();
            int epoch;
            lock (gate)
            {
                if (pendingTcpTargets.Count == 0) return;
                epoch = transportEpoch;
                foreach (IPEndPoint target in pendingTcpTargets)
                    if (activeTcpProbes.Add(target)) batch.Add(target);
                pendingTcpTargets.Clear();
            }
            foreach (IPEndPoint target in batch)
            {
                bool cold;
                lock (gate) cold = !peers.Values.Any(peer => peer.Endpoint.Equals(target));
                Task.Run(async () =>
                {
                    if(cold)await coldProbeSlots.WaitAsync().ConfigureAwait(false);
                    try {
                        await probeConcurrency.WaitAsync().ConfigureAwait(false);
                        try { ProbeTcpInEpoch(target, epoch); }
                        finally { probeConcurrency.Release(); }
                    }
                    finally {if(cold)coldProbeSlots.Release();lock(gate)activeTcpProbes.Remove(target);}
                });
            }
        }
        private void ProbeTcp(IPEndPoint target)
        {
            ProbeTcpInEpoch(target, TransportEpoch);
        }
        private void ProbeTcpInEpoch(IPEndPoint target, int epoch)
        {
            if (disposed || tcp == null || epoch != TransportEpoch) return;
            if (LoopbackOnly && !IPAddress.IsLoopback(target.Address)) return;
            if (!LoopbackOnly && LanNetwork.Route(links, target.Address) == null) return;
            Peer known = null;
            lock (gate)
            {
                if (disposed) return;
                known = peers.Values.FirstOrDefault(p => p.Endpoint.Equals(target));
                TimeSpan elapsed = clock.Elapsed;
                ProbeCooldown cooldown;if(probeCooldowns.TryGetValue(target,out cooldown)&&elapsed<cooldown.Next)return;
                if (known != null && known.Online && known.Misses == 0 && known.Seen >= verifyFrom && elapsed - known.Seen < TimeSpan.FromSeconds(1)) return;
            }
            bool connected = false, discovered = false;
            TcpClient client = new TcpClient(AddressFamily.InterNetwork);
            lock (gate) { if (!RegisterConnection(client,ConnectionClass.Control)) { client.Close(); return; } probeSockets.Add(client); }
            try
            {
                using (client)
                {
                    BindClient(client, target);
                    DiscoveryConnector(client,target);
                    connected = true;
                    client.ReceiveTimeout = 1500; client.SendTimeout = 1500;
                    NetworkStream stream = client.GetStream();
                    stream.Write(new byte[] { 70, 81, 68, 10 }, 0, 4);
                    SecureIdentity.WriteFrame(stream, WithPort(Encode(Protocol.Entry | Protocol.CapUtf8 | Protocol.FileAttach, Protocol.Field(Settings.Nickname), Protocol.Field(Settings.Group))));
                    Packet packet;
                    if (Protocol.TryParse(SecureIdentity.ReadFrame(new SecureIdentity.Deadline(stream, 1500), 60000), out packet)
                        && (packet.Mode == Protocol.AnswerEntry || packet.Mode == Protocol.Entry || packet.Mode == Protocol.Absence))
                    {
                        IPEndPoint from = new IPEndPoint(target.Address, packet.ReplyPort > 0 ? packet.ReplyPort : target.Port);
                        if (!IsSelf(packet, from))
                        {
                            Peer latest = UpsertInEpoch(packet, from, false, epoch);
                            if (latest != null)
                            {
                                known = latest;
                                discovered = true;
                            }
                        }
                    }
                }
            }
            catch (Exception) { }
            finally {
                ReleaseConnection(client);
                lock(gate){
                    if (discovered && epoch == transportEpoch) probeCooldowns.Remove(target);
                    else if (!disposed && epoch == transportEpoch) {
                        ProbeCooldown cooldown;
                        if(!probeCooldowns.TryGetValue(target,out cooldown)&&probeCooldowns.Count<2000)probeCooldowns[target]=cooldown=new ProbeCooldown();
                        if(cooldown!=null){cooldown.Failures=Math.Min(4,cooldown.Failures+1);cooldown.Next=clock.Elapsed+TimeSpan.FromSeconds(3*(1<<(cooldown.Failures-1)));}
                    }
                }
            }
            if (connected && !discovered && known != null && Security != null && known.Fingerprint != null && Security.IsTrusted(known.DeviceId, known.Fingerprint))
            {
                ScheduleSyncInEpoch(known, epoch);
            }
        }

        private void ServeDiscovery(TcpClient client, Stream input)
        {
            int epoch = TransportEpoch;
            Packet packet;
            if (!Protocol.TryParse(SecureIdentity.ReadFrame(input, 60000), out packet)) return;
            if (packet.Mode != Protocol.Entry && packet.Mode != Protocol.AnswerEntry && packet.Mode != Protocol.Absence) return;
            IPEndPoint from = new IPEndPoint(((IPEndPoint)client.Client.RemoteEndPoint).Address, packet.ReplyPort > 0 ? packet.ReplyPort : Port);
            if (IsSelf(packet, from)) return;
            Peer peer = UpsertInEpoch(packet, from, false, epoch);
            if (peer == null) return;
            if (packet.Mode == Protocol.Entry)
            {
                uint flags = Protocol.AnswerEntry | Protocol.CapUtf8 | Protocol.FileAttach | (peer.Utf8 ? Protocol.Utf8 : 0);
                SecureIdentity.WriteFrame(client.GetStream(), WithPort(Encode(flags, Protocol.Field(Settings.Nickname), Protocol.Field(Settings.Group))));
            }
        }
    }
}
