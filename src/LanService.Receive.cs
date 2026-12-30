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
        private const int BatchFileLimit = 64, BatchFileIdleMilliseconds = 1500, BatchRequestMilliseconds = 3000;
        private const int RetryReadTimeoutMilliseconds = 12000;
        private readonly object downloadGate = new object();
        private long downloadDeadline;
        private int downloadRate, downloadEpoch;

        // 每个槽只预订一小段时间，避免低速时某个文件长时间独占总额度。等待不持有网络锁。
        private void PaceDownload(int bytes, int epoch, CancellationToken cancel)
        {
            int rate = Settings.DownloadLimitKiB;
            if (rate == 0) return;
            long deadline;
            long frequency = System.Diagnostics.Stopwatch.Frequency;
            lock (downloadGate)
            {
                long now = System.Diagnostics.Stopwatch.GetTimestamp();
                if (downloadRate != rate || downloadEpoch != epoch)
                {
                    downloadDeadline = now;
                    downloadRate = rate;
                    downloadEpoch = epoch;
                }
                long cost = (long)Math.Ceiling(bytes * (double)frequency / (rate * 1024L));
                deadline = Math.Max(now - frequency / 50, downloadDeadline) + cost;
                downloadDeadline = deadline;
                if (deadline - now < frequency / 100) return;
            }
            while (Settings.DownloadLimitKiB == rate)
            {
                cancel.ThrowIfCancellationRequested();
                if (epoch != TransportEpoch) throw new TransportUnavailableException("网络已变化，请重新接收。");
                long remaining = deadline - System.Diagnostics.Stopwatch.GetTimestamp();
                if (remaining <= 0) return;
                int delay = (int)Math.Min(50, Math.Ceiling(remaining * 1000.0 / frequency));
                if (cancel.WaitHandle.WaitOne(delay)) cancel.ThrowIfCancellationRequested();
            }
        }
        private sealed class FileConnection
        {
            internal TcpClient Client;
            internal SslStream Stream;
            internal string DeviceId, Fingerprint;
            internal IPEndPoint Endpoint;
            internal int Epoch, Files;
            internal TimeSpan IdleSince;
            internal Timer IdleTimer;
        }
        private readonly List<FileConnection> idleFileConnections = new List<FileConnection>();
        internal Action<long> VerificationRead = null;
        internal Func<string, long> ReceiveAvailableSpace = path => StorageProbe.AvailableSpace(Path.GetDirectoryName(path));
        private readonly Dictionary<string,long> receiveReservations = new Dictionary<string,long>();
        private readonly Dictionary<TcpClient,string> fileBatchPeers = new Dictionary<TcpClient,string>();

        private FileConnection CreateFileConnection(TcpClient client, SslStream stream, Peer peer)
        {
            FileConnection channel=new FileConnection{Client=client,Stream=stream,DeviceId=peer.DeviceId,Fingerprint=peer.Fingerprint,
                Endpoint=(IPEndPoint)client.Client.RemoteEndPoint,Epoch=TransportEpoch};
            channel.IdleTimer=new Timer(_=>{lock(gate)if(idleFileConnections.Contains(channel)&&
                (clock.Elapsed-channel.IdleSince).TotalMilliseconds>=BatchFileIdleMilliseconds)CloseFileConnection(channel);},null,Timeout.Infinite,Timeout.Infinite);
            lock(gate)fileBatchPeers[client]=peer.DeviceId;
            return channel;
        }

        private void CloseFileConnection(FileConnection channel)
        {
            if (channel == null) return;
            lock (gate)
            {
                idleFileConnections.Remove(channel);
                if (channel.IdleTimer != null) channel.IdleTimer.Dispose();
                channel.Client.Close();
                try { channel.Stream.Dispose(); } catch (IOException) { }
                ReleaseConnection(channel.Client); fileBatchPeers.Remove(channel.Client);
            }
        }
        private void CloseFileBatches(string deviceId)
        {
            lock (gate)
            {
                foreach (TcpClient client in fileBatchPeers.Where(item => deviceId == null || item.Value == deviceId).Select(item => item.Key).ToList()) client.Close();
                foreach(FileConnection channel in idleFileConnections.Where(c=>deviceId==null||c.DeviceId==deviceId).ToArray())CloseFileConnection(channel);
            }
        }
        private FileConnection TakeFileConnection(Peer peer)
        {
            lock (gate)
            {
                foreach(FileConnection channel in idleFileConnections.ToArray())
                {
                    if(disposed||channel.Epoch!=transportEpoch||!channel.Client.Connected||!Security.IsTrusted(channel.DeviceId,channel.Fingerprint)||
                        (clock.Elapsed-channel.IdleSince).TotalMilliseconds>=BatchFileIdleMilliseconds){CloseFileConnection(channel);continue;}
                    if(channel.DeviceId!=peer.DeviceId||channel.Fingerprint!=peer.Fingerprint||!channel.Endpoint.Equals(peer.Endpoint))continue;
                    idleFileConnections.Remove(channel);channel.IdleTimer.Change(Timeout.Infinite,Timeout.Infinite);return channel;
                }
                return null;
            }
        }
        private void ReturnFileConnection(FileConnection channel, CancellationToken cancel)
        {
            lock (gate)
            {
                if (disposed || cancel.IsCancellationRequested || channel.Files >= BatchFileLimit || channel.Epoch != transportEpoch ||
                    !channel.Client.Connected || !Security.IsTrusted(channel.DeviceId, channel.Fingerprint)) { CloseFileConnection(channel); return; }
                while(idleFileConnections.Count>=Settings.ConcurrentReceiveLimit)CloseFileConnection(idleFileConnections[0]);
                idleFileConnections.Add(channel);
                channel.IdleSince=clock.Elapsed;
                channel.IdleTimer.Change(BatchFileIdleMilliseconds, Timeout.Infinite);
            }
        }
        private void SendReleaseFiles(Peer peer, string body)
        {
            DeliverRelease(peer, body, null, TransportEpoch);
        }
        public void RejectFiles(Peer peer, long packet, int? fileId = null, Action confirmed = null, string noticeKey = null)
        {
            if(fileId.HasValue&&fileId.Value<0)throw new ArgumentOutOfRangeException("fileId");
            string body = packet.ToString(CultureInfo.InvariantCulture);
            if(fileId.HasValue)body="reject:"+body+":"+fileId.Value.ToString(CultureInfo.InvariantCulture);
            Peer snapshot = new Peer {
                Endpoint = new IPEndPoint(peer.Endpoint.Address, peer.Endpoint.Port), DeviceId = peer.DeviceId, Fingerprint = peer.Fingerprint, Login = peer.Login,
                Nickname = peer.DisplayName
            };
            RequireSecurePeer(snapshot.DeviceId,snapshot.Fingerprint);
            CancelPendingPause(snapshot, packet, fileId);
            QueueRelease(snapshot, body, confirmed, noticeKey);
        }
        public Task<string> ReceiveFileAsync(Peer peer, long packet, Attachment file, string destination, IProgress<int> progress, CancellationToken cancel,
            bool renameOnCollision = false, IProgress<TransferProgress> details = null, Func<bool> keepPartial = null, bool requireTrust = false)
        {
            RequireSecurePeer(peer.DeviceId,peer.Fingerprint);
            CancelPendingPause(peer, packet, file.Id);
            return Task.Factory.StartNew(()=>ReceiveSecureFile(peer,packet,file,destination,progress,cancel,renameOnCollision,details,keepPartial,requireTrust),cancel,TaskCreationOptions.LongRunning,TaskScheduler.Default);
        }
        public static string PartialPath(Peer peer, long packet, Attachment file, string destination)
        {
            string path = Path.GetFullPath(destination);
            string identity = (peer.DeviceId??peer.Id) + "\n" + peer.Fingerprint + "\n" + packet + "\n" + file.Id + "\n" + file.Size + "\n" + file.Sha256 + "\n" + path.ToUpperInvariant();
            return NamedPartial(identity,path);
        }
        private static string LegacyPartial(Peer peer,long packet,Attachment file,string path) {
            return NamedPartial(peer.Id + "\n" + peer.Host + "\n" + packet + "\n" + file.Id + "\n" + file.Name + "\n" + file.Size + "\n" + file.Modified + "\n" + path.ToUpperInvariant(),path);
        }
        private static string NamedPartial(string identity,string path) {
            using (SHA256 sha = SHA256.Create())
                return Path.Combine(Path.GetDirectoryName(path), ".feiq-" + BitConverter.ToString(sha.ComputeHash(System.Text.Encoding.UTF8.GetBytes(identity))).Replace("-", "") + ".part");
        }
        private sealed class ReceiveLease : IDisposable
        {
            internal readonly SemaphoreSlim Semaphore = new SemaphoreSlim(1,1);
            internal string Key;
            internal int Users;
            internal void ReleaseUser()
            {
                lock(receiveLockGate)if(--Users==0){receiveLocks.Remove(Key);Semaphore.Dispose();}
            }
            public void Dispose() { ReleaseUser(); }
        }
        private static ReceiveLease ReceiveLock(string path)
        {
            string key=Path.GetFullPath(path);
            lock(receiveLockGate){ReceiveLease target;if(!receiveLocks.TryGetValue(key,out target)){target=new ReceiveLease{Key=key};receiveLocks.Add(key,target);}target.Users++;return target;}
        }
        internal static void DiscardPartial(Peer peer,long packet,Attachment file,string root,IEnumerable<string> registered=null) {
            string path=SendBatch.DestinationPath(root,file);
            using(ReceiveLease target=ReceiveLock(PartialPath(peer,packet,file,path))) {
            if(!target.Semaphore.Wait(0))throw new IOException("接收任务尚未释放断点。");
            try {
                ReceiveStorage.DeletePartialAndEmptyParents(root,PartialPath(peer,packet,file,path),file.RelativePath);
                if(!String.IsNullOrEmpty(peer.Host))ReceiveStorage.DeletePartialAndEmptyParents(root,LegacyPartial(peer,packet,file,path),file.RelativePath);
                if(registered!=null)foreach(string part in registered)ReceiveStorage.DeletePartialAndEmptyParents(root,part,file.RelativePath);
            } finally {target.Semaphore.Release();}
            }
        }
        private string ReceiveSecureFile(Peer peer,long packet,Attachment file,string destination,IProgress<int> progress,CancellationToken cancel,bool rename,
            IProgress<TransferProgress> details,Func<bool> keepPartial,bool requireTrust)
        {
            if(!Protocol.SafeFileName(file.Name)||file.Size<0||!SecureIdentity.ValidFingerprint(file.Sha256))throw new IOException("文件元数据或校验值无效。");
            string path=Path.GetFullPath(destination),part=PartialPath(peer,packet,file,path);
            bool owned=false,revoked=false;
            bool reuseConnection=false;
            bool borrowedConnection=false;
            FileConnection channel=null;
            TcpClient connection=null;
            SslStream directStream=null;
            PendingDownload pd=null;
            ReceiveLease targetLock=ReceiveLock(part);
            try { targetLock.Semaphore.Wait(cancel); }
            catch { targetLock.Dispose();throw; }
            string legacy=String.IsNullOrEmpty(peer.Host)?null:LegacyPartial(peer,packet,file,path);
            lock(ReceiveStorage.ActivePartials){ReceiveStorage.ActivePartials.Add(part);if(legacy!=null)ReceiveStorage.ActivePartials.Add(legacy);}
            CancellationTokenRegistration activeCancellation=cancel.Register(()=>{
                if(connection!=null)try{connection.Close();}catch(ObjectDisposedException){}
                if(pd!=null) {
                    if(pd.DirectClient!=null)try{pd.DirectClient.Close();}catch(ObjectDisposedException){}
                    if(pd.PushedClient!=null)try{pd.PushedClient.Close();}catch(ObjectDisposedException){}
                }
            });
            try {
                if(!rename&&(File.Exists(path)||Directory.Exists(path)))throw new IOException("目标已存在，不会覆盖。");
                cancel.ThrowIfCancellationRequested();
                if(!File.Exists(part)&&legacy!=null) {
                    if(File.Exists(legacy)&&(File.GetAttributes(legacy)&FileAttributes.ReparsePoint)==0)File.Move(legacy,part);
                }
                using(FileStream output=new FileStream(part,FileMode.OpenOrCreate,FileAccess.ReadWrite,FileShare.None)) {
                    owned=true;if((File.GetAttributes(part)&FileAttributes.ReparsePoint)!=0)throw new IOException("断点文件不能是链接。");
                    if(output.Length>file.Size)output.SetLength(0);long offset=output.Length;output.Position=offset;
                    lock(gate) {
                        long available=ReceiveAvailableSpace(path)-16L*1024*1024;
                        foreach(var reservation in receiveReservations)if(String.Equals(Path.GetPathRoot(reservation.Key),Path.GetPathRoot(part),StringComparison.OrdinalIgnoreCase))available-=reservation.Value;
                        if(file.Size-offset>available)throw new IOException("接收空间不足，已计入其他正在接收的文件。");
                        receiveReservations[part]=file.Size-offset;
                    }
                    channel=TakeFileConnection(peer);
                    borrowedConnection=channel!=null;
                    int receiveEpoch=TransportEpoch;
                    string[] response;
                    while(true) {
                        cancel.ThrowIfCancellationRequested();
                        if(receiveEpoch!=TransportEpoch)throw new IOException("网络已变化，请重新接收。");
                        pd=new PendingDownload(peer.DeviceId,peer.Fingerprint,packet,file.Id,offset);
                        pd.RequireTrust=requireTrust;
                        PendingDownload activePd=pd;
                        if(channel!=null) {
                            connection=channel.Client;directStream=channel.Stream;pd.DirectClient=connection;pd.Claimed=1;
                        } else {
                            lock(gate)pendingDownloads.Add(pd);
                            Task.Delay(150).ContinueWith(_=>{
                                if(activePd.Claimed==0&&!disposed)
                                    try{Send(Encode(Protocol.Entry|Protocol.CapUtf8|Protocol.FileAttach,Protocol.Field(Settings.Nickname),Protocol.Field(Settings.Group)),peer.Endpoint);}catch{}
                            },TaskScheduler.Default);
                        }
                        TimeSpan waitUntil=clock.Elapsed+TimeSpan.FromSeconds(8);
                        Exception connectError=null;
                        if(channel==null)try {
                            connection=SecureConnect(peer.Endpoint,c=>{activePd.DirectClient=c;RegisterConnectionFingerprint(c,peer.Fingerprint);if(cancel.IsCancellationRequested)c.Close();},ConnectionClass.Data);
                            directStream=Security.Client(connection,peer.Fingerprint);
                            Packet remote=AuthenticateSecureClient(directStream,peer.DeviceId,peer.Fingerprint,peer.DisplayName,false,requireTrust);
                            VerifyInEpoch(remote, peer.Endpoint, receiveEpoch);
                            if(Interlocked.CompareExchange(ref pd.Claimed,1,0)==0) {
                                lock(gate)pendingDownloads.Remove(pd);
                                if(remote.BatchFiles)channel=CreateFileConnection(connection,directStream,peer);
                            } else {
                                try{directStream.Dispose();}catch{}directStream=null;
                                try{connection.Close();}catch{}ReleaseConnection(connection);connection=null;
                            }
                        } catch(Exception e) {
                            connectError=e is AggregateException?e.GetBaseException():e;
                            if(directStream!=null){try{directStream.Dispose();}catch{}directStream=null;}
                            if(connection!=null){try{connection.Close();}catch{}ReleaseConnection(connection);connection=null;}
                        }
                        if(directStream==null) {
                            pd.DirectClient=null;
                            pd.DirectFailed=true;
                            cancel.ThrowIfCancellationRequested();
                            string msg=connectError==null?null:connectError.Message;
                            if(connectError is SecureIdentity.TrustException||connectError is System.Security.Authentication.AuthenticationException||connectError is ConnectionCapacityException
                                ||msg=="回环模式禁止连接局域网。"||msg=="目标不在当前物理局域网内。")throw connectError;
                            while(pd.PushedStream==null&&HeartbeatRetry>=TimeSpan.FromSeconds(1)&&clock.Elapsed<waitUntil) {
                                cancel.ThrowIfCancellationRequested();
                                if(disposed)throw new ObjectDisposedException("LanService");
                                if(pd.Ready.Wait(100,cancel))break;
                            }
                            if(pd.PushedStream==null)throw connectError??new IOException("加密连接超时。");
                        }
                        if(directStream==null)response=SecureIdentity.ReadText(pd.PushedStream,256).Split('\n');
                        else {
                            byte[] request=Protocol.Encode(Next(),Login,Host,Protocol.GetFile|Protocol.Utf8,
                                packet.ToString("x")+":"+file.Id.ToString("x")+":"+offset.ToString("x")+":",null,Settings.DeviceId,null,Security.Fingerprint);
                            cancel.ThrowIfCancellationRequested();
                            try {
                                SecureIdentity.WriteText(directStream,"F\n"+Port);SecureIdentity.WriteFrame(directStream,request);
                                response=SecureIdentity.ReadText(directStream,256).Split('\n');break;
                            } catch(IOException error) {
                                if(!borrowedConnection||cancel.IsCancellationRequested||channel.Epoch!=TransportEpoch||!Security.IsTrusted(peer.DeviceId,peer.Fingerprint)
                                    ||!(error is EndOfStreamException||error.GetBaseException() is SocketException))throw;
                                // 回到完整建连路径，重新登记反向 P，单向可达时也能完成这一次重试。
                                borrowedConnection=false;CloseFileConnection(channel);channel=null;
                                directStream=null;connection=null;
                                lock(gate)pendingDownloads.Remove(pd);
                                pd.Done.Set();
                                continue;
                            }
                        }
                        break;
                    }
                    SslStream stream=directStream??pd.PushedStream;
                    {
                        if (response.Length == 1 && response[0] == "REVOKED") { revoked = true; throw new OfferRevokedException(); }
                        if(response.Length!=3||response[0]!="OK"||response[1]!=file.Size.ToString(CultureInfo.InvariantCulture)||response[2]!=file.Sha256)throw new IOException("发送方文件信息已变化。");
                        int initialPercent=(int)(offset*100.0/Math.Max(1,file.Size));
                        if(progress!=null)progress.Report(initialPercent);
                        if(details!=null)details.Report(new TransferProgress(initialPercent,0));
                        byte[] buffer=new byte[65536];long received=offset;TransferRate rate=new TransferRate(offset);var timer=System.Diagnostics.Stopwatch.StartNew();
                        using(SHA256 sha=SHA256.Create()) {
                        bool retryOnStall = Settings.AutoRetryTransfers && received < file.Size;
                        int previousTimeout = stream.ReadTimeout;
                        if (retryOnStall) stream.ReadTimeout = RetryReadTimeoutMilliseconds;
                        while(received<file.Size){
                            cancel.ThrowIfCancellationRequested();
                            int rateLimit = Settings.DownloadLimitKiB;
                            int chunk = rateLimit == 0 ? buffer.Length : Math.Min(buffer.Length, rateLimit * 64);
                            int count = stream.Read(buffer, 0, (int)Math.Min(chunk, file.Size - received));
                            if (count == 0) throw new TransportUnavailableException("传输中断，已保留断点。");
                            PaceDownload(count, receiveEpoch, cancel);
                            output.Write(buffer,0,count);
                            if(offset==0)sha.TransformBlock(buffer,0,count,null,0);
                            received+=count;
                            lock(gate)receiveReservations[part]=file.Size-received;
                            bool sampled=rate.Update(received,timer.Elapsed.TotalMilliseconds);
                            if(sampled){
                                int percent=(int)(received*100.0/Math.Max(1,file.Size));
                                if(progress!=null)progress.Report(percent);
                                if(details!=null)details.Report(new TransferProgress(percent,rate.BytesPerSecond));
                            }
                        }
                        if (retryOnStall) stream.ReadTimeout = previousTimeout;
                        output.Flush(true);if(details!=null)details.Report(new TransferProgress(100,0,"正在校验"));
                        if(offset>0) {
                            output.Position=0;int count;long checkedBytes=0;timer.Restart();
                            while((count=output.Read(buffer,0,buffer.Length))>0) {
                                cancel.ThrowIfCancellationRequested();sha.TransformBlock(buffer,0,count,null,0);checkedBytes+=count;
                                if(VerificationRead!=null)VerificationRead(count);
                                if(details!=null&&(timer.ElapsedMilliseconds>=250||checkedBytes==file.Size)){details.Report(new TransferProgress(100,0,"正在校验 "+(int)(checkedBytes*100.0/Math.Max(1,file.Size))+"%"));timer.Restart();}
                            }
                        }
                        sha.TransformFinalBlock(buffer,0,0);string hash=BitConverter.ToString(sha.Hash).Replace("-","").ToLowerInvariant();
                        if(hash!=file.Sha256){output.SetLength(0);throw new IOException("文件校验失败，已清除错误断点，请重新接收。");}
                        }
                    }
                }
                cancel.ThrowIfCancellationRequested();string original=path;int suffix=0;
                lock(ReceiveStorage.ActivePartials)while(true){
                    try{
                        File.Move(part,path);
                        break;
                    }
                    catch(IOException){
                        if(!rename||(!File.Exists(path)&&!Directory.Exists(path))||++suffix>10000)throw;
                        path=Path.Combine(Path.GetDirectoryName(original),Path.GetFileNameWithoutExtension(original)+" ("+suffix+")"+Path.GetExtension(original));
                    }
                }
                if (CommitReceivedFile != null) CommitReceivedFile(peer, packet, file, path);
                CancelPendingPause(peer, packet, file.Id);
                SslStream finalStream=directStream??pd.PushedStream;
                // 正式文件移动成功后，本地保存不可被远端确认失败改写；异常连接不再复用。
                try {
                    SecureIdentity.WriteText(finalStream,"STORED\n"+file.Sha256);
                    if(channel!=null) {
                        string boundary=SecureIdentity.ReadText(finalStream,16);
                        if(boundary!="NEXT"&&boundary!="DONE")throw new IOException("批量文件边界确认无效，连接已丢弃。");
                        channel.Files++;reuseConnection=boundary=="NEXT";
                    } else QueueRelease(peer,"stored:"+packet+":"+file.Id+":"+file.Sha256);
                }
                catch(IOException){QueueRelease(peer,"stored:"+packet+":"+file.Id+":"+file.Sha256);Report("文件已校验保存，远端确认待自动同步；连接已丢弃。");}
                catch(ObjectDisposedException){QueueRelease(peer,"stored:"+packet+":"+file.Id+":"+file.Sha256);Report("文件已校验保存，远端确认待自动同步；连接已丢弃。");}
                if(progress!=null)progress.Report(100);return path;
            } catch(Exception){if(cancel.IsCancellationRequested)throw new OperationCanceledException(cancel);throw;}
            finally {
                activeCancellation.Dispose();
                lock(gate)receiveReservations.Remove(part);
                if(pd!=null){lock(gate)pendingDownloads.Remove(pd);pd.Done.Set();
                    if(pd.PushedStream!=null)try{pd.PushedStream.Dispose();}catch(IOException){}
                    if(pd.PushedClient!=null){pd.PushedClient.Close();ReleaseConnection(pd.PushedClient);}
                }
                if(channel!=null) {
                    if(reuseConnection)ReturnFileConnection(channel,cancel);else CloseFileConnection(channel);
                    directStream=null;connection=null;
                }
                if(directStream!=null)try{directStream.Dispose();}catch{}
                if(connection!=null){try{connection.Close();}catch{}ReleaseConnection(connection);}
                try{
                    if(owned&&File.Exists(part)&&(revoked||cancel.IsCancellationRequested&&!(keepPartial!=null&&keepPartial())
                        ||new FileInfo(part).Length==0))File.Delete(part);
                }
                finally{
                    lock(ReceiveStorage.ActivePartials){ReceiveStorage.ActivePartials.Remove(part);if(legacy!=null)ReceiveStorage.ActivePartials.Remove(legacy);}
                    targetLock.Semaphore.Release();targetLock.Dispose();
                }
            }
        }
    }
}
