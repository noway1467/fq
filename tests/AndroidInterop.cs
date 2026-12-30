using System;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Threading;
using System.Text;
using FeiqLight;

public static class AndroidInteropHost
{
    [System.Runtime.InteropServices.DllImport("kernel32.dll")] private static extern uint SetErrorMode(uint mode);
    private sealed class RateProgress : IProgress<TransferProgress>
    {
        public bool Observed;
        public void Report(TransferProgress value) { if(value.BytesPerSecond>0)Observed=true; Thread.Sleep(8); }
    }
    private sealed class PauseAtProgress : IProgress<int>
    {
        private readonly CancellationTokenSource cancel;
        public PauseAtProgress(CancellationTokenSource cancel) { this.cancel = cancel; }
        public void Report(int percent) { if (percent > 0 && percent < 100) cancel.Cancel(); }
    }
    private static readonly string UnicodeText=String.Concat(Enumerable.Repeat("𠮷 e\u0301 👩🏽‍💻 👨‍👩‍👧‍👦 🇨🇳 1️⃣ (๑•̀ㅂ•́)و✧\t\r\n",400));
    public static int Main(string[] args)
    {
        // 测试失败写入日志和退出码，不让 Windows 错误对话框阻塞无人值守回归。
        SetErrorMode(0x0001 | 0x0002);
        try { return Run(args); }
        catch(Exception error) { Console.Error.WriteLine("INTEROP HOST FAIL: "+error.GetType().Name+": "+error.Message);Console.Error.WriteLine(error.StackTrace);return 1; }
    }
    private static int Run(string[] args)
    {
        Console.OutputEncoding = Encoding.UTF8;
        if (args[0] == "--issuer-list")
        {
            using (var identity = new SecureIdentity(Path.Combine(args[1], "windows-security")))
                VerifyIssuerList(identity, Int32.Parse(args[2]), args[3]);
            return 0;
        }
        long size = Int64.Parse(args[2]); byte[] bytes = new byte[65536]; for (int i = 0; i < bytes.Length; i++) bytes[i] = (byte)(i * 17 + 3);
        string source = Path.Combine(args[1], "Windows资料😀.bin");
        string pauseSource = Path.Combine(args[1], "Windows暂停互通.bin");
        long pauseSize = 2L * 1024 * 1024 + 7;
        var historyBundle=new HistoryBackup.Bundle{contacts=new[]{new HistoryBackup.Contact{id="device:"+new string('3',32),name="历史 中文😀",avatar="builtin:5",messages=new[]{new HistoryBackup.Entry{packet=71,time=1700000000000L,text="跨端压缩加密\nEnglish 😀",files=new[]{new HistoryBackup.FileEntry{id=7,name="附件.txt",size=23}}}}}}};
        File.WriteAllBytes(Path.Combine(args[1],"windows-history.fqh"),HistoryBackup.Encode(historyBundle));
        const string passphrase = "跨端恢复🔑 test 42";
        byte[] locked = HistoryBackup.Encode(historyBundle, passphrase);
        File.WriteAllBytes(Path.Combine(args[1], "windows-protected.fqh"), locked);
        foreach (string wrong in new[] { null, "", "short", "        ", "incorrect password" })
        {
            try { HistoryBackup.Decode(locked, wrong); }
            catch (IOException) { continue; }
            throw new Exception("无效口令打开了受保护备份");
        }
        string avatarImage;
        using(var image = new System.Drawing.Bitmap(128,128)) using(var graphics = System.Drawing.Graphics.FromImage(image)) using(var encoded = new MemoryStream()) {
            graphics.Clear(System.Drawing.Color.Coral);image.Save(encoded,System.Drawing.Imaging.ImageFormat.Jpeg);File.WriteAllBytes(Path.Combine(args[1],"avatar.jpg"),encoded.ToArray());avatarImage="image:"+Convert.ToBase64String(encoded.ToArray());
        }
        using (FileStream output = File.Create(source)) { for (long left = size; left > 0;) { int count = (int)Math.Min(left, bytes.Length); output.Write(bytes, 0, count); left -= count; } }
        using (FileStream output = File.Create(pauseSource)) { for (long left = pauseSize; left > 0;) { int count = (int)Math.Min(left, bytes.Length); output.Write(bytes, 0, count); left -= count; } }
        Exception error = null; bool received = false; ManualResetEvent complete = new ManualResetEvent(false);
        using (LanService node = new LanService(new AppSettings { Avatar = "builtin:15", Nickname = "Windows 测试👩🏽‍💻", Group = "互通验证", ReceiveFolder = Path.Combine(args[1], "received") }, Int32.Parse(args[0]), true, "windows-test"))
        {
            int outgoingRate=0;node.TransferChanged+=(record,id,percent,state,rate)=>{if(rate>0)Interlocked.Exchange(ref outgoingRate,1);};
            ChatRecord cancelControl=null,rejectControl=null,pauseFromAndroid=null;int savedConfirmation=0,unexpectedInterruption=0,pauseFromAndroidSeen=0,pauseFromAndroidSaved=0;
            node.TransferChanged+=(record,id,percent,state,rate)=>{
                if(record.Text.StartsWith("Windows→安卓：",StringComparison.Ordinal)) {
                    if(state=="对方已校验保存")Interlocked.Exchange(ref savedConfirmation,1);
                    if(state=="传输中断或保存确认未送达")Interlocked.Exchange(ref unexpectedInterruption,1);
                }
                if(pauseFromAndroid!=null&&record.Packet==pauseFromAndroid.Packet&&id==0) {
                    if(state=="对方已暂停"&&Interlocked.Exchange(ref pauseFromAndroidSeen,1)==0)
                        File.WriteAllText(Path.Combine(args[1],"pause-from-android-ok"),"OK");
                    if(state=="对方已校验保存"&&Interlocked.Exchange(ref pauseFromAndroidSaved,1)==0)
                        File.WriteAllText(Path.Combine(args[1],"pause-from-android-saved"),"OK");
                }
                if(rejectControl!=null&&record.Packet==rejectControl.Packet&&state=="对方已拒绝") {
                    if(id!=1){error=new Exception("单件拒收误改同批附件");complete.Set();}
                    else File.WriteAllText(Path.Combine(args[1],"reject-control-ok"),"OK");
                }
            };
            node.Error+=text=>Console.Error.WriteLine("NOTICE "+text);
            node.ConfigureSecurity(Path.Combine(args[1],"windows-security"),(name,code)=>{if(code.StartsWith("QR\n"))File.WriteAllText(Path.Combine(args[1],"scan-receiver-ok"),"OK");return true;});
            string clipboard=null;node.ReceiveClipboard=(peer,text,authorized)=>{if(!authorized())return "REJECTED";clipboard=text;return "OK";};
            node.MessageReceived += async message =>
            {
                try
                {
                    if(message.Record.Text=="SCAN_BACK_PREPARE") {
                        node.SendMessage(message.Peer,"SCAN_BACK_READY",null);
                        await System.Threading.Tasks.Task.Run(()=>{var timer=System.Diagnostics.Stopwatch.StartNew();while(!File.Exists(Path.Combine(args[1],"scan-back-go"))&&timer.ElapsedMilliseconds<10000)Thread.Sleep(10);if(!File.Exists(Path.Combine(args[1],"scan-back-go")))throw new Exception("反向扫码未就绪");
                            node.Security.Forget(message.Peer.DeviceId);node.PairFromCode(new PairingCode{DeviceId=message.Peer.DeviceId,Fingerprint=message.Peer.Fingerprint,Endpoints=new[]{message.Peer.Endpoint}});});
                        node.SendMessage(message.Peer,"SCAN_BACK_DONE",null);return;
                    }
                    if(message.Record.Text.StartsWith("M3_REFERENCE_")) {
                        bool originalAtWindows=message.Record.Text.EndsWith("PEER");
                        if(message.Record.ReplyPacket!=777||message.Record.ReplyOutgoing!=originalAtWindows)throw new Exception("Android→Windows 引用方向错误");
                        node.SendReply(message.Peer,message.Record.Text+"_OK",null,new ChatRecord{PeerId=message.Peer.Id,Packet=777,Outgoing=originalAtWindows,Sender="原发送方",Text="原消息"});return;
                    }
                    if(message.Record.Text=="M3_CLIPBOARD_ENABLE") {
                        node.Settings.AllowLanClipboardPush=true;
                        string response=await System.Threading.Tasks.Task.Run(()=>node.PushClipboard(message.Peer,"Windows 剪贴板😀\n第二行"));
                        if(response!="OK")throw new Exception("Windows→Android 剪贴板未写入");node.SendMessage(message.Peer,"M3_CLIPBOARD_READY",null);return;
                    }
                    if(message.Record.Text=="M3_CLIPBOARD_CHECK") {if(clipboard!="Android 剪贴板😀\n第二行")throw new Exception("Android→Windows 剪贴板内容不一致");node.SendMessage(message.Peer,"M3_CLIPBOARD_OK",null);return;}
                    if(message.Record.Text=="REQUEST_CANCEL_CONTROL") {cancelControl=node.SendMessage(message.Peer,"CANCEL_CONTROL",new[]{source});return;}
                    if(message.Record.Text=="CANCEL_CONTROL_START") {
                        message.Peer.Endpoint=new IPEndPoint(IPAddress.Loopback,1);
                        node.CancelOutgoing(message.Peer.Id,cancelControl.Packet,"未确认送达",true);return;
                    }
                    if(message.Record.Text=="REQUEST_REJECT_CONTROL") {rejectControl=node.SendMessage(message.Peer,"REJECT_CONTROL",new[]{source,source,source});return;}
                    if(message.Record.Text=="REJECT_CONTROL_START") {
                        await System.Threading.Tasks.Task.Delay(300);
                        typeof(LanService).GetMethod("SyncPeer",System.Reflection.BindingFlags.Instance|System.Reflection.BindingFlags.NonPublic).Invoke(node,new object[]{message.Peer});return;
                    }
                    if(message.Record.Text=="ANDROID_REJECT_CONTROL") {
                        IPEndPoint endpoint=message.Peer.Endpoint;
                        message.Peer.Endpoint=new IPEndPoint(IPAddress.Loopback,1);node.RejectFiles(message.Peer,message.Record.Packet,message.Files[0].Id);message.Peer.Endpoint=endpoint;
                        string kept=Path.Combine(args[1],"single-reject-retained.bin");
                        await node.ReceiveFileAsync(message.Peer,message.Record.Packet,message.Files[1],kept,null,CancellationToken.None);
                        if(SecureIdentity.HashFile(kept)!=SecureIdentity.HashFile(source))throw new Exception("单件拒收后同批文件内容错误");
                        node.SendMessage(message.Peer,"SINGLE_REJECT_RETAINED",null);return;
                    }
                    if(message.Record.Text=="REQUEST_PAUSE_FROM_ANDROID") {
                        pauseFromAndroid=node.SendMessage(message.Peer,"PAUSE_FROM_ANDROID",new[]{pauseSource});
                        return;
                    }
                    if(message.Record.Text=="PAUSE_FROM_WINDOWS") {
                        string pausedTarget=Path.Combine(args[1],"windows-paused-resumed.bin");
                        node.Settings.DownloadLimitKiB=512;
                        try {
                            using(var cts=new CancellationTokenSource()) {
                                try {
                                    await node.ReceiveFileAsync(message.Peer,message.Record.Packet,message.Files[0],pausedTarget,
                                        new PauseAtProgress(cts),cts.Token,false,null,()=>true);
                                    throw new Exception("Windows 暂停后不应直接完成");
                                } catch(OperationCanceledException) { }
                            }
                        } finally { node.Settings.DownloadLimitKiB=0; }
                        string part=LanService.PartialPath(message.Peer,message.Record.Packet,message.Files[0],pausedTarget);
                        if(!File.Exists(part)||new FileInfo(part).Length<=0||new FileInfo(part).Length>=pauseSize)
                            throw new Exception("Windows 暂停断点长度异常");
                        node.NotifyReceivePaused(message.Peer,message.Record.Packet,message.Files[0].Id);
                        var wait=System.Diagnostics.Stopwatch.StartNew();
                        while(!File.Exists(Path.Combine(args[1],"pause-from-windows-ok"))&&wait.ElapsedMilliseconds<8000)
                            await System.Threading.Tasks.Task.Delay(20);
                        if(!File.Exists(Path.Combine(args[1],"pause-from-windows-ok")))
                            throw new Exception("Android 未收到 Windows 暂停通知");
                        await node.ReceiveFileAsync(message.Peer,message.Record.Packet,message.Files[0],pausedTarget,null,CancellationToken.None);
                        if(SecureIdentity.HashFile(pausedTarget)!=SecureIdentity.HashFile(pauseSource))
                            throw new Exception("Windows 暂停续传后文件哈希不一致");
                        node.SendMessage(message.Peer,"PAUSE_FROM_WINDOWS_RESUMED",null);
                        return;
                    }
                    if (message.Record.Text == "0") { if(message.Peer.Avatar!="builtin:5")throw new Exception("Android 内置头像未同步");node.SendMessage(message.Peer, "IDLE_ECHO:0", null); return; }
                    if (message.Record.Text == "REQUEST_AVATAR_IMAGE") { node.Settings.Avatar=avatarImage;node.Refresh();node.SendMessage(message.Peer,"AVATAR_IMAGE_READY",null);return; }
                    if (message.Record.Text == "VERIFY_AVATAR_IMAGE") {
                        // TLS 资料复核与文本投递分别完成，消息送达时头像广播可能仍在核对。
                        var wait=System.Diagnostics.Stopwatch.StartNew();
                        while(!node.Peers.Any(p=>p.Id==message.Peer.Id && p.Avatar==avatarImage) && wait.ElapsedMilliseconds<2000)
                            await System.Threading.Tasks.Task.Delay(10);
                        if(!node.Peers.Any(p=>p.Id==message.Peer.Id && p.Avatar==avatarImage))throw new Exception("Android 图片头像未同步");
                        node.SendMessage(message.Peer,"AVATAR_IMAGE_OK",null);return;
                    }
                    if (message.Record.Text == "REQUEST_TEXT_FILE") { node.SendContent(message.Peer, "Windows 自动 TXT："+UnicodeText, null, args[1]); return; }
                    if (message.Record.Text == "ANDROID_TXT") {
                        if(message.Files.Count!=1)throw new Exception("缺少 Android TXT 附件");
                        string target=Path.Combine(args[1],"windows-long-text.txt");
                        await node.ReceiveFileAsync(message.Peer,message.Record.Packet,message.Files[0],target,null,CancellationToken.None);
                        if(File.ReadAllText(target,Encoding.UTF8)!="Android 自动 TXT："+UnicodeText)throw new Exception("Android TXT 原文不一致");
                        node.SendMessage(message.Peer,"ANDROID_TXT_OK",null);return;
                    }
                    if (message.Record.Text == "ANDROID_COMPLETE")
                    {
                        HistoryBackup.Bundle restored=HistoryBackup.Decode(HistoryBackup.ReadFile(Path.Combine(args[1],"android-history.fqh")));
                        if(restored.contacts[0].messages[0].text!="跨端压缩加密\nEnglish 😀"||restored.contacts[0].messages[0].files[0].id!=7)throw new Exception("Android→Windows 加密历史格式不兼容");
                        Console.WriteLine("HISTORY_BACKUP_INTEROP PASS: 双向免密码压缩加密备份，中文、Emoji与附件编号一致");
                        byte[] archive = HistoryBackup.ReadFile(Path.Combine(args[1], "android-protected.fqh"));
                        var merged = HistoryBackup.Decode(archive, passphrase);
                        var store = new LocalStore(Path.Combine(args[1], "restore"));
                        string contact = merged.contacts.Single().id;
                        var selected = new System.Collections.Generic.HashSet<string> { contact };
                        store.Append(new ChatRecord { PeerId = contact, Packet = 72, Text = "本机", Time = DateTime.UtcNow });
                        store.BeforeHistorySwitch = destination => { throw new IOException("模拟指针写入失败"); };
                        try { store.ImportHistory(merged, selected); }
                        catch (IOException failure) { if (failure.Message != "模拟指针写入失败") throw; }
                        if (new LocalStore(store.Root).History(contact, 10).Single().Text != "本机")
                            throw new Exception("失败导入污染本机历史");
                        store.BeforeHistorySwitch = null;
                        if (store.ImportHistory(merged, selected) != 1 || store.ImportHistory(merged, selected) != 0
                            || new LocalStore(store.Root).History(contact, 10).Count != 2)
                            throw new Exception("增量合并或重试失败");
                        Console.WriteLine("PROTECTED_HISTORY PASS 双向口令备份、写失败、冷读与重复合并");
                        if (!received) throw new Exception("尚未收到安卓文件");
                        if(savedConfirmation==0||unexpectedInterruption!=0)throw new Exception("高频同步时保存确认丢失或误报中断");
                        if(size>64L*1024*1024&&Interlocked.CompareExchange(ref outgoingRate,0,0)==0)throw new Exception("Windows 发送缺少实际速率");
                        node.SendMessage(message.Peer, "WINDOWS_COMPLETE", null); complete.Set(); return;
                    }
                    if (message.Record.Text != "安卓→Windows："+UnicodeText || message.Files.Count != 2 || message.Files[0].Name!="安卓资料👩🏽‍💻.bin" || message.Peer.Nickname!="安卓测试😀") throw new Exception("安卓文本、昵称或附件解析失败");
                    string path = Path.Combine(args[1], "windows-received.bin");
                    long prefix = Math.Min(8L * 1024 * 1024, size / 2);
                    using (FileStream output = File.Create(LanService.PartialPath(message.Peer, message.Record.Packet, message.Files[0], path))) { for (long left = prefix; left > 0;) { int count = (int)Math.Min(left, bytes.Length); output.Write(bytes, 0, count); left -= count; } }
                    RateProgress progress=new RateProgress();
                    bool capped = size < 64L * 1024 * 1024;
                    if (capped) node.Settings.DownloadLimitKiB = 1024;
                    var download = System.Diagnostics.Stopwatch.StartNew();
                    await node.ReceiveFileAsync(message.Peer, message.Record.Packet, message.Files[0], path, null, CancellationToken.None, false, size>64L*1024*1024?progress:null);
                    node.Settings.DownloadLimitKiB = 0;
                    if (capped && download.ElapsedMilliseconds < 1450) throw new Exception("Windows 限速未生效");
                    Console.WriteLine("WINDOWS_DOWNLOAD_MS=" + download.ElapsedMilliseconds);
                    if (size > 64L * 1024 * 1024)
                    {
                        if (!progress.Observed) throw new Exception("Windows 接收缺少实际速率");
                        Console.WriteLine("WINDOWS_RATE PASS: 接收报告正速率，非零断点续传");
                    }
                    using (var hash = System.Security.Cryptography.SHA256.Create())
                    using (FileStream expected = File.OpenRead(source))
                    using (FileStream actual = File.OpenRead(path))
                        if (actual.Length != size || !hash.ComputeHash(expected).SequenceEqual(hash.ComputeHash(actual))) throw new Exception("Android→Windows 文件不一致");
                    string second=Path.Combine(args[1],"windows-second.txt");
                    await node.ReceiveFileAsync(message.Peer,message.Record.Packet,message.Files[1],second,null,CancellationToken.None);
                    if(File.ReadAllText(second,Encoding.UTF8)!="多文件邀请验证 😀") throw new Exception("同条邀请第二个附件不一致");
                    received = true;
                    node.SendMessage(message.Peer, "Windows→安卓："+UnicodeText, new[] { source });
                }
                catch (Exception e) { error = e; complete.Set(); }
            };
            node.Start(); VerifyPlaintextBoundary(node); Console.WriteLine("READY");
            if (!complete.WaitOne(180000)) { Console.WriteLine("FAIL: 等待安卓超时"); return 1; }
            if (error != null) { Console.WriteLine(error); return 1; }
            Thread.Sleep(500); Console.WriteLine("WINDOWS INTEROP PASS"); return 0;
        }
    }
    private static void VerifyIssuerList(SecureIdentity identity, int port, string expectedFingerprint)
    {
        for (int attempt = 0; attempt < 2; attempt++)
        {
            using (var client = new TcpClient())
            {
                client.Connect(IPAddress.Loopback, port);
                using (var tls = identity.Client(client, expectedFingerprint))
                {
                    tls.ReadTimeout = 5000;
                    if (SecureIdentity.ReadText(tls, 32) != "ISSUER_OK")
                        throw new Exception("服务端带 CA 列表时 Windows TLS 响应异常");
                }
            }
        }
        using (var wrong = new TcpClient())
        {
            wrong.Connect(IPAddress.Loopback, port);
            try
            {
                using (identity.Client(wrong, new string('0', 64)))
                    throw new Exception("错误指纹未被 TrustException 拦截");
            }
            catch (SecureIdentity.TrustException)
            {
                return;
            }
        }
    }

