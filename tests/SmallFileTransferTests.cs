using System;
using System.Collections;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using Control = System.Windows.Forms.Control;
using Application = System.Windows.Forms.Application;
using WindowsFormsSynchronizationContext = System.Windows.Forms.WindowsFormsSynchronizationContext;
using FeiqLight;

namespace FeiqLight.Tests
{
    public static class SmallFileTransferTests
    {
        private const string AId="11111111111111111111111111111111",BId="22222222222222222222222222222222";
        private static int passed,failed;
        private static object Field(object value,string name) { return value.GetType().GetField(name,BindingFlags.Instance|BindingFlags.Public|BindingFlags.NonPublic).GetValue(value); }
        private static object Idle(LanService node) { lock(Field(node,"gate"))return ((IEnumerable)Field(node,"idleFileConnections")).Cast<object>().FirstOrDefault(); }
        private static void Check(bool value,string reason) { if(!value)throw new Exception(reason); }
        private static void Wait(Func<bool> condition,string reason)
        {
            Stopwatch timing=Stopwatch.StartNew();
            while(!condition()) {if(timing.ElapsedMilliseconds>10000)throw new Exception(reason);Thread.Sleep(5);}
        }
        private static LanService Node(string root,string id,bool start=true)
        {
            var node=new LanService(new AppSettings{DeviceId=id,ReceiveFolder=root},LoopbackPorts.Chat(),true,"wp5-"+id.Substring(0,2));
            try {node.ConfigureSecurity(root,(name,code)=>true);if(start)node.Start();return node;}catch{node.Dispose();throw;}
        }
        private static Peer Find(LanService from,LanService to)
        {
            from.Probe(new IPEndPoint(IPAddress.Loopback,to.Port));
            Wait(()=>from.Peers.Any(peer=>peer.DeviceId==to.Settings.DeviceId),"发现超时");
            return from.Peers.Single(peer=>peer.DeviceId==to.Settings.DeviceId);
        }
        private sealed class Pair : IDisposable
        {
            internal readonly LanService A,B;
            internal readonly Peer Target,Back;
            internal readonly BlockingCollection<IncomingMessage> Incoming=new BlockingCollection<IncomingMessage>();
            internal readonly string Source,Root;
            internal Pair(string root)
            {
                Root=root;Directory.CreateDirectory(root);Source=Path.Combine(root,"source.bin");File.WriteAllBytes(Source,new byte[]{3,5,7,11});
                A=Node(Path.Combine(root,"a"),AId);B=Node(Path.Combine(root,"b"),BId);B.MessageReceived+=Incoming.Add;
                Target=Find(A,B);A.VerifyPeer(Target);Back=Find(B,A);
            }
            internal List<Tuple<long,Attachment>> Send(int count)
            {
                var records=new List<ChatRecord>();var files=new List<Tuple<long,Attachment>>();
                for(int offset=0;offset<count;offset+=20)records.Add(A.SendMessage(Target,"",Enumerable.Repeat(Source,Math.Min(20,count-offset)).ToArray()));
                for(int index=0;index<records.Count;index++)
                {
                    IncomingMessage message;Check(Incoming.TryTake(out message,10000),"邀请没有到达");
                    files.AddRange(message.Files.Select(file=>Tuple.Create(message.Record.Packet,file)));
                }
                Wait(()=>records.All(record=>record.State=="已送达"),"邀请未确认送达");
                return files;
            }
            public void Dispose() {B.Dispose();A.Dispose();Incoming.Dispose();}
        }
        private static void Capacity(LanService node,int count)
        {
            try {typeof(LanService).GetMethod("CheckOfferCapacity",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(node,new object[]{count,null});}
            catch(TargetInvocationException error){throw error.InnerException;}
        }
        private static void InvitationBoundaries(string root) {
            using(var pair=new Pair(root)) {
                var text=pair.A.SendMessage(pair.Target,"仅文本",null);IncomingMessage received;
                Check(pair.Incoming.TryTake(out received,5000)&&received.Record.Packet==text.Packet,"文本未到达");
                Wait(()=>text.State=="已送达","文本未确认");Check(!File.Exists(Path.Combine(root,"a/transfer-offers.json")),"纯文本写入了邀请快照");
                var files=pair.Send(2);var record=pair.A.OutgoingRecord(pair.Target.Id,files[0].Item1);Check(record.GetLocalFiles().Length==2,"重复路径丢失附件");
                var retry=record.Snapshot();retry.Packet+=100000;retry.State="发送失败";
                retry.Transfers[0].Id=9;retry.Transfers[0].RelativePath="甲/"+retry.Transfers[0].Name;
                retry.Transfers[1].Id=2;retry.Transfers[1].RelativePath="乙/"+retry.Transfers[1].Name;
                pair.A.RetryMessage(pair.Target,retry);Check(pair.Incoming.TryTake(out received,5000)&&received.Files.Select(file=>file.Id).SequenceEqual(new[]{9,2})&&
                    received.Files.Select(file=>file.RelativePath).SequenceEqual(retry.Transfers.Select(file=>file.RelativePath)),"重复源路径重发时混用了附件编号或相对路径");
                pair.A.CancelOutgoing(pair.Target.Id,retry.Packet,null,false);
                var budget=new Peer{DeviceId=BId,NextSync=TimeSpan.FromSeconds(3)};
                Check(!LanService.IdleSyncDue(budget,TimeSpan.FromMilliseconds(2999))&&LanService.IdleSyncDue(budget,TimeSpan.FromSeconds(3)),"3s 本地主动拉取边界错误");
                string dest=Path.Combine(root,"saved.bin"),part=LanService.PartialPath(pair.Back,files[0].Item1,files[0].Item2,dest);
                var renamed=new Peer{DeviceId=pair.Back.DeviceId,Fingerprint=pair.Back.Fingerprint,Host="新主机名"};
                Check(part==LanService.PartialPath(renamed,files[0].Item1,files[0].Item2,dest),"改名丢失断点");
                renamed.Fingerprint=new string('a',64);Check(part!=LanService.PartialPath(renamed,files[0].Item1,files[0].Item2,dest),"不同证书共用断点");
                pair.B.ReceiveFileAsync(pair.Back,files[0].Item1,files[0].Item2,dest,null,CancellationToken.None).GetAwaiter().GetResult();
                var revoked=new List<int>();pair.A.TransferChanged+=(message,file,percent,state,speed)=>{
                    if(!state.Contains("信任已撤销"))return;
                    Check(!Monitor.IsEntered(Field(pair.A,"gate")),"撤信监听器位于节点锁内");revoked.Add(file);
                };
                string blocker=Path.Combine(root,"a/trusted-devices.json.new");Directory.CreateDirectory(blocker);bool rejected=false;
                try{pair.A.ForgetSecurity(pair.Target);}catch(IOException){rejected=true;}catch(UnauthorizedAccessException){rejected=true;}finally{Directory.Delete(blocker);}
                Check(rejected&&revoked.Count==0&&pair.A.Security.IsTrusted(pair.Target.DeviceId,pair.Target.Fingerprint)&&Offers(pair.A)==2,"撤信写盘失败发布了状态");
                pair.A.ForgetSecurity(pair.Target);Check(revoked.SequenceEqual(new[]{files[1].Item2.Id}),"撤信遗漏待接收项或覆写已保存项");
                pair.A.ForgetSecurity(pair.Target);Check(revoked.Count==1,"重复撤信通知");
            }
        }
        private static int Offers(LanService node) {lock(Field(node,"gate"))return ((IDictionary)Field(node,"offers")).Count;}
        private static void HoldReverseSync(LanService node,string deviceId)
        {
            Wait(()=>{lock(Field(node,"gate"))return ((HashSet<string>)Field(node,"activeSyncPeers")).Add(deviceId);},"已有同步连接未结束");
        }
        private static int Completed(LanService node)
        {
            lock(Field(node,"gate"))return ((IDictionary)Field(node,"offers")).Values.Cast<object>().Count(offer=>(bool)Field(offer,"Stored"));
        }
        private static void Run(string name,Action test)
        {
            try {test();passed++;Console.WriteLine("PASS "+name);}catch(Exception error){failed++;Console.WriteLine("FAIL "+name+"："+error);}
        }
        [STAThread]
        public static int Main(string[] args)
        {
            Console.OutputEncoding=new UTF8Encoding(false);string root=Path.GetFullPath(args[0]);Directory.CreateDirectory(root);
            if(args.Length>1&&args[1]=="crash-writer") {CrashWriter(root);return 1;}
            string selected=args.Length>1?args[1]:"all";
            if(selected=="all"||selected=="quota")Run("控制与文件配额隔离、满额不扣重试和50条消息连续送达",()=>ControlQuota(Path.Combine(root,"control-quota")));
            if(selected=="all"||selected=="quota")Run("50个冷地址超时期间两台可信设备持续在线",()=>ColdPresence(Path.Combine(root,"cold-presence")));
            if(selected=="all"||selected=="quota")Run("反向P在文件额度满时替换同任务直连并归还额度",()=>ReverseAtCapacity(Path.Combine(root,"reverse-capacity")));
            if(selected=="all"||selected=="cancel-retry") {
                Run("同进程重试复用文件身份与摘要、已保存源缺失不阻塞其余项",()=>RetryDigest(Path.Combine(root,"retry-digest")));
                Run("逐文件拒收：保存项与其他邀请保留，重启重试不重新开放拒收项",()=>RefusedRetry(Path.Combine(root,"refused-retry")));
                Run("旧附件历史的缺失与空状态数组保留原号和完整元数据",()=>LegacyRetry(Path.Combine(root,"legacy-retry")));
                foreach(bool automatic in new[]{false,true})foreach(bool textOnly in new[]{false,true}) {
                    bool auto=automatic,body=textOnly;
                    Run((auto?"自动":"手动")+"原号重试跨重启保留"+(body?"最后一件取消与正文":"单附件取消及剩余编号"),
                        ()=>CancelledRetry(Path.Combine(root,"cancel-retry-"+auto+"-"+body),auto,body));
                }
            }
            if(selected=="all"||selected=="m1") {
                Run("同包单文件取消断流且保留其余四件与完成授权",()=>SingleFileCancellation(Path.Combine(root,"file-cancel")));
                Run("零偏移免重读、续传全量校验与坏断点清理",()=>StreamingHash(Path.Combine(root,"stream-hash")));
                Run("真实TLS接收默认三路与动态额度自然收敛",()=>DynamicReceives(Path.Combine(root,"coordinator")));
                Run("并发剩余空间累计预留在第三件写入前拒绝",()=>ConcurrentQuota(Path.Combine(root,"quota")));
            }
            if(selected=="all"||selected=="progress")Run("真实续传、再次拉取都从实际断点报告到保存确认",()=>ProgressStages(Path.Combine(root,"progress")));
            if(selected=="all"||selected=="progress"||selected=="sync") {
                Run("暂停通知严格解析、真实 TLS 暂停与续传、迟到通知隔离", () => PauseAndResume(Path.Combine(root, "pause")));
                Run("并发落败流不报中断且存活流保存确认必达",()=>ConcurrentStreams(Path.Combine(root,"streams")));
                Run("取消拒收经S补发、撤信清队列及通知有界",()=>ReliableReleases(Path.Combine(root,"releases")));
                Run("落盘后丢回执经S补确认且拒绝伪造摘要",()=>LostStored(Path.Combine(root,"lost-stored")));
                Run("反向P接收取消立即关闭活动连接",()=>ReverseCancel(Path.Combine(root,"reverse-cancel")));
            }
            if(selected=="all"||selected=="batch")Run("独立能力、64件连接上限、逐件授权与撤信立即断连",()=>Batch(Path.Combine(root,"batch")));
            if(selected=="all"||selected=="boundary")Run("批量连接拒绝非F下一帧",()=>Boundary(Path.Combine(root,"boundary")));
            if(selected=="all"||selected=="recovery")Run("真实进程崩溃、截断确认日志恢复与损坏日志拒绝",()=>Recovery(Path.Combine(root,"recovery")));
            if(selected=="all"||selected=="eviction")Run("1105完成项淘汰与100待处理额度跨重启",()=>Eviction(Path.Combine(root,"eviction")));
            if(selected=="all"||selected=="phase2") {
                Run("纯文本不写邀请、稳定断点与锁外撤信",()=>InvitationBoundaries(Path.Combine(root,"invitation-boundaries")));
                Run("快照提交后日志清理失败仍保持发送撤销状态一致",()=>JournalCleanup(Path.Combine(root,"cleanup")));
                Run("确认日志失败不发送NEXT且保留本机已保存文件",()=>JournalFailure(Path.Combine(root,"journal-failure")));
                Run("取消单邀请保留同联系人正反向批量连接",()=>CancelIsolation(Path.Combine(root,"cancel-isolation")));
                Run("旧批量连接断开后单次操作经反向P完成",()=>StaleReverse(Path.Combine(root,"stale-reverse")));
            }
            Console.WriteLine("WINDOWS SMALL FILE: "+passed+" passed, "+failed+" failed");return failed==0?0:1;
        }
        private static void ControlQuota(string root)
        {
            using(var pair=new Pair(root)) {
                var register=typeof(LanService).GetMethod("RegisterConnection",BindingFlags.Instance|BindingFlags.NonPublic);
                Type kind=typeof(LanService).GetNestedType("ConnectionClass",BindingFlags.NonPublic);
                var slots=(SemaphoreSlim)Field(pair.A,"probeConcurrency");for(int i=0;i<4;i++)slots.Wait();
                try {
                    pair.Target.Online=false;Stopwatch latency=Stopwatch.StartNew();
                    typeof(LanService).GetMethod("ScheduleSync",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(pair.A,new object[]{pair.Target,false,false});
                    Wait(()=>pair.Target.Online,"高优同步被探测阻塞");Check(latency.ElapsedMilliseconds<1000,"高优同步超过1秒");
                    Console.WriteLine("METRIC Windows urgent_sync_ms="+latency.ElapsedMilliseconds);
                }finally{slots.Release(4);}
                int probes=0;pair.A.DiscoveryConnector=(socket,target)=>{Interlocked.Increment(ref probes);throw new SocketException((int)SocketError.TimedOut);};
                var missing=new IPEndPoint(IPAddress.Loopback,LoopbackPorts.Chat());var probe=typeof(LanService).GetMethod("ProbeTcp",BindingFlags.Instance|BindingFlags.NonPublic);
                probe.Invoke(pair.A,new object[]{missing});probe.Invoke(pair.A,new object[]{missing});Check(probes==1,"失败探测没有退避");
                pair.A.Probe(missing);Wait(()=>Volatile.Read(ref probes)==2,"人工探测没有绕过退避");
                var data=new List<Tuple<LanService,TcpClient>>();var controls=new List<TcpClient>();
                try {
                    foreach(LanService node in new[]{pair.A,pair.B})for(int i=0;i<12;i++){
                        var socket=new TcpClient();Check((bool)register.Invoke(node,new object[]{socket,Enum.Parse(kind,"Data"),true}),"文件配额未填满");data.Add(Tuple.Create(node,socket));
                    }
                    var text=pair.A.SendMessage(pair.Target,"数据额度满仍可发消息",null);IncomingMessage incoming;
                    Check(pair.Incoming.TryTake(out incoming,2000),"文件配额影响文字到达");Wait(()=>text.State=="已送达","文件配额影响ACK");
                    HoldReverseSync(pair.A,BId);HoldReverseSync(pair.B,AId);
                    Wait(()=>{lock(Field(pair.A,"gate"))return (int)Field(pair.A,"controlActive")==0;},"控制连接尚未空闲");
                    for(int i=0;i<16;i++){
                        var socket=new TcpClient();Check((bool)register.Invoke(pair.A,new object[]{socket,Enum.Parse(kind,"Control"),true}),"控制配额未填满");controls.Add(socket);
                    }
                    var queued=pair.A.SendMessage(pair.Target,"等待本地配额",null);Thread.Sleep(250);
                    lock(Field(pair.A,"gate")) {
                        var pending=(IDictionary)Field(pair.A,"pending");Check(pending.Count==1&&(int)Field(pending[queued.Packet],"Attempts")==0,"本地满额消耗重试次数");
                    }
                    foreach(TcpClient socket in controls){socket.Close();pair.A.ReleaseConnection(socket);}controls.Clear();
                    Check(pair.Incoming.TryTake(out incoming,3000),"额度释放后没有恢复投递");Wait(()=>queued.State=="已送达","额度释放后未确认");
                    var messages=new List<ChatRecord>();for(int i=0;i<50;i++)messages.Add(pair.A.SendMessage(pair.Target,"批量消息 "+i,null));
                    var numbers=new HashSet<long>();for(int i=0;i<50;i++){Check(pair.Incoming.TryTake(out incoming,3000),"批量消息缺失");numbers.Add(incoming.Record.Packet);}
                    Check(numbers.Count==50,"批量消息重复");Wait(()=>messages.All(message=>message.State=="已送达"),"批量消息未全部确认");
                }finally{
                    foreach(TcpClient socket in controls){socket.Close();pair.A.ReleaseConnection(socket);}
                    foreach(var item in data){item.Item2.Close();item.Item1.ReleaseConnection(item.Item2);}
                }
                pair.A.Dispose();pair.B.Dispose();Check((int)Field(pair.A,"controlActive")+(int)Field(pair.A,"dataActive")+(int)Field(pair.A,"toolActive")==0,"关闭后分类额度泄漏");
            }
        }
        private static void ColdPresence(string root) {
            using(var pair=new Pair(root))using(var third=Node(Path.Combine(root,"c"),new string('3',32))) {
                Peer other=Find(pair.A,third);pair.A.VerifyPeer(other);
                pair.A.Settings.KnownPeers=Enumerable.Range(2,50).Select(index=>"127.0.1."+index+":"+pair.A.Port).ToArray();int probes=0;
                pair.A.DiscoveryConnector=(socket,target)=>{if(!target.Address.Equals(IPAddress.Loopback)){Interlocked.Increment(ref probes);Thread.Sleep(1200);throw new SocketException((int)SocketError.TimedOut);}if(!socket.ConnectAsync(target.Address,target.Port).Wait(1200))throw new IOException("超时");};
                var before=pair.Target.Seen;var beforeOther=other.Seen;Stopwatch elapsed=Stopwatch.StartNew();pair.A.Refresh();pair.A.Revalidate();
                Wait(()=>pair.Target.Seen>before&&other.Seen>beforeOther,"冷地址挡住可信设备认证");Check(elapsed.ElapsedMilliseconds<=1000,"两台可信设备同步超过1秒");
                while(elapsed.ElapsedMilliseconds<15000){Check(pair.Target.Online&&other.Online,"冷地址探测造成可信设备假离线");Thread.Sleep(20);}
                Check(probes>0&&probes<=28,"冷历史并发没有限制到两路");Console.WriteLine("METRIC Windows cold50_probes_15s="+probes);
            }
        }
        private static void ReverseAtCapacity(string root) {
            using(var pair=new Pair(root)) {
                var file=pair.Send(1).Single();var held=new List<TcpClient>();var stalled=new TcpListener(IPAddress.Loopback,0);stalled.Start();
                var register=typeof(LanService).GetMethod("RegisterConnection",BindingFlags.Instance|BindingFlags.NonPublic);Type kind=typeof(LanService).GetNestedType("ConnectionClass",BindingFlags.NonPublic);
                try {
                    for(int i=0;i<11;i++){var socket=new TcpClient();Check((bool)register.Invoke(pair.B,new object[]{socket,Enum.Parse(kind,"Data"),true}),"占位文件额度失败");held.Add(socket);}
                    var blocked=new Peer{DeviceId=pair.Back.DeviceId,Fingerprint=pair.Back.Fingerprint,Login=pair.Back.Login,Endpoint=(IPEndPoint)stalled.LocalEndpoint};Task<TcpClient> accept=stalled.AcceptTcpClientAsync();
                    Task<string> receive=pair.B.ReceiveFileAsync(blocked,file.Item1,file.Item2,Path.Combine(root,"received.bin"),null,CancellationToken.None);
                    Check(accept.Wait(2000),"直连未进入握手");using(TcpClient direct=accept.Result){
                        typeof(LanService).GetMethod("ScheduleSync",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(pair.A,new object[]{pair.Target,false,false});
                        Check(receive.Wait(10000),"满额反向P未完成");Check(File.ReadAllBytes(receive.Result).SequenceEqual(File.ReadAllBytes(pair.Source)),"反向文件内容损坏");
                    }
                    Check((int)Field(pair.B,"dataActive")==11,"反向P未归还自己的连接额度");
                }finally{stalled.Stop();foreach(TcpClient socket in held){socket.Close();pair.B.ReleaseConnection(socket);}}
            }
        }
        private static void RetryDigest(string root) {
            using(var pair=new Pair(root)) {
                int hashes=0;pair.A.HashOutgoingFile=path=>{hashes++;return SecureIdentity.HashFile(path);};
                var files=pair.Send(2);ChatRecord original=pair.A.OutgoingRecord(pair.Target.Id,files[0].Item1);
                original.State="发送失败";int before=hashes;pair.A.RetryMessage(pair.Target,original);
                Wait(()=>original.State=="已送达","重试ACK缺失");Check(hashes==before,"同进程未改文件仍重算摘要");Check(pair.Incoming.Count==0,"同号重试产生重复消息");
                DateTime previousTime=File.GetLastWriteTimeUtc(pair.Source);byte[] edited=File.ReadAllBytes(pair.Source);edited[0]^=1;File.WriteAllBytes(pair.Source,edited);File.SetLastWriteTimeUtc(pair.Source,previousTime);
                original.State="发送失败";bool sameMetadataRejected=false;try{pair.A.RetryMessage(pair.Target,original);}catch(IOException){sameMetadataRejected=true;}Check(sameMetadataRejected&&hashes>before,"同长编辑并恢复修改时间后复用了旧摘要");
                File.WriteAllText(pair.Source,"changed");original.State="发送失败";bool rejected=false;try{pair.A.RetryMessage(pair.Target,original);}catch(IOException){rejected=true;}Check(rejected,"源文件变化没有拒绝");
                File.WriteAllBytes(pair.Source,new byte[]{3,5,7,11});File.SetLastWriteTimeUtc(pair.Source,DateTime.UtcNow);
                original.State="发送失败";using(var canceled=new CancellationTokenSource()){canceled.Cancel();bool stopped=false;try{pair.A.RetryMessage(pair.Target,original,pair.A.TransportEpoch,false,canceled.Token);}catch(OperationCanceledException){stopped=true;}Check(stopped,"重试没有响应取消");}
                original.Transfers[0].Status="对方已校验保存";original.Transfers[0].LocalPath=Path.Combine(root,"already-saved-source-gone");
                pair.A.RetryMessage(pair.Target,original);Wait(()=>original.State=="已送达","完成项跳过后ACK缺失");
                Check(original.Transfers[0].Status=="对方已校验保存","重试回退已保存项");
            }
        }
        private static void RefusedRetry(string root)
        {
            using(var pair=new Pair(root)) {
                var files=pair.Send(3);
                ChatRecord original=pair.A.OutgoingRecord(pair.Target.Id,files[0].Item1);
                ChatRecord stale=original.Snapshot();stale.State="发送失败";
                pair.B.ReceiveFileAsync(pair.Back,files[0].Item1,files[0].Item2,Path.Combine(root,"saved.bin"),null,CancellationToken.None).GetAwaiter().GetResult();
                pair.B.RejectFiles(pair.Back,original.Packet,1);
                Wait(()=>!pair.A.CanCancelOutgoingFile(pair.Target.Id,original.Packet,1),"单文件拒收未撤销授权");
                Check(pair.A.CanCancelOutgoingFile(pair.Target.Id,original.Packet,2),"单文件拒收撤销了其他附件");
                string sibling=Path.Combine(root,"sibling.bin");
                pair.B.ReceiveFileAsync(pair.Back,files[2].Item1,files[2].Item2,sibling,null,CancellationToken.None).GetAwaiter().GetResult();
                Check(File.ReadAllBytes(sibling).SequenceEqual(File.ReadAllBytes(pair.Source))&&File.Exists(Path.Combine(root,"saved.bin")),"拒收破坏已保存项或剩余文件");
                pair.A.Dispose();stale.Transfers[1].LocalPath=null;
                using(var restored=Node(Path.Combine(root,"a"),AId)) {
                    var offline=new Peer{Endpoint=new IPEndPoint(IPAddress.Loopback,1),DeviceId=pair.Target.DeviceId,Fingerprint=pair.Target.Fingerprint,Login=pair.Target.Login,Host=pair.Target.Host,Nickname=pair.Target.Nickname};
                    ChatRecord retry=restored.RetryMessage(offline,stale,restored.TransportEpoch,false);
                    Check(retry.Transfers[1].Status=="对方已拒绝"&&!restored.CanCancelOutgoingFile(offline.Id,retry.Packet,1),"重启重试复活拒收项或误写取消状态");
                    Packet packet;
                    lock(Field(restored,"gate"))Check(Protocol.TryParse((byte[])Field(((IDictionary)Field(restored,"pending"))[retry.Packet],"Bytes"),out packet),"重试报文无法解析");
                    Check(Protocol.ParseFiles(packet.Extra).Select(file=>file.Id).SequenceEqual(new[]{0,2}),"重试报文包含已拒收文件或改变剩余编号");
                }
            }
        }
        private static void LegacyRetry(string root)
        {
            Directory.CreateDirectory(root);string source=Path.Combine(root,"legacy.txt");File.WriteAllText(source,"旧历史内容");
            using(var other=Node(Path.Combine(root,"b"),BId,false))
            using(var sender=Node(Path.Combine(root,"a"),AId)) {
                var peer=new Peer{DeviceId=BId,Fingerprint=other.Security.Fingerprint,Endpoint=new IPEndPoint(IPAddress.Loopback,other.Port),Login="offline",Nickname="离线接收端"};
                sender.Security.EnsureTrusted(peer.DeviceId,peer.Fingerprint,peer.Nickname);
                foreach(bool empty in new[]{false,true}) {
                    var original=new ChatRecord{PeerId=peer.Id,Packet=empty?900002:900001,Outgoing=true,State="发送失败",Time=DateTime.Now,
                        Text="[文件] legacy.txt",HasAttachments=true,AttachmentNames=new[]{"legacy.txt"},LocalFiles=new[]{source},Transfers=empty?new FileTransferState[0]:null};
                    ChatRecord retry=sender.RetryMessage(peer,original);
                    Check(retry.Packet==original.Packet&&retry.Transfers.Length==1&&retry.Transfers[0].Id==0&&retry.Transfers[0].LocalPath==source&&
                        retry.Transfers[0].Sha256==SecureIdentity.HashFile(source),"旧历史重试丢失附件状态、路径或摘要");
                    Check(sender.CanCancelOutgoingFile(peer.Id,retry.Packet,0),"旧历史重试没有建立授权");
                    sender.CancelOutgoing(peer.Id,retry.Packet,null,false);
                }
            }
        }
        private static void CancelledRetry(string root,bool automatic,bool textOnly)
        {
            Directory.CreateDirectory(root);
            string first=Path.Combine(root,"取消的原文件.txt"),second=Path.Combine(root,"remaining.txt");
            File.WriteAllText(first,"取消的内容");File.WriteAllText(second,"保留的内容");
            using(var other=Node(Path.Combine(root,"b"),BId,false)) {
                var peer=new Peer{DeviceId=BId,Fingerprint=other.Security.Fingerprint,Endpoint=new IPEndPoint(IPAddress.Loopback,other.Port),Login="offline",Nickname="离线接收端"};
                ChatRecord stale;
                using(var sender=Node(Path.Combine(root,"a"),AId)) {
                    sender.Security.EnsureTrusted(peer.DeviceId,peer.Fingerprint,peer.Nickname);
                    ChatRecord record=sender.SendMessage(peer,textOnly?"保留这段正文":"",textOnly?new[]{first}:new[]{first,second});
                    stale=record.Snapshot();
                    if(!automatic&&!textOnly) {
                        string saved=Path.Combine(root,"a/transfer-offers.json"),blocker=saved+".new";byte[] before=File.ReadAllBytes(saved);
                        Directory.CreateDirectory(blocker);bool rejected=false;
                        try{sender.CancelOutgoingFile(peer.Id,record.Packet,0,null,false);}
                        catch(IOException){rejected=true;}catch(UnauthorizedAccessException){rejected=true;}
                        finally{Directory.Delete(blocker);}
                        Check(rejected&&sender.CanCancelOutgoingFile(peer.Id,record.Packet,0)&&record.Transfers[0].Status==stale.Transfers[0].Status&&File.ReadAllBytes(saved).SequenceEqual(before),"撤销写盘失败改变了授权、历史状态或快照");
                    }
                    Check(sender.CancelOutgoingFile(peer.Id,record.Packet,0,null,false),"无法取消第一件");
                    Check(!sender.CanCancelOutgoingFile(peer.Id,record.Packet,0)&&record.Transfers[0].Status=="已取消发送","取消未同步更新授权及原记录");
                    if(textOnly)Check(record.State!="已取消发送","取消最后一件附件同时取消了正文");
                }
                File.Delete(first);stale.Transfers[0].LocalPath=null;stale.State="发送失败";
                using(var restored=Node(Path.Combine(root,"a"),AId)) {
                    Check(!restored.CanCancelOutgoingFile(peer.Id,stale.Packet,0),"重启恢复了已取消授权");
                    ChatRecord retry=restored.RetryMessage(peer,stale,restored.TransportEpoch,automatic);
                    Check(retry.Packet==stale.Packet&&retry.Time==stale.Time&&retry.Transfers[0].Status=="已取消发送","重试改变消息身份或取消状态");
                    Check(!restored.CanCancelOutgoingFile(peer.Id,retry.Packet,0),"重试重新授权了已取消文件");
                    Packet packet;
                    lock(Field(restored,"gate"))Check(Protocol.TryParse((byte[])Field(((IDictionary)Field(restored,"pending"))[retry.Packet],"Bytes"),out packet),"重试报文不可解析");
                    int[] ids=Protocol.ParseFiles(packet.Extra).Select(file=>file.Id).ToArray();
                    Check(ids.SequenceEqual(textOnly?new int[0]:new[]{1})&&packet.Body==(textOnly?"保留这段正文":""),"重试报文包含取消项、重排剩余编号或丢失正文");
                    if(!textOnly)Check(restored.CanCancelOutgoingFile(peer.Id,retry.Packet,1),"重试遗漏了未取消文件");
                    Check(!restored.CancelOutgoingFile(peer.Id,retry.Packet,0,null,false),"重复取消重新登记了已结束项");
                }
            }
        }
        private static void SingleFileCancellation(string root)
        {
            using(var pair=new Pair(root)) {
                var files=pair.Send(5);var record=pair.A.OutgoingRecord(pair.Target.Id,files[0].Item1);
                var notifications=new ConcurrentQueue<int>();pair.B.OfferFileCanceled+=(peer,packet,id)=>{Check(!Monitor.IsEntered(Field(pair.B,"gate")),"取消回调仍持有网络锁");notifications.Enqueue(id);};
                HoldReverseSync(pair.A,BId);HoldReverseSync(pair.B,AId);
                TcpClient firstClient,secondClient;
                using(SslStream first=FileRequest(pair,files[0],out firstClient,true))using(firstClient)
                using(SslStream second=FileRequest(pair,files[1],out secondClient,true))using(secondClient) {
                    Check(pair.A.CancelOutgoingFile(pair.Target.Id,record.Packet,files[1].Item2.Id),"无法取消第二件");
                    Wait(()=>notifications.Contains(files[1].Item2.Id),"单附件取消未送达");
                    bool ended=false;second.ReadTimeout=2000;try{ended=second.ReadByte()<0;}catch(IOException){ended=true;}
                    Check(ended,"被取消的活动流未关闭");
                    SecureIdentity.WriteText(first,"STORED\n"+files[0].Item2.Sha256);Check(SecureIdentity.ReadText(first,16)=="NEXT","第一件受单文件取消影响");
                }
                for(int index=2;index<files.Count;index++)pair.B.ReceiveFileAsync(pair.Back,record.Packet,files[index].Item2,Path.Combine(root,"saved-"+index+".bin"),null,CancellationToken.None).GetAwaiter().GetResult();
                Wait(()=>Completed(pair.A)==4,"兄弟文件保存确认丢失");
                Check(record.State=="已送达"&&Offers(pair.A)==4,"单文件取消覆盖整条消息或其他授权");
                Check(!pair.A.CancelOutgoingFile(pair.Target.Id,record.Packet,files[0].Item2.Id),"迟到取消移除了已保存授权");
                string target=Path.Combine(root,"revoked.bin");bool revoked=false;
                try{pair.B.ReceiveFileAsync(pair.Back,record.Packet,files[1].Item2,target,null,CancellationToken.None).GetAwaiter().GetResult();}catch(OfferRevokedException){revoked=true;}
                Check(revoked&&!File.Exists(target)&&!File.Exists(LanService.PartialPath(pair.Back,record.Packet,files[1].Item2,target)),"撤销文件未拒绝或断点残留");
            }
        }
        private static void StreamingHash(string root)
        {
            using(var pair=new Pair(root)) {
                long read=0;pair.B.VerificationRead=count=>Interlocked.Add(ref read,count);
                var file=pair.Send(1).Single();string first=Path.Combine(root,"first.bin");
                pair.B.ReceiveFileAsync(pair.Back,file.Item1,file.Item2,first,null,CancellationToken.None).GetAwaiter().GetResult();Check(read==0,"从头接收仍重读文件");
                string resumed=Path.Combine(root,"resumed.bin"),part=LanService.PartialPath(pair.Back,file.Item1,file.Item2,resumed);
                File.WriteAllBytes(part,File.ReadAllBytes(pair.Source).Take(2).ToArray());var stages=new ConcurrentQueue<string>();
                pair.B.ReceiveFileAsync(pair.Back,file.Item1,file.Item2,resumed,null,CancellationToken.None,false,new DetailProgress{Changed=value=>stages.Enqueue(value.Stage)}).GetAwaiter().GetResult();
                Check(read==file.Item2.Size&&stages.Contains("正在校验 100%"),"续传没有完整重读或阶段进度");
                string broken=Path.Combine(root,"broken.bin"),bad=LanService.PartialPath(pair.Back,file.Item1,file.Item2,broken);File.WriteAllBytes(bad,new byte[]{99,5});
                bool rejected=false;try{pair.B.ReceiveFileAsync(pair.Back,file.Item1,file.Item2,broken,null,CancellationToken.None).GetAwaiter().GetResult();}catch(IOException){rejected=true;}
                Check(rejected&&!File.Exists(broken)&&!File.Exists(bad),"篡改断点未检出或未清理");
                File.WriteAllBytes(pair.Source,new byte[0]);var zero=pair.Send(1).Single();read=0;
                pair.B.ReceiveFileAsync(pair.Back,zero.Item1,zero.Item2,Path.Combine(root,"empty.bin"),null,CancellationToken.None).GetAwaiter().GetResult();
                Check(read==0&&zero.Item2.Sha256==SecureIdentity.Hash(new byte[0]),"空文件摘要或零重读错误");
            }
        }
        private sealed class HoldProgress : IProgress<int>,IDisposable
        {
            internal readonly ManualResetEventSlim Entered=new ManualResetEventSlim(),Release=new ManualResetEventSlim();
            public void Report(int value){if(value!=0)return;Entered.Set();if(!Release.Wait(15000))throw new IOException("受控接收未释放");}
            public void Dispose(){Release.Set();Entered.Dispose();Release.Dispose();}
        }
        private static void Pump(Func<bool> condition)
        {
            Stopwatch clock=Stopwatch.StartNew();while(!condition()){if(clock.ElapsedMilliseconds>12000)throw new Exception("UI 接收调度未完成");Application.DoEvents();Thread.Sleep(3);}
        }
        private static void DynamicReceives(string root)
        {
            using(var pair=new Pair(root))using(var control=new Control()) {
                SynchronizationContext previous=SynchronizationContext.Current;bool install=WindowsFormsSynchronizationContext.AutoInstall;WindowsFormsSynchronizationContext.AutoInstall=false;
                Check(control.Handle!=IntPtr.Zero,"无法创建 UI 调度句柄");SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
                var files=pair.Send(6);int limit=3;var coordinator=new ReceiveCoordinator(()=>limit);var holds=Enumerable.Range(0,6).Select(_=>new HoldProgress()).ToArray();var tasks=new List<Task>();
                try {
                    for(int index=0;index<files.Count;index++){int id=index;tasks.Add(coordinator.Enqueue("file:"+id,()=>pair.B.ReceiveFileAsync(pair.Back,files[id].Item1,files[id].Item2,Path.Combine(root,"file-"+id+".bin"),holds[id],CancellationToken.None),false));}
                    Pump(()=>holds.Take(3).All(item=>item.Entered.IsSet));Check(coordinator.ActiveCount==3&&!holds[3].Entered.IsSet,"默认没有三路接收和排队保护");
                    limit=1;coordinator.Drain();Check(coordinator.ActiveCount==3,"调小强杀在途任务");holds[0].Release.Set();holds[1].Release.Set();Pump(()=>coordinator.ActiveCount==1);
                    limit=4;coordinator.Drain();Pump(()=>holds.Skip(3).All(item=>item.Entered.IsSet));Check(coordinator.ActiveCount==4,"调大没有立即补位");
                    limit=2;coordinator.Drain();Check(coordinator.ActiveCount==4,"调小中断了在途接收");holds[2].Release.Set();holds[3].Release.Set();Pump(()=>coordinator.ActiveCount==2);
                    holds[4].Release.Set();holds[5].Release.Set();Pump(()=>tasks.All(task=>task.IsCompleted));Task.WhenAll(tasks).GetAwaiter().GetResult();Check(coordinator.ActiveCount==0,"接收额度未回收");
                    for(int index=0;index<6;index++)Check(File.ReadAllBytes(Path.Combine(root,"file-"+index+".bin")).SequenceEqual(File.ReadAllBytes(pair.Source)),"并发文件内容不一致");
                }finally{
                    foreach(HoldProgress hold in holds)hold.Release.Set();Pump(()=>tasks.All(task=>task.IsCompleted));foreach(HoldProgress hold in holds)hold.Dispose();SynchronizationContext.SetSynchronizationContext(previous);WindowsFormsSynchronizationContext.AutoInstall=install;
                }
            }
        }
        private static void ConcurrentQuota(string root)
        {
            using(var pair=new Pair(root))using(var first=new HoldProgress())using(var second=new HoldProgress()) {
                var files=pair.Send(3);pair.B.ReceiveAvailableSpace=_=>16L*1024*1024+8;
                var one=pair.B.ReceiveFileAsync(pair.Back,files[0].Item1,files[0].Item2,Path.Combine(root,"one.bin"),first,CancellationToken.None);
                var two=pair.B.ReceiveFileAsync(pair.Back,files[1].Item1,files[1].Item2,Path.Combine(root,"two.bin"),second,CancellationToken.None);
                try{
                    Check(first.Entered.Wait(5000)&&second.Entered.Wait(5000),"未建立两件空间预留");bool rejected=false;
                    try{pair.B.ReceiveFileAsync(pair.Back,files[2].Item1,files[2].Item2,Path.Combine(root,"three.bin"),null,CancellationToken.None).GetAwaiter().GetResult();}catch(IOException error){rejected=error.Message.Contains("计入其他");}
                    Check(rejected&&!File.Exists(Path.Combine(root,"three.bin")),"并发空间未累计或第三件已写入");
                }finally{first.Release.Set();second.Release.Set();Task.WaitAll(one,two);}
            }
        }
        private static void ProgressStages(string root)
        {
            using (var pair = new Pair(root))
            {
                var item = pair.Send(1).Single();
                var stages = new ConcurrentQueue<string>();
                pair.A.TransferChanged += (record, id, percent, state, rate) => { if (record.Packet == item.Item1 && id == item.Item2.Id) stages.Enqueue(percent + "% " + state); };
                for (int attempt = 0; attempt < 2; attempt++)
                {
                    string target = Path.Combine(root, "copy-" + attempt + ".bin");
                    File.WriteAllBytes(LanService.PartialPath(pair.Back, item.Item1, item.Item2, target), File.ReadAllBytes(pair.Source).Take(2 - attempt).ToArray());
                    pair.B.ReceiveFileAsync(pair.Back, item.Item1, item.Item2, target, null, CancellationToken.None).GetAwaiter().GetResult();
                    Wait(() => stages.Contains("100% 对方已校验保存"), "没有收到保存确认");
                    string[] events = stages.ToArray(); Console.WriteLine(String.Join(" -> ", events));
                    Check(events.First() == (attempt == 0 ? "50% 发送中" : "25% 重新发送中"), "首个发送进度没有使用真实断点");
                    Check(events.Contains(attempt == 0 ? "100% 已发送，等待校验保存" : "100% 重新发送完毕，等待校验保存") && events.Last() == "100% 对方已校验保存", "数据发完与保存确认没有分开");
                    Check(File.ReadAllBytes(target).SequenceEqual(File.ReadAllBytes(pair.Source)), "续传副本内容错误");
                    string discarded; while (stages.TryDequeue(out discarded)) { }
                }
                using(var cancel=new CancellationTokenSource())
                {
                    pair.A.TransferChanged+=(record,id,percent,state,rate)=>{if(state=="重新发送中")cancel.Cancel();};
                    string target=Path.Combine(root,"canceled.bin");bool stopped=false;
                    try {pair.B.ReceiveFileAsync(pair.Back,item.Item1,item.Item2,target,null,cancel.Token).GetAwaiter().GetResult();}
                    catch(OperationCanceledException){stopped=true;}
                    Wait(()=>stages.Any(stage=>stage.EndsWith("重新发送中断，保留上次结果")),"重收取消没有结束瞬时进度");
                    Check(stopped&&!File.Exists(target)&&Completed(pair.A)==1&&!stages.Contains("100% 对方已校验保存"),"取消重收伪造了保存确认或破坏了历史完成项");
                }
            }
        }
        private static void Invoke(LanService node,string name,params object[] args) {
            try {typeof(LanService).GetMethod(name,BindingFlags.Instance|BindingFlags.NonPublic).Invoke(node,args);}
            catch(TargetInvocationException error){throw error.InnerException;}
        }
        private static SslStream FileRequest(Pair pair,Tuple<long,Attachment> item,out TcpClient client,bool batch=false)
        {
            client=new TcpClient();client.Connect(IPAddress.Loopback,pair.A.Port);client.ReceiveTimeout=3000;
            client.GetStream().Write(new byte[]{70,81,50,10},0,4);
            SslStream tls=pair.B.Security.Client(client,pair.A.Security.Fingerprint);tls.ReadTimeout=3000;
            byte[] hello=Protocol.Encode(0,pair.B.Login,pair.B.Host,Protocol.Entry|Protocol.Utf8,"","",BId,null,pair.B.Security.Fingerprint);
            SecureIdentity.WriteFrame(tls,batch?hello.Concat(Encoding.ASCII.GetBytes("FQBATCH=1\0")).ToArray():hello);
            SecureIdentity.ReadFrame(tls,4096);SecureIdentity.WriteText(tls,"YES");Check(SecureIdentity.ReadText(tls,16)=="YES","认证失败");
            SecureIdentity.WriteText(tls,"F\n"+pair.B.Port);
            SecureIdentity.WriteFrame(tls,Protocol.Encode(1,pair.B.Login,pair.B.Host,Protocol.GetFile|Protocol.Utf8,item.Item1.ToString("x")+":"+item.Item2.Id.ToString("x")+":0:",null,BId,null,pair.B.Security.Fingerprint));
            Check(SecureIdentity.ReadText(tls,256).StartsWith("OK\n",StringComparison.Ordinal),"文件请求未成功");
            SecureIdentity.ReadBytes(tls,(int)item.Item2.Size);return tls;
        }
        private static void PauseAndResume(string root)
        {
            long packet;
            int fileId;
            Check(Protocol.TryParsePause("pause:9223372036854775807:2147483647", out packet, out fileId)
                && packet == Int64.MaxValue && fileId == Int32.MaxValue, "暂停编号上限解析失败");
            Check(Protocol.TryParsePause("pause:1:0", out packet, out fileId) && packet == 1 && fileId == 0,
                "首个附件编号解析失败");
            foreach (string bad in new[] { null, "", "pause:0:0", "pause:1:", "pause:1", "pause:1:2:3", "Pause:1:0",
                "pause:+1:0", "pause:1:-1", "pause:１:0", "pause:1:０", "pause:1: 0", "pause:1:0\0",
                "pause:9223372036854775808:0", "pause:1:2147483648" })
                Check(!Protocol.TryParsePause(bad, out packet, out fileId), "接受非法暂停通知：" + bad);

            using (var pair = new Pair(root))
            {
                var item = pair.Send(1).Single();
                long number = item.Item1;
                int id = item.Item2.Id;
                var events = new ConcurrentQueue<string>();
                pair.A.TransferChanged += (record, index, percent, stage, rate) => events.Enqueue(stage);
                var offers = (IDictionary)Field(pair.A, "offers");
                object offer = offers[number + ":" + id];
                Func<bool> pending = () => {
                    lock (Field(pair.A, "gate")) return (long)Field(offer, "PausePendingForVersion") > 0;
                };
                // 未识别的 ReleaseFiles 必须像旧端一样确认后忽略，不能当作整批拒收。
                Invoke(pair.B, "SendReleaseFiles", pair.Back, "future-pause:" + number + ":" + id);
                Check(Offers(pair.A) == 1 && events.IsEmpty, "未知通知改变了邀请");
                TcpClient client;
                using (SslStream stream = FileRequest(pair, item, out client))
                using (client)
                {
                    pair.B.NotifyReceivePaused(pair.Back, number, id);
                    Wait(pending, "活动流没有收到暂停通知");
                    Check(pair.A.HasActiveOutgoingTransfer(pair.Target.Id, number, id)
                        && !pair.A.CancelOutgoingFile(pair.Target.Id, number, id, "已送达", true, true), "删记录强杀活动流");
                }
                Wait(() => events.Contains("对方已暂停"), "暂停断流误报中断");
                Check(!events.Contains("传输中断或保存确认未送达") && pair.A.CanCancelOutgoingFile(pair.Target.Id, number, id)
                    && !pending(), "暂停丢失授权或残留旧代次");

                using (SslStream stream = FileRequest(pair, item, out client))
                using (client)
                {
                    Wait(() => events.LastOrDefault() == FileTransferState.AwaitingSave, "恢复后没有继续发送");
                    Invoke(pair.B, "SendReleaseFiles", pair.Back, "pause:" + number + ":" + id);
                    Check(pending(), "未标记活动流暂停");
                    TcpClient newer;
                    using (SslStream second = FileRequest(pair, item, out newer))
                    using (newer)
                        Check(!pending(), "续传沿用了旧连接的暂停");
                }
                Wait(() => events.LastOrDefault() == "传输中断或保存确认未送达", "旧暂停污染了新断流");
                Invoke(pair.B, "SendReleaseFiles", pair.Back, "pause:" + number + ":" + id);
                Check(events.Last() == "对方已暂停", "断流后收到暂停仍显示中断");
                string target = Path.Combine(root, "resumed.bin");
                File.WriteAllBytes(LanService.PartialPath(pair.Back, number, item.Item2, target), new byte[] { 3, 5 });
                int before = events.Count;
                Task<string> resumed;
                lock (Field(pair.B, "gate"))
                {
                    var notices = (IDictionary)Field(pair.B, "pendingReleases");
                    IPEndPoint endpoint = pair.Back.Endpoint;
                    pair.Back.Online = false;
                    pair.Back.Endpoint = new IPEndPoint(IPAddress.Parse("192.0.2.1"), pair.A.Port);
                    pair.B.NotifyReceivePaused(pair.Back, number, id);
                    Check(notices.Count == 1, "未能模拟暂停通知待发");
                    pair.Back.Endpoint = endpoint;
                    pair.Back.Online = true;
                    resumed = pair.B.ReceiveFileAsync(pair.Back, number, item.Item2, target, null, CancellationToken.None);
                    Check(notices.Count == 0, "立即续传仍保留待发暂停通知");
                }
                resumed.GetAwaiter().GetResult();
                Wait(() => events.LastOrDefault() == "对方已校验保存", "续传没有保存回执");
                Invoke(pair.B, "SendReleaseFiles", pair.Back, "pause:" + number + ":" + id);
                Check(events.Skip(before).First() == "发送中" && events.Last() == "对方已校验保存"
                    && File.ReadAllBytes(target).SequenceEqual(File.ReadAllBytes(pair.Source)), "续传字节错误或迟到暂停覆盖了保存");
            }
        }

        private static void ConcurrentStreams(string root)
        {
            using(var pair=new Pair(root)) {
                var item=pair.Send(1).Single();var events=new ConcurrentQueue<string>();ChatRecord record=pair.A.OutgoingRecord(pair.Target.Id,item.Item1);
                pair.A.TransferChanged+=(r,id,pct,state,rate)=>{events.Enqueue(state);r.Transfers.Single(f=>f.Id==id).SetOutgoingProgress(pct,state,rate);};
                TcpClient firstClient,secondClient;
                using(SslStream first=FileRequest(pair,item,out firstClient))using(firstClient) {
                    using(SslStream second=FileRequest(pair,item,out secondClient))using(secondClient) {secondClient.Close();}
                    Wait(()=>{lock(Field(pair.A,"gate"))return ((IDictionary)Field(((IDictionary)Field(pair.A,"offers"))[item.Item1+":0"],"ActiveStreams")).Count==1;},"落败流未释放");
                    Check(!events.Contains("传输中断或保存确认未送达"),"存活流被落败流误报中断");
                    SecureIdentity.WriteText(first,"STORED\n"+item.Item2.Sha256);
                    Wait(()=>events.Contains("对方已校验保存"),"存活流完成事件被吞掉");
                    Check(Completed(pair.A)==1&&record.Transfers[0].Percent==100&&record.Transfers[0].Status=="对方已校验保存","权威完成状态没有修复聊天记录");
                }
                Check(LanService.StoredTimeoutMilliseconds(0)==45000&&LanService.StoredTimeoutMilliseconds(8L*1024*1024)==46000&&LanService.StoredTimeoutMilliseconds(Int64.MaxValue)==600000,"校验超时边界或溢出错误");
            }
        }
        private static void ReliableReleases(string root)
        {
            using(var pair=new Pair(Path.Combine(root,"cancel"))) {
                var files=pair.Send(3);HoldReverseSync(pair.A,BId);HoldReverseSync(pair.B,AId);
                ((TcpListener)Field(pair.B,"tcp")).Stop();var canceled=new ConcurrentQueue<long>();pair.B.OfferCanceled+=(peer,packet)=>canceled.Enqueue(packet);
                pair.A.OutgoingRecord(pair.Target.Id,files[0].Item1).State="未确认送达";
                Check(pair.A.CancelOutgoing(pair.Target.Id,files[0].Item1,"未确认送达",true),"本地取消失败");
                Check(!pair.A.CanCancelOutgoing(pair.Target.Id,files[0].Item1),"取消未立即撤授权");
                Invoke(pair.B,"SyncPeer",pair.Back);Wait(()=>canceled.Contains(files[0].Item1),"单向S未补发取消");
                pair.Target.Online=false;pair.Target.Endpoint=new IPEndPoint(IPAddress.Parse("192.0.2.1"),pair.B.Port);
                Invoke(pair.A, "QueueRelease", pair.Target, "cancel:98765", null, null);
                Invoke(pair.A, "QueueRelease", pair.Target, "cancel:98765", null, null);
                lock(Field(pair.A,"gate"))Check(((IDictionary)Field(pair.A,"pendingReleases")).Count==1,"通知未去重");
                object queued=((IDictionary)Field(pair.A,"pendingReleases")).Values.Cast<object>().Single();
                pair.Target.Online=true;pair.Target.Endpoint=new IPEndPoint(IPAddress.Loopback,1);
                Peer latest=(Peer)typeof(LanService).GetMethod("ReleaseTarget",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(pair.A,new object[]{queued,false});
                Check(latest.Endpoint.Equals(pair.Target.Endpoint),"重试锁死初始旧地址");
                queued.GetType().GetField("CreatedAt",BindingFlags.Instance|BindingFlags.NonPublic).SetValue(queued,TimeSpan.FromMinutes(-11));
                Invoke(pair.A,"RetryReleases");lock(Field(pair.A,"gate"))Check(((IDictionary)Field(pair.A,"pendingReleases")).Count==0,"通知TTL未清理");
                pair.Target.Online=false;pair.Target.Endpoint=new IPEndPoint(IPAddress.Parse("192.0.2.1"),pair.B.Port);
                ChatRecord silent=pair.A.SendMessage(pair.Target,"",new[]{pair.Source});pair.A.CancelOutgoing(pair.Target.Id,silent.Packet,"未确认送达",false);
                lock(Field(pair.A,"gate"))Check(((IDictionary)Field(pair.A,"pendingReleases")).Count==0,"notify=false仍发送通知");
                var notices = (IDictionary)Field(pair.A, "pendingReleases");
                for (int i = 0; i < 65; i++) pair.A.NotifyReceivePaused(pair.Target, 31, i);
                lock (Field(pair.A, "gate"))
                {
                    Check(notices.Count == 64 && notices.Values.Cast<object>().All(item => (string)Field(item, "Body") != "pause:31:0"),
                        "暂停通知未限制在 64 项或未优先淘汰最旧项");
                    pair.A.CancelPendingPause(pair.Target, 31, 1);
                    Check(notices.Count == 63, "继续接收未取消待发暂停通知");
                    foreach (object item in notices.Values)
                        item.GetType().GetField("CreatedAt", BindingFlags.Instance | BindingFlags.NonPublic)
                            .SetValue(item, TimeSpan.FromSeconds(-61));
                    Invoke(pair.A, "RetryReleases");
                    Check(notices.Count == 0, "过期暂停通知仍可补发");
                }
                for (int i = 0; i < 1030; i++)
                    Invoke(pair.A, "QueueRelease", pair.Target, "cancel:" + (200000 + i), null, null);
                pair.A.NotifyReceivePaused(pair.Target, 32, 0);
                lock (Field(pair.A, "gate"))
                    Check(notices.Values.Cast<object>().All(item => ((string)Field(item, "Body")).StartsWith("cancel:")),
                        "满额时暂停通知挤掉取消通知");
                lock(Field(pair.A,"gate"))Check(((IDictionary)Field(pair.A,"pendingReleases")).Count==1024,"通知队列超上限");
                pair.A.Security.Forget(BId);lock(Field(pair.A,"gate"))Check(((IDictionary)Field(pair.A,"pendingReleases")).Count==0,"撤信没有清通知");
            }
            using(var pair=new Pair(Path.Combine(root,"reject"))) {
                var files=pair.Send(2);HoldReverseSync(pair.A,BId);HoldReverseSync(pair.B,AId);
                pair.B.ReceiveFileAsync(pair.Back,files[0].Item1,files[0].Item2,Path.Combine(root,"saved.bin"),null,CancellationToken.None).GetAwaiter().GetResult();
                ((TcpListener)Field(pair.A,"tcp")).Stop();pair.B.RejectFiles(pair.Back,files[1].Item1);
                Invoke(pair.A,"SyncPeer",pair.Target);Wait(()=>Offers(pair.A)==1,"S未补发拒收或已完成项被移除");
                Check(Completed(pair.A)==1,"拒收破坏已完成历史");
            }
        }
        private sealed class DetailProgress : IProgress<TransferProgress> {
            internal Action<TransferProgress> Changed;
            public void Report(TransferProgress value){Changed(value);}
        }
        private static void LostStored(string root)
        {
            using(var pair=new Pair(root)) {
                var item=pair.Send(1).Single();HoldReverseSync(pair.A,BId);HoldReverseSync(pair.B,AId);
                var details=new DetailProgress{Changed=value=>{if(value.Stage=="正在校验") {
                    ((TcpListener)Field(pair.A,"tcp")).Stop();
                    lock(Field(pair.B,"gate"))foreach(TcpClient socket in ((HashSet<TcpClient>)Field(pair.B,"connections")).ToArray())socket.Close();
                }}};
                string path=Path.Combine(root,"saved.bin");pair.B.ReceiveFileAsync(pair.Back,item.Item1,item.Item2,path,null,CancellationToken.None,false,details).GetAwaiter().GetResult();
                Wait(()=>!pair.A.HasActiveOutgoingTransfer(pair.Target.Id,item.Item1),"失败主连接未释放");
                Check(File.ReadAllBytes(path).SequenceEqual(File.ReadAllBytes(pair.Source))&&Completed(pair.A)==0,"落盘或丢回执夹具无效");
                foreach(string body in new[]{"stored:"+item.Item1+":0:"+new string('0',64),"stored:-1:0:"+item.Item2.Sha256,"stored:"+item.Item1+":-1:"+item.Item2.Sha256}) {
                    Packet packet;Protocol.TryParse(Protocol.Encode(1,pair.B.Login,pair.B.Host,Protocol.ReleaseFiles,body,null,BId,null,pair.B.Security.Fingerprint),out packet);Invoke(pair.A,"Handle",packet,pair.Target.Endpoint,true);
                }
                Packet fake;Protocol.TryParse(Protocol.Encode(1,pair.B.Login,pair.B.Host,Protocol.ReleaseFiles,"stored:"+item.Item1+":0:"+item.Item2.Sha256,null,BId,null,new string('a',64)),out fake);
                Invoke(pair.A,"Handle",fake,pair.Target.Endpoint,true);Check(Completed(pair.A)==0,"伪造确认被接受");
                Invoke(pair.A,"SyncPeer",pair.Target);Wait(()=>Completed(pair.A)==1,"S未补发已保存确认");
                Check(pair.A.OutgoingRecord(pair.Target.Id,item.Item1)!=null,"补确认破坏原邀请");
            }
        }
        private static void ReverseCancel(string root)
        {
            using(var pair=new Pair(root))using(var cancel=new CancellationTokenSource()) {
                var item=pair.Send(1).Single();HoldReverseSync(pair.A,BId);HoldReverseSync(pair.B,AId);
                ((TcpListener)Field(pair.A,"tcp")).Stop();object pd=null;
                var ready=new ManualResetEventSlim(false);var release=new ManualResetEventSlim(false);
                var details=new DetailProgress{Changed=value=>{if(value.Stage==null&&value.Percent==0){ready.Set();release.Wait(3000);}}};
                Task<string> receive=pair.B.ReceiveFileAsync(pair.Back,item.Item1,item.Item2,Path.Combine(root,"cancel.bin"),null,cancel.Token,false,details);
                Wait(()=>{lock(Field(pair.B,"gate")){pd=((IList)Field(pair.B,"pendingDownloads")).Cast<object>().FirstOrDefault();return pd!=null;}},"未登记反向接收");
                Invoke(pair.A,"SyncPeer",pair.Target);Check(ready.Wait(3000),"未进入反向P接收");
                Check(Field(pd,"DirectClient")==null&&Field(pd,"PushedClient")!=null,"反向流或直连清理无效");
                Stopwatch timing=Stopwatch.StartNew();cancel.Cancel();release.Set();bool stopped=false;
                try{receive.GetAwaiter().GetResult();}catch(OperationCanceledException){stopped=true;}
                Check(stopped&&timing.ElapsedMilliseconds<2000&&!((TcpClient)Field(pd,"PushedClient")).Connected,"反向P取消未立即关闭socket");
            }
        }
        private static void Batch(string root)
        {
            Packet parsed;byte[] hello=Protocol.Encode(0,"test","host",Protocol.Entry|Protocol.Utf8,"","",AId,null,new string('a',64));
            Check(Protocol.TryParse(hello.Concat(Encoding.ASCII.GetBytes("FQREV=1\0")).ToArray(),out parsed)&&parsed.ReverseConnections&&!parsed.BatchFiles,"FQREV 被错误复用为批量能力");
            Check(Protocol.TryParse(hello.Concat(Encoding.ASCII.GetBytes("FQBATCH=1\0")).ToArray(),out parsed)&&parsed.BatchFiles&&!parsed.ReverseConnections,"独立批量能力解析错误");
            using(var pair=new Pair(root))
            {
                var files=pair.Send(80);var clients=new HashSet<object>();string received=Path.Combine(root,"received");Directory.CreateDirectory(received);
                for(int index=0;index<files.Count;index++)
                {
                    var item=files[index];pair.B.ReceiveFileAsync(pair.Back,item.Item1,item.Item2,Path.Combine(received,index+".bin"),null,CancellationToken.None).GetAwaiter().GetResult();
                    object channel=Idle(pair.B);if(channel!=null)clients.Add(Field(channel,"Client"));
                }
                Check(clients.Count==2,"80件没有按64件上限复用为两条连接");
                var legacy=pair.Send(1)[0];object legacyOffer;
                lock(Field(pair.A,"gate")) {
                    legacyOffer=((IDictionary)Field(pair.A,"offers"))[legacy.Item1+":"+legacy.Item2.Id];
                    legacyOffer.GetType().GetField("TransferState").SetValue(legacyOffer,"已发送（非保存确认）");
                    legacyOffer.GetType().GetField("Percent").SetValue(legacyOffer,100);
                }
                legacy.Item2.Sha256=new string('0',64);
                try{pair.B.ReceiveFileAsync(pair.Back,legacy.Item1,legacy.Item2,Path.Combine(root,"legacy-failed.bin"),null,CancellationToken.None).GetAwaiter().GetResult();throw new Exception("错误摘要未被拒绝");}catch(IOException){}
                Wait(()=>!pair.A.HasActiveOutgoingTransfer(pair.Target.Id,legacy.Item1),"错误摘要连接没有释放");
                Check((string)Field(legacyOffer,"TransferState")=="已发送（非保存确认）","历史完成项在失败重收后退回待处理");
                pair.A.Settings.PendingFileLimit=100;Capacity(pair.A,100);
                using(LanService other=Node(Path.Combine(root,"c"),"33333333333333333333333333333333"))
                {
                    Peer sender=Find(other,pair.A);other.VerifyPeer(sender);bool denied=false;
                    try{other.ReceiveFileAsync(sender,files[0].Item1,files[0].Item2,Path.Combine(root,"unauthorized.bin"),null,CancellationToken.None).GetAwaiter().GetResult();}catch(IOException){denied=true;}
                    Check(denied&&!File.Exists(Path.Combine(root,"unauthorized.bin")),"其他已信任设备取得了未授权附件");
                }
                var fresh=pair.Send(1)[0];
                pair.B.ReceiveFileAsync(pair.Back,fresh.Item1,fresh.Item2,Path.Combine(root,"fresh.bin"),null,CancellationToken.None).GetAwaiter().GetResult();
                var batchClients=(IDictionary)Field(pair.A,"fileBatchPeers");TcpClient active;
                lock(Field(pair.A,"gate"))active=batchClients.Keys.Cast<TcpClient>().First();
                Check(active.Connected,"撤信前批量连接已经关闭");
                Wait(()=>Completed(pair.A)==81,"撤信前 81 件附件未取得保存确认");
                pair.A.Security.ConfirmPeer=(name,code)=>false;
                Stopwatch timing=Stopwatch.StartNew();pair.A.Security.Forget(BId);
                Check(!active.Connected&&timing.ElapsedMilliseconds<1000,"撤信未立即关闭批量连接");
                Check(Offers(pair.A)==0,"撤信后仍保留该指纹的发送授权");
                byte[] expected=File.ReadAllBytes(pair.Source);
                string[] saved=Directory.GetFiles(received);
                Check(saved.Length==80&&saved.Concat(new[]{Path.Combine(root,"fresh.bin")}).All(path=>File.ReadAllBytes(path).SequenceEqual(expected)),"撤信改写了已保存的文件");
            }
        }
        private static void Boundary(string root)
        {
            using(var pair=new Pair(root))
            {
                var file=pair.Send(1)[0];int injected=0;pair.A.MessageReceived+=message=>Interlocked.Increment(ref injected);
                using(var client=new TcpClient())
                {
                    client.Connect(IPAddress.Loopback,pair.A.Port);client.ReceiveTimeout=2000;client.GetStream().Write(new byte[]{70,81,50,10},0,4);
                    using(SslStream tls=pair.B.Security.Client(client,pair.A.Security.Fingerprint))
                    {
                        byte[] hello=Protocol.Encode(0,pair.B.Login,pair.B.Host,Protocol.Entry|Protocol.Utf8,"","",BId,null,pair.B.Security.Fingerprint);
                        SecureIdentity.WriteFrame(tls,hello.Concat(Encoding.ASCII.GetBytes("FQBATCH=1\0")).ToArray());SecureIdentity.ReadFrame(tls,4096);
                        SecureIdentity.WriteText(tls,"YES");Check(SecureIdentity.ReadText(tls,16)=="YES","认证失败");
                        SecureIdentity.WriteText(tls,"F\n"+pair.B.Port);
                        SecureIdentity.WriteFrame(tls,Protocol.Encode(1,pair.B.Login,pair.B.Host,Protocol.GetFile|Protocol.Utf8,file.Item1.ToString("x")+":"+file.Item2.Id.ToString("x")+":0:",null,BId,null,pair.B.Security.Fingerprint));
                        Check(SecureIdentity.ReadText(tls,256).StartsWith("OK\n",StringComparison.Ordinal),"授权请求失败");
                        Check(SecureIdentity.Hash(SecureIdentity.ReadBytes(tls,(int)file.Item2.Size))==file.Item2.Sha256,"正文损坏");
                        SecureIdentity.WriteText(tls,"STORED\n"+file.Item2.Sha256);Check(SecureIdentity.ReadText(tls,16)=="NEXT","未确认批量边界");
                        SecureIdentity.WriteText(tls,"M\n"+pair.B.Port);
                        SecureIdentity.WriteFrame(tls,Protocol.Encode(2,pair.B.Login,pair.B.Host,Protocol.SendMessage|Protocol.Utf8,"invalid-batch-message",null,BId,null,pair.B.Security.Fingerprint));
                        bool rejected=false;try{SecureIdentity.ReadText(tls,16);}catch(IOException){rejected=true;}
                        Check(rejected&&injected==0,"批量通道接受了非F帧或保持了异常连接");
                    }
                }
            }
        }
        private static void CrashWriter(string root)
        {
            var pair=new Pair(root);var files=pair.Send(100);
            pair.A.TransferChanged+=(record,id,percent,state,rate)=>{
                if(state!="对方已校验保存")return;
                Console.WriteLine("CRASH_READY");Console.Out.Flush();new ManualResetEventSlim(false).Wait();
            };
            pair.B.ReceiveFileAsync(pair.Back,files[0].Item1,files[0].Item2,Path.Combine(root,"saved.bin"),null,CancellationToken.None).GetAwaiter().GetResult();
            throw new Exception("崩溃写入夹具不应正常返回");
        }
        private static void Recovery(string root)
        {
            Directory.CreateDirectory(root);string executable=Assembly.GetExecutingAssembly().Location;
            var info=new ProcessStartInfo(executable,"\""+root+"\" crash-writer"){UseShellExecute=false,CreateNoWindow=true,RedirectStandardOutput=true,RedirectStandardError=true};
            using(Process child=Process.Start(info))
            {
                try
                {
                    Task<string> ready=Task.Run(()=>child.StandardOutput.ReadLine());Check(ready.Wait(30000)&&ready.Result=="CRASH_READY","崩溃夹具未到确认日志边界");
                    Check(!child.HasExited&&String.Equals(child.MainModule.FileName,executable,StringComparison.OrdinalIgnoreCase),"子进程归属错误");
                    child.Kill();Check(child.WaitForExit(10000),"崩溃进程没有退出");
                }
                finally {if(!child.HasExited&&String.Equals(child.MainModule.FileName,executable,StringComparison.OrdinalIgnoreCase)){child.Kill();child.WaitForExit(10000);}}
            }
            string journal=Path.Combine(root,"a/transfer-offer-completions.log");Check(File.ReadAllBytes(journal).Length>0,"崩溃前没有同步确认日志");
            string[] confirmation=File.ReadLines(journal).First().Split(':');
            string snapshot=Path.Combine(root,"a/transfer-offers.json");
            var serializer=new System.Web.Script.Serialization.JavaScriptSerializer();
            LanService.StoredOffer[] saved=serializer.Deserialize<LanService.StoredOffer[]>(File.ReadAllText(snapshot));
            saved.Single(item=>item.Key==confirmation[0]+":"+confirmation[1]).ExpiresTicks=DateTime.UtcNow.AddSeconds(-5).Ticks;
            SecureIdentity.AtomicBytes(snapshot,Encoding.UTF8.GetBytes(serializer.Serialize(saved)));
            File.AppendAllText(journal,"999:0:partial",new UTF8Encoding(false));
            using(LanService restored=Node(Path.Combine(root,"a"),AId,false))
            {
                Check(Offers(restored)==100&&Completed(restored)==1,"确认日志、续期或末尾半条恢复错误");
                ChatRecord recovered=restored.CompletedOutgoingRecords().Single();
                Check(recovered.Transfers.Single(file=>file.Id==Int32.Parse(confirmation[1])).Status=="对方已校验保存"&&
                    recovered.Transfers.Single(file=>file.Id==Int32.Parse(confirmation[1])).Percent==100,"日志重放未同步恢复Record.Transfers");
                restored.Settings.PendingFileLimit=100;Capacity(restored,1);bool full=false;try{Capacity(restored,2);}catch(InvalidOperationException){full=true;}
                Check(full,"崩溃恢复后已完成项重占额度或待处理额度失效");
            }
            Check(File.ReadAllBytes(Path.Combine(root,"saved.bin")).SequenceEqual(new byte[]{3,5,7,11}),"崩溃恢复损坏了单份正式文件");
            File.WriteAllText(journal,"broken-record\n",new UTF8Encoding(false));bool corrupt=false;
            try{using(Node(Path.Combine(root,"a"),AId,false)){} }catch(IOException){corrupt=true;}
            Check(corrupt&&File.ReadAllText(journal)=="broken-record\n","完整损坏记录被静默忽略或清空");
        }
        private static void Eviction(string root)
        {
            using(var pair=new Pair(root))
            {
                var files=pair.Send(1105);string received=Path.Combine(root,"r");Directory.CreateDirectory(received);
                for(int index=0;index<files.Count;index++)pair.B.ReceiveFileAsync(pair.Back,files[index].Item1,files[index].Item2,Path.Combine(received,index+".bin"),null,CancellationToken.None).GetAwaiter().GetResult();
                Check(Completed(pair.A)==1105,"1105件没有全部确认保存");
                pair.A.Settings.PendingFileLimit=100;Capacity(pair.A,100);Check(Offers(pair.A)==1000,"完成缓存未淘汰到1000项");
                pair.Send(100);bool full=false;try{Capacity(pair.A,1);}catch(InvalidOperationException){full=true;}
                Check(full&&Offers(pair.A)==1100&&Directory.GetFiles(received).Length==1105,"完成缓存占了额度或文件出现副本");
            }
            using(LanService restored=Node(Path.Combine(root,"a"),AId,false))
            {
                Check(Offers(restored)==1100&&Completed(restored)==1000,"淘汰后的完成/待处理状态未跨重启保留");
                restored.Settings.PendingFileLimit=100;bool full=false;try{Capacity(restored,1);}catch(InvalidOperationException){full=true;}Check(full,"重启后待处理额度失效");
            }
        }
        private static void JournalCleanup(string root)
        {
            string journal=Path.Combine(root,"a/transfer-offer-completions.log");
            using(var pair=new Pair(root)) {
                pair.Send(1);File.WriteAllText(journal,"unfinished",new UTF8Encoding(false));File.SetAttributes(journal,FileAttributes.ReadOnly);
                try {
                    var second=pair.Send(1)[0];Check(Offers(pair.A)==2,"已提交的新邀请未进入内存");
                    Check(pair.A.CancelOutgoing(pair.Target.Id,second.Item1,null,false),"快照提交后的日志清理失败被误报为撤销失败");
                    Check(Offers(pair.A)==1,"撤销未同步当前内存");
                }finally{File.SetAttributes(journal,FileAttributes.Normal);}
            }
            using(var restored=Node(Path.Combine(root,"a"),AId,false))Check(Offers(restored)==1,"重启恢复授权与当前内存分叉");
        }
        private static void JournalFailure(string root)
        {
            using(var pair=new Pair(root)) {
                var files=pair.Send(2);string journal=Path.Combine(root,"a/transfer-offer-completions.log");Directory.CreateDirectory(journal);
                string target=Path.Combine(root,"saved.bin");
                try {
                    pair.B.ReceiveFileAsync(pair.Back,files[0].Item1,files[0].Item2,target,null,CancellationToken.None).GetAwaiter().GetResult();
                    Check(File.ReadAllBytes(target).SequenceEqual(new byte[]{3,5,7,11}),"回执失败丢失本地正式文件");
                    Check(Idle(pair.B)==null,"未落盘确认仍发NEXT并复用连接");
                    Check(Completed(pair.A)==0,"写日志失败却已标记完成");
                }finally{Directory.Delete(journal);}
                pair.B.ReceiveFileAsync(pair.Back,files[1].Item1,files[1].Item2,Path.Combine(root,"second.bin"),null,CancellationToken.None).GetAwaiter().GetResult();
                Wait(()=>Completed(pair.A)==2,"故障恢复后新文件或补确认未提交");
                Check(Directory.GetFiles(root,"saved*").Length==1,"回执丢失造成重复副本");
            }
        }
        private static void CancelIsolation(string root)
        {
            using(var pair=new Pair(root))
            using(var reverse=new BlockingCollection<IncomingMessage>()) {
                var inbox = new LocalStore(Path.Combine(root, "cancel-history"));
                pair.B.OfferCanceled += (peer, packet) => inbox.CommitIncomingCancellation(peer.Id, packet, null);
                pair.A.MessageReceived+=reverse.Add;
                var forward=pair.Send(2);var cancel=pair.Send(1)[0];
                pair.B.SendMessage(pair.Back,"",new[]{pair.Source,pair.Source});IncomingMessage incoming;
                Check(reverse.TryTake(out incoming,10000),"反向邀请未到达");
                HoldReverseSync(pair.A,BId);HoldReverseSync(pair.B,AId);
                Task.WaitAll(pair.B.ReceiveFileAsync(pair.Back,forward[0].Item1,forward[0].Item2,Path.Combine(root,"forward1.bin"),null,CancellationToken.None),
                    pair.A.ReceiveFileAsync(pair.Target,incoming.Record.Packet,incoming.Files[0],Path.Combine(root,"back1.bin"),null,CancellationToken.None));
                object forwardChannel=Idle(pair.B),backChannel=Idle(pair.A);
                Check(forwardChannel!=null&&backChannel!=null,"夹具预热期间连接已空闲过期：forward="+(forwardChannel!=null)+" reverse="+(backChannel!=null));
                object forwardClient=Field(forwardChannel,"Client"),backClient=Field(backChannel,"Client");
                var elapsed=(Stopwatch)typeof(LanService).GetField("clock",BindingFlags.Static|BindingFlags.NonPublic).GetValue(null);
                Console.WriteLine("DETAIL 取消前批量连接闲置 ms：forward="+(elapsed.Elapsed-(TimeSpan)Field(forwardChannel,"IdleSince")).TotalMilliseconds+" reverse="+(elapsed.Elapsed-(TimeSpan)Field(backChannel,"IdleSince")).TotalMilliseconds);
                Check(pair.A.CancelOutgoing(pair.Target.Id,cancel.Item1,null,false),"未取消指定邀请");
                typeof(LanService).GetMethod("SendReleaseFiles",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(pair.A,new object[]{pair.Target,"cancel:"+cancel.Item1});
                pair.B.ReceiveFileAsync(pair.Back,forward[1].Item1,forward[1].Item2,Path.Combine(root,"forward2.bin"),null,CancellationToken.None).GetAwaiter().GetResult();
                Check(Idle(pair.B)!=null,"取消甲后的乙没有可复用连接");
                Check(Object.ReferenceEquals(forwardClient,Field(Idle(pair.B),"Client")),"取消甲后乙未沿原连接完成");
                Console.WriteLine("DETAIL 反向复用前原连接闲置 ms="+(elapsed.Elapsed-(TimeSpan)Field(backChannel,"IdleSince")).TotalMilliseconds);
                pair.A.ReceiveFileAsync(pair.Target,incoming.Record.Packet,incoming.Files[1],Path.Combine(root,"back2.bin"),null,CancellationToken.None).GetAwaiter().GetResult();
                Check(Object.ReferenceEquals(backClient,Field(Idle(pair.A),"Client")),"取消出站甲误关反向接收连接");
                Check(new LocalStore(inbox.Root).IncomingOfferCanceled(pair.Back.Id, cancel.Item1),
                    "接收端未先保存指定邀请的取消再确认");
                Check(File.ReadAllBytes(Path.Combine(root,"forward2.bin")).SequenceEqual(File.ReadAllBytes(pair.Source))&&File.ReadAllBytes(Path.Combine(root,"back2.bin")).SequenceEqual(File.ReadAllBytes(pair.Source)),"正反向内容不符");
                pair.A.MessageReceived-=reverse.Add;
            }
        }
        private static void StaleReverse(string root)
        {
            using(var pair=new Pair(root)) {
                var files=pair.Send(2);
                HoldReverseSync(pair.A,BId);
                pair.B.ReceiveFileAsync(pair.Back,files[0].Item1,files[0].Item2,Path.Combine(root,"first.bin"),null,CancellationToken.None).GetAwaiter().GetResult();
                object channel=Idle(pair.B);Check(channel!=null,"未预热批量连接");
                ((Timer)Field(channel,"IdleTimer")).Change(Timeout.Infinite,Timeout.Infinite);
                ((TcpListener)Field(pair.A,"tcp")).Stop();
                lock(Field(pair.A,"gate"))foreach(TcpClient client in ((IDictionary)Field(pair.A,"fileBatchPeers")).Keys)client.Close();
                lock(Field(pair.A,"gate"))((HashSet<string>)Field(pair.A,"activeSyncPeers")).Remove(BId);
                pair.B.ReceiveFileAsync(pair.Back,files[1].Item1,files[1].Item2,Path.Combine(root,"reverse.bin"),null,CancellationToken.None).GetAwaiter().GetResult();
                Check(File.ReadAllBytes(Path.Combine(root,"reverse.bin")).SequenceEqual(File.ReadAllBytes(pair.Source)),"反向重试内容不符");
                Check(Idle(pair.B)==null,"反向P被误回收为批量连接");
                Check(Directory.GetFiles(root,"reverse*").Length==1,"单次接收产生重复文件");
            }
        }
    }
}
