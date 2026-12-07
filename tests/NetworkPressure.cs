using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using FeiqLight;

public static class NetworkPressure
{
    private static string root;
    private static void Mark(string name) { File.WriteAllText(Path.Combine(root,name),"OK"); }
    private static void Wait(Func<bool> condition,string reason,int milliseconds=120000) {
        Stopwatch timer=Stopwatch.StartNew();
        while(!condition()){if(File.Exists(Path.Combine(root,"failed"))||timer.ElapsedMilliseconds>milliseconds)throw new Exception(reason);Thread.Sleep(5);}
    }
    private static void Barrier(string phase){Mark("w-"+phase);Wait(()=>File.Exists(Path.Combine(root,"a-"+phase)),"Android未到达 "+phase);}
    private sealed class Hold : IProgress<TransferProgress> {
        private readonly Action action;private bool held;
        internal Hold(Action action){this.action=action;}
        public void Report(TransferProgress progress){if(!held){held=true;action();}}
    }
    public static int Main(string[] args) {
        Console.OutputEncoding=Encoding.UTF8;root=args[2];
        try{Run(Int32.Parse(args[0]),Int32.Parse(args[1]));return 0;}
        catch(Exception error){Console.Error.WriteLine(error);Mark("failed");return 1;}
    }
    private static void Run(int port,int android) {
        string sources=Path.Combine(root,"ws"),received=Path.Combine(root,"wr");Directory.CreateDirectory(sources);Directory.CreateDirectory(received);
        var files=new List<string>();
        for(int i=0;i<1000;i++){string path=Path.Combine(sources,"Win-"+i+".bin");byte[] bytes=new byte[8192];new Random(i).NextBytes(bytes);File.WriteAllBytes(path,bytes);files.Add(path);}
        using(var node=new LanService(new AppSettings{ConcurrentReceiveLimit=6,AutoReceiveFiles=true,ReceiveFolder=received},port,true,"pressure-windows"))
        using(var incoming=new BlockingCollection<IncomingMessage>())using(var longRelease=new ManualResetEventSlim()) {
            int saved=0,blocked=0,texts=0;var receipts=new ConcurrentDictionary<string,bool>();var errors=new ConcurrentQueue<string>();
            node.ConfigureSecurity(Path.Combine(root,"wk"),(name,code)=>true);
            node.MessageReceived+=message=>{if(message.Files.Count>0)incoming.Add(message);else Interlocked.Increment(ref texts);};
            node.TransferChanged+=(record,id,percent,state,rate)=>{if(state=="对方已校验保存")receipts.TryAdd(record.Packet+":"+id,true);};
            node.Error+=text=>{errors.Enqueue(text);Console.Error.WriteLine("NOTICE "+text);};
            node.Start();Mark("w-ready");Wait(()=>node.Peers.Any(peer=>peer.Endpoint.Port==android),"未发现Android");Peer target=node.Peers.Single(peer=>peer.Endpoint.Port==android);Wait(()=>node.Security.IsTrusted(target.DeviceId,target.Fingerprint),"Android首次配对未完成");Barrier("paired");
            var receiveJobs=new BlockingCollection<Tuple<IncomingMessage,Attachment>>();
            Task dispatcher=Task.Factory.StartNew(()=>{foreach(var message in incoming.GetConsumingEnumerable())foreach(var file in message.Files)receiveJobs.Add(Tuple.Create(message,file));receiveJobs.CompleteAdding();},TaskCreationOptions.LongRunning);
            Task[] receivers=Enumerable.Range(0,6).Select(index=>Task.Factory.StartNew(()=>{
                foreach(var entry in receiveJobs.GetConsumingEnumerable()) {
                    var message=entry.Item1;var file=entry.Item2;string path=Path.Combine(received,message.Record.Packet+"-"+file.Id+".bin");
                    IProgress<TransferProgress> hold=message.Record.Text=="long"?new Hold(()=>{Interlocked.Increment(ref blocked);if(!longRelease.Wait(45000))throw new Exception("长流未释放");}):null;
                    try {
                        node.ReceiveFileAsync(message.Peer,message.Record.Packet,file,path,null,
                            CancellationToken.None,false,hold).GetAwaiter().GetResult();
                    } catch(Exception error) {
                        Console.Error.WriteLine("RECEIVE FAILED packet="+message.Record.Packet+" file="+file.Id+
                            " name="+file.Name+" saved="+Volatile.Read(ref saved)+": "+error);
                        throw;
                    }
                    if(new FileInfo(path).Length!=file.Size||SecureIdentity.HashFile(path)!=file.Sha256)throw new Exception("Windows落盘校验不一致");Interlocked.Increment(ref saved);
                }
            },TaskCreationOptions.LongRunning)).ToArray();
            try {
                var sent=new List<ChatRecord>();Stopwatch bulk=Stopwatch.StartNew();
                for(int i=0;i<1000;i+=20)sent.Add(node.SendMessage(target,"bulk",files.Skip(i).Take(20).ToArray()));
                Wait(()=>sent.All(record=>record.State=="已送达"),"50条文件邀请未全部ACK");
                Wait(()=>Volatile.Read(ref saved)==1000||receivers.Any(job=>job.IsFaulted),"1000文件接收未完成");foreach(var job in receivers)if(job.IsFaulted)job.GetAwaiter().GetResult();
                Wait(()=>receipts.Count==1000,"Windows缺少STORED回执");Barrier("bulk");
                Console.WriteLine("PASS Windows bidirectional bulk: ACK=50, received=1000, STORED=1000, concurrency=6, ms="+bulk.ElapsedMilliseconds);
                string large=Path.Combine(sources,"long.bin");File.WriteAllBytes(large,new byte[8*1024*1024]);
                node.SendMessage(target,"long",Enumerable.Repeat(large,6).ToArray());Wait(()=>Volatile.Read(ref blocked)==6,"Windows未建立六路长流");Barrier("active");Stopwatch held=Stopwatch.StartNew();
                var latency=new List<long>();
                for(int i=0;i<20;i++) {Stopwatch timer=Stopwatch.StartNew();ChatRecord text=node.SendMessage(target,"control-"+i,null);Wait(()=>text.State=="已送达","长流期间文字未送达",5000);latency.Add(timer.ElapsedMilliseconds);}
                Wait(()=>Volatile.Read(ref texts)==20,"Windows未收到20条文字");
                if(latency.Max()>=500)throw new Exception("长流期间ACK超过500ms："+latency.Max());
                while(held.ElapsedMilliseconds<20000)Thread.Sleep(50);longRelease.Set();Wait(()=>Volatile.Read(ref saved)==1006||receivers.Any(job=>job.IsFaulted),"长流接收未完成");foreach(var job in receivers)if(job.IsFaulted)job.GetAwaiter().GetResult();
                Wait(()=>receipts.Count==1006,"长流STORED不完整");Barrier("done");
                if(errors.Any())throw new Exception("压力期间出现网络错误："+String.Join(" | ",errors));
                Console.WriteLine("PASS Windows six streams held 20s: text ACK=20, max_ms="+latency.Max()+", files=1006, no errors");
            }finally{longRelease.Set();incoming.CompleteAdding();dispatcher.Wait();Task.WaitAll(receivers);receiveJobs.Dispose();}
        }
    }
}