    internal static void VerifyPlaintextBoundary(LanService node)
    {
        var endpoint=new IPEndPoint(IPAddress.Loopback,node.Port);
        int deliveries=0;Action<ChatRecord> delivery=record=>Interlocked.Increment(ref deliveries);
        Action<IncomingMessage> incoming=message=>Interlocked.Increment(ref deliveries);
        node.DeliveryChanged+=delivery;node.MessageReceived+=incoming;
        try {
            var handle=typeof(LanService).GetMethod("Handle",System.Reflection.BindingFlags.NonPublic|System.Reflection.BindingFlags.Instance);
            var flags=System.Reflection.BindingFlags.NonPublic|System.Reflection.BindingFlags.Instance;
            var pending=(System.Collections.IDictionary)typeof(LanService).GetField("pending",flags).GetValue(node);
            var itemType=typeof(LanService).GetNestedType("Pending",System.Reflection.BindingFlags.NonPublic);
            var item=Activator.CreateInstance(itemType,new object[]{new Peer{Endpoint=endpoint,Login="old-fixture"}});
            var waiting=new ChatRecord{Packet=1,State="等待确认"};itemType.GetField("Record").SetValue(item,waiting);
            lock(typeof(LanService).GetField("gate",flags).GetValue(node)){
                pending.Add(1L,item);
                try{
                    foreach(uint mode in new[]{Protocol.SendMessage,Protocol.ReceiveMessage,Protocol.ReleaseFiles})
                        handle.Invoke(node,new object[]{new Packet{Command=mode,Number=1,Body="1",Login="old-fixture",Host="test"},endpoint,false});
                    if(!pending.Contains(1L)||waiting.State!="等待确认")throw new Exception("明文 ACK 修改了待确认消息");
                }finally{pending.Remove(1L);}
            }
            if(deliveries!=0||node.Peers.Any(peer=>peer.Login=="old-fixture"))throw new Exception("明文业务进入消息或联系人状态");
            foreach(byte[] request in new[]{new byte[]{(byte)'1'},Protocol.Encode(1,"old-fixture","test",Protocol.GetFile,"1:0:0:",null)})using(var client=new TcpClient()) {
                client.Connect(endpoint);client.ReceiveTimeout=1500;
                NetworkStream stream=client.GetStream();stream.Write(request,0,request.Length);
                try {if(stream.ReadByte()!=-1)throw new Exception("明文文件入口返回了内容");}
                catch(IOException error){var socket=error.InnerException as SocketException;if(socket==null||socket.SocketErrorCode!=SocketError.ConnectionReset)throw;}
            }
        } finally {node.DeliveryChanged-=delivery;node.MessageReceived-=incoming;}
        Console.WriteLine("PASS Windows 拒绝明文 SENDMSG / ACK / RELEASE / GET_FILE");
    }
}
