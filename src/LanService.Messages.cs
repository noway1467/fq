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
using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;
using System.Threading;
using System.Threading.Tasks;

namespace FeiqLight
{
    public sealed partial class LanService
    {
        private readonly HashSet<string> receivingMessages = new HashSet<string>();
        internal Func<string, string> HashOutgoingFile = SecureIdentity.HashFile;

        internal void CheckSendTarget(int epoch, string deviceId, string fingerprint, bool requireTrust)
        {
            if (epoch != TransportEpoch || !NetworkAvailable)
                throw new TransportUnavailableException("网络已变化，未提交发送。");
            if (requireTrust && !Security.IsTrusted(deviceId, fingerprint))
                throw new SecureIdentity.TrustException("设备信任已撤销，未提交发送。");
        }

        internal bool RefreshSendTarget(Peer target, int epoch)
        {
            lock (gate)
            {
                if (!NetworkAvailable || epoch != transportEpoch) return false;
                Peer live = peers.Values.FirstOrDefault(candidate => candidate.Online &&
                    candidate.DeviceId == target.DeviceId && candidate.Fingerprint == target.Fingerprint);
                if (live == null) return false;
                target.Endpoint = live.Endpoint;
                target.Login = live.Login;
                return true;
            }
        }
        private void NotifyDelivery(ChatRecord record) { Action<ChatRecord> handler=DeliveryChanged;if(!disposed&&handler!=null)handler(record); }

        private long Next() { return Interlocked.Increment(ref sequence); }

        internal bool CanQueueText(Peer target)
        {
            return Settings.AutoRetryTransfers && Security != null && Security.IsTrusted(target.DeviceId, target.Fingerprint);
        }

        internal ChatRecord CreateWaitingText(Peer target, string text, ChatRecord reply)
        {
            if (!CanQueueText(target)) throw new IOException("设备信任或自动重试设置已变化，请重新发送。");
            if (String.IsNullOrWhiteSpace(text) || text.Contains("\0") || MessageText.AsFile(text))
                throw new ArgumentException("请输入有效的普通文本消息。");
            long packet = Security.NextMessageNumber();
            long reference = reply == null ? 0 : reply.Packet;
            bool outgoing = reply != null && reply.Outgoing;
            // 提交草稿之前执行与实际发送相同的严格报文编码校验。
            Protocol.EncodeReply(packet, Login, Host, Protocol.SendMessage | Protocol.SendCheck | Protocol.Utf8,
                text, null, Settings.DeviceId, null, Security.Fingerprint, outgoing ? Settings.DeviceId : target.DeviceId, reference);
            return new ChatRecord {
                Packet = packet, PeerId = target.Id, Outgoing = true, Time = DateTime.Now, Sender = Settings.Nickname,
                Text = text, TextRecipient = target.DeviceId + "/" + target.Fingerprint, State = ChatRecord.WaitingText,
                SendRetryCode = (int)SendRetry.Retryable,
                ReplyPacket = reference, ReplyOutgoing = outgoing, ReplySender = reply == null ? null : reply.Sender,
                ReplyPreview = reply == null ? null : reply.ReplySummary()
            };
        }

        internal bool HasPendingText(string peerId)
        {
            lock (gate) return pending.Values.Any(p => p.Record.PeerId == peerId && !p.Record.HasAttachments);
        }

        internal bool StopTextDelivery(ChatRecord known, string state)
        {
            TcpClient connecting;
            lock (gate)
            {
                Pending item;
                if (known.State == "已送达") return false;
                if (!pending.TryGetValue(known.Packet, out item)) return true;
                if (item.Record.PeerId != known.PeerId || item.Record.HasAttachments) return false;
                item.Canceled = true;
                item.Record.SetDelivery(state, SendRetry.Stopped);
                pending.Remove(known.Packet);
                connecting = item.ConnectingClient;
                item.ConnectingClient = null;
            }
            if (connecting != null) connecting.Close();
            return true;
        }
        private byte[] Encode(uint command, string body, string extra) {
            uint mode = command & 255;
            return Protocol.Encode(Next(), Login, Host, command | Protocol.Utf8, body, extra, Settings.DeviceId,
                mode == Protocol.Entry || mode == Protocol.AnswerEntry || mode == Protocol.Absence ? Settings.Avatar ?? "default" : null,
                Security==null ? null : Security.Fingerprint);
        }

