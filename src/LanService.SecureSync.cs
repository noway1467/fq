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
        private readonly Dictionary<TcpClient,string> connectionFingerprints=new Dictionary<TcpClient,string>();
        internal void RegisterConnectionFingerprint(TcpClient client,string fingerprint)
        {
            lock(gate)
            {
                foreach(TcpClient stale in connectionFingerprints.Keys.Where(value=>!connections.Contains(value)&&!probeSockets.Contains(value)).ToArray())
                    connectionFingerprints.Remove(stale);
                connectionFingerprints[client]=fingerprint;
            }
        }
        public void ConfigureSecurity(string root, Func<string,string,bool> confirmation)
        {
            if(udp!=null)throw new InvalidOperationException("安全身份必须在启动前配置。");
            dataRoot=root;Security=new SecureIdentity(root);Security.ConfirmPeer=confirmation;Security.TrustRevoked+=OnTransportRevoked;RestoreOffers();
        }
        private void OnTransportRevoked(string fingerprint)
        {
            var clients=new HashSet<TcpClient>();
            var signals=new List<ManualResetEventSlim>();
            var deliveries=new List<ChatRecord>();
            var transfers=new List<Tuple<ChatRecord,int,int>>();
            lock(offerWriter){
            bool removed=false;
            lock(gate)
            {
                RemoveReleases(item=>item.Fingerprint==fingerprint);
                foreach(TcpClient client in connectionFingerprints.Where(item=>item.Value==fingerprint).Select(item=>item.Key).ToArray())
                {
                    clients.Add(client);
                    ReleaseConnection(client);
                }
                foreach(string ticket in reverseRequests.Where(item=>item.Value.Fingerprint==fingerprint).Select(item=>item.Key).ToArray())
                {
                    ReverseRequest request=reverseRequests[ticket];
                    reverseRequests.Remove(ticket);
                    clients.Add(request.Direct);
                    ReleaseConnection(request.Direct);
                    if(request.Client!=null){clients.Add(request.Client);ReleaseConnection(request.Client);}
                    signals.Add(request.Ready);
                }
                foreach(PendingDownload download in pendingDownloads.Where(item=>item.Fingerprint==fingerprint))
                {
                    if(download.DirectClient!=null)clients.Add(download.DirectClient);
                    if(download.PushedClient!=null)clients.Add(download.PushedClient);
                    signals.Add(download.Ready);
                }
                foreach(Pending item in pending.Values.Where(item=>item.Fingerprint==fingerprint).ToArray()) {
                    item.Canceled=true;pending.Remove(item.Record.Packet);
                    if(item.ConnectingClient!=null){clients.Add(item.ConnectingClient);item.ConnectingClient=null;}
                    item.Record.SetDelivery("设备信任已撤销，未确认送达", SendRetry.Manual);
                    deliveries.Add(item.Record.Snapshot());
                }
                foreach(var entry in offers.Where(item=>item.Value.Fingerprint==fingerprint).ToArray()) {
                    Offer offer=entry.Value;offer.Canceled=true;offer.ProgressVersion++;clients.UnionWith(offer.ActiveClients);
                    offer.ActiveClients.Clear();offer.ActiveStreams.Clear();offers.Remove(entry.Key);removed=true;
                    if(IsOfferCompleted(offer))continue;
                    offer.TransferState="设备信任已撤销，已停止发送";
                    transfers.Add(Tuple.Create(offer.Record.Snapshot(),offer.FileId,offer.Percent));
                }
            }
            foreach(var client in clients)client.Close();
            foreach(var signal in signals)signal.Set();
            if(removed)try{SaveOffers();}catch(IOException error){Report("信任已撤销，邀请快照清理失败："+error.Message);}
                catch(UnauthorizedAccessException error){Report("信任已撤销，邀请快照清理失败："+error.Message);}
            }
            foreach(var record in deliveries)NotifyDelivery(record);
            var handler=TransferChanged;
            if(handler!=null&&!disposed)foreach(var entry in transfers)handler(entry.Item1,entry.Item2,entry.Item3,"设备信任已撤销，已停止发送",0);
        }

        private bool HasPendingFor(string targetDeviceId, string targetFingerprint)
        {
            if (targetDeviceId == null || targetFingerprint == null) return false;
            lock (gate)
            {
                return pending.Values.Any(item => !item.RequireTrust && !item.Delivered && !item.Canceled && item.DeviceId == targetDeviceId && item.Fingerprint == targetFingerprint)
                    || pendingDownloads.Any(pd => !pd.RequireTrust && pd.Claimed == 0 && pd.DeviceId == targetDeviceId && pd.Fingerprint == targetFingerprint);
            }
        }
        private readonly SemaphoreSlim idleSyncSlots=new SemaphoreSlim(2,2);
        private readonly SemaphoreSlim urgentSyncSlots=new SemaphoreSlim(4,4);
        private readonly HashSet<string> queuedIdleSync=new HashSet<string>();
        private void ScheduleSync(Peer peer,bool movedCandidate=false,bool idle=false)
        {
            ScheduleSyncInEpoch(peer, TransportEpoch, movedCandidate, idle);
        }
        private void ScheduleSyncInEpoch(Peer peer, int epoch, bool movedCandidate = false, bool idle = false)
        {
            if (disposed || tcp == null || Security == null || peer == null || peer.DeviceId == null || peer.Fingerprint == null) return;
            string key = movedCandidate?peer.DeviceId+":candidate":peer.DeviceId;
            lock (gate)
            {
                if (epoch != transportEpoch || activeSyncPeers.Contains(key)) return;
                if (!(idle ? queuedIdleSync : activeSyncPeers).Add(key)) return;
            }
            Task.Run(async () =>
            {
                SemaphoreSlim lane=idle?idleSyncSlots:urgentSyncSlots;await lane.WaitAsync().ConfigureAwait(false);
                bool claimed=!idle;
                try {
                    lock(gate){
                        if(disposed||transportEpoch!=epoch)return;
                        if(idle){if(!peer.Online||!IdleSyncDue(peer,clock.Elapsed)||!activeSyncPeers.Add(key))return;claimed=true;}
                        Peer known=idle?peer:peers.Values.FirstOrDefault(value=>value.DeviceId==peer.DeviceId&&value.Endpoint.Equals(peer.Endpoint));
                        if(known!=null&&!movedCandidate)known.NextSync=clock.Elapsed+TimeSpan.FromSeconds(known.NextSync.HasValue?3:1+(peer.DeviceId.GetHashCode()&Int32.MaxValue)%3);
                    }
                    SyncPeerInEpoch(peer, epoch);
                } finally {lock(gate){if(claimed)activeSyncPeers.Remove(key);if(idle)queuedIdleSync.Remove(key);}lane.Release();}
            });
        }
        private void SyncPeer(Peer peer)
        {
            SyncPeerInEpoch(peer, TransportEpoch);
        }
        private void SyncPeerInEpoch(Peer peer, int epoch)
        {
            if (disposed || tcp == null || Security == null || peer.DeviceId == null || peer.Fingerprint == null) return;
            IPEndPoint target = peer.Endpoint;
            if (LoopbackOnly && !IPAddress.IsLoopback(target.Address)) return;
            if (!LoopbackOnly && LanNetwork.Route(links, target.Address) == null) return;
            TcpClient client = new TcpClient(AddressFamily.InterNetwork);
            lock (gate)
            {
                if (epoch != transportEpoch || !RegisterConnection(client, ConnectionClass.Control))
                {
                    client.Close();
                    return;
                }
                probeSockets.Add(client);
            }
            RegisterConnectionFingerprint(client,peer.Fingerprint);
            try
            {
                using (client)
                {
                    BindClient(client, target);
                    Task connecting = client.ConnectAsync(target.Address, target.Port);
                    connecting.ContinueWith(t => { var unused = t.Exception; }, TaskContinuationOptions.OnlyOnFaulted);
                    if (!connecting.Wait(2500)) return;
                    client.ReceiveTimeout = 15000; client.SendTimeout = 15000;
                    client.GetStream().Write(new byte[] { 70, 81, 50, 10 }, 0, 4);
                    using (SslStream stream = Security.Client(client, peer.Fingerprint))
                    {
                        stream.ReadTimeout = 15000; stream.WriteTimeout = 15000;
                        Packet remote = AuthenticateSecureClient(stream, peer.DeviceId, peer.Fingerprint, peer.DisplayName, true);
                        SecureIdentity.WriteText(stream, "S\n" + Port);
                        SecureIdentity.WriteFrame(stream, SecureSyncHello());
                        string avatar=peer.Avatar;
                        if(avatar!=null&&remote.AvatarDigest!=null&&SecureIdentity.Hash(System.Text.Encoding.UTF8.GetBytes(avatar))==remote.AvatarDigest)remote.Avatar=avatar;
                        peer = UpsertInEpoch(remote, target, true, epoch);
                        if (peer == null) return;
                        while (!disposed)
                        {
                            string cmd = SecureIdentity.ReadText(stream, 1024);
                            if (cmd == "OK") break;
                            if (cmd == "M")
                            {
                                Packet msg;
                                if (!Protocol.TryParse(SecureIdentity.ReadFrame(stream, 60000), out msg) || msg.DeviceId != peer.DeviceId
                                    || msg.Fingerprint != peer.Fingerprint || (msg.Mode != Protocol.SendMessage && msg.Mode != Protocol.ReleaseFiles))
                                    throw new IOException("同步消息无效。");
                                HandleInEpoch(msg, target, true, epoch);
                                SecureIdentity.WriteText(stream, "OK");
                            }
                            else if (cmd.StartsWith("D\n", StringComparison.Ordinal))
                            {
                                string[] f = cmd.Substring(2).Split(':');
                                long number, offset; int id;
                                if (f.Length >= 3 && Int64.TryParse(f[0], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out number)
                                    && Int32.TryParse(f[1], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out id)
                                    && Int64.TryParse(f[2], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out offset))
                                    Task.Factory.StartNew(() => PushSecureFile(peer, number, id, offset, epoch),
                                        CancellationToken.None, TaskCreationOptions.LongRunning, TaskScheduler.Default);
                            }
                            else if(cmd.StartsWith("R\n",StringComparison.Ordinal))
                            {
                                string[] fields=cmd.Substring(2).Split(':');int port;
                                if(fields.Length!=2||Protocol.NormalizeDeviceId(fields[0])==null||!Int32.TryParse(fields[1],out port))throw new IOException("回连请求无效。");
                                string ticket = fields[0];
                                string key = peer.DeviceId + ":" + ticket;
                                lock (gate)
                                {
                                    if (epoch != transportEpoch) return;
                                    if (activeReverseRequests.Count >= 8 || !activeReverseRequests.Add(key)) continue;
                                }
                                Task.Factory.StartNew(()=>{try{ServeReverse(target,port,ticket,peer.DeviceId,peer.Fingerprint,epoch);}finally{lock(gate)activeReverseRequests.Remove(key);}},CancellationToken.None,port==Port?TaskCreationOptions.None:TaskCreationOptions.LongRunning,TaskScheduler.Default);
                            }
                            else throw new IOException("未知同步响应。");
                        }
                    }
                }
            }
            catch (Exception) { }
            finally { ReleaseConnection(client); }
        }
        private void PushSecureFile(Peer peer, long number, int fileId, long offset, int epoch)
        {
            Offer offer;
            lock (gate)
            {
                if (epoch != transportEpoch || !offers.TryGetValue(number + ":" + fileId, out offer)
                    || offer.Canceled || offer.ActiveClients.Count > 0) return;
            }
            if (offer.DeviceId != peer.DeviceId || offer.Fingerprint != peer.Fingerprint || offer.Expires < DateTime.UtcNow || offset < 0 || offset > offer.Size) return;
            if (Interlocked.CompareExchange(ref offer.Pushing, 1, 0) != 0) return;
            TcpClient connection = null;
            try
            {
                using (TcpClient client = connection = SecureConnect(peer.Endpoint,c=>RegisterConnectionFingerprint(c,peer.Fingerprint),ConnectionClass.Data))
                using (SslStream stream = Security.Client(client, peer.Fingerprint))
                {
                    client.ReceiveTimeout = 45000; stream.ReadTimeout = 45000;
                    Packet remote = AuthenticateSecureClient(stream, peer.DeviceId, peer.Fingerprint, peer.DisplayName);
                    VerifyInEpoch(remote, peer.Endpoint, epoch);
                    lock(gate)if(offer.Canceled||offer.ActiveClients.Count>0)return;
                    SecureIdentity.WriteText(stream, "P\n" + Port);
                    SecureIdentity.WriteFrame(stream, Protocol.Encode(Next(), Login, Host, Protocol.GetFile | Protocol.Utf8,
                        number.ToString("x") + ":" + fileId.ToString("x") + ":" + offset.ToString("x") + ":", null, Settings.DeviceId, null, Security.Fingerprint));
                    StreamOffer(client,stream,number+":"+fileId,o=>o.DeviceId==peer.DeviceId&&o.Fingerprint==peer.Fingerprint&&offset>=0&&offset<=o.Size&&o.ActiveClients.Count==0,offset);
                }
            }
            catch (Exception) { }
            finally
            {
                Interlocked.Exchange(ref offer.Pushing, 0);
                if (connection != null) ReleaseConnection(connection);
            }
        }

        private void SchedulePending()
        {
            lock(gate)
            {
                if(disposed)return;
                foreach(Pending item in pending.Values.OrderBy(value=>value.Record.Packet))
                {
                    if(outgoingActive>=6)break;
                    if(item.Canceled||item.Delivered||item.Sending!=0||item.Transmitting!=0||item.Attempts>=4
                        ||(DateTime.UtcNow-item.Last).TotalSeconds<(item.LocalDeferred?.1:2))continue;
                    string key=item.DeviceId??item.Endpoint.ToString();int count;
                    outgoingPeers.TryGetValue(key,out count);if(count>=2)continue;
                    item.Sending=1;outgoingActive++;outgoingPeers[key]=count+1;
                    int epoch = transportEpoch;
                    Task.Run(() => SendSecurePending(item, epoch));
                }
            }
        }
        private void SendSecurePending(Pending item, int epoch)
        {
            item.AttemptStarted=clock.Elapsed;
            item.DirectFailed=false;
            TcpClient connection=null;
            Task.Delay(150).ContinueWith(_ =>
            {
                if (!item.Delivered && !item.Canceled && item.ConnectingClient != null && !disposed && epoch == TransportEpoch)
                    try{Send(Encode(Protocol.Entry|Protocol.CapUtf8|Protocol.FileAttach,Protocol.Field(Settings.Nickname),Protocol.Field(Settings.Group)),item.Endpoint);}catch{}
            }, TaskScheduler.Default);
            try {
                if (item.Delivered || item.Canceled || epoch != TransportEpoch) return;
                using(TcpClient client=connection=SecureConnect(item.Endpoint,c=>{
                    RegisterConnectionFingerprint(c,item.Fingerprint);
                    lock(gate){
                        if (item.Canceled || item.Delivered || epoch != transportEpoch) {
                            c.Close();
                            throw new IOException("已取消发送。");
                        }
                        item.ConnectingClient=c;
                        item.Attempts++;item.LocalDeferred=false;
                    }
                }))using(SslStream stream=Security.Client(client,item.Fingerprint)) {
                    if(item.Delivered||item.Canceled)return;
                    client.ReceiveTimeout=45000;stream.ReadTimeout=45000;
                    Packet remote=AuthenticateSecureClient(stream,item.DeviceId,item.Fingerprint,item.Login,false,item.RequireTrust);
                    if(item.Delivered||item.Canceled||Interlocked.CompareExchange(ref item.Transmitting,1,0)!=0)return;
                    try {
                        if(item.Delivered||item.Canceled)return;
                        lock(gate){Pending active;if(item.Canceled||item.Delivered||!pending.TryGetValue(item.Record.Packet,out active)||active!=item)return;}
                        SecureIdentity.WriteText(stream,"M\n"+Port);SecureIdentity.WriteFrame(stream,item.Bytes);
                        if(SecureIdentity.ReadText(stream,1024)!="OK")throw new IOException("对方未接受消息或未完成配对。");
                        lock(offerWriter)lock(gate){
                            Pending active;
                            if(item.Canceled||!pending.TryGetValue(item.Record.Packet,out active)||active!=item)return;
                            item.Delivered=true;
                            item.Record.SetDelivery("已送达", SendRetry.Stopped);
                            pending.Remove(item.Record.Packet);
                        }
                        UpsertInEpoch(remote, item.Endpoint, true, epoch);
                        Complete(item.Record,"已送达");
                        if (item.Record.HasAttachments) ScheduleAttachmentSync(item.Peer, epoch);
                    } finally {
                        Interlocked.Exchange(ref item.Transmitting,0);
                    }
                }
            } catch(ConnectionCapacityException) {
                item.LocalDeferred=true;
            } catch(Exception error) {
                item.DirectFailed=true;
                if (item.Delivered || item.Canceled || epoch != TransportEpoch) return;
                if(!(error is IOException||error is SocketException||error is System.Security.Authentication.AuthenticationException||error is AggregateException
                    ||error is ObjectDisposedException))throw;
                Exception baseErr=error.GetBaseException();
                if(baseErr is SecureIdentity.TrustException)
                {
                    lock(gate)
                    {
                        Pending active;
                        if(item.Canceled||item.Delivered||!pending.TryGetValue(item.Record.Packet,out active)||active!=item)return;
                        pending.Remove(item.Record.Packet);
                        item.Record.SetDelivery("设备身份核对未通过，未确认送达", SendRetry.Manual);
                    }
                    NotifyDelivery(item.Record);
                }
                else if(HeartbeatRetry>=TimeSpan.FromSeconds(1)&&!disposed) {
                    TimeSpan waitUntil=clock.Elapsed+TimeSpan.FromMilliseconds(2200);
                    while(!item.Delivered&&!item.Canceled&&!disposed&&clock.Elapsed<waitUntil)Thread.Sleep(50);
                    if(item.Delivered||item.Canceled)return;
                }
                if (!disposed && epoch == TransportEpoch && !item.Delivered && !item.Canceled && item.Record.TextRecipient == null)
                    Report("加密发送未完成：" + baseErr.Message);
            }
            finally {
                if(connection!=null)ReleaseConnection(connection);
                lock(gate){
                    item.ConnectingClient=null;item.Last=DateTime.UtcNow;item.Sending=0;outgoingActive--;
                    string key=item.DeviceId??item.Endpoint.ToString();int remaining=outgoingPeers[key]-1;
                    if(remaining==0)outgoingPeers.Remove(key);else outgoingPeers[key]=remaining;
                }
                SchedulePending();
            }
        }

        private void ScheduleAttachmentSync(Peer peer, int epoch)
        {
            ScheduleDeliverySnapshot();
            if (disposed || peer == null) return;
            Task.Delay(300).ContinueWith(_ => ScheduleSyncInEpoch(peer, epoch), TaskScheduler.Default);
            Task.Delay(1200).ContinueWith(_ => ScheduleSyncInEpoch(peer, epoch), TaskScheduler.Default);
        }

        internal volatile Action ScannedPairingCompleted = null;

        private bool ServeSecure(TcpClient client)
        {
            // 身份核对期间用户可能关闭并重开二维码，只通知请求开始时的窗口。
            Action pairingCompleted = ScannedPairingCompleted;
            int epoch = TransportEpoch;
            bool handedOff=false;
            SslStream stream;
            try { stream=Security.Server(client,true); }
            // SslStream 在握手中收到 EOF 时可抛出没有内部 SocketException 的 IOException。
            // 仅在握手的网络 IO 阶段归类为中断；后续身份校验和协议错误仍正常报告。
            catch(IOException) { ReportConnectionInterrupted(); return false; }
            try {
                RegisterConnectionFingerprint(client,SecureIdentity.RemoteFingerprint(stream));
                client.ReceiveTimeout=45000;stream.ReadTimeout=45000;client.SendTimeout=45000;stream.WriteTimeout=45000;
                Packet identity=AuthenticateSecureServer(stream,((IPEndPoint)client.Client.RemoteEndPoint).Address.ToString());
                if(identity==null)return false;
                RequestInput input=new RequestInput(client,stream);input.Begin(5000);
                string[] header=SecureIdentity.ReadText(input,128).Split('\n');int senderPort;
                if(header.Length!=2||!Int32.TryParse(header[1],out senderPort)||senderPort<1024||senderPort>65535)throw new IOException("安全报文端口无效。");
                if(header[0]=="C"){SecureIdentity.WriteText(stream,AcceptClipboard(identity,input));return false;}
                if(header[0]=="I") {
                    SecureIdentity.WriteText(stream,MoveConnection(client,ConnectionClass.Data)?AcceptClipboardImage(identity,input,stream):"BUSY");
                    return false;
                }
                Packet packet;if(!Protocol.TryParse(SecureIdentity.ReadFrame(input,60000),out packet))throw new IOException("安全报文无效。");
                string fingerprint=SecureIdentity.RemoteFingerprint(stream);
                if(packet.DeviceId!=identity.DeviceId||packet.Fingerprint!=fingerprint||packet.Login!=identity.Login)throw new IOException("报文身份与证书不一致。");
                client.ReceiveTimeout=45000;stream.ReadTimeout=45000;
                IPEndPoint endpoint=new IPEndPoint(((IPEndPoint)client.Client.RemoteEndPoint).Address,senderPort);
                if (header[0] == "M" && (packet.Mode == Protocol.SendMessage || packet.Mode == Protocol.ReleaseFiles))
                {
                    HandleInEpoch(packet, endpoint, true, epoch);
                    SecureIdentity.WriteText(stream, "OK");
                    return false;
                }
                if (header[0] == "V" && packet.Mode == Protocol.Entry)
                {
                    Peer verified = VerifyInEpoch(packet, endpoint, epoch);
                    SecureIdentity.WriteText(stream, "OK");
                    if (identity.ScannedPairing && verified != null && pairingCompleted != null)
                        pairingCompleted();
                    return false;
                }
                if(header[0]=="S"&&(packet.Mode==Protocol.Entry||packet.Mode==Protocol.Absence))
                {
                        VerifyInEpoch(packet, endpoint, epoch);
                        double waitMs=0;
                        lock(gate) {
                            TimeSpan now=clock.Elapsed;
                            foreach(Pending item in pending.Values)if(!item.Delivered&&!item.Canceled&&item.DeviceId==packet.DeviceId&&item.Fingerprint==fingerprint
                                &&!item.DirectFailed){
                                double rem=120-(now-item.AttemptStarted).TotalMilliseconds;
                                if(rem>waitMs)waitMs=rem;
                            }
                            foreach(PendingDownload pd in pendingDownloads)if(pd.Claimed==0&&pd.DeviceId==packet.DeviceId&&pd.Fingerprint==fingerprint&&!pd.DirectFailed){
                                double rem=600-(now-pd.CreatedAt).TotalMilliseconds;
                                if(rem>waitMs)waitMs=rem;
                            }
                        }
                        lock(gate)if(pendingReleases.Values.Any(item=>item.DeviceId==packet.DeviceId&&item.Fingerprint==fingerprint))waitMs=0;
                        if(waitMs>0)Thread.Sleep((int)waitMs+5);
                        List<Pending> due=new List<Pending>();
                        lock(gate) {
                            foreach(Pending item in pending.Values.OrderBy(p=>p.Record.Packet))
                                if(!item.Delivered&&!item.Canceled&&item.DeviceId==packet.DeviceId&&item.Fingerprint==fingerprint)due.Add(item);
                        }
                        foreach(Pending item in due) {
                            // 逐条占用发送权；前一条失败不能把后续消息永久留在“发送中”。
                            if(Interlocked.CompareExchange(ref item.Transmitting,1,0)!=0)continue;
                            try {
                                lock(gate){
                                    Pending current;
                                    if(item.Delivered||item.Canceled||!pending.TryGetValue(item.Record.Packet,out current)||current!=item
                                        ||!Security.IsTrusted(item.DeviceId,item.Fingerprint))continue;
                                }
                                SecureIdentity.WriteText(stream,"M");
                                SecureIdentity.WriteFrame(stream,item.Bytes);
                                if(SecureIdentity.ReadText(stream,1024)=="OK") {
                                    TcpClient connecting;bool delivered=false;
                                    lock(offerWriter)lock(gate){
                                        Pending active;
                                        if(!item.Canceled&&pending.TryGetValue(item.Record.Packet,out active)&&active==item){
                                            item.Delivered=true;
                                            item.Record.SetDelivery("已送达", SendRetry.Stopped);
                                            connecting=item.ConnectingClient;
                                            item.ConnectingClient=null;
                                            pending.Remove(item.Record.Packet);
                                            delivered=true;
                                        }
                                        else connecting=null;
                                    }
                                    if(connecting!=null)try{connecting.Close();}catch{}
                                    if(!delivered)continue;
                                    Complete(item.Record,"已送达");
                                    if (item.Record.HasAttachments) ScheduleAttachmentSync(item.Peer, epoch);
                                }
                            } finally {
                                item.Last=DateTime.UtcNow;
                                Interlocked.Exchange(ref item.Transmitting,0);
                            }
                        }
                        List<PendingDownload> pulls=new List<PendingDownload>();
                        SyncReleases(stream,packet.DeviceId,fingerprint);
                        lock(gate) {
                            foreach(PendingDownload pd in pendingDownloads)if(pd.Claimed==0&&pd.DeviceId==packet.DeviceId&&pd.Fingerprint==fingerprint)pulls.Add(pd);
                        }
                        foreach(PendingDownload pd in pulls) {
                            SecureIdentity.WriteText(stream,"D\n"+pd.Packet.ToString("x")+":"+pd.FileId.ToString("x")+":"+pd.Offset.ToString("x"));
                        }
                        if(packet.ReverseConnections){
                            List<KeyValuePair<string,ReverseRequest>> requests;
                            lock(gate)requests=reverseRequests.Where(p=>p.Value.DeviceId==packet.DeviceId&&p.Value.Fingerprint==fingerprint).ToList();
                            foreach(var request in requests)SecureIdentity.WriteText(stream,"R\n"+request.Key+":"+request.Value.Port);}
                        SecureIdentity.WriteText(stream,"OK");
                        return false;
                }
                if(header[0]=="P"&&packet.Mode==Protocol.GetFile)
                {
                    VerifyInEpoch(identity, endpoint, epoch);
                    string[] pFields=packet.Body.Split(':');long pNum,pOff;int pFileId;
                    if(pFields.Length<3||!Int64.TryParse(pFields[0],NumberStyles.HexNumber,CultureInfo.InvariantCulture,out pNum)
                        ||!Int32.TryParse(pFields[1],NumberStyles.HexNumber,CultureInfo.InvariantCulture,out pFileId)
                        ||!Int64.TryParse(pFields[2],NumberStyles.HexNumber,CultureInfo.InvariantCulture,out pOff))throw new IOException("文件请求无效。");
                    PendingDownload match=null;TcpClient direct=null;
                    lock(gate) {
                        foreach(PendingDownload pd in pendingDownloads) {
                            if(pd.DeviceId==packet.DeviceId&&pd.Fingerprint==fingerprint&&pd.Packet==pNum&&pd.FileId==pFileId&&pd.Offset==pOff&&Interlocked.CompareExchange(ref pd.Claimed,1,0)==0) {
                                // 反向连接替代本任务的直连额度，双向六路满载时不额外占第十三个文件槽。
                                if(pd.DirectClient!=null){pd.DirectClient.Close();ReleaseConnection(pd.DirectClient);}
                                if(!MoveConnection(client,ConnectionClass.Data)){Interlocked.Exchange(ref pd.Claimed,0);return false;}
                                match=pd;pendingDownloads.Remove(pd);pd.PushedClient=client;pd.PushedStream=stream;direct=pd.DirectClient;pd.Ready.Set();break;
                            }
                        }
                    }
                    if(match==null)return false;
                    handedOff=true;
                    if(direct!=null)try{direct.Close();}catch{}
                    return true;
                }
                if(header[0]!="F"||packet.Mode!=Protocol.GetFile)throw new IOException("未知安全操作。");
                if(!MoveConnection(client,ConnectionClass.Data))return false;
                VerifyInEpoch(identity, endpoint, epoch);
                // 长文件流占用专用线程，不能耗尽处理消息与撤销通知的线程池。
                Task.Factory.StartNew(()=>{
                    try{ServeFiles(client,stream,identity,packet,input,senderPort,fingerprint);}
                    catch(IOException error){if(!disposed&&!(error is EndOfStreamException||error.GetBaseException() is SocketException))Report("文件连接未完成："+error.Message);}
                    catch(ObjectDisposedException){}
                    finally{client.Close();ReleaseConnection(client);stream.Dispose();}
                },CancellationToken.None,TaskCreationOptions.LongRunning,TaskScheduler.Default);
                handedOff=true;return true;
            } catch (TransportUnavailableException) {
                return false;
            } finally {if(!handedOff)stream.Dispose();}
        }
        private void ServeFiles(TcpClient client,SslStream stream,Packet identity,Packet packet,RequestInput input,int senderPort,string fingerprint) {
                if(identity.BatchFiles)lock(gate)fileBatchPeers[client]=identity.DeviceId;
                try {
                    int limit=identity.BatchFiles?BatchFileLimit:1;
                    for(int index=0;index<limit;index++) {
                        if(!Security.IsTrusted(identity.DeviceId,fingerprint))throw new IOException("设备信任已撤销。");
                        string[] fields=packet.Body.Split(':');long number,offset;int fileId;
                        if(fields.Length<3||!Int64.TryParse(fields[0],NumberStyles.HexNumber,CultureInfo.InvariantCulture,out number)||number<0
                            ||!Int32.TryParse(fields[1],NumberStyles.HexNumber,CultureInfo.InvariantCulture,out fileId)||fileId<0
                            ||!Int64.TryParse(fields[2],NumberStyles.HexNumber,CultureInfo.InvariantCulture,out offset)||offset<0)throw new IOException("文件请求无效。");
                        client.ReceiveTimeout=45000;stream.ReadTimeout=45000;
                        StreamOffer(client,stream,number+":"+fileId,o=>o.DeviceId==identity.DeviceId&&o.Fingerprint==fingerprint&&offset<=o.Size,offset);
                        if(!identity.BatchFiles)break;
                        SecureIdentity.WriteText(stream,index+1==limit?"DONE":"NEXT");
                        if(index+1==limit)break;
                        input.Begin(BatchRequestMilliseconds);
                        string[] header;
                        try{header=SecureIdentity.ReadText(input,128).Split('\n');}
                        catch(EndOfStreamException){return;}
                        catch(IOException error){if(error.GetBaseException() is SocketException||error.Message=="请求读取超时")return;throw;}
                        int nextPort;
                        if(header.Length!=2||header[0]!="F"||!Int32.TryParse(header[1],out nextPort)||nextPort!=senderPort
                            ||!Protocol.TryParse(SecureIdentity.ReadFrame(input,60000),out packet)||packet.Mode!=Protocol.GetFile
                            ||packet.DeviceId!=identity.DeviceId||packet.Fingerprint!=fingerprint||packet.Login!=identity.Login)throw new IOException("批量文件报文身份或边界无效。");
                    }
                } finally {
                    client.Close();ReleaseConnection(client);lock(gate)fileBatchPeers.Remove(client);
                    if(identity.BatchFiles)FlushOfferCompletions();
                }
        }
        private byte[] SecureHello() {
            string capabilities = "FQBATCH=1\0FQCLIPIMG=1\0FQCLIPREASON=1\0FQAVH="
                + SecureIdentity.Hash(System.Text.Encoding.UTF8.GetBytes(Settings.Avatar ?? "default")) + "\0";
            return Protocol.Encode(0, Login, Host, Protocol.Entry | Protocol.Utf8,
                Protocol.Field(Settings.Nickname), Protocol.Field(Settings.Group), Settings.DeviceId, null,
                Security.Fingerprint).Concat(System.Text.Encoding.ASCII.GetBytes(capabilities)).ToArray();
        }
        private byte[] SecureSyncHello() {
            string capabilities = "FQREV=1\0FQCLIPIMG=1\0FQCLIPREASON=1\0FQAVH="
                + SecureIdentity.Hash(System.Text.Encoding.UTF8.GetBytes(Settings.Avatar ?? "default")) + "\0";
            return Protocol.Encode(0, Login, Host, Protocol.Absence | Protocol.Utf8,
                Protocol.Field(Settings.Nickname), Protocol.Field(Settings.Group), Settings.DeviceId, null,
                Security.Fingerprint).Concat(System.Text.Encoding.ASCII.GetBytes(capabilities)).ToArray();
        }
        private TcpClient SecurePeerConnect(Peer peer,CancellationToken cancellation = default(CancellationToken)){
            TcpClient client=ConnectPeer(peer,peer.Endpoint.Port,cancellation,true);
            try{
                client.GetStream().Write(new byte[]{
                    70,81,50,10
                },0,4);
                return client;
            }
            catch{
                client.Close();
                ReleaseConnection(client);
                throw;
            }
        }
        private void RequireSecurePeer(string deviceId,string fingerprint){
            if(deviceId==null||fingerprint==null)throw new IOException("对方版本过旧，不支持加密通信，请升级至 0.8 及以上版本。");
            if(Security==null)throw new IOException("本机加密身份未就绪，请重新连接。");
        }
        public void VerifyPeer(Peer peer, CancellationToken cancellation = default(CancellationToken),
            bool requireTrust = false) {
            RequireSecurePeer(peer.DeviceId,peer.Fingerprint);
            int epoch = TransportEpoch;
            using(TcpClient client=SecurePeerConnect(peer,cancellation))
            using(cancellation.Register(()=>client.Close()))try{
                using(SslStream stream=Security.Client(client,peer.Fingerprint)){
                    Packet remote = AuthenticateSecureClient(
                        stream, peer.DeviceId, peer.Fingerprint, peer.DisplayName, false, requireTrust);
                    SecureIdentity.WriteText(stream,"V\n"+Port);
                    SecureIdentity.WriteFrame(stream,SecureHello());
                    if(SecureIdentity.ReadText(stream,16)!="OK")throw new IOException("身份验证未完成。");
                    cancellation.ThrowIfCancellationRequested();
                    VerifyInEpoch(remote, peer.Endpoint, epoch);
                }
            }
            finally{
                ReleaseConnection(client);
            }
        }
        internal void VerifyPreparationPeer(Peer peer, CancellationToken cancellation, bool requireTrust, int epoch)
        {
            try { VerifyPeer(peer, cancellation, requireTrust); }
            catch (SecureIdentity.TrustException)
            {
                if (requireTrust && epoch != TransportEpoch && Security.IsTrusted(peer.DeviceId, peer.Fingerprint))
                    throw new TransportUnavailableException("网络已切换，请等待原设备重新上线。");
                throw;
            }
            catch (IOException failure) { throw new TransportUnavailableException(failure.Message); }
            catch (ObjectDisposedException)
            {
                cancellation.ThrowIfCancellationRequested();
                throw new TransportUnavailableException("连接已中断，等待对方上线。");
            }
        }

        public string ForgetSecurity(Peer peer){
            return Security.Forget(peer.DeviceId);
        }
        private Packet AuthenticateSecureClient(SslStream stream,string id,string fingerprint,string name,bool sync=false,bool requireTrust=false,bool scanned=false)
        {
            stream.ReadTimeout=45000;stream.WriteTimeout=15000;
            int revision=scanned?Security.CheckScannedIdentity(id,fingerprint):0;
            byte[] hello=sync?SecureSyncHello():SecureHello();
            if(scanned)hello=hello.Concat(System.Text.Encoding.ASCII.GetBytes("FQPAIR=1\0")).ToArray();
            SecureIdentity.WriteFrame(stream,hello);Packet remote;
            if(!Protocol.TryParse(SecureIdentity.ReadFrame(new SecureIdentity.Deadline(stream,5000),Protocol.HelloFrameBytes),out remote)||remote.DeviceId!=id
                ||remote.Fingerprint!=fingerprint)throw new SecureIdentity.TrustException("对方设备身份与所选联系人不一致。");
            bool accepted=scanned||(requireTrust||sync&&!HasPendingFor(id,fingerprint)?Security.IsTrusted(id,fingerprint):Security.EnsureTrusted(id,fingerprint,name));SecureIdentity.WriteText(stream,accepted?"YES":"NO");
            if(!accepted||SecureIdentity.ReadText(new SecureIdentity.Deadline(stream,45000),16)!="YES")throw new SecureIdentity.TrustException("设备配对未通过，请在两端核对后重试。");
            if(scanned)Security.TrustScanned(id,fingerprint,revision);
            return remote;
        }
        private Packet AuthenticateSecureServer(SslStream stream,string address)
        {
            Packet remote;
            if(!Protocol.TryParse(SecureIdentity.ReadFrame(new SecureIdentity.Deadline(stream,5000),Protocol.HelloFrameBytes),out remote)||remote.DeviceId==null
                ||remote.Fingerprint!=SecureIdentity.RemoteFingerprint(stream))throw new IOException("加密连接身份无效。");
            SecureIdentity.WriteFrame(stream,SecureHello());
            bool accepted=remote.Mode==Protocol.Absence
                ?(Security.IsTrusted(remote.DeviceId,remote.Fingerprint)||(HasPendingFor(remote.DeviceId,remote.Fingerprint)&&Security.EnsureTrusted(remote.DeviceId,remote.Fingerprint,remote.Body)))
                :Security.EnsureTrusted(remote.DeviceId,remote.Fingerprint,remote.Body+" ("+address+")",remote.ScannedPairing);
            bool other=SecureIdentity.ReadText(new SecureIdentity.Deadline(stream,45000),16)=="YES";
            SecureIdentity.WriteText(stream,accepted&&other?"YES":"NO");return accepted&&other?remote:null;
        }
    }
}