        private void ReceiveLoop()
        {
            while (!disposed)
            {
                try
                {
                    IPEndPoint remote = new IPEndPoint(IPAddress.Any, 0);
                    byte[] bytes = udp.Receive(ref remote);
                    int epoch = TransportEpoch;
                    Packet packet;
                    if(!LoopbackOnly&&LanNetwork.Route(links,remote.Address)==null)continue;
                    if (!Protocol.TryParse(bytes, out packet)) continue;
                    if (IsSelf(packet, remote)) continue;
                    lock(gate)foreach(IPEndPoint target in probeCooldowns.Keys.Where(target=>target.Address.Equals(remote.Address)).ToArray())probeCooldowns.Remove(target);
                    var sender = packet.ReplyPort > 0 ? new IPEndPoint(remote.Address, packet.ReplyPort) : remote;
                    HandleInEpoch(packet, sender, false, epoch);
                }
                catch (ObjectDisposedException) { break; }
                catch (SocketException e) { if (!disposed) { Report("网络接收错误：" + e.Message); Thread.Sleep(100); } }
                catch (Exception e) { if (!disposed) Report("消息处理错误：" + e.Message); }
            }
        }
        private void Handle(Packet packet, IPEndPoint remote, bool secure=false)
        {
            HandleInEpoch(packet, remote, secure, TransportEpoch);
        }
        private void HandleInEpoch(Packet packet, IPEndPoint remote, bool secure, int epoch)
        {
            bool discovery = packet.Mode == Protocol.Entry || packet.Mode == Protocol.AnswerEntry || packet.Mode == Protocol.Absence || packet.Mode == Protocol.Exit;
            if (!discovery && !(secure && (packet.Mode == Protocol.SendMessage || packet.Mode == Protocol.ReleaseFiles))) return;
            if (packet.Mode == Protocol.ReleaseFiles)
            {
                if (!Security.IsTrusted(packet.DeviceId, packet.Fingerprint))
                {
                    if ((packet.Body ?? "").StartsWith("cancel:", StringComparison.Ordinal))
                        throw new IOException("附件取消通知所属设备已撤销信任。");
                    return;
                }
                if((packet.Body??"").StartsWith("stored:",StringComparison.Ordinal)) {
                    string[] fields=packet.Body.Substring(7).Split(':');long number;int id;
                    if(fields.Length!=3||!Int64.TryParse(fields[0],NumberStyles.None,CultureInfo.InvariantCulture,out number)||number<=0
                        ||!Int32.TryParse(fields[1],NumberStyles.None,CultureInfo.InvariantCulture,out id)||id<0||!SecureIdentity.ValidFingerprint(fields[2]))return;
                    lock(offerWriter) {
                        Offer offer;lock(gate)offers.TryGetValue(number+":"+id,out offer);
                        if(offer!=null&&!offer.Stored&&!offer.Canceled&&offer.DeviceId==packet.DeviceId&&offer.Fingerprint==packet.Fingerprint&&offer.Sha256==fields[2])
                            StoreOfferCompletion(offer);
                    }
                    return;
                }
                long messageId;
                int pausedFileId;
                if (Protocol.TryParsePause(packet.Body, out messageId, out pausedFileId))
                {
                    PauseOutgoingOffer(packet, messageId, pausedFileId, epoch);
                    return;
                }
                if ((packet.Body ?? "").StartsWith("cancel:", StringComparison.Ordinal))
                {
                    int? fileId;
                    if (!Protocol.TryParseCancellation(packet.Body, out messageId, out fileId)) return;
                    // 已配对设备可能在重启后的首轮发现前重投。沿用认证消息的联系人归属规则。
                    Peer sender = UpsertInEpoch(packet, remote, true, epoch);
                    if (sender == null) throw new IOException("无法接收该联系人的附件取消通知。");
                    if (fileId.HasValue)
                    {
                        Action<Peer, long, int> canceled = OfferFileCanceled;
                        if (canceled == null) throw new IOException("附件取消处理尚未就绪。");
                        canceled(sender, messageId, fileId.Value);
                    }
                    else
                    {
                        Action<Peer, long> canceled = OfferCanceled;
                        if (canceled == null) throw new IOException("附件取消处理尚未就绪。");
                        canceled(sender, messageId);
                    }
                    return;
                }
                int? rejectedFileId=null;
                if((packet.Body??"").StartsWith("reject:",StringComparison.Ordinal)) {
                    string[] fields=packet.Body.Substring(7).Split(':');int id;
                    if(fields.Length!=2||!Int64.TryParse(fields[0],NumberStyles.None,CultureInfo.InvariantCulture,out messageId)||messageId<=0
                        ||!Int32.TryParse(fields[1],NumberStyles.None,CultureInfo.InvariantCulture,out id)||id<0)return;
                    rejectedFileId=id;
                }
                else if (!Int64.TryParse(packet.Body, out messageId)) return;
                lock (offerWriter) {
                    List<KeyValuePair<string,Offer>> refused; Dictionary<string,Offer> remaining;
                    lock(gate){refused=offers.Where(pair=>pair.Value.Record.Packet==messageId && pair.Value.DeviceId==packet.DeviceId
                        && pair.Value.Fingerprint==packet.Fingerprint && (!rejectedFileId.HasValue||pair.Value.FileId==rejectedFileId.Value) && !IsOfferCompleted(pair.Value)).ToList();
                    if(refused.Count==0)return;
                    remaining=new Dictionary<string,Offer>(offers);
                    foreach(var entry in refused)remaining.Remove(entry.Key);}
                    var rejections=new HashSet<string>(refused.Select(entry=>entry.Key));
                    Dictionary<string,Offer> cancellations;lock(gate)cancellations=new Dictionary<string,Offer>(canceledOffers);
                    foreach(var entry in refused)cancellations[entry.Key]=entry.Value;
                    SaveOffers(remaining,cancellations,rejections);
                    foreach(var entry in refused) {
                        Offer offer=entry.Value;
                        TcpClient[] clients;long version;int percent;
                        lock(gate){offers.Remove(entry.Key);offer.Canceled=true;offer.TransferState="对方已拒绝";version=++offer.ProgressVersion;percent=offer.Percent;
                            clients=offer.ActiveClients.ToArray();offer.ActiveClients.Clear();offer.ActiveStreams.Clear();}
                        foreach(TcpClient client in clients)client.Close();
                        Transfer(offer,version,percent,"对方已拒绝");
                    }
                }
                return;
            }
            Peer peer = UpsertInEpoch(packet, remote, secure, epoch);
            if (peer == null && packet.Mode == Protocol.SendMessage) throw new IOException("无法接收该联系人的消息。");
            if (peer == null) return;
            if (packet.Mode == Protocol.Entry)
            {
                uint flags = Protocol.AnswerEntry | Protocol.CapUtf8 | Protocol.FileAttach | (peer.Utf8 ? Protocol.Utf8 : 0);
                try { Send(Encode(flags, Protocol.Field(Settings.Nickname), Protocol.Field(Settings.Group)), remote); } catch (SocketException) { }
            }
            if (packet.Mode != Protocol.SendMessage) return;
            string seenKey = peer.Id + ":" + packet.Number;
            lock (gate)
            {
                if (seen.ContainsKey(seenKey)) return;
                // 直连和反向同步可同时投递原号。另一条连接稍后再试，不能提前替正在落盘的一份确认。
                if (!receivingMessages.Add(seenKey)) throw new IOException("消息正在保存，请稍后重试。");
            }
            try
            {
                DeliverIncoming(peer, packet);
                lock (gate)
                {
                    if (seen.Count >= 8192) seen.Remove(seen.OrderBy(item => item.Value).First().Key);
                    seen[seenKey] = DateTime.UtcNow;
                }
            }
            finally
            {
                lock (gate) receivingMessages.Remove(seenKey);
            }
        }

        private void DeliverIncoming(Peer peer, Packet packet)
        {
            IncomingMessage message = new IncomingMessage
            {
                Peer = peer,
                Record = new ChatRecord
                {
                    Packet = packet.Number, PeerId = peer.Id, Sender = peer.Nickname,
                    Text = packet.Body, Time = DateTime.Now, Outgoing = false, State = "已收到"
                }
            };
            if (packet.ReplyPacket > 0 &&
                (packet.ReplyDeviceId == Settings.DeviceId || packet.ReplyDeviceId == peer.DeviceId))
            {
                message.Record.ReplyPacket = packet.ReplyPacket;
                message.Record.ReplyOutgoing = packet.ReplyDeviceId == Settings.DeviceId;
            }
            if ((packet.Command & Protocol.FileAttach) != 0) message.Files = Protocol.ParseFiles(packet.Extra);
            Action<IncomingMessage> handler = MessageReceived;
            if (handler == null) throw new IOException("消息接收尚未就绪，请稍后重试。");
            handler(message);
        }
        private void Complete(ChatRecord record, string state, SendRetry policy = SendRetry.Stopped)
        {
            lock (gate)
            {
                // 取消是本机的终态，晚到的切网或发送失败回调不能重新开启重发入口。
                if (record.Outgoing && (record.State == ChatRecord.SourceChanged ||
                    record.State == "已取消发送" && state != "已取消发送")) return;
                record.SetDelivery(state, policy);
            }
            NotifyDelivery(record);
        }
        internal bool CommitStoppedRetry(ChatRecord stopped, Func<bool> commit)
        {
            return CancelOutgoingCore(stopped.PeerId, stopped.Packet, stopped.State, true, false, stopped, commit);
        }

        private bool CancelOutgoingCore(string peerId, long packet, string knownState, bool notify,
            bool onlyUndelivered, ChatRecord stopped = null, Func<bool> commit = null)
        {
            Pending item = null;
            var socketsToClose = new List<TcpClient>();
            var notifiedTransfers = new List<Tuple<Offer, long, int>>();
            ChatRecord stateRecord = null;
            bool updateRecordState;
            Peer cancelPeer = null;
            lock (offerWriter)
            {
                if (stopped != null)
                {
                    lock (gate) MergeOfferResults(stopped);
                    if (!commit()) return false;
                }
                List<KeyValuePair<string, Offer>> selected;
                string effectiveState;
                lock (gate)
                {
                    Pending candidate;
                    if (pending.TryGetValue(packet, out candidate) && candidate.Record.PeerId == peerId &&
                        !candidate.Canceled && !candidate.Delivered) item = candidate;
                    if (stopped != null) BindStoppedOffers(stopped);
                    selected = offers.Where(entry => entry.Value.Record.PeerId == peerId &&
                        entry.Value.Record.Packet == packet && !entry.Value.Canceled &&
                        (stopped == null ? !IsOfferCompleted(entry.Value) : !entry.Value.Stored)).ToList();
                    if (item == null && selected.Count == 0) return stopped != null;
                    bool active = selected.Any(entry => entry.Value.ActiveClients.Count > 0);
                    string offerState = selected.Select(entry => entry.Value.Record.State).FirstOrDefault();
                    effectiveState = item != null ? item.Record.State : offerState;
                    if (item == null && offerState != "已送达" && !String.IsNullOrEmpty(knownState))
                        effectiveState = knownState;
                    if (onlyUndelivered && knownState == "已送达") return false;
                    if (onlyUndelivered && item == null && (!IsUnconfirmedState(effectiveState) || active)) return false;
                    if (notify && !onlyUndelivered && selected.Count > 0 && (stopped != null || active ||
                        effectiveState == "已送达" || selected.Any(entry => entry.Value.Percent > 0) ||
                        item != null && (item.Transmitting != 0 || item.Attempts > 0) || IsUnconfirmedState(effectiveState)))
                    {
                        Peer target = item != null ? item.Peer : peers.Values.FirstOrDefault(peer => peer.Id == peerId);
                        Offer grant = selected[0].Value;
                        cancelPeer = new Peer { DeviceId = grant.DeviceId, Fingerprint = grant.Fingerprint, Endpoint = null };
                        if (target != null && target.DeviceId == grant.DeviceId &&
                            target.Fingerprint == grant.Fingerprint && target.Endpoint != null)
                        {
                            cancelPeer.Endpoint = new IPEndPoint(target.Endpoint.Address, target.Endpoint.Port);
                            cancelPeer.Login = target.Login;
                            cancelPeer.Nickname = target.DisplayName;
                        }
                    }
                }
                if (selected.Count != 0 && stopped == null)
                {
                    // 普通取消仍以邀请快照为提交点，写失败时保留原授权与连接。
                    Dictionary<string, Offer> remaining, cancellations;
                    lock (gate)
                    {
                        remaining = new Dictionary<string, Offer>(offers);
                        cancellations = new Dictionary<string, Offer>(canceledOffers);
                    }
                    foreach (var entry in selected)
                    {
                        remaining.Remove(entry.Key);
                        cancellations[entry.Key] = entry.Value;
                    }
                    SaveOffers(remaining, cancellations);
                }
                lock (gate)
                {
                    if (item != null)
                    {
                        item.Canceled = true;
                        pending.Remove(packet);
                        if (item.ConnectingClient != null) socketsToClose.Add(item.ConnectingClient);
                        item.ConnectingClient = null;
                        stateRecord = item.Record;
                    }
                    foreach (var entry in selected)
                    {
                        Offer offer = entry.Value;
                        offer.Canceled = true;
                        offers.Remove(entry.Key);
                        socketsToClose.AddRange(offer.ActiveClients);
                        offer.ActiveClients.Clear();
                        offer.ActiveStreams.Clear();
                        long version = ++offer.ProgressVersion;
                        offer.TransferState = "已取消发送";
                        if (stopped != null)
                        {
                            var file = (stopped.Transfers ?? new FileTransferState[0]).FirstOrDefault(f => f.Id == offer.FileId);
                            if (file != null) offer.TransferState = CancellationState(file.Status);
                            offer.Record = stopped;
                            canceledOffers[entry.Key] = offer;
                        }
                        else if (notify) notifiedTransfers.Add(Tuple.Create(offer, version, offer.Percent));
                        if (stateRecord == null) stateRecord = offer.Record;
                    }
                    updateRecordState = stopped == null && (item != null || IsUnconfirmedState(effectiveState));
                    if (updateRecordState && stateRecord != null) stateRecord.SetDelivery("已取消发送", SendRetry.Stopped);
                }
                // 历史已提交的停止操作直接关闭授权，派生快照交给可重试的合并刷盘。
                if (stopped != null && selected.Count != 0) ScheduleDeliverySnapshot();
            }
            foreach (TcpClient client in socketsToClose)
            {
                try { client.Close(); }
                catch (SocketException error) { Report("关闭文件连接失败：" + error.Message); }
            }
            foreach (var entry in notifiedTransfers) Transfer(entry.Item1, entry.Item2, entry.Item3, "已取消发送");
            if (notify && updateRecordState && stateRecord != null) NotifyDelivery(stateRecord);
            if (cancelPeer != null) QueueRelease(cancelPeer, "cancel:" + packet.ToString(CultureInfo.InvariantCulture));
            return true;
        }
        public bool CancelOutgoing(string peerId,long packet,string knownState=null,bool notify=true) { return CancelOutgoingCore(peerId,packet,knownState,notify,false); }
        public bool CanCancelOutgoingFile(string peerId, long packet, int fileId)
        {
            lock (gate) { Offer offer; return offers.TryGetValue(packet + ":" + fileId, out offer) && offer.Record.PeerId == peerId && !offer.Canceled && !IsOfferCompleted(offer); }
        }
        public bool CancelOutgoingFile(string peerId, long packet, int fileId, string knownState = null,
            bool notify = true, bool onlyIfIdle = false)
        {
            Offer selected; Pending delivery = null; TcpClient connecting = null; TcpClient[] clients; Peer target; long version; bool ended;
            lock (offerWriter)
            {
                Dictionary<string, Offer> remaining;
                string key = packet + ":" + fileId;
                lock (gate)
                {
                    if (!offers.TryGetValue(key, out selected) || selected.Record.PeerId != peerId || selected.Canceled
                        || IsOfferCompleted(selected) || onlyIfIdle && selected.ActiveClients.Count > 0) return false;
                    remaining = new Dictionary<string, Offer>(offers); remaining.Remove(key);
                    Pending candidate;
                    if (pending.TryGetValue(packet, out candidate) && candidate.Record.PeerId == peerId && !candidate.Canceled && !candidate.Delivered) delivery = candidate;
                    ended = delivery != null && !remaining.Values.Any(o => o.Record.PeerId == peerId && o.Record.Packet == packet && !o.Canceled) && String.IsNullOrEmpty(delivery.Record.DisplayText());
                    Peer peer = delivery != null ? delivery.Peer : peers.Values.FirstOrDefault(p => p.Id == peerId);
                    target = new Peer { DeviceId = selected.DeviceId, Fingerprint = selected.Fingerprint };
                    if (peer != null && peer.DeviceId == target.DeviceId && peer.Fingerprint == target.Fingerprint) { target.Endpoint = peer.Endpoint; target.Nickname = peer.DisplayName; target.Login = peer.Login; }
                }
                // 撤销快照先提交，失败时保持原授权和其他文件的连接。
                var cancellations = new Dictionary<string, Offer>(canceledOffers);
                cancellations[key] = selected;
                SaveOffers(remaining, cancellations);
                lock (gate)
                {
                    offers.Remove(key); selected.Canceled = true; selected.TransferState = "已取消发送"; version = ++selected.ProgressVersion;
                    FileTransferState state = (selected.Record.Transfers ?? new FileTransferState[0]).FirstOrDefault(file => file.Id == fileId);
                    if (state != null) state.SetOutgoingProgress(selected.Percent, "已取消发送", 0);
                    clients = selected.ActiveClients.ToArray(); selected.ActiveClients.Clear(); selected.ActiveStreams.Clear();
                    if (ended) {
                        delivery.Canceled = true;
                        pending.Remove(packet);
                        connecting = delivery.ConnectingClient;
                        delivery.ConnectingClient = null;
                        delivery.Record.SetDelivery("已取消发送", SendRetry.Stopped);
                    }
                }
            }
            if (connecting != null) connecting.Close();
            foreach (TcpClient client in clients) client.Close();
            if (notify)
            {
                Transfer(selected, version, selected.Percent, "已取消发送");
                if (ended) NotifyDelivery(delivery.Record);
                QueueRelease(target, "cancel:" + packet.ToString(CultureInfo.InvariantCulture) + ":" + fileId.ToString(CultureInfo.InvariantCulture));
            }
            return true;
        }
        public bool CancelUndeliveredOutgoing(string peerId,long packet,string knownState,bool notify=false) { return CancelOutgoingCore(peerId,packet,knownState,notify,true); }
        public void CancelUndeliveredOutgoingForPeer(string peerId)
        {
            List<KeyValuePair<long,string>> messages;
            lock(gate) messages=pending.Values.Where(p=>p.Record.PeerId==peerId&&!p.Canceled
                &&!p.Delivered).Select(p=>new KeyValuePair<long,string>(p.Record.Packet,p.Record.State)).Concat(offers.Values.Where(o=>o.Record.PeerId==peerId&&!o.Canceled
                &&IsUnconfirmedState(o.Record.State)).Select(o=>new KeyValuePair<long,string>(o.Record.Packet,
                o.Record.State))).GroupBy(p=>p.Key).Select(g=>g.First()).ToList();
            foreach(KeyValuePair<long,string> message in messages)CancelUndeliveredOutgoing(peerId,message.Key,message.Value,false);
        }
        public ChatRecord SendContent(Peer peer, string text, IList<string> paths, string dataRoot)
        {
            return SendContent(peer, text, paths, dataRoot, null, TransportEpoch);
        }
        internal ChatRecord SendContent(Peer peer, string text, IList<string> paths, string dataRoot,
            Dictionary<string,string> relatives, int epoch, bool requireTrust = false,
            CancellationToken cancellation = default(CancellationToken), IProgress<TransferProgress> preparation = null,
            ChatRecord reply = null, Action<long> beforeCommit = null)
        {
            cancellation.ThrowIfCancellationRequested();
            if (!MessageText.AsFile(text))
                return SendMessage(peer, text, paths, null, relatives, epoch, requireTrust, cancellation,
                    preparation, reply, beforeCommit);
            RequireSecurePeer(peer.DeviceId,peer.Fingerprint);
            if (text.Length > MessageText.InputLimit || text.IndexOf('\0') >= 0) throw new ArgumentException("正文超过 1,048,576 个字符或含有空字符，请直接选择文件发送。");
            if (paths != null && paths.Count >= Protocol.MaxAttachmentsPerMessage) throw new ArgumentException("超长正文需要一个 TXT 附件位置，请最多选择 19 个其他文件。");
            string folder = Path.Combine(dataRoot, "text-offers"); Directory.CreateDirectory(folder);
            string generated = Path.Combine(folder, "消息-" + DateTime.Now.ToString("yyyyMMdd-HHmmss") + "-" + Guid.NewGuid().ToString("N").Substring(0, 8) + ".txt");
            // 只清理本功能生成、超过一天且没有有效邀请引用的副本，不触及用户附件。
            bool created = false;
            try
            {
                lock (gate)
                {
                    foreach (string old in Directory.GetFiles(folder, "消息-*.txt"))
                        try {
                            if (File.GetLastWriteTimeUtc(old) < DateTime.UtcNow.AddDays(-1) && !offers.Values.Any(o => o.Path == old && o.Expires > DateTime.UtcNow)) File.Delete(old);
                        } catch (IOException) { continue; } catch (UnauthorizedAccessException) { continue; }
                    byte[] bytes = new System.Text.UTF8Encoding(false, true).GetBytes(text);
                    if (Directory.GetFiles(folder).Sum(p => new FileInfo(p).Length) + bytes.Length > 64L * 1024 * 1024) throw new IOException("长文本缓存已达 64 MiB，请稍后重试或直接选择 TXT 文件发送。");
                    using (FileStream output = new FileStream(generated, FileMode.CreateNew, FileAccess.Write)) { created = true; output.Write(bytes, 0, bytes.Length); }
                }
                List<string> files = paths == null ? new List<string>() : new List<string>(paths); files.Add(generated);
                if (relatives != null) { relatives = new Dictionary<string,string>(relatives, StringComparer.OrdinalIgnoreCase); relatives[generated] = null; }
                return SendMessage(peer, "长文本已转为 TXT，打开附件查看完整内容。", files, null, relatives, epoch, requireTrust,
                    cancellation, preparation, reply, beforeCommit);
            }
            catch { if (created) lock (gate) File.Delete(generated); throw; }
        }
        public ChatRecord SendMessage(Peer peer, string text, IList<string> paths)
        {
            return SendMessage(peer, text, paths, null);
        }
        public ChatRecord SendReply(Peer peer,string text,IList<string> paths,ChatRecord reference){return SendMessage(peer,text,paths,null,null,null,false,CancellationToken.None,null,reference);}
        public List<ChatRecord> SendBatchContent(Peer peer,string text,IEnumerable<string> paths,string root,Action<ChatRecord,int,int> sent)
        {
            return SendBatchContent(peer, text, paths, root, sent, TransportEpoch);
        }
        internal List<ChatRecord> SendBatchContent(Peer peer, string text, IEnumerable<string> paths, string root,
            Action<ChatRecord,int,int> sent, int epoch, bool requireTrust = false,
            CancellationToken cancellation = default(CancellationToken), IProgress<TransferProgress> preparation = null,
            ChatRecord reply = null, List<SendBatch.Item> expanded = null, int submitted = 0, Action<long> beforeCommit = null)
        {
            int limit=Settings.BatchFileLimit;
            RequireSecurePeer(peer.DeviceId,peer.Fingerprint);
            if (expanded == null) expanded = SendBatch.Expand(paths, limit, cancellation);
            bool longText = submitted == 0 && MessageText.AsFile(text);
            if(longText&&expanded.Count>=limit)throw new IOException("超长正文需要一个 TXT 附件位置，请最多选择 "+(limit-1)+" 个文件。");
            CheckOfferCapacity(expanded.Count - submitted + (longText ? 1 : 0), null);
            CheckSendTarget(epoch,peer.DeviceId,peer.Fingerprint,requireTrust);
            VerifyPreparationPeer(peer, cancellation, requireTrust, epoch);
            List<ChatRecord> records=new List<ChatRecord>();
            for (int offset = submitted; offset < expanded.Count;)
            {
                TimeSpan deadline=clock.Elapsed+TimeSpan.FromSeconds(30);
                while(true){
                    cancellation.ThrowIfCancellationRequested();
                    CheckSendTarget(epoch,peer.DeviceId,peer.Fingerprint,true);
                    lock(gate){if(disposed)throw new IOException("连接已断开，已发邀请保留。");if(pending.Count<64)break;}
                    if (clock.Elapsed >= deadline) throw new TransportUnavailableException("等待对方确认超时，已发邀请保留。");
                    Thread.Sleep(25);
                }
                string body = offset == 0 ? text : "";
                int end = SendBatch.BatchEnd(expanded, offset, body);
                var batch = expanded.GetRange(offset, end - offset);
                ChatRecord record = SendContent(peer, body, batch.Select(f => f.Path).ToArray(), root,
                    batch.ToDictionary(f => f.Path, f => f.Relative, StringComparer.OrdinalIgnoreCase),
                    epoch, true, cancellation, preparation, offset == 0 ? reply : null, offset == 0 ? beforeCommit : null);
                records.Add(record);
                offset = end;
                sent(record, offset, expanded.Count);
            }
            return records;
        }
        public ChatRecord RetryMessage(Peer peer, ChatRecord original)
        {
            return RetryMessage(peer, original, TransportEpoch, false);
        }
        internal void RebindRetryRecord(ChatRecord snapshot,ChatRecord source) {
            lock(gate) {
                foreach(Offer offer in offers.Values)if(Object.ReferenceEquals(offer.Record,snapshot))offer.Record=source;
                Pending delivery;if(pending.TryGetValue(source.Packet,out delivery)&&Object.ReferenceEquals(delivery.Record,snapshot))delivery.Record=source;
            }
        }
        internal ChatRecord RetryMessage(Peer peer, ChatRecord original, int epoch, bool requireTrust,CancellationToken cancellation=default(CancellationToken),IProgress<TransferProgress> preparation=null)
        {
            lock (gate)
            {
                if (!original.CanRetryManually || original.StoppedOutgoingRetry || original.PeerId != peer.Id ||
                    pending.ContainsKey(original.Packet))
                    throw new InvalidOperationException("此消息正在发送或已送达。");
                if (original.TextRecipient != null && original.TextRecipient != peer.DeviceId + "/" + peer.Fingerprint)
                    throw new SecureIdentity.TrustException("原消息的目标设备身份已变化。");
            }
            string[] paths=original.Transfers!=null&&original.Transfers.Length>0?original.Transfers.Select(file=>file.LocalPath).ToArray():original.GetLocalFiles();
            string text = original.Transfers != null && original.Transfers.Length > 0 ? original.DisplayText() : original.ForwardText();
            return SendMessage(peer, text, paths, original,null,epoch,requireTrust,cancellation,preparation);
        }
        private ChatRecord SendMessage(Peer peer, string text, IList<string> paths, ChatRecord original,
            Dictionary<string,string> relatives = null, int? expectedEpoch = null, bool requireTrust = false,
            CancellationToken cancellation = default(CancellationToken), IProgress<TransferProgress> preparation = null,
            ChatRecord reply = null, Action<long> beforeCommit = null)
        {
            int epoch = expectedEpoch ?? TransportEpoch;
            if (String.IsNullOrWhiteSpace(text) && (paths == null || paths.Count == 0)) throw new ArgumentException("请先输入消息或选择文件。");
            if ((text ?? "").IndexOf('\0') >= 0) throw new ArgumentException("消息不能包含空字符。");
            if (paths != null && paths.Count > Protocol.MaxAttachmentsPerMessage) throw new ArgumentException("一次最多发送 20 个文件。");
            Pending delivery;
            // 发现报文可以更新联系人地址，但不能改变已发消息的接收者、ACK 或附件授权。
            lock (gate) delivery = new Pending(peer);
            if (original != null && original.TextRecipient != null)
            {
                if (original.TextRecipient != delivery.DeviceId + "/" + delivery.Fingerprint)
                    throw new SecureIdentity.TrustException("原消息的目标设备身份已变化。");
                requireTrust = true;
            }
            RequireSecurePeer(delivery.DeviceId,delivery.Fingerprint);
            requireTrust = requireTrust || Security.IsTrusted(delivery.DeviceId, delivery.Fingerprint);
            long number = original == null ? Security.NextMessageNumber() : original.Packet;
            List<Attachment> files = new List<Attachment>();
            Dictionary<string, Offer> additions = new Dictionary<string, Offer>();
            var canceledFileIds = new HashSet<int>();
            var completedFileIds = new HashSet<int>();
            var preparedPaths = new Dictionary<int,string>();
            if (original != null) lock (gate) {
                foreach (FileTransferState file in original.Transfers ?? new FileTransferState[0]) {
                    Offer canceled;
                    bool revoked = canceledOffers.TryGetValue(number + ":" + file.Id, out canceled) &&
                        canceled.Record.PeerId == original.PeerId;
                    if (revoked && canceled.Record.StoppedOutgoingRetry)
                        throw new InvalidOperationException("此消息正在发送、已取消或已送达。");
                    if (file.Status == "已取消发送" || file.Status == "对方已拒绝" || revoked)
                        canceledFileIds.Add(file.Id);
                }
            }
            var changedIds = new List<int>();
            Exception accessError = null;
            if (paths != null)
            {
                for (int id = 0; id < paths.Count; id++)
                {
                    cancellation.ThrowIfCancellationRequested();
                    string path = paths[id];
                    FileTransferState previous = original != null && original.Transfers != null && id < original.Transfers.Length
                        ? original.Transfers[id] : null;
                    if (previous != null && canceledFileIds.Contains(previous.Id)) continue;
                    Offer existing=null;
                    if(previous!=null)lock(gate)offers.TryGetValue(number+":"+previous.Id,out existing);
                    if(previous!=null&&(previous.Status=="对方已校验保存"||existing!=null&&IsOfferCompleted(existing)&&existing.DeviceId==delivery.DeviceId&&existing.Fingerprint==delivery.Fingerprint&&existing.Sha256==previous.Sha256)) {
                        completedFileIds.Add(previous.Id);preparedPaths[previous.Id]=path;
                        files.Add(new Attachment {
                            Id = previous.Id, Name = previous.Name, Size = previous.Size, Modified = previous.Modified,
                            Sha256 = previous.Sha256, RelativePath = previous.RelativePath
                        });
                        continue;
                    }
                    if (previous != null && !SecureIdentity.ValidFingerprint(previous.Sha256))
                    {
                        changedIds.Add(previous.Id);
                        continue;
                    }
                    FileInfo info;
                    FileStamp stamp;
                    string digest;
                    long changed;
                    try
                    {
                        if (String.IsNullOrEmpty(path)) throw new IOException("原附件不可访问，请重新选择文件。");
                        info = new FileInfo(Path.GetFullPath(path));
                        if (!info.Exists || !Protocol.SafeFileName(info.Name))
                            throw new IOException("文件不存在、文件名不安全或过长：" + info.Name);
                        using (var source = new FileStream(info.FullName, FileMode.Open, FileAccess.Read, FileShare.Read))
                        {
                            if (!FileStamp.Read(source, out stamp, out changed))
                                throw new IOException("无法核对原文件身份。",
                                    new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error()));
                            info.Refresh();
                            bool reuse = existing != null && !existing.Canceled && !existing.SourceMissing
                                && existing.Expires >= DateTime.UtcNow && existing.VerifiedSource.HasValue
                                && existing.VerifiedSource.Value.Same(stamp) && existing.Path == info.FullName
                                && existing.DeviceId == delivery.DeviceId && existing.Fingerprint == delivery.Fingerprint
                                && changed > 0 && existing.VerifiedChangeTime == changed && existing.Sha256 == previous.Sha256;
                            if (reuse) digest = existing.Sha256;
                            else if (HashOutgoingFile != (Func<string, string>)SecureIdentity.HashFile)
                                digest = HashOutgoingFile(info.FullName);
                            else digest = SecureIdentity.HashFile(info.FullName, cancellation, (read, total, speed) => {
                                if (preparation == null) return;
                                string label = "正在准备" + (paths.Count > 1 ? "（" + (id + 1) + "/" + paths.Count + "）" : "");
                                preparation.Report(new TransferProgress((int)(read * 100.0 / Math.Max(1, total)), speed, label));
                            });
                        }
                    }
                    catch (IOException error)
                    {
                        if (previous == null) throw;
                        accessError = accessError ?? error;
                        continue;
                    }
                    catch (UnauthorizedAccessException error)
                    {
                        if (previous == null) throw;
                        accessError = accessError ?? error;
                        continue;
                    }
                    if (previous != null && (previous.Name != info.Name || previous.Size != info.Length || previous.Sha256 != digest))
                    {
                        changedIds.Add(previous.Id);
                        continue;
                    }
                    Attachment file = new Attachment {
                        Id = previous==null?id:previous.Id, RelativePath=previous==null?null:previous.RelativePath, Name = info.Name, Size = info.Length, Modified = (long)(info.LastWriteTimeUtc - new DateTime(1970, 1, 1)).TotalSeconds,
                            Sha256=digest
                    };
                    files.Add(file);
                    preparedPaths[file.Id]=info.FullName;
                    if(relatives!=null)file.RelativePath=relatives[info.FullName];
                    additions[number + ":" + file.Id] = new Offer {
                        Path = info.FullName, Size = info.Length, Modified = info.LastWriteTimeUtc,
                            Expires = DateTime.UtcNow.AddDays(7), DeviceId=delivery.DeviceId,Fingerprint=delivery.Fingerprint,Sha256=file.Sha256,VerifiedSource=stamp,VerifiedChangeTime=changed
                    };
                }
            }
            // 同批可能同时有暂不可读和已改变的文件，后者会使原邀请永久无法重发。
            if (changedIds.Count > 0)
                throw new SourceChangedException("原附件已改变，请作为新附件发送。", changedIds.ToArray());
            if (accessError != null) throw accessError;
            if (String.IsNullOrWhiteSpace(text) && files.Count == 0) throw new InvalidOperationException("这条消息的附件已全部取消，无需重发。");
            uint command = Protocol.SendMessage | Protocol.SendCheck | Protocol.Utf8 | (files.Count > 0 ? Protocol.FileAttach : 0);
            long replyPacket=original!=null?original.ReplyPacket:reply==null?0:reply.Packet;
            bool replyOutgoing=original!=null?original.ReplyOutgoing:reply!=null&&reply.Outgoing;
            byte[] bytes = Protocol.EncodeReply(number, Login, Host, command, text, files.Count > 0 ? Protocol.FileList(files) : null, Settings.DeviceId,null,Security.Fingerprint,replyOutgoing?Settings.DeviceId:peer.DeviceId,replyPacket);
            string display = text ?? "";
            if (files.Count > 0) display += (display.Length > 0 ? "\n" : "") + "[文件] " + String.Join("、", files.Select(f => f.Name));
            ChatRecord record = new ChatRecord {
                Packet = number, PeerId = peer.Id, Sender = Settings.Nickname, Text = display, Time = DateTime.Now, Outgoing = true, State = "等待确认",
                SendRetryCode = (int)SendRetry.AwaitingAck,
                    LocalFiles = paths == null ? null : files.Select(file => preparedPaths[file.Id]).ToArray()
            };
            record.ReplyPacket=replyPacket;record.ReplyOutgoing=replyOutgoing;record.ReplySender=original!=null?original.ReplySender:reply==null?null:reply.Sender;record.ReplyPreview=original!=null?original.ReplyPreview:reply==null?null:reply.ReplySummary();
            record.HasAttachments = files.Count > 0; record.AttachmentNames = files.Select(f => f.Name).ToArray();
            record.Transfers = files.Select((f,index) => new FileTransferState {
                Id = f.Id, Name = f.Name, Size = f.Size, Modified=f.Modified,Sha256=f.Sha256,RelativePath=f.RelativePath,Status = "等待对方接收", LocalPath = record.LocalFiles[index]
            }).ToArray();
            FileTransferState[] retryTransfers = null;
            foreach(FileTransferState file in record.Transfers)if(completedFileIds.Contains(file.Id)){file.Percent=100;file.Status="对方已校验保存";}
            if (original != null)
            {
                retryTransfers = original.Transfers == null || original.Transfers.Length == 0 ? record.Transfers : original.Transfers.Select(old => {
                    FileTransferState fresh = record.Transfers.FirstOrDefault(file => file.Id == old.Id);
                    if (fresh != null) return fresh;
                    Offer ended;string state=old.Status;
                    lock(gate)if(canceledOffers.TryGetValue(number+":"+old.Id,out ended))state=ended.TransferState;
                    FileTransferState canceled = old.Copy();
                    canceled.SetOutgoingProgress(old.Percent, CancellationState(state), 0);
                    return canceled;
                }).ToArray();
                record = original;
            }
            foreach (Attachment file in files) { Offer offer;if(additions.TryGetValue(number+":"+file.Id,out offer)){offer.Record=record;offer.FileId=file.Id;} }
            lock (files.Count == 0 ? gate : offerWriter)
            {
                Dictionary<string,Offer> nextOffers=null;HashSet<string> trim=null;
                lock(gate){
                if (disposed || udp == null) throw new TransportUnavailableException("尚未连接局域网。");
                CheckSendTarget(epoch, delivery.DeviceId, delivery.Fingerprint, requireTrust);
                cancellation.ThrowIfCancellationRequested();
                if (original != null && (original.RetryInvalidated || pending.ContainsKey(original.Packet) || !original.CanRetryManually))
                    throw new InvalidOperationException("此消息正在发送、已取消或已送达。");
                if (original != null && additions.Any(item => canceledOffers.ContainsKey(item.Key) ||
                    (original.Transfers ?? new FileTransferState[0]).Any(file => file.Id == item.Value.FileId && (file.Status == "已取消发送"||file.Status=="对方已拒绝"))))
                    throw new InvalidOperationException("附件已取消，请重新重试其余内容。");
                if (pending.Count >= 256) throw new InvalidOperationException("等待送达的消息过多，请等待对方上线后继续。");
                if(additions.Count!=0){
                    if(original!=null)foreach(var key in additions.Keys.ToArray()){
                        Offer known;if(offers.TryGetValue(key,out known)&&IsOfferCompleted(known)&&known.DeviceId==delivery.DeviceId&&known.Fingerprint==delivery.Fingerprint&&known.Sha256==additions[key].Sha256){
                            additions.Remove(key);var file=retryTransfers.First(value=>value.Id==known.FileId);file.Percent=100;file.Status=known.TransferState;
                        }
                    }
                    trim=CapacityRemovals(additions.Count,additions.Keys);nextOffers=new Dictionary<string,Offer>(offers);
                    foreach(string key in trim)nextOffers.Remove(key);foreach(var item in additions)nextOffers[item.Key]=item.Value;
                }
                }
                // 首批的草稿交接必须先落盘，正式历史提交后即使 UI 未回调也能识别已提交草稿。
                if (beforeCommit != null) beforeCommit(number);
                if(nextOffers!=null)SaveOffers(nextOffers);
                if (original == null && CommitOutgoing != null)
                {
                    // 只有新消息需要建立历史行。此时尚未对网络发送线程开放。
                    try { CommitOutgoing(record); }
                    catch (Exception failure)
                    {
                        if (nextOffers != null)
                        {
                            try { SaveOffers(); }
                            catch (Exception rollback)
                            {
                                throw new IOException("记录和邀请回退均失败，请检查存储空间和权限。",
                                    new AggregateException(failure, rollback));
                            }
                        }
                        throw new IOException("发送记录未保存，请检查存储空间和权限。", failure);
                    }
                }
                lock(gate){
                if(trim!=null)foreach(string key in trim)offers.Remove(key);
                if (retryTransfers != null) record.Transfers = retryTransfers;
                record.SetDelivery("等待确认", SendRetry.AwaitingAck);
                if(original!=null)original.RetrySubmitted=true;
                foreach (var item in additions) offers[item.Key] = item.Value;
                delivery.Bytes = bytes; delivery.Record = record; delivery.Last = DateTime.MinValue; delivery.Attempts = 0;
                delivery.RequireTrust = requireTrust;
                pending[number] = delivery;}
            }
            SchedulePending();
            return record;
        }
    }
}
