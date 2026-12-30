using System;
using System.Collections.Generic;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static partial class UiSmokeTests
    {
        private static IDataObject CaptureClipboard() {
            IDataObject original=Clipboard.GetDataObject();if(original==null)return null;var snapshot=new DataObject();
            // 必须在首次覆盖前物化延迟渲染数据，结束时不能再向失效的OLE来源取数据。
            foreach(string format in original.GetFormats(false)) {
                object value=original.GetData(format,false);MemoryStream bytes=value as MemoryStream;
                if(bytes!=null)value=new MemoryStream(bytes.ToArray());
                if(value!=null)snapshot.SetData(format,false,value);
            }
            return snapshot;
        }
        [StructLayout(LayoutKind.Sequential)] private struct DropPoint {public int X,Y;}
        [UnmanagedFunctionPointer(CallingConvention.StdCall)] private delegate int DropData(IntPtr self,[MarshalAs(UnmanagedType.Interface)]System.Runtime.InteropServices.ComTypes.IDataObject data,uint keys,DropPoint point,ref uint effect);
        [UnmanagedFunctionPointer(CallingConvention.StdCall)] private delegate int DropOver(IntPtr self,uint keys,DropPoint point,ref uint effect);
        [DllImport("user32.dll",CharSet=CharSet.Unicode)] private static extern IntPtr GetProp(IntPtr window,string name);
        private static void NativeFileDrop(Control target,string[] paths)
        {
            // 走已注册的原生 OLE 目标，而不是只反射 OnDragDrop；覆盖 RichEdit 自带插入流程。
            IntPtr pointer=GetProp(target.Handle,"OleDropTargetInterface");Check(pointer!=IntPtr.Zero,"控件没有注册原生文件拖放目标");
            Marshal.AddRef(pointer);IntPtr table=Marshal.ReadIntPtr(pointer);
            DropData enter=(DropData)Marshal.GetDelegateForFunctionPointer(Marshal.ReadIntPtr(table,3*IntPtr.Size),typeof(DropData)),drop=(DropData)Marshal.GetDelegateForFunctionPointer(Marshal.ReadIntPtr(table,6*IntPtr.Size),typeof(DropData));
            DropOver over=(DropOver)Marshal.GetDelegateForFunctionPointer(Marshal.ReadIntPtr(table,4*IntPtr.Size),typeof(DropOver));
            try {
                var data=(System.Runtime.InteropServices.ComTypes.IDataObject)new DataObject(DataFormats.FileDrop,paths);Point p=target.PointToScreen(new Point(4,4));DropPoint point=new DropPoint {X=p.X,Y=p.Y};uint effect=1;
                Check(enter(pointer,data,1,point,ref effect)==0&&effect==1,"原生 DragEnter 未接受 Copy");effect=1;Check(over(pointer,1,point,ref effect)==0&&effect==1,"原生 DragOver 未接受 Copy");effect=1;int result=drop(pointer,data,0,point,ref effect);
                // RichEdit 的默认 OLE 插入必须返回 E_FAIL；应用侧附件队列和草稿另行断言。
                Check(result==(target is RichTextBox?unchecked((int)0x80004005):0),"原生 Drop 的默认插入处理错误");
            } finally {Marshal.Release(pointer);}
        }
        private static IEnumerable<Control> All(Control root)
        {
            foreach (Control child in root.Controls) { yield return child; foreach (Control descendant in All(child)) yield return descendant; }
        }
        private static void FilePreparationRegression(string directory, bool dark, bool failure)
        {
            string theme = dark ? "dark" : "light";
            string folder = Path.Combine(directory, failure ? "prepare-failure" : "prepare-" + theme);
            Directory.CreateDirectory(folder);
            string first = Path.Combine(folder, "项目交付 English " + new string('长', 24) + ".zip"), second = Path.Combine(folder, "第二批 English.txt");
            File.WriteAllText(first, "第一批真实内容"); File.WriteAllText(second, "第二批真实内容");
            var store = new LocalStore(Path.Combine(folder, "sender"));
            var settings = new AppSettings { Nickname = "发送设备", Notifications = false, CloseToTray = false, FollowSystemTheme = false, DarkMode = dark, AutoSendDroppedFiles = true, AutoReceiveFiles = false, ReceiveFolder = Path.Combine(folder, "receive-a") };
            Theme.Configure(dark, "blue");
            using (var sender = new LanService(settings, Port(), true, "prepare-a"))
            using (var receiver = new LanService(new AppSettings { Nickname = "接收设备", AutoReceiveFiles = false, ReceiveFolder = Path.Combine(folder, "receive-b") }, Port(), true, "prepare-b"))
            using (var main = new MainForm(sender, store))
            using (var hashing = new ManualResetEventSlim())
            using (var resume = new ManualResetEventSlim())
            {
                sender.ConfigureSecurity(store.Root, (name, code) => true); receiver.ConfigureSecurity(Path.Combine(folder, "receiver"), (name, code) => true);
                sender.Start(); receiver.Start(); main.Show(); main.NetworkStarted(); sender.Probe(new IPEndPoint(IPAddress.Loopback, receiver.Port));
                Pump(() => sender.Peers.Any(value => value.Login == "prepare-b"), "未发现准备测试节点");
                Peer target = sender.Peers.Single(value => value.Login == "prepare-b"); sender.VerifyPeer(target); main.OpenChat(target);
                var delivered = new ConcurrentQueue<IncomingMessage>(); receiver.MessageReceived += delivered.Enqueue;
                ChatForm chat = main.ActiveChat; var history = All(chat).OfType<BubbleHistory>().Single(); var editor = Find<RichTextBox>(chat, "消息输入框");
                if (dark) { main.Size = main.MinimumSize; Application.DoEvents(); }
                editor.Text = "我的原草稿"; chat.QueueSharedFiles(new[]{second});
                string waitingPath = first, droppedPath = first;
                if (failure)
                {
                    droppedPath = Path.Combine(folder, "分批文件夹"); Directory.CreateDirectory(droppedPath);
                    for (int index = 0; index < 21; index++) File.WriteAllText(Path.Combine(droppedPath, index.ToString("D2") + ".txt"), "数据 " + index);
                    waitingPath = Path.Combine(droppedPath, "20.txt");
                }
                sender.HashOutgoingFile = path => {
                    if (path == waitingPath) { hashing.Set(); if (!resume.Wait(15000)) throw new TimeoutException("校验未放行");if(failure)throw new IOException("注入最后一件来源不可用"); }
                    return SecureIdentity.HashFile(path);
                };
                var other = new Peer { DeviceId = Guid.NewGuid().ToString("N"), Endpoint = new IPEndPoint(IPAddress.Loopback, Port()), Login = "other", Nickname = "另一个会话" };
                int uiThread = Thread.CurrentThread.ManagedThreadId, crossThreadUpdates = 0;
                Button submit = Find<Button>(chat,"发送消息");
                submit.EnabledChanged += delegate { if (Thread.CurrentThread.ManagedThreadId != uiThread) Interlocked.Increment(ref crossThreadUpdates); };
                try
                {
                    SynchronizationContext previousContext = SynchronizationContext.Current;
                    try { SynchronizationContext.SetSynchronizationContext(new SynchronizationContext()); NativeFileDrop(editor, new[]{droppedPath,droppedPath}); }
                    finally { SynchronizationContext.SetSynchronizationContext(previousContext); }
                    Pump(() => hashing.IsSet, "第一批未进入后台校验"); history.Update();
                    string phase = history.AccessibleDescription ?? "";
                    Check(failure ? phase.Contains("20 / 21") : phase.Contains(Path.GetFileName(first)) && phase.Contains("尚未发送"), "文件气泡没有区分未发送和部分提交：" + phase);
                    Check(store.History(target.Id, 20).Count == (failure ? 1 : 0) && main.TransferRecords.Length == (failure ? 1 : 0), "准备项提前进入正式历史或任务列表");
                    NativeFileDrop(history, new[]{second}); history.Update();
                    Check(chat.HasPreparingSends && history.AccessibleDescription.Contains(Path.GetFileName(second)) && history.AccessibleDescription.Contains("已排队"), "第二次拖放未显示对应排队气泡");
                    Check(All(chat).OfType<Label>().Any(label=>label.Text=="Enter 发送") && Find<Button>(chat,"发送消息").Enabled,"准备期间未开放后续文字发送");
                    if (!failure)
                    {
                        history.SelectAllMessages(); Check(history.SelectedMessages.Length == 0, "准备气泡可作为真实消息操作"); history.EndSelection();
                        Rectangle card = (Rectangle)typeof(BubbleHistory).GetField("firstPreparation", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(history);
                        using (var image = new Bitmap(history.Width, history.Height))
                        {
                            history.DrawToBitmap(image, history.ClientRectangle);
                            int top = card.Top + history.AutoScrollPosition.Y;
                            Check(top >= 0 && image.GetPixel(card.Left + card.Width / 2, top + 3).ToArgb() == Theme.Outgoing.ToArgb(), "校验尚未完成时没有绘出准备气泡");
                        }
                        Render(main, "prepare-queued-" + theme);
                    }
                    main.OpenChat(other); Find<RichTextBox>(main.ActiveChat, "消息输入框").Text = "另一个会话的草稿";
                }
                finally { resume.Set(); }
                var activeSendField = typeof(ChatForm).GetField("activeSend", BindingFlags.Instance | BindingFlags.NonPublic);
                var sendQueueField = typeof(ChatForm).GetField("sendQueue", BindingFlags.Instance | BindingFlags.NonPublic);
                Func<bool> partialWaiting = () => activeSendField.GetValue(chat) == null &&
                    ((System.Collections.ICollection)sendQueueField.GetValue(chat)).Count == 1;
                Pump(() => (failure ? partialWaiting() : !chat.HasPreparingSends) && delivered.Count == 2,
                    "失败或切会话后后续批次未各提交一次");
                var sent = new LocalStore(store.Root).History(target.Id, 30);
                Check(sent.Count == 2 && sent.Select(record => record.Packet).Distinct().Count() == 2 && sent.Last().AttachmentNames.SequenceEqual(new[]{Path.GetFileName(second)}), "持久化顺序错误或有重复/幽灵历史");
                var invites = delivered.SelectMany(message => message.Files).ToArray();
                Check(invites.Length == (failure ? 21 : 2) && invites.GroupBy(file => file.Name).All(group => group.Count() == 1), "丢失、重复提交或重新发送部分成功的批次");
                Check((failure ? (history.AccessibleDescription ?? "").Contains("20 / 21") : String.IsNullOrEmpty(history.AccessibleDescription))
                    && main.ActiveChat != chat && Find<RichTextBox>(main.ActiveChat, "消息输入框").Text == "另一个会话的草稿",
                    "旧会话回调抢占界面或准备气泡状态异常");
                Check(All(chat).OfType<Label>().Any(label=>label.Text=="Enter 发送") && Find<Button>(chat,"发送消息").Enabled,"队列结束后未恢复发送按钮与快捷键提示");
                Check(crossThreadUpdates==0,"拖放回调没有 WinForms 同步上下文时从线程池操作了发送队列和按钮");
                Check(editor.Text == "我的原草稿" && ((List<string>)typeof(ChatForm).GetField("attachments", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(chat)).SequenceEqual(new[]{second}), "自动拖放改动了草稿或手动待发附件");
                if (!failure && !dark)
                {
                    main.OpenChat(target); int next = 1;
                    using(var nextBatch=new System.Windows.Forms.Timer{Interval=10}) {
                        nextBatch.Tick+=delegate {if(!chat.HasPreparingSends&&next<8)chat.ForwardContent("接续 "+next++,new string[0]);};nextBatch.Start();
                        chat.ForwardContent("接续 0",new string[0]);
                        Pump(() => !chat.HasPreparingSends && delivered.Count == 10,"队列刚结束时连续加入的批次丢失或重复");
                        Check(delivered.Select(item=>item.Record.Packet).Distinct().Count()==10 && crossThreadUpdates==0,"连续发送出现重复包或跨线程收尾");
                    }
                }
                if (failure)
                {
                    object remaining = ((System.Collections.IEnumerable)sendQueueField.GetValue(chat)).Cast<object>().Single();
                    bool awaiting = (bool)remaining.GetType().GetField("AwaitingContinue", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(remaining);
                    Check(awaiting && (history.AccessibleDescription ?? "").Contains("20 / 21"),
                        "部分成功的批次没有保留待继续状态与已提交数量：" + history.AccessibleDescription);
                    typeof(ChatForm).GetMethod("CancelPreparingSend", BindingFlags.Instance | BindingFlags.NonPublic)
                        .Invoke(chat, new[] { remaining });
                    Check(!chat.HasPreparingSends && String.IsNullOrEmpty(history.AccessibleDescription), "取消剩余后仍残留准备气泡");
                    foreach (bool revoke in new[]{false,true})
                    {
                        if (!target.Online)
                        {
                            // 上一轮 ResetNetwork 会清除在线状态，撤信回归需先让对端重新上线再拖入文件。
                            sender.Probe(new IPEndPoint(IPAddress.Loopback, receiver.Port));
                            Pump(() => target.Online, "切网后接收节点未重新上线");
                        }
                        hashing.Reset(); resume.Reset(); waitingPath = first; main.OpenChat(target);
                        try
                        {
                            NativeFileDrop(history, new[]{first}); Pump(() => hashing.IsSet, "旧网络批次未进入后台校验"); NativeFileDrop(history, new[]{second}); main.OpenChat(other);
                            if (revoke) sender.ForgetSecurity(target);
                            else typeof(LanService).GetMethod("ResetNetwork", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(sender, null);
                        }
                        finally { resume.Set(); }
                        Pump(() => !chat.HasPreparingSends, "切网或撤信后残留旧准备队列");
                        Check(delivered.Count == 2 && store.History(target.Id, 30).Count == 2 && main.TransferRecords.Length == 2, "旧网络或旧信任的准备项发出了邀请");
                    }
                }
                main.ExitApplication();
            }
        }
        private static T Find<T>(Control root, string accessible) where T : Control { return All(root).OfType<T>().Single(c => c.AccessibleName == accessible); }
        private static Button Button(Control root, string text) { return All(root).OfType<Button>().Single(c => c.Text.StartsWith(text)); }
        private static void SettingsTab(SettingsDialog dialog,string name) { Find<Button>(dialog,"设置标签："+name).PerformClick();Application.DoEvents(); }
        private static void Check(bool value, string error) { if (!value) throw new Exception(error); }
        private static void AutoRetryRegression(string directory)
        {
            var updateJson=new System.Web.Script.Serialization.JavaScriptSerializer();
            string update=updateJson.Serialize(new {tag_name="v0.10.0",html_url=AboutDialog.RepositoryUrl+"/releases/tag/v0.10.0",draft=false,prerelease=false});
            Check(UpdateChecker.Parse(update).Version>new Version("0.9.9"),"更新版本被按字符串比较");
            foreach(string invalid in new[]{update.Replace("v0.10.0","future"),update.Replace("\"draft\":false","\"draft\":true"),update.Replace(AboutDialog.RepositoryUrl,"https://example.com"),"{}"}){
                bool rejected=false;try{UpdateChecker.Parse(invalid);}catch(IOException){rejected=true;}Check(rejected,"更新检查接受非法版本/地址/草稿");
            }
            using(var security=new SecureIdentity(Path.Combine(directory,"tls-classification")))
            using(var other=new SecureIdentity(Path.Combine(directory,"tls-other")))
            {
                var listener=new TcpListener(IPAddress.Loopback,0);listener.Start();
                try {
                    Task closed=Task.Run(()=>{using(TcpClient accepted=listener.AcceptTcpClient())accepted.GetStream().ReadByte();});
                    using(var client=new TcpClient()){client.Connect((IPEndPoint)listener.LocalEndpoint);bool interrupted=false;try{security.Client(client,other.Fingerprint);}catch(Exception error){Check(!(error is SecureIdentity.TrustException),"断流被误判为身份拒绝");interrupted=true;}Check(interrupted,"断流握手竟然成功");}
                    Check(closed.Wait(8000),"断流夹具未结束");
                    Task rejected=Task.Run(()=>{using(TcpClient accepted=listener.AcceptTcpClient())try{using(var tls=other.Server(accepted,true)){} }catch(IOException){}catch(System.Security.Authentication.AuthenticationException){} });
                    using(var client=new TcpClient()){client.Connect((IPEndPoint)listener.LocalEndpoint);bool blocked=false;try{security.Client(client,new string('0',64));}catch(SecureIdentity.TrustException){blocked=true;}Check(blocked,"证书不匹配未被归为身份拒绝");}
                    Check(rejected.Wait(8000),"拒绝证书夹具未结束");
                }finally{listener.Stop();}
            }
            var store = new LocalStore(Path.Combine(directory, "auto-retry"));
            AppSettings settings = store.LoadSettings();Check(!settings.AutoRetryTransfers,"旧配置默认开启自动重试");
            settings.AutoRetryTransfers=true;settings.AutoReceiveFiles=false;settings.Notifications=false;settings.CloseToTray=false;settings.ReceiveFolder=Path.Combine(store.Root,"received");store.SaveSettings(settings);
            Check(store.LoadSettings().AutoRetryTransfers,"重启丢失自动重试开关");
            var crashStore=new LocalStore(Path.Combine(store.Root,"crash-history"));crashStore.Append(new ChatRecord{PeerId="crash",Packet=1,Outgoing=true,Text="退出前未确认",State="等待确认",Time=DateTime.Now});
            Check(new LocalStore(crashStore.Root).AttachmentHistory("crash",includeUnconfirmed:true).Single().State=="上次退出，未确认送达","未打开会话的崩溃等待消息没有恢复");
            foreach(string state in new[]{"已暂停","已取消 · 点击重试","已拒绝","对方已取消发送","本机文件已删除","已保存","排队中"})Check(!AppSettings.AutoRetryReceiveState(state,true),"人工终态被自动拉起："+state);
            Check(!AppSettings.AutoRetryReceiveState("待接收 · 点击接收",false)&&AppSettings.AutoRetryReceiveState("接收失败 · 点击续传",false),"新邀请绕过手动接收");
            foreach(string state in new[]{"已取消发送","身份核对未通过，未确认送达","设备身份核对未通过，未确认送达","设备信任已撤销，未确认送达","已送达"})Check(!AppSettings.AutoRetrySendState(state),"不安全的出站状态进入自动重发");
            Check(AppSettings.AutoRetrySendState("身份核对未通过，未确认送达",true)&&!AppSettings.AutoRetrySendState("设备身份核对未通过，未确认送达",true),"旧 TLS 状态恢复放宽了新身份拒绝");
            using(var a=new LanService(settings,Port(),true,"auto-a"))
            using(var b=new LanService(new AppSettings{AutoReceiveFiles=false},Port(),true,"auto-b"))
            {
                a.ConfigureSecurity(store.Root,(name,code)=>true);b.ConfigureSecurity(Path.Combine(store.Root,"remote"),(name,code)=>true);a.Start();b.Start();a.Probe(new IPEndPoint(IPAddress.Loopback,b.Port));
                Pump(()=>a.Peers.Count==1&&b.Peers.Count==1,"自动重试节点未发现");Peer remote=a.Peers.Single();a.VerifyPeer(remote);
                IncomingMessage incoming=null;a.MessageReceived+=message=>incoming=message;
                var remoteInbox = new LocalStore(Path.Combine(store.Root, "remote-inbox"));
                b.MessageReceived += message => remoteInbox.AppendIncoming(message.Record);
                string source=Path.Combine(store.Root,"original.bin");byte[] content=Enumerable.Range(0,128).Select(i=>(byte)i).ToArray();File.WriteAllBytes(source,content);
                b.SendMessage(b.Peers.Single(),"",new[]{source});Pump(()=>incoming!=null,"恢复邀请未收到");
                ChatRecord record=incoming.Record;Attachment attachment=incoming.Files.Single();record.Transfers=new[]{new FileTransferState{Id=attachment.Id,Name=attachment.Name,Size=attachment.Size,Modified=attachment.Modified,Sha256=attachment.Sha256,Status="接收失败 · 点击续传",Percent=25}};store.AppendIncoming(record);
                Directory.CreateDirectory(settings.ReceiveFolder);string destination=Path.Combine(settings.ReceiveFolder,attachment.Name);string part=LanService.PartialPath(incoming.Peer,record.Packet,attachment,destination);File.WriteAllBytes(part,content.Take(32).ToArray());
                var fresh=new ChatRecord{PeerId=remote.Id,Packet=record.Packet+100,Time=DateTime.Now,Text="手动邀请",Transfers=new[]{new FileTransferState{Id=0,Name="manual.bin",Size=1,Sha256=attachment.Sha256,Status="待接收 · 点击接收"}}};store.AppendIncoming(fresh);
                ChatRecord outgoing=a.SendMessage(remote,"幂等网络消息",new string[0]);Pump(()=>outgoing.State=="已送达","出站基线未送达");outgoing.State="上次退出，未确认送达";store.Append(outgoing);
                var legacyRecords=new List<ChatRecord>();
                foreach(bool withFile in new[]{false,true}) {
                    ChatRecord legacy=a.SendMessage(remote,"0.9.8 遗留失败",withFile?new[]{source}:new string[0]);
                    Pump(()=>legacy.State=="已送达","旧失败基线未送达");
                    legacy.State="身份核对未通过，未确认送达";store.Append(legacy);legacyRecords.Add(legacy);
                }
                using(var main=new MainForm(a,store))
                {
                    main.Show();
                    // 升级启动时对端已在线，在线通知可能先于 NetworkStarted 被 UI 处理。
                    typeof(MainForm).GetMethod("UpdateAutoRetryPresence",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(main,null);
                    main.NetworkStarted();
                    Pump(()=>store.AttachmentHistory(remote.Id).Any(r=>!r.Outgoing&&r.Packet==record.Packet&&r.Transfers[0].Status=="已保存"),"未打开会话未自动续传");
                    try { Pump(()=>store.History(remote.Id,20).Any(r=>r.Outgoing&&r.Packet==outgoing.Packet&&r.State=="已送达"),"原消息号自动重发未送达"); }
                    catch(Exception failure) { var tried=(System.Collections.IDictionary)typeof(MainForm).GetField("autoRetriedSends",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(main);throw new Exception("重发诊断：历史="+String.Join(";",store.History(remote.Id,20).Where(r=>r.Outgoing).Select(r=>r.State))+"，尝试="+tried.Count+"，pending="+a.PendingMessageCount,failure); }
                    Check(File.ReadAllBytes(destination).SequenceEqual(content)&&!File.Exists(part),"断点续传内容不一致");
                    Check(store.History(remote.Id,20).Count(r=>r.Outgoing&&r.Packet==outgoing.Packet)==1,"自动重发新增了气泡");
                    Pump(()=>legacyRecords.All(legacy=>store.History(remote.Id,30).Any(r=>r.Packet==legacy.Packet&&r.Outgoing&&r.State=="已送达")),"0.9.8 旧文本或附件失败未自动恢复");
                    Check(legacyRecords.All(legacy=>store.History(remote.Id,30).Count(r=>r.Outgoing&&r.Packet==legacy.Packet)==1),"旧失败恢复改变原消息号或重复添加气泡");
                    Check(store.AttachmentHistory(remote.Id).Single(r=>r.Packet==fresh.Packet).Transfers[0].Status.StartsWith("待接收"),"新邀请被自动下载");
                    var table=(System.Collections.IDictionary)typeof(MainForm).GetField("autoRetriedSends",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(main);int attempts=table.Count;main.TriggerAutoRetry();Application.DoEvents();Check(table.Count==attempts,"同代次重复入队");
                    // 设备已上线且恢复扫描已结束，失败通知才到达；不再制造一次上线事件。
                    foreach(bool withFile in new[]{false,true}) {
                        ChatRecord late=a.SendMessage(remote,"上线后才报告失败",withFile?new[]{source}:new string[0]);
                        Pump(()=>late.State=="已送达","迟到失败基线未送达");
                        late.State="未确认送达，请检查网络后重发";
                        typeof(MainForm).GetMethod("OnDelivery",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(main,new object[]{late});
                        Pump(()=>store.History(remote.Id,30).Any(r=>r.Packet==late.Packet&&r.State.Contains("未确认")),"失败没有落盘");
                        Pump(()=>store.History(remote.Id,30).Any(r=>r.Packet==late.Packet&&r.State=="已送达"),"上线后迟到的消息/附件失败没有自动重试");
                        Check(store.History(remote.Id,30).Count(r=>r.Packet==late.Packet)==1,"迟到失败重发新增气泡");
                    }
                    a.Settings.ConcurrentReceiveLimit=1;
                    var occupied=new TaskCompletionSource<bool>();Task slot=main.Receives.Enqueue("retry-switch-blocker",()=>occupied.Task,true);bool manualDone=false;
                    Task manualTask=main.Receives.Enqueue("retry-switch-manual",()=>{manualDone=true;return Task.FromResult(true);},true);
                    var queued=new ChatRecord{PeerId=remote.Id,Packet=record.Packet+200,Time=DateTime.Now,Text="自动重试开关排队",Transfers=new[]{new FileTransferState{Id=0,Name="retry-switch.bin",Size=1,Sha256=attachment.Sha256,Status="接收失败 · 点击续传"}}};main.TrySave(queued);
                    var chat=(ChatForm)typeof(MainForm).GetMethod("GetOrCreateChat",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(main,new object[]{remote});
                    Check(chat.QueueAutoRetryTask(queued,0),"自动重试未排队");a.Settings.AutoRetryTransfers=false;occupied.SetResult(true);
                    Pump(()=>slot.IsCompleted&&manualTask.IsCompleted&&manualDone&&queued.Transfers[0].Status=="连接已断开","关闭自动重试后仍执行或阻塞手动项");
                    Check(queued.Transfers[0].Error==null,"关闭开关后仍开始了网络接收");queued.Transfers[0].Status="已暂停";main.TrySave(queued);a.Settings.AutoRetryTransfers=true;
                    using(var dialog=new SettingsDialog(a.Settings,store.Root,a.Port)){dialog.Show();Application.DoEvents();SettingsTab(dialog,"文件");var toggle=Find<ToggleSwitch>(dialog,"自动重试收发");Check(toggle.Checked,"设置没有回显自动重试");Button(dialog,"保存").PerformClick();Check(dialog.Value.AutoRetryTransfers,"保存其他设置丢失开关");}
                    main.ExitApplication();
                }
            }
        }
        private static void BadgeRegression(string directory)
        {
            foreach(bool dark in new[]{false,true})
            {
                Theme.Configure(dark,"blue");
                using(var history=new BubbleHistory())
                using(var image=new Bitmap(960,500))
                using(Graphics graphics=Graphics.FromImage(image))
                {
                    graphics.Clear(Theme.Surface);graphics.SmoothingMode=System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
                    var draw=typeof(BubbleHistory).GetMethod("DrawFileCard",BindingFlags.Instance|BindingFlags.NonPublic);var colors=new HashSet<int>();
                    string[] extensions={"png","mp4","mp3","zip","pdf","apk"};
                    for(int i=0;i<extensions.Length;i++)for(int mode=0;mode<4;mode++)
                    {
                        var area=new Rectangle(mode*240+12,i*74+12,216,60);Color back=mode%2==0?Theme.Outgoing:Theme.Surface;
                        using(var brush=new SolidBrush(back))graphics.FillRectangle(brush,area);
                        var file=new FileTransferState{Name="交付 English."+extensions[i],Size=8192,Percent=47,Status=mode==0?"已保存":mode==1?"待接收 · 点击接收":"接收中",LocalPath=mode==0?"saved":null};
                        var record=new ChatRecord{Outgoing=mode==2,Transfers=new[]{file}};
                        draw.Invoke(history,new object[]{graphics,area,record,file,Theme.Muted,back});Color fill,ink;Theme.FileKindColors(Theme.FileKind(file.Name),out fill,out ink);colors.Add(fill.ToArgb());
                        // 折角文件页：页面左侧取格式底色，右上折角比底色浅，被折去的角露出气泡底色。
                        float u=(int)Math.Round(44*history.DeviceDpi/96F)/44F;int top=area.Top+(area.Height-(int)Math.Round(44*u))/2;
                        Color page=image.GetPixel(area.Left+(int)Math.Ceiling(5*u)+1,top+(int)(22*u));Check(page.ToArgb()==fill.ToArgb(),"聊天徽章没有使用格式底色："+extensions[i]+" mode="+mode+" 实际 "+page+" 期望 "+fill);
                        Check(image.GetPixel(area.Left+(int)(30.5F*u),top+(int)(9*u)).ToArgb()!=fill.ToArgb(),"聊天徽章缺少折角："+extensions[i]+" mode="+mode);
                        Check(image.GetPixel(area.Left+(int)(38*u),top+(int)(2*u)).ToArgb()==back.ToArgb(),"聊天徽章折去的角没有露出气泡底色："+extensions[i]+" mode="+mode);
                    }
                    Check(colors.Count==6,"六类格式配色未区分");image.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory,"chat-badges-"+(dark?"dark":"light")+".png"),ImageFormat.Png);
                }
            }
        }
        private static void CancelFolderPreparation(string directory)
        {
            string root=Path.Combine(directory,"cancel-folder");var store=new LocalStore(root);string folder=Path.Combine(root,"home");Directory.CreateDirectory(folder);File.WriteAllText(Path.Combine(folder,"文件.txt"),"保留原文件");
            var listener=new TcpListener(IPAddress.Loopback,Port());listener.Start();Task<TcpClient> accepted=listener.AcceptTcpClientAsync();
            using(var node=new LanService(new AppSettings{AutoReceiveFiles=false,Notifications=false,CloseToTray=false},Port(),true,"cancel-folder"))
            using(var main=new MainForm(node,store))
            {
                node.ConfigureSecurity(root,(name,code)=>true);node.Start();main.Show();main.NetworkStarted();
                var peer=new Peer{DeviceId=Guid.NewGuid().ToString("N"),ConversationId="cancel-target",Fingerprint=new string('a',64),Login="offline",Nickname="离线设备",Endpoint=(IPEndPoint)listener.LocalEndpoint};main.OpenChat(peer);
                ChatForm chat=main.ActiveChat;var editor=Find<RichTextBox>(chat,"消息输入框");editor.Text="保留草稿";Check(chat.ForwardContent("",new[]{folder}),"文件夹未加入准备队列");
                Pump(()=>accepted.IsCompleted,"没有进入连接等待");var history=All(chat).OfType<BubbleHistory>().Single();history.Update();
                Render(main,"preview-cancel-folder");
                var preparations=(Array)typeof(BubbleHistory).GetField("preparations",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);Check(preparations.Length==1,"未显示准备气泡");
                var cancel=(Action)preparations.GetValue(0).GetType().GetField("Cancel",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(preparations.GetValue(0));Check(cancel!=null,"准备气泡缺少取消操作");Stopwatch timer=Stopwatch.StartNew();cancel();
                cancel();Pump(()=>!chat.HasPreparingSends&&Find<Button>(chat,"发送消息").Enabled,"取消连接没有恢复发送按钮");Check(timer.ElapsedMilliseconds<2000,"取消仍等待连接超时");cancel();
                Check(editor.Text=="保留草稿"&&File.Exists(Path.Combine(folder,"文件.txt"))&&store.History(peer.Id,20).Count==0,"取消发送破坏草稿、原文件或提交旧邀请");main.ExitApplication();
            }
            if(accepted.IsCompleted)accepted.Result.Close();listener.Stop();
        }
        private static void Pump(Func<bool> done, string message)
        {
            Stopwatch clock = Stopwatch.StartNew();
            while (!done() && clock.ElapsedMilliseconds < 5000) { Application.DoEvents(); Thread.Sleep(10); }
            Check(done(), message + " | " + String.Join(" | ", Application.OpenForms.Cast<Form>().SelectMany(f => All(f).OfType<Label>()).Select(c => c.Text)));
        }
        private static int Port()
        {
            return SelfTests.FreePort();
        }
        private static void Render(Form form, string name)
        {
            // 平滑滚动是异步动画；预览截图前让它落位，避免把过渡中的半帧当作最终布局。
            Stopwatch settle = Stopwatch.StartNew();
            while (settle.ElapsedMilliseconds < 900 && All(form).OfType<SmoothScrollView>().Any(v => v.Busy)) { Application.DoEvents(); Thread.Sleep(8); }
            string[] scroll = All(form).OfType<SmoothScrollView>().Select(v => "SCROLL " + v.GetType().Name + " client=" + v.ClientSize + " content=" + v.AutoScrollMinSize + " at=" + v.AutoScrollPosition + " busy=" + v.Busy).ToArray();
            File.WriteAllLines(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, name + "-layout.txt"), new[] { "FORM " + form.Size + " CLIENT " + form.ClientSize }.Concat(scroll).Concat(All(form).Select(c => c.GetType().Name + " " + c.AccessibleName + " " + Protocol.Prefix(c.Text.Replace("\n", " "),28) + " bounds=" + c.Bounds + " parent=" + c.Parent.GetType().Name + " client=" + c.Parent.ClientSize + (c is TableLayoutPanel ? " rows=" + String.Join(",", ((TableLayoutPanel)c).GetRowHeights()) : ""))));
            using (Bitmap bitmap = new Bitmap(form.Width, form.Height))
            {
                form.DrawToBitmap(bitmap, new Rectangle(Point.Empty, form.Size));
                // RichTextBox 不支持 DrawToBitmap，使用其原生打印接口输出同一份 RTF。
                // 这是控件渲染预览，不伪装成桌面截图。
                using (Graphics graphics = Graphics.FromImage(bitmap))
                {
                    foreach (RichTextBox box in All(form).OfType<RichTextBox>().Where(c => c.Visible))
                    {
                        Point screen = box.PointToScreen(Point.Empty);
                        Rectangle bounds = new Rectangle(screen.X - form.Left, screen.Y - form.Top, box.Width, box.Height);
                        using (SolidBrush background = new SolidBrush(box.BackColor)) graphics.FillRectangle(background, bounds);
                        float x = 1440F / graphics.DpiX, y = 1440F / graphics.DpiY;
                        IntPtr dc = graphics.GetHdc(), memory = IntPtr.Zero;
                        try
                        {
                            FormatRange range = new FormatRange { Dc = dc, Target = dc, Area = new Rect { Left = (int)(bounds.Left * x), Top = (int)(bounds.Top * y), Right = (int)(bounds.Right * x), Bottom = (int)(bounds.Bottom * y) }, Page = new Rect { Right = (int)(bitmap.Width * x), Bottom = (int)(bitmap.Height * y) }, Min = 0, Max = -1 };
                            memory = Marshal.AllocCoTaskMem(Marshal.SizeOf(typeof(FormatRange))); Marshal.StructureToPtr(range, memory, false);
                            SendMessage(box.Handle, 0x0439, new IntPtr(1), memory);
                        }
                        finally { SendMessage(box.Handle, 0x0439, IntPtr.Zero, IntPtr.Zero); if (memory != IntPtr.Zero) Marshal.FreeCoTaskMem(memory); graphics.ReleaseHdc(dc); }
                    }
                }
                bitmap.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, name + ".png"), ImageFormat.Png);
            }
        }
        [StructLayout(LayoutKind.Sequential)] private struct Rect { public int Left, Top, Right, Bottom; }
        [StructLayout(LayoutKind.Sequential)] private struct FormatRange { public IntPtr Dc, Target; public Rect Area, Page; public int Min, Max; }
        [DllImport("user32.dll")] private static extern IntPtr SendMessage(IntPtr window, int message, IntPtr wParam, IntPtr lParam);
        [DllImport("user32.dll")] private static extern int GetWindowLong(IntPtr window, int index);
        private delegate bool WindowVisitor(IntPtr window, IntPtr parameter);
        [DllImport("user32.dll")] private static extern bool EnumThreadWindows(uint thread, WindowVisitor visitor, IntPtr parameter);
        [DllImport("kernel32.dll")] private static extern uint GetCurrentThreadId();
        private static ToolStripDropDown OpenMenu()
        {
            ToolStripDropDown result = null;
            EnumThreadWindows(GetCurrentThreadId(), delegate(IntPtr window, IntPtr parameter)
            {
                ToolStripDropDown menu = Control.FromHandle(window) as ToolStripDropDown;
                if (menu != null && menu.Visible) result = menu;
                return true;
            }, IntPtr.Zero);
            Check(result != null, "弹出菜单没有打开"); return result;
        }
        private static void ClickMenu(ToolStripDropDown menu, string text)
        {
            ToolStripItem item = menu.Items.Cast<ToolStripItem>().Single(i => i.Text == text);
            Point point = new Point(item.Bounds.Left + item.Width / 2, item.Bounds.Top + item.Height / 2);
            // 走菜单真实鼠标事件分发，不能只调用条目的 Click 回调跳过自动关闭流程。
            foreach (string method in new[] { "OnMouseDown", "OnMouseUp" })
                typeof(ToolStrip).GetMethod(method, BindingFlags.Instance | BindingFlags.NonPublic).Invoke(menu, new object[] { new MouseEventArgs(MouseButtons.Left, 1, point.X, point.Y, 0) });
        }
        private static void MenuKey(ToolStripDropDown menu, Keys key)
        {
            typeof(ToolStripDropDown).GetMethod("ProcessDialogKey", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(menu, new object[] { key });
        }
        // 菜单排版：窗口不窄于菜单项，正文连同快捷键、箭头或开关留白放得下，且实际绘制到整段文字末尾（截断时只剩前半段）。
        private static void CheckMenuText(ToolStripDropDown menu, string preview)
        {
            float scale; using (Graphics screen = Graphics.FromHwnd(IntPtr.Zero)) scale = screen.DpiX / 96F;
            using (Bitmap bitmap = new Bitmap(menu.Width, menu.Height))
            {
                menu.DrawToBitmap(bitmap, new Rectangle(Point.Empty, menu.Size));
                bitmap.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, preview + ".png"), ImageFormat.Png);
                foreach (ToolStripMenuItem item in menu.Items.OfType<ToolStripMenuItem>().Where(i => i.Available && !(i is ProfileMenuItem)))
                {
                    Rectangle bounds = item.Bounds; Check(bounds.Right <= menu.Width, "菜单项超出窗口：" + item.Text);
                    int left = Theme.MenuTextLeft(menu, scale), trailing = Theme.MenuTrailing(item, scale), glyphs = -1;
                    int shortcut = String.IsNullOrEmpty(item.ShortcutKeyDisplayString) ? 0 : TextRenderer.MeasureText(item.ShortcutKeyDisplayString, item.Font).Width;
                    Check(left + TextRenderer.MeasureText(item.Text, item.Font).Width + (shortcut > 0 ? (int)(24 * scale) + shortcut : 0) + trailing <= bounds.Width, "菜单项宽度不足：" + item.Text);
                    // 同一字体在空白画布上完整绘制一次，以其最右墨迹为准；MeasureText 含额外留白，不能当作字形宽度。
                    using (Bitmap probe = new Bitmap(bounds.Width, bounds.Height))
                    using (Graphics g = Graphics.FromImage(probe))
                    {
                        g.Clear(Color.White); TextRenderer.DrawText(g, item.Text, item.Font, Point.Empty, Color.Black);
                        for (int x = 0; x < probe.Width; x++) for (int y = 0; y < probe.Height; y++) if (probe.GetPixel(x, y).R < 195) glyphs = x;
                    }
                    Color back = bitmap.GetPixel(bounds.Right - 2, bounds.Top + 2); int ink = -1;
                    for (int x = bounds.Left + left; x < bounds.Right - trailing - shortcut; x++)
                        for (int y = bounds.Top; y < bounds.Bottom; y++) { Color c = bitmap.GetPixel(x, y); if (Math.Max(Math.Abs(c.R - back.R), Math.Max(Math.Abs(c.G - back.G), Math.Abs(c.B - back.B))) > 60) ink = x; }
                    Check(ink >= bounds.Left + left + glyphs - 2, "菜单文字被截断：" + item.Text + " 绘制到 " + ink + "，需要 " + (bounds.Left + left + glyphs));
                }
            }
        }
        private static void MenuDialog<T>(Action openMenu, string item, Action<T> inspect, bool keyboard = false) where T : Form
        {
            Exception asynchronous = null; bool shown = false;
            ThreadExceptionEventHandler handler = delegate(object sender, ThreadExceptionEventArgs args) { if (asynchronous == null) asynchronous = args.Exception; };
            Application.ThreadException += handler;
            using (System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 30 })
            {
                timer.Tick += delegate
                {
                    T dialog = Application.OpenForms.OfType<T>().FirstOrDefault(); if (dialog == null) return;
                    timer.Stop(); shown = true;
                    try { inspect(dialog); } catch (Exception e) { asynchronous = e; }
                    finally { if (!dialog.IsDisposed) dialog.Close(); }
                };
                try
                {
                    if(item==null) { timer.Start();openMenu(); }
                    else {
                        openMenu(); ToolStripDropDown menu = OpenMenu(); timer.Start();
                        if (keyboard) { menu.Items.Cast<ToolStripItem>().Single(i => i.Text == item).Select(); MenuKey(menu, Keys.Enter); }
                        else ClickMenu(menu, item);
                    }
                    Application.DoEvents(); if (asynchronous != null) System.Runtime.ExceptionServices.ExceptionDispatchInfo.Capture(asynchronous).Throw(); Check(shown, "菜单没有打开目标对话框：" + item);
                }
                // .NET Framework 的 add_ThreadException 替换而非叠加处理器；移除局部处理后恢复全局失败捕获。
                finally { timer.Stop(); Application.ThreadException -= handler; SelfTests.InstallUiExceptionHandler(); }
            }
        }
        private static void PersistentIncomingWorkflow(string directory, Action<string, Action> test)
        {
            test("真实重复附件邀请：重启及去重过期后保留已保存/拒绝状态，不重新排队或增加未读", () =>
            {
                foreach(string state in new[]{"已保存","已拒绝"})
                using(UdpClient sender=new UdpClient(new IPEndPoint(IPAddress.Loopback,0)))
                {
                    string folder=Path.Combine(directory,"persisted-"+state);Directory.CreateDirectory(folder);string saved=Path.Combine(folder,"same.txt");File.WriteAllText(saved,"payload");
                    Peer peer=new Peer {Endpoint=(IPEndPoint)sender.Client.LocalEndPoint,Login="persisted-peer",Host="host",Nickname="peer"};
                    new LocalStore(folder).Append(new ChatRecord {PeerId=peer.Id,Packet=42,Text="[文件] same.txt",Time=DateTime.Now.AddSeconds(-5),State=state,HasAttachments=true,AttachmentNames=new[]{"same.txt"},LocalFiles=state=="已保存"?new[]{saved}:new string[0],Transfers=new[]{new FileTransferState {Id=0,Name="same.txt",Size=7,Status=state,LocalPath=state=="已保存"?saved:null}}});
                    LocalStore store=new LocalStore(folder);string history=Directory.GetFiles(folder,"history-*.jsonl").Single();byte[] before=File.ReadAllBytes(history);
                    AppSettings settings=new AppSettings {Nickname="接收方",Notifications=false,AutoReceiveFiles=true,ReceiveFolder=folder,Conversations=new[]{new SavedConversation {Endpoint=peer.Endpoint.ToString(),Login=peer.Login,Host=peer.Host,Nickname=peer.Nickname,Hidden=true,Preview="更新的预览",Unread=4,MessageUtcTicks=DateTime.UtcNow.Ticks}}};
                    using(LanService network=new LanService(settings,Port(),true,"persisted-receiver"))
                    using(var source=new TlsFilePeer(Path.Combine(folder,"tls-fixture"),peer.Endpoint,network))
                    using(MainForm main=new MainForm(network,store))
                    {
                        peer.ConversationId=peer.Id;peer.DeviceId=source.Peer.DeviceId;peer.Fingerprint=source.Peer.Fingerprint;
                        network.Security.EnsureTrusted(peer.DeviceId,peer.Fingerprint,peer.Nickname);
                        typeof(MainForm).GetMethod("PrepareNetworkCallbacks",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(main,null);network.Start();main.NetworkStarted();int delivered=0;network.MessageReceived+=m=>Interlocked.Increment(ref delivered);
                        byte[] bytes=Protocol.Encode(42,peer.Login,peer.Host,Protocol.SendMessage|Protocol.SendCheck|Protocol.FileAttach|Protocol.Utf8,"",Protocol.FileList(new[]{new Attachment {Id=0,Name="same.txt",Size=7,Modified=1}}),peer.DeviceId,null,peer.Fingerprint);
                        for(int round=1;round<=2;round++)
                        {
                            Packet packet;Check(Protocol.TryParse(bytes,out packet),"测试邀请编码无效");
                            typeof(LanService).GetMethod("Handle",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(network,new object[]{packet,peer.Endpoint,true});Pump(()=>Volatile.Read(ref delivered)==round,"重复邀请未到达消息层");
                            bool drained=false;main.BeginInvoke((MethodInvoker)(()=>drained=true));Pump(()=>drained,"UI 队列未处理");
                            Check(File.ReadAllBytes(history).SequenceEqual(before),"重复邀请回写了历史");
                            var chats=(Dictionary<string,ChatForm>)typeof(MainForm).GetField("chats",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(main);Check(chats.Count==0,"重复邀请创建聊天或重新入队");
                            var unread=(Dictionary<string,int>)typeof(MainForm).GetField("unread",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(main);Check(unread[peer.Id]==4,"重复邀请增加未读");
                            Check(network.Peers.Single().Hidden&&network.Settings.Conversations.Single().Preview=="更新的预览","重复邀请取消隐藏或回退预览");
                            object gate=typeof(LanService).GetField("gate",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(network);
                            lock(gate)((Dictionary<string,DateTime>)typeof(LanService).GetField("seen",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(network)).Clear();
                        }
                        Check(delivered==2,"未覆盖两轮历史去重");
                        Check(File.ReadAllText(saved)=="payload","原附件被修改");
                    }
                }
            });
        }
        private static void SelectHistoryPacket(BubbleHistory history,long packet)
        {
            var rows=(List<ChatRecord>)typeof(BubbleHistory).GetField("records",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);
            int index=rows.FindIndex(record=>record.Packet==packet);
            Check(index>=0,"菜单夹具的附件不在当前记录中");
            typeof(BubbleHistory).GetField("selected",BindingFlags.Instance|BindingFlags.NonPublic).SetValue(history,index);
        }
        private static void ReceiveWorkflow(string directory, Action<string, Action> test)
        {
            int senderPort = Port(), receiverPort = Port(); while (senderPort == receiverPort) receiverPort = Port();
            string folder = Path.Combine(directory, "自动接收"), source = Path.Combine(directory, "后台附件.txt"), empty = Path.Combine(directory, "空文件.txt");
            File.WriteAllText(source, "后台接收验证"); File.WriteAllText(empty, ""); Directory.CreateDirectory(folder); File.WriteAllText(Path.Combine(folder, "后台附件.txt"), "不能覆盖");
            LocalStore store = new LocalStore(Path.Combine(directory, "receive-ui"));
            using (LanService sender = new LanService(new AppSettings { Nickname = "文件测试发送方", Notifications = false }, senderPort, true, "receive-sender"))
            using (LanService receiver = new LanService(new AppSettings { Nickname = "文件测试接收方", Notifications = false, ReceiveFolder = folder }, receiverPort, true, "receive-receiver"))
            using (MainForm main = new MainForm(receiver, store))
            {
                sender.ConfigureSecurity(Path.Combine(directory,"receive-send-identity"),(name,code)=>true);receiver.ConfigureSecurity(Path.Combine(directory,"receive-identity"),(name,code)=>true);
                sender.Start(); receiver.Start(); main.Show(); main.NetworkStarted(); sender.Probe(new IPEndPoint(IPAddress.Loopback, receiverPort));
                Pump(() => sender.Peers.Count == 1 && receiver.Peers.Count == 1, "文件测试发现失败"); Peer peer = receiver.Peers.Single(); ChatForm chat = null;
                Func<ChatRecord> receiveBatch=()=>{
                    ChatRecord sent=sender.SendMessage(sender.Peers.Single(),"自动接收测试",new[]{source,empty,source});
                    try { Pump(()=>store.History(peer.Id,20).Any(r=>r.Packet==sent.Packet&&r.State=="已保存"),"批量邀请未完成"); }
                    catch(Exception error) {
                        ChatRecord received=store.History(peer.Id,20).FirstOrDefault(record=>record.Packet==sent.Packet);
                        string state=received==null?"未入库":received.State;
                        string files=received==null?"":String.Join("；",received.Transfers.Select(file=>file.Id+"="+file.Status+"，保存路径="+!String.IsNullOrEmpty(file.LocalPath)));
                        throw new Exception(error.Message+"；消息="+state+"；附件="+files,error);
                    }
                    return sent;
                };
                try
                {
                    test("自动接收：首次未打开会话、批量/空文件、同名保护与历史路径", () =>
                    {
                        receiveBatch();
                        try { Pump(() => Directory.GetFiles(folder).Length == 4 && store.History(peer.Id, 20).Count(r => r.State == "已保存") == 1, "默认自动接收未完成"); }
                        catch (Exception e) { throw new Exception(e.Message + "；文件=" + String.Join(",", Directory.GetFiles(folder).Select(Path.GetFileName)) + "；历史=" + String.Join(",", store.History(peer.Id, 20).Select(r => r.State)) + "；自动=" + receiver.Settings.AutoReceiveFiles); }
                        Check(main.ActiveChat == null && !Application.OpenForms.OfType<NoticeDialog>().Any(), "自动接收打开了会话或授权弹窗");
                        Check(File.ReadAllText(Path.Combine(folder, "后台附件.txt")) == "不能覆盖", "自动接收覆盖旧文件");
                        Check(File.ReadAllText(Path.Combine(folder, "后台附件 (1).txt")) == File.ReadAllText(source) && File.ReadAllText(Path.Combine(folder, "后台附件 (2).txt")) == File.ReadAllText(source), "同名自动接收内容不一致");
                        Check(new FileInfo(Path.Combine(folder, "空文件.txt")).Length == 0 && !Directory.GetFiles(folder, "*.part").Any(), "空文件或临时清理失败");
                        ChatRecord invite = new LocalStore(store.Root).History(peer.Id, 20).First(r => r.Sender == "文件测试发送方"); Check(invite.GetLocalFiles().Length == 3 && invite.GetLocalFiles().All(File.Exists), "原邀请消息未关联全部本地路径");
                        chat = All(main).OfType<ChatForm>().Single(); Check(chat.PendingFileCount == 0, "完成后仍留在待接收队列");
                        Check(store.History(peer.Id,20).Count==1,"批量普通文件生成了重复完成消息");
                    });
                    test("图片接收：单条邀请原位完成、预览唯一且重新读取历史不重复",()=>{
                        if(store.History(peer.Id,20).Count==0)receiveBatch();
                        string image=Path.Combine(directory,"单张图片.png");using(Bitmap bitmap=new Bitmap(120,80))using(Graphics g=Graphics.FromImage(bitmap)){g.Clear(Color.Orange);bitmap.Save(image,ImageFormat.Png);}
                        ChatRecord sent=sender.SendMessage(sender.Peers.Single(),"",new[]{image});
                        Pump(()=>store.History(peer.Id,20).Any(r=>r.Packet==sent.Packet&&r.State=="已保存"),"图片未接收完成");
                        List<ChatRecord> rows=new LocalStore(store.Root).History(peer.Id,20);Check(rows.Count==2&&rows.Count(r=>r.Packet==sent.Packet)==1,"单张图片新增了第二条完成消息");
                        ChatRecord saved=rows.Single(r=>r.Packet==sent.Packet);Check(saved.GetLocalFiles().Length==1&&File.ReadAllBytes(image).SequenceEqual(File.ReadAllBytes(saved.GetLocalFiles()[0])),"图片附件重复或字节改变");
                        main.OpenChat(peer); chat=main.ActiveChat;BubbleHistory history=All(chat).OfType<BubbleHistory>().Single();
                        var visible=(List<ChatRecord>)typeof(BubbleHistory).GetField("records",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);Check(visible.Count(r=>r.Packet==sent.Packet)==1&&visible.Count==2,"渲染消息重复");
                        history.Refresh();var previews=(Dictionary<string,Bitmap>)typeof(BubbleHistory).GetField("previews",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);
                        Pump(()=>previews.ContainsKey(saved.GetLocalFiles()[0])&&previews[saved.GetLocalFiles()[0]]!=null,"接收图片未生成预览");
                        Render(main,"preview-single-image-received");
                    });
                    test("传输列表绘制：完成移除后的旧索引回调不越界",()=>{
                        main.OpenChat(peer); chat=main.ActiveChat;
                        Check(chat.PendingFileCount==0,"前置接收尚未完成");
                        using(var window=new TransferWindow(main)) {
                            window.Show();ListBox list=Find<ListBox>(window,"传输任务列表");list.Items.Clear();
                            using(Bitmap bitmap=new Bitmap(220,60))using(Graphics g=Graphics.FromImage(bitmap)){
                                MethodInfo draw=typeof(TransferWindow).GetMethod("DrawItem",BindingFlags.Instance|BindingFlags.NonPublic);
                                foreach(int index in new[]{-1,0,3})draw.Invoke(window,new object[]{list,new DrawItemEventArgs(g,Theme.Body,new Rectangle(0,0,220,60),index,DrawItemState.None)});
                            }
                            window.Close();
                        }
                    });
                    test("旧重复完成行：只隐藏已有邀请关联的副本，不删除独立记录",()=>{
                        LocalStore legacy=new LocalStore(Path.Combine(directory,"legacy-completion"));string path=Path.Combine(directory,"old.png");
                        legacy.Append(new ChatRecord{PeerId="legacy",Packet=1,Text="[文件] old.png",Sender="phone",State="已收到",LocalFiles=new[]{path},Time=DateTime.Now});
                        legacy.Append(new ChatRecord{PeerId="legacy",Packet=2,Text="已保存："+path,Sender="文件",State="已保存",LocalFiles=new[]{path},Time=DateTime.Now});
                        legacy.Append(new ChatRecord{PeerId="legacy",Packet=3,Text="已保存："+path+".other",Sender="文件",State="已保存",Time=DateTime.Now});
                        legacy.Append(new ChatRecord{PeerId="legacy",Packet=4,Text="普通正文：已保存",Sender="phone",State="已收到",Time=DateTime.Now});
                        var rows=legacy.History("legacy",20);Check(rows.Count==3&&rows.All(r=>r.Packet!=2)&&rows.Any(r=>r.Packet==3),"旧历史合并误删独立消息");
                    });
                    test("自动接收失败：无抢焦点弹窗、不无限重试、修正目录后手动重试", () =>
                    {
                        main.OpenChat(peer); chat=main.ActiveChat;
                        receiver.Settings.ReceiveFolder = source; sender.SendMessage(sender.Peers.Single(), "失败后重试", new[] { source });
                        Pump(() => chat.PendingFileCount == 1 && !chat.HasAutomaticFile, "错误目录未进入可重试状态");
                        Check(!Application.OpenForms.OfType<NoticeDialog>().Any(), "自动失败弹窗阻塞界面");
                        receiver.Settings.ReceiveFolder = Path.Combine(directory, "重试成功"); main.OpenChat(peer); ChatRecord retryRecord=store.IncomingAttachments(peer.Id).OrderByDescending(record=>record.Packet).First();main.TransferAction(retryRecord,retryRecord.Transfers.Single().Id,false);
                        Pump(() => chat.PendingFileCount == 0, "手动重试未完成"); Check(File.ReadAllText(Path.Combine(receiver.Settings.ReceiveFolder, "后台附件.txt")) == File.ReadAllText(source), "重试文件不正确");
                    });
                    test("自动接收开关：关闭时等待、设置恢复后处理排队文件、目录持久化", () =>
                    {
                        main.OpenChat(peer); chat=main.ActiveChat;
                        receiver.Settings.AutoReceiveFiles = false; string nextFolder = Path.Combine(directory, "设置指定目录"); receiver.Settings.ReceiveFolder = nextFolder;
                        sender.SendMessage(sender.Peers.Single(), "需要手动确认", new[] { source }); Pump(() => chat.PendingFileCount == 1, "未保留等待任务");
                        for (int i = 0; i < 10; i++) { Application.DoEvents(); Thread.Sleep(10); } Check(!Directory.Exists(nextFolder), "关闭自动接收后仍下载了文件");
                        MenuDialog<SettingsDialog>(() => Find<Button>(main, "菜单").PerformClick(), "设置", dialog =>
                        {
                            Check(!Find<ToggleSwitch>(dialog, "自动接收文件").Checked && Find<TextBox>(dialog, "文件保存文件夹").Text == nextFolder, "设置未回显");
                            Find<ToggleSwitch>(dialog, "自动接收文件").Checked = true; Button(dialog, "保存").PerformClick();
                        });
                        Pump(() => chat.PendingFileCount == 0, "开启自动接收没有处理排队文件"); Check(File.Exists(Path.Combine(nextFolder, "后台附件.txt")) && store.LoadSettings().ReceiveFolder == nextFolder && store.LoadSettings().AutoReceiveFiles, "新目录或接收开关未持久化");
                    });
                    test("文件气泡菜单：接收完成、重新读取历史、复制路径和多个文件入口", () =>
                    {
                        // 同时验证多文件邀请的目录子菜单与单文件的复制菜单，两者独立准备。
                        receiver.Settings.ReceiveFolder=folder;
                        receiver.Settings.AutoReceiveFiles=true;
                        ChatRecord multi=receiveBatch();
                        ChatRecord single=sender.SendMessage(sender.Peers.Single(),"单文件菜单",new[]{source});
                        Pump(()=>store.History(peer.Id,30).Any(r=>r.Packet==single.Packet&&r.State=="已保存"),"单文件菜单夹具未完成");
                        main.OpenChat(peer); chat=main.ActiveChat;
                        BubbleHistory history=Find<BubbleHistory>(chat,"聊天记录");
                        SelectHistoryPacket(history,multi.Packet);
                        history.ContextMenuStrip.Show(history, new Point(20, 20)); ToolStripMenuItem folderItem = history.ContextMenuStrip.Items.OfType<ToolStripMenuItem>().Single(i => i.Text == "打开文件所在目录");
                        Check(folderItem.Visible && folderItem.DropDownItems.Count == 3, "多文件邀请没有目录子菜单"); history.ContextMenuStrip.Close();
                        using (HistoryDialog dialog = new HistoryDialog(new LocalStore(store.Root), peer))
                        {
                            dialog.Show(main); BubbleHistory stored = Find<BubbleHistory>(dialog, "聊天记录");
                            Pump(() => stored.Records.Any(r => r.Packet == single.Packet), "附件历史未完成加载");
                            SelectHistoryPacket(stored,single.Packet);
                            IDataObject clipboard = CaptureClipboard();
                            try { stored.ContextMenuStrip.Show(stored, new Point(20, 20)); ClickMenu(stored.ContextMenuStrip, "复制文件路径"); Check(File.Exists(Clipboard.GetText()), "历史右键未复制真实路径"); }
                            finally { if (clipboard != null) Clipboard.SetDataObject(clipboard, true); else Clipboard.Clear(); }
                            dialog.Close();
                        }
                        Render(main, "preview-file-context");
                    });
                    test("自动接收取消：真实停滞 TCP、无半成品、队列可拒绝", () =>
                    {
                        string cancelledFolder = Path.Combine(directory, "取消自动接收"); receiver.Settings.ReceiveFolder = cancelledFolder;
                        TcpListener server = new TcpListener(IPAddress.Loopback, 0); server.Start();
                        using (var sourcePeer=new TlsFilePeer(Path.Combine(directory,"ui-cancel-fixture"),(IPEndPoint)server.LocalEndpoint,receiver))
                        using (ManualResetEventSlim release = new ManualResetEventSlim(false))
                        {
                            var file=new Attachment{Id=0,Name="取消.bin",Size=1048576,Sha256=new string('a',64)};
                            Task hold = Task.Run(() => { long offset;using (TcpClient connection = server.AcceptTcpClient())using(Stream stream=sourcePeer.Open(connection,file,out offset)){stream.Write(new byte[32],0,32);release.Wait(30000);} });
                            try
                            {
                                receiver.Security.EnsureTrusted(sourcePeer.Peer.DeviceId,sourcePeer.Peer.Fingerprint,sourcePeer.Peer.Nickname);
                                var packet=new Packet{Number=42,Login=sourcePeer.Peer.Login,Host=sourcePeer.Peer.Host,DeviceId=sourcePeer.Peer.DeviceId,Fingerprint=sourcePeer.Peer.Fingerprint,Command=Protocol.SendMessage|Protocol.FileAttach|Protocol.Utf8,Body="取消测试",Extra=Protocol.FileList(new[]{file})};
                                typeof(LanService).GetMethod("Handle",BindingFlags.NonPublic|BindingFlags.Instance).Invoke(receiver,new object[]{packet,sourcePeer.Peer.Endpoint,true});
                                Pump(() => Directory.Exists(cancelledFolder) && Directory.GetFiles(cancelledFolder, "*.part").Length == 1, "自动接收未连接停滞测试服务器");
                                Peer cancelPeer=receiver.Peers.Single(p=>p.DeviceId==sourcePeer.Peer.DeviceId);main.OpenChat(cancelPeer); ChatForm cancelChat = main.ActiveChat;ChatRecord cancelRecord=store.IncomingAttachments(cancelPeer.Id,42).Single();Task cancel=main.CancelReceiveTask(cancelRecord,0);
                                Pump(() => cancel.IsCompleted&&!Directory.GetFiles(cancelledFolder).Any()&&!main.ReceivingTask(cancelRecord,0), "取消没有中止传输或清理半成品");cancel.GetAwaiter().GetResult();
                                Check(cancelChat.PendingFileCount == 1 && !cancelChat.HasAutomaticFile, "取消后立即重试或丢失任务");
                                Task refused=main.RejectTransfer(cancelRecord);Pump(()=>refused.IsCompleted&&cancelChat.PendingFileCount==0,"取消后不能拒绝邀请");refused.GetAwaiter().GetResult();
                            }
                            finally { release.Set(); server.Stop(); try { hold.Wait(7000); } catch (AggregateException) { } }
                        }
                    });
                }
                finally { main.ExitApplication(); Application.DoEvents(); }
            }
        }
        internal static void RunSettingsMessageTests(string directory, Action<string, Action> test)
        {
            test("联系人资料：放大头像、最小窗口滚动与固定操作区", () => {
                Peer peer = new Peer { Endpoint = new IPEndPoint(IPAddress.Loopback, 2425), Login = "layout", Nickname = "长昵称 English 中文", Group = "研发部门 Engineering " + new string('长', 80), Avatar = "builtin:15" };
                foreach(bool dark in new[] { false, true }) {
                    Theme.Change(dark, "blue");
                    using(ContactProfileDialog dialog = new ContactProfileDialog(peer, value => true)) {
                    dialog.Show(); dialog.Size = dialog.MinimumSize; Application.DoEvents();
                    PictureBox portrait = Find<PictureBox>(dialog, "联系人资料头像");
                    Check(portrait.Width >= 108 && portrait.Height >= 108, "资料头像仍偏小");
                    Label address = Find<Label>(dialog, "联系人资料地址"); Panel scroll = (Panel)address.Parent.Parent;
                    scroll.ScrollControlIntoView(address); Application.DoEvents();
                    Rectangle visible = scroll.RectangleToScreen(scroll.ClientRectangle), bounds = address.RectangleToScreen(address.ClientRectangle);
                    Check(visible.Contains(bounds), "最小窗口无法滚动查看完整 IP");
                    Button save = Button(dialog, "保存"); Check(bounds.Bottom <= save.PointToScreen(Point.Empty).Y, "资料内容覆盖保存按钮");
                    Render(dialog, "preview-contact-profile-minimum-" + (dark ? "dark" : "light")); dialog.Close();
                    }
                }
                Theme.Change(false, "blue");
            });
            test("长按消息：悬浮菜单、选字手柄、复制引用转发删除及多选入口", () => {
                IDataObject clipboard=CaptureClipboard();Point previousCursor=Cursor.Position,lastCursor=previousCursor;
                try {
                    foreach(bool dark in new[]{false,true})using(Form form=new Form{ClientSize=new Size(620,470)})using(BubbleHistory history=new BubbleHistory{Dock=DockStyle.Fill}) {
                        Theme.Configure(dark,"blue");form.Controls.Add(history);form.Show();form.Activate();
                        ChatRecord deleted=null;int quoted=0,forwarded=0;string deletedFile=null;
                        history.DeleteRequested+=rows=>deleted=rows.Single();history.QuoteRequested+=targetRecord=>quoted++;history.ForwardRequested+=targetRecord=>forwarded++;
                        history.DeleteFileRequested+=(targetRecord,path)=>deletedFile=path;
                        var record=new ChatRecord{PeerId="hold",Packet=1,Text="长按选字 English 😀\n第二行可以部分复制",Time=DateTime.Now};
                        history.SetRecords(new[]{record});history.Refresh();
                        var bounds=(List<Rectangle>)typeof(BubbleHistory).GetField("bounds",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);
                        Point point=new Point(bounds[0].Left+18,bounds[0].Bottom-8);
                        Action<string,Point> mouse=(method,at)=>{
                            if(method=="OnMouseDown") {
                                lastCursor=history.PointToScreen(at);Cursor.Position=lastCursor;
                                // 先核对设置光标的结果，再处理消息，避免把期间真实鼠标的轻微移动误判成设置失败。
                                Check(Cursor.Position==lastCursor,"桌面光标未移动到测试位置：目标="+lastCursor+"，实际="+Cursor.Position+"，窗口="+form.Bounds+"，可移动区域="+Cursor.Clip);
                                Application.DoEvents();
                            }
                            typeof(BubbleHistory).GetMethod(method,BindingFlags.Instance|BindingFlags.NonPublic).Invoke(history,new object[]{new MouseEventArgs(MouseButtons.Left,1,at.X,at.Y,0)});
                        };
                        Action wait=()=>{Stopwatch clock=Stopwatch.StartNew();while(clock.ElapsedMilliseconds<650){Application.DoEvents();Thread.Sleep(10);}};
                        Action hold=()=>{mouse("OnMouseDown",point);Pump(()=>history.FloatingMessageMenu!=null&&history.FloatingMessageMenu.Visible,"长按没有打开悬浮菜单");mouse("OnMouseUp",point);};
                        Action<string> click=label=>history.FloatingMessageMenu.Items.Cast<ToolStripItem>().Single(item=>item.Text==label).PerformClick();
                        mouse("OnMouseDown",point);mouse("OnMouseUp",point);wait();Check(history.FloatingMessageMenu==null&&!history.SelectionMode,"短按打开菜单或多选");
                        hold();Check(!history.SelectionMode&&history.HasTextSelection&&history.SelectedTextValue==record.Text,"长按没有选中正文或直接进入多选");
                        Check(history.FloatingMessageMenu.Items.Cast<ToolStripItem>().Select(item=>item.Text).SequenceEqual(new[]{"复制","转发","引用","删除消息","多选"}),"文本悬浮菜单操作不完整或出现无文件删除入口");
                        ToolStripItem[] cells=history.FloatingMessageMenu.Items.Cast<ToolStripItem>().ToArray();
                        for(int index=0;index<cells.Length;index++) {
                            Check(history.FloatingMessageMenu.ClientRectangle.Contains(cells[index].Bounds),"菜单动作超出弹层边界");
                            for(int other=index+1;other<cells.Length;other++)Check(!cells[index].Bounds.IntersectsWith(cells[other].Bounds),"菜单动作格子发生重叠");
                        }
                        Render(form,"preview-longpress-text-"+(dark?"dark":"light"));
                        using(Bitmap menu=new Bitmap(history.FloatingMessageMenu.Width,history.FloatingMessageMenu.Height)){history.FloatingMessageMenu.DrawToBitmap(menu,new Rectangle(Point.Empty,menu.Size));menu.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory,"preview-longpress-menu-"+(dark?"dark":"light")+".png"),ImageFormat.Png);}
                        click("复制");Check(Clipboard.GetText()==record.Text,"长按复制没有保留中文、换行和 Emoji");
                        Rectangle handle=(Rectangle)typeof(BubbleHistory).GetMethod("TextHandleBounds",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(history,new object[]{0});
                        var items=(System.Collections.IList)typeof(BubbleHistory).GetField("items",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);
                        object measure=items[0].GetType().GetField("M",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(items[0]);
                        MessageLayout layout=(MessageLayout)measure.GetType().GetField("Layout",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(measure);
                        Point origin=(Point)typeof(BubbleHistory).GetMethod("TextOrigin",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(history,new object[]{0});
                        Rectangle caret=layout.CaretBounds(4,false);Point target=new Point(origin.X+caret.X,origin.Y+caret.Y+layout.LineHeight/2+8);
                        mouse("OnMouseDown",new Point(handle.Left+handle.Width/2,handle.Top+handle.Height/2));mouse("OnMouseMove",target);mouse("OnMouseUp",target);
                        Check(history.SelectedTextValue==record.Text.Substring(4)&&history.FloatingMessageMenu!=null,"拖动选字手柄没有精确更新选区或恢复菜单");
                        click("复制");Check(Clipboard.GetText()==record.Text.Substring(4),"复制没有使用当前局部选区");
                        hold();click("引用");hold();click("转发");Check(quoted==1&&forwarded==1,"悬浮菜单没有复用引用和转发操作");
                        hold();click("多选");Check(history.SelectionMode&&history.SelectionCount==1&&!history.HasTextSelection,"菜单多选没有独立进入批量选择");history.EndSelection();
                        hold();click("删除消息");Check(deleted==record,"菜单删除没有指向当前消息");
                        mouse("OnMouseDown",point);mouse("OnMouseMove",new Point(point.X+40,point.Y));wait();mouse("OnMouseUp",point);Check(history.FloatingMessageMenu==null&&!history.SelectionMode,"移动后仍触发长按");
                        mouse("OnMouseDown",point);history.SetRecords(new[]{new ChatRecord{PeerId="other",Packet=2,Text="新会话",Time=DateTime.Now}});wait();Check(history.FloatingMessageMenu==null&&!history.HasTextSelection,"旧长按或菜单影响新会话");mouse("OnMouseUp",point);
                        string folder=Path.Combine(directory,"longpress-"+dark);Directory.CreateDirectory(folder);string file=Path.Combine(folder,"received.txt");File.WriteAllText(file,"接收副本");
                        var attachment=new ChatRecord{PeerId="hold",Packet=3,Text="[文件] received.txt",Time=DateTime.Now,HasAttachments=true,LocalFiles=new[]{file},Transfers=new[]{new FileTransferState{Id=0,Name="received.txt",Size=12,LocalPath=file,Status="已保存"}}};
                        history.SetRecords(new[]{attachment});history.Refresh();point=new Point(bounds[0].Left+22,bounds[0].Bottom-8);hold();
                        Check(history.FloatingMessageMenu.Items.Cast<ToolStripItem>().Any(item=>item.Text=="删除文件"&&item.Enabled),"接收文件缺少删除文件入口");click("删除文件");Check(deletedFile==file&&File.Exists(file),"菜单文件删除没有复用当前文件回调或提前删除原件");
                        attachment.LocalFiles=new string[0];attachment.Transfers[0].LocalPath=null;attachment.Transfers[0].Status="待接收";
                        ChatRecord rejected=null;history.CanRejectFiles=targetRecord=>targetRecord==attachment;history.RejectFilesRequested+=targetRecord=>rejected=targetRecord;
                        history.SetRecords(new[]{attachment});history.Refresh();point=new Point(bounds[0].Left+22,bounds[0].Bottom-8);hold();
                        Check(history.FloatingMessageMenu.Items.Cast<ToolStripItem>().Any(item=>item.Text=="拒绝这批"&&item.Enabled),"批次拒收没有明确标明范围");click("拒绝这批");Check(rejected==attachment,"拒收未复用原回调");
                        int selectedFile=-1,deletedAttachment=-1;
                        history.CanRejectFile=(targetRecord,id)=>targetRecord==attachment&&id==0;
                        history.RejectFileRequested+=(targetRecord,id)=>selectedFile=id;
                        history.DeleteAttachmentRequested+=(targetRecord,id)=>deletedAttachment=id;
                        var hits=(List<Tuple<Rectangle,ChatRecord,int>>)typeof(BubbleHistory).GetField("fileHits",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);
                        Rectangle card=hits.Single().Item1;point=new Point(card.Left+card.Width/2,card.Top+card.Height/2);hold();
                        Check(!history.FloatingMessageMenu.Items.Cast<ToolStripItem>().Any(item=>item.Text=="拒绝这批"),"单附件菜单误提供整批拒收");click("拒绝此文件");Check(selectedFile==0,"单文件拒收丢失附件编号");
                        hold();click("删除记录");Check(deletedAttachment==0,"附件记录删除丢失编号");
                        form.Close();
                    }
                } finally {if(Cursor.Position==lastCursor)Cursor.Position=previousCursor;if(clipboard!=null)Clipboard.SetDataObject(clipboard,true,10,100);else Clipboard.Clear();Theme.Configure(false,"blue");}
            });
            test("顶部头像资料：保存昵称、取消、清空恢复、部门可选与重启保留", () => {
                LocalStore store = new LocalStore(Path.Combine(directory, "contact-profile"));
                AppSettings settings = new AppSettings { Notifications = false, CloseToTray = false, Conversations = new[] { new SavedConversation { Endpoint = "127.0.0.1:" + Port(), Login = "profile", Nickname = "原昵称", Group = "研发部门 Engineering", Avatar = "builtin:15" } } };
                using(LanService node = new LanService(settings, Port(), true, "profile-local")) using(MainForm main = new MainForm(node, store)) {
                    main.Show(); Peer peer = node.Peers.Single(); main.OpenChat(peer); Application.DoEvents();
                    Action<Action<ContactProfileDialog>> open = inspect => {
                        using(System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 30 }) {
                            timer.Tick += delegate { ContactProfileDialog dialog = Application.OpenForms.OfType<ContactProfileDialog>().FirstOrDefault(); if(dialog == null) return; timer.Stop(); try { inspect(dialog); } finally { if(!dialog.IsDisposed) dialog.Close(); } };
                            timer.Start(); typeof(Control).GetMethod("OnClick", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(Find<PictureBox>(main.ActiveChat, "聊天联系人头像"), new object[] { EventArgs.Empty });
                        }
                    };
                    foreach(bool dark in new[] { false, true }) {
                        Theme.Change(dark, "blue"); open(dialog => {
                            Check(Find<Label>(dialog, "联系人资料部门").Text == peer.Group, "部门未显示");
                            Check(Find<Label>(dialog, "联系人资料地址").Text == peer.Endpoint.ToString(), "IP 地址或端口未显示");
                            PictureBox portrait=Find<PictureBox>(dialog,"联系人资料头像");Check(Math.Abs(portrait.Left+portrait.Width/2-portrait.Parent.ClientSize.Width/2)<=1,"资料头像未居中");
                            Render(dialog, "preview-contact-profile-" + (dark ? "dark" : "light"));
                            using(System.Windows.Forms.Timer previewTimer = new System.Windows.Forms.Timer { Interval = 30 }) {
                                previewTimer.Tick += delegate { AvatarPreviewDialog preview=Application.OpenForms.OfType<AvatarPreviewDialog>().FirstOrDefault();if(preview==null)return;previewTimer.Stop();try{Check(Find<PictureBox>(preview,"头像大图").Image!=null,"大图未加载");Render(preview,"preview-avatar-full-"+(dark?"dark":"light"));}finally{preview.Close();} };
                                previewTimer.Start();typeof(Control).GetMethod("OnClick",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(portrait,new object[]{EventArgs.Empty});
                            }
                            Find<TextBox>(dialog, "联系人资料昵称").Text = "昵称 English 😀"; Button(dialog, "保存").PerformClick();
                        });
                    }
                    Panel dot=Find<Panel>(main,"连接状态指示");Check(dot.Left>=dot.Parent.Padding.Left&&dot.Width>=12,"在线小点贴住窗口左边缘");Render(main,"preview-presence-aligned");
                    Check(peer.Note == "昵称 English 😀" && Find<Label>(main.ActiveChat, "聊天联系人昵称").Text == peer.Note, "昵称没有更新聊天标题");
                    Check(store.LoadSettings().Conversations.Single().Note == peer.Note, "昵称未持久保存");
                    open(dialog => { Find<TextBox>(dialog, "联系人资料昵称").Text = "取消的修改"; Button(dialog, "取消").PerformClick(); }); Check(peer.Note == "昵称 English 😀", "取消仍保存昵称");
                    peer.Group = ""; open(dialog => { Check(!All(dialog).Any(c => c.AccessibleName == "联系人资料部门"), "空部门仍占位"); Find<TextBox>(dialog, "联系人资料昵称").Text = ""; Button(dialog, "保存").PerformClick(); }); Check(peer.DisplayName == "原昵称", "清空没有恢复原昵称");
                    main.ExitApplication(); Theme.Change(false, "blue");
                }
            });
            test("速率：续传只计新字节、按时间刷新、历史不保留瞬时速率", () => {
                TransferRate rate = new TransferRate(5L * 1024 * 1024 * 1024);
                Check(!rate.Update(5L * 1024 * 1024 * 1024 + 1000, 100), "不足采样间隔仍刷新");
                Check(rate.Update(5L * 1024 * 1024 * 1024 + 262144, 250) && rate.BytesPerSecond == 1048576, "续传旧字节计入速率");
                Check(rate.Update(5L * 1024 * 1024 * 1024 + 393216, 500) && rate.BytesPerSecond == 524288, "速率没有反映最近时间段");
                Check(rate.Update(5L * 1024 * 1024 * 1024 + 393216, 1000) && rate.BytesPerSecond == 0, "停滞采样速率非零");
                var json = new System.Web.Script.Serialization.JavaScriptSerializer(); string saved = json.Serialize(new FileTransferState { BytesPerSecond = 12345, Status = "接收中", Percent = 42 });
                Check(!saved.Contains("BytesPerSecond"), "瞬时速率写入历史");
                foreach(bool dark in new[] { false, true }) using(Form form = new Form { ClientSize = new Size(600, 400) }) using(BubbleHistory history = new BubbleHistory { Dock = DockStyle.Fill }) {
                    Theme.Change(dark, "blue"); form.Controls.Add(history); form.Show(); history.SetRecords(new[] { new ChatRecord { PeerId = "rate", Packet = 1, Text = "实时文件速率", Time = DateTime.Now, Transfers = new[] { new FileTransferState { Name = "中文长文件名 English.zip", Size = 104857600, Percent = 42, Status = "接收中 · 点击取消", BytesPerSecond = 1572864 } } } }); history.Refresh(); Render(form, "preview-transfer-rate-" + (dark ? "dark" : "light")); form.Close();
                }
                Theme.Change(false, "blue");
            });
            test("跟随系统主题：旧配置兼容、保存取消、系统通知与手动覆盖", () => {
                LocalStore store=new LocalStore(Path.Combine(directory,"system-theme"));File.WriteAllText(Path.Combine(store.Root,"settings.json"),"{\"Nickname\":\"旧夜间设置\",\"DarkMode\":true}");AppSettings saved=store.LoadSettings();saved.ReceiveFolder=Path.Combine(store.Root,"received");
                Check(saved.DarkMode&&!saved.FollowSystemTheme,"旧配置被改为跟随系统");
                using(SettingsDialog dialog=new SettingsDialog(saved,store.Root,2425)) {
                    dialog.Show();SettingsTab(dialog,"外观");Find<ToggleSwitch>(dialog,"跟随系统切换").Checked=true;ToggleSwitch dark=Find<ToggleSwitch>(dialog,"夜间模式");Check(!dark.Enabled&&dark.Checked==Theme.SystemDark,"跟随系统时手动夜间开关状态不符");
                    Render(dialog,"preview-follow-system-settings");Button(dialog,"保存").PerformClick();store.SaveSettings(dialog.Value);dialog.Close();
                }
                Check(store.LoadSettings().FollowSystemTheme,"跟随系统未持久化");
                using(LanService node=new LanService(store.LoadSettings(),Port(),true,"system-theme")) using(MainForm main=new MainForm(node,store)) {
                    main.Show();Theme.Change(!Theme.SystemDark,"blue");
                    typeof(MainForm).GetMethod("SystemThemeChanged",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(main,new object[]{main,new Microsoft.Win32.UserPreferenceChangedEventArgs(Microsoft.Win32.UserPreferenceCategory.General)});Application.DoEvents();Check(Theme.Dark==Theme.SystemDark,"系统通知未应用主题");
                    CheckThemeModes(main, store);
                    main.ExitApplication();
                }
                Theme.Change(false,"blue");
            });
            test("自选头像：内置选择、本地图片副本、设置保存取消与明暗预览", () => {
                string folder = Path.Combine(directory, "avatar-ui"); Directory.CreateDirectory(folder); string source = Path.Combine(folder, "原头像.png");
                using(Bitmap bitmap = new Bitmap(120, 80)) using(Graphics g = Graphics.FromImage(bitmap)) { g.Clear(Color.FromArgb(30, 130, 170)); g.FillEllipse(Brushes.White, 40, 15, 40, 40); bitmap.Save(source, ImageFormat.Png); }
                string image = EmojiAvatars.FromLocalImage(source); Check(Protocol.NormalizeAvatar(image) == image, "本地头像格式不合法");
                using(var bytes=new MemoryStream(Convert.FromBase64String(image.Substring(6))))using(Bitmap avatar=new Bitmap(bytes))Check(avatar.Size==new Size(128,128),"导入头像未生成128像素副本");
                foreach(int size in new[]{64,128}) {
                    string value;using(Bitmap avatarSource=new Bitmap(size,size))using(Graphics g=Graphics.FromImage(avatarSource))using(var bytes=new MemoryStream()){g.Clear(Color.Coral);avatarSource.Save(bytes,ImageFormat.Jpeg);value="image:"+Convert.ToBase64String(bytes.ToArray());}
                    Check(Protocol.NormalizeAvatar(value)==value,"不兼容已有或新版头像");
                    using(AvatarPreviewDialog preview=new AvatarPreviewDialog("peer",value)){preview.Show();Application.DoEvents();PictureBox picture=Find<PictureBox>(preview,"头像大图");Check(picture.Image.Size==new Size(size,size),"大图改变了保存图像的尺寸");Check(((Bitmap)picture.Image).GetPixel(0,0).R>200,"大图仍被圆形裁剪");preview.Close();}
                }
                File.Move(source, Path.Combine(folder, "移动后的原图.png"));
                LocalStore store = new LocalStore(folder); AppSettings original = new AppSettings { Nickname = "头像测试", Avatar = "default", ReceiveFolder = Path.Combine(folder, "received") };
                foreach(bool night in new[] { false, true }) {
                    Theme.Change(night, "blue");
                    using(AvatarPickerDialog picker = new AvatarPickerDialog(image, original.DeviceId)) {
                        picker.Show(); Application.DoEvents(); Check(Find<TableLayoutPanel>(picker, "内置头像列表").Controls.Count == 24, "内置头像数量不符");
                        Render(picker, "preview-avatar-picker-picture" + (night ? "-dark" : "-light"));
                        Find<Button>(picker, "内置头像：熬夜猫头鹰").PerformClick(); Check(picker.SelectedValue == "builtin:15", "未选中内置头像");
                        Render(picker, "preview-avatar-picker-builtin" + (night ? "-dark" : "-light")); picker.Close();
                    }
                }
                Theme.Change(false, "blue");
                using(SettingsDialog dialog = new SettingsDialog(original, folder, 2425)) {
                    dialog.Show(); Application.DoEvents();
                    using(System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 20 }) {
                        timer.Tick += delegate { AvatarPickerDialog picker = Application.OpenForms.OfType<AvatarPickerDialog>().FirstOrDefault(); if(picker != null) { timer.Stop(); Find<Button>(picker, "内置头像：熬夜猫头鹰").PerformClick(); Button(picker, "使用此头像").PerformClick(); } };
                        timer.Start(); Button(dialog, "更换头像").PerformClick();
                    }
                    Button(dialog, "保存").PerformClick(); Check(dialog.Value.Avatar == "builtin:15", "设置未保存所选头像"); store.SaveSettings(dialog.Value); dialog.Close();
                }
                AppSettings saved = store.LoadSettings(); Check(saved.Avatar == "builtin:15", "重启丢失内置头像");
                saved.Avatar = image; store.SaveSettings(saved); Check(store.LoadSettings().Avatar == image, "图片副本未持久化");
                using(SettingsDialog dialog = new SettingsDialog(saved, folder, 2425)) { dialog.Show(); Application.DoEvents(); Button(dialog, "取消").PerformClick(); Check(dialog.Value == null && store.LoadSettings().Avatar == image, "取消改写了头像"); dialog.Close(); }
                using(Bitmap picture = Theme.ContactAvatar(64, "peer", false, image)) Check(picture.GetPixel(picture.Width / 2, picture.Height / 2).R > 180, "原图移动后头像未显示");
            });
            test("头像协议：新旧报文兼容、非法数据与超大画布拒绝", () => {
                Packet packet; string id = "0123456789abcdef0123456789abcdef";
                byte[] bytes = Protocol.Encode(1, "user", "host", Protocol.Entry | Protocol.Utf8, "昵称", "部门", id, "builtin:23");
                Check(Protocol.TryParse(bytes, out packet) && packet.DeviceId == id && packet.Avatar == "builtin:23" && packet.Body == "昵称" && packet.Extra == "部门", "头像扩展破坏既有字段");
                Check(Protocol.TryParse(Protocol.Encode(2, "user", "host", Protocol.Entry | Protocol.Utf8, "旧客户端", "组", id), out packet) && packet.Avatar == null, "旧报文被要求提供头像");
                Check(Protocol.NormalizeAvatar("builtin:24") == null && Protocol.NormalizeAvatar("image:invalid") == null, "非法头像被接受");
                string source = Path.Combine(directory, "avatar-protocol.png"); using(Bitmap image = new Bitmap(64, 64)) { image.Save(source, ImageFormat.Png); }
                string avatar = EmojiAvatars.FromLocalImage(source); bytes = Convert.FromBase64String(avatar.Substring(6));
                for(int i = 2; i + 8 < bytes.Length; i++) if(bytes[i] == 255 && bytes[i + 1] == 192) { bytes[i + 7] = 1; break; }
                Check(Protocol.NormalizeAvatar("image:" + Convert.ToBase64String(bytes)) == null, "超大头像画布被接受");
            });
            test("头像同步：真实 Windows 双节点发现、改图、恢复默认与离线保存", () => {
                LocalStore store = new LocalStore(Path.Combine(directory, "avatar-network"));
                using(LanService sender = new LanService(new AppSettings { Avatar = "builtin:5", Nickname = "头像发送端" }, Port(), true, "avatar-sender"))
                using(LanService receiver = new LanService(new AppSettings { Notifications = false, CloseToTray = false }, Port(), true, "avatar-receiver"))
                using(MainForm main = new MainForm(receiver, store)) {
                    main.PrepareNetworkCallbacks(); sender.Start(); receiver.Start(); main.Show(); main.NetworkStarted(); sender.Probe(new IPEndPoint(IPAddress.Loopback, receiver.Port));
                    Pump(() => receiver.Peers.Any(p => p.Avatar == "builtin:5"), "未收到内置头像"); Peer peer = receiver.Peers.Single(); main.OpenChat(peer);
                    string source = Path.Combine(store.Root, "头像.png"); using(Bitmap picture = new Bitmap(64, 64)) using(Graphics g = Graphics.FromImage(picture)) { g.Clear(Color.OrangeRed); picture.Save(source, ImageFormat.Png); }
                    string selected = EmojiAvatars.FromLocalImage(source); sender.Settings.Avatar = selected; sender.Refresh();
                    Pump(() => peer.Avatar == selected && store.LoadSettings().Conversations.Single().Avatar == selected, "图片头像未同步持久化");
                    Render(main, "preview-avatar-received");
                    PictureBox portrait = Find<PictureBox>(main.ActiveChat, "聊天联系人头像"); Check(((Bitmap)portrait.Image).GetPixel(portrait.Image.Width / 2, portrait.Image.Height / 2).R > 200, "聊天标题未刷新头像");
                    sender.Settings.Avatar = "default"; sender.Refresh(); Pump(() => peer.Avatar == "default" && store.LoadSettings().Conversations.Single().Avatar == "default", "恢复默认未同步"); main.ExitApplication();
                }
                Check(new LocalStore(store.Root).LoadSettings().Conversations.Single().Avatar == "default", "离线头像未保存");
            });
            test("单条与批量删除：持久化、方向隔离、正文移除、附件和草稿保留", () => {
                string folder = Path.Combine(directory, "delete-store"); LocalStore store = new LocalStore(folder);
                string file = Path.Combine(folder, "保留的附件.txt"); File.WriteAllText(file, "附件不能随消息删除"); store.SaveDraft("peer", "保留草稿");
                ChatRecord incoming = new ChatRecord { PeerId = "peer", Packet = 10, Text = "删除的入站正文", Time = DateTime.Now, LocalFiles = new[] { file } };
                ChatRecord outgoing = new ChatRecord { PeerId = "peer", Packet = 10, Text = "保留的同号出站", Time = DateTime.Now, Outgoing = true, State = "等待确认" };
                ChatRecord other = new ChatRecord { PeerId = "other", Packet = 10, Text = "其他会话", Time = DateTime.Now };
                store.AppendIncoming(incoming); store.Append(outgoing); store.Append(other); incoming.State = "已保存"; store.Append(incoming);
                store.DeleteRecords("peer", new[] { incoming });
                Check(store.History("peer", 20).Single().Outgoing, "删除入站时误删同号出站");
                store = new LocalStore(folder);
                Check(!store.AppendIncoming(incoming), "重启后重复入站消息复活");
                store.DeleteRecords("peer", store.History("peer", 20)); outgoing.State = "已送达"; store.Append(outgoing); store.CompletePending();
                store = new LocalStore(folder); store.Append(outgoing);
                Check(store.History("peer", 20).Count == 0, "重启后的 ACK 恢复已删除消息");
                Check(store.History("other", 20).Single().Text == other.Text && store.LoadDraft("peer") == "保留草稿" && File.ReadAllText(file) == "附件不能随消息删除", "误改其他会话、草稿或附件");
                Check(!File.ReadAllText(Directory.GetFiles(folder, "history-*.jsonl").Single(p => File.ReadAllText(p).Contains("\"Deleted\":true"))).Contains(incoming.Text), "删除后仍保留正文");
            });
            test("消息删除失败：文件占用时原历史和后续送达写入保持可用", () => {
                LocalStore store = new LocalStore(Path.Combine(directory, "delete-locked")); ChatRecord record = new ChatRecord { PeerId = "peer", Packet = 1, Outgoing = true, Text = "原消息", Time = DateTime.Now, State = "等待确认" }; store.Append(record);
                string path = Directory.GetFiles(store.Root, "history-*.jsonl").Single(); byte[] before = File.ReadAllBytes(path); bool failed = false;
                using(FileStream locked = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read)) {
                    try { store.DeleteRecords("peer", new[] { record }); } catch(IOException) { failed = true; }
                }
                Check(failed && before.SequenceEqual(File.ReadAllBytes(path)), "删除失败破坏了原历史");
                record.State = "已送达"; store.Append(record); Check(store.History("peer", 10).Single().State == "已送达", "删除失败仍屏蔽了 ACK");
                Check(Directory.GetFiles(store.Root, "*.tmp").Length == 0, "删除失败残留临时文件");
            });
            test("删除标记：历史超过尾部读取窗口仍阻止重复消息", () => {
                LocalStore store = new LocalStore(Path.Combine(directory, "delete-old")); ChatRecord record = new ChatRecord { PeerId = "peer", Packet = 1, Text = "已删除", Time = DateTime.Now };
                store.AppendIncoming(record); store.DeleteRecords("peer", new[] { record });
                for(int i = 0; i < 70; i++) store.Append(new ChatRecord { PeerId = "peer", Packet = 10 + i, Text = new string('a', 65536), Time = DateTime.Now });
                Check(new FileInfo(Directory.GetFiles(store.Root, "*.jsonl").Single()).Length > 4 * 1024 * 1024, "未覆盖历史窗口边界");
                store = new LocalStore(store.Root); Check(!store.AppendIncoming(record), "尾部窗口外删除标记失效"); Check(store.History("peer", 1).Single().Packet == 79, "删除标记影响新消息");
            });
            test("设置布局：明暗主题、全部分类、最小和最大窗口、错误行不覆盖按钮", () => {
                foreach(bool night in new[] { false, true }) {
                    Theme.Change(night, "blue");
                    using(SettingsDialog dialog = new SettingsDialog(new AppSettings { Nickname = "中文 English", Signature = "较长的签名 English signature", ReceiveFolder = Path.Combine(directory, "settings-layout-received") }, directory, 2425)) {
                        dialog.Show(); Application.DoEvents();
                        Panel body = (Panel)typeof(SettingsDialog).GetField("body", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(dialog);
                        foreach(string tab in new[] { "通用", "外观", "文件", "诊断" }) {
                            SettingsTab(dialog, tab); Check(!body.HorizontalScroll.Visible, "设置出现横向滚动条：" + tab);
                            foreach(ToggleSwitch toggle in All(dialog).OfType<ToggleSwitch>().Where(t => t.Visible)) Check(toggle.Height >= toggle.PreferredHeightFor(toggle.Width), "开关说明被截断：" + toggle.Text);
                            Render(dialog, "preview-settings-fixed-" + tab + (night ? "-dark" : "-light"));
                        }
                        dialog.Size = dialog.MinimumSize; Application.DoEvents(); SettingsTab(dialog,"文件");
                        foreach(string action in new[]{"清理已接收文件","整理聊天记录索引","聊天记录保存、导入与导出"}) {
                            Button control=Button(dialog,action);body.ScrollControlIntoView(control);Application.DoEvents();
                            Check(control.Width>=TextRenderer.MeasureText(control.Text,control.Font,Size.Empty,TextFormatFlags.SingleLine|TextFormatFlags.NoPadding).Width+24,"窄窗按钮文案被截断："+action);
                        }
                        Render(dialog,"preview-settings-files-storage-minimum"+(night?"-dark":"-light"));SettingsTab(dialog,"通用");
                        body.ScrollControlIntoView(Find<ToggleSwitch>(dialog, "开机自启动")); Application.DoEvents();
                        Check(!body.HorizontalScroll.Visible, "最小设置窗口横向越界"); Render(dialog, "preview-settings-fixed-minimum" + (night ? "-dark" : "-light"));
                        Find<TextBox>(dialog, "昵称").Text = ""; Button(dialog, "保存").PerformClick(); Application.DoEvents();
                        Label error = Find<Label>(dialog, "设置错误");
                        foreach(Button button in new[] { Button(dialog, "保存"), Button(dialog, "取消") }) {
                            Rectangle errorBounds = new Rectangle(error.PointToScreen(Point.Empty), error.Size), buttonBounds = new Rectangle(button.PointToScreen(Point.Empty), button.Size);
                            Check(error.Visible && !errorBounds.IntersectsWith(buttonBounds), "错误提示覆盖按钮");
                            Check(button.Parent.ClientRectangle.Contains(button.Bounds), "操作按钮越界");
                        }
                        Render(dialog, "preview-settings-fixed-error" + (night ? "-dark" : "-light"));
                        dialog.WindowState = FormWindowState.Maximized; Application.DoEvents(); Check(!body.HorizontalScroll.Visible, "最大化设置窗口越界");
                        Render(dialog, "preview-settings-fixed-maximized" + (night ? "-dark" : "-light")); dialog.Close();
                    }
                }
                Theme.Change(false, "blue");
            });
            test("消息操作：右键单删、取消确认、多选批删、计数与会话预览同步", () => {
                string folder = Path.Combine(directory, "delete-ui"); LocalStore store = new LocalStore(folder);
                int port = Port(); AppSettings settings = new AppSettings { Notifications = false, CloseToTray = false, ReceiveFolder = Path.Combine(folder, "received"), Conversations = new[] { new SavedConversation { Endpoint = "127.0.0.1:" + Port(), Login = "delete-peer", Nickname = "删除测试" } } };
                using(LanService node = new LanService(settings, port, true, "delete-local")) using(MainForm main = new MainForm(node, store)) {
                    Peer peer = node.Peers.Single();
                    ChatRecord[] records = Enumerable.Range(0, 6).Select(i => new ChatRecord { PeerId = peer.Id, Packet = 100 + i, Text = "消息 " + i, Sender = "测试", Time = DateTime.Now, Outgoing = true, State = "已送达" }).ToArray();
                    foreach(ChatRecord record in records) store.Append(record);
                    main.Show(); main.OpenChat(peer); Application.DoEvents(); ChatForm chat = main.ActiveChat; BubbleHistory history = All(chat).OfType<BubbleHistory>().Single();
                    Action<int, MouseButtons> mouse = (index, button) => {
                        var bounds = (List<Rectangle>)typeof(BubbleHistory).GetField("bounds", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(history);
                        Rectangle r = bounds[index]; int y = r.Y + r.Height / 2 + history.AutoScrollPosition.Y;
                        typeof(BubbleHistory).GetMethod("OnMouseDown", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(history, new object[] { new MouseEventArgs(button, 1, r.X + r.Width / 2, y, 0) });
                    };
                    Action<bool> deleteLatest = accept => {
                        mouse(5, MouseButtons.Right); history.ContextMenuStrip.Show(history, new Point(40, 40)); Application.DoEvents();
                        using(System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 20 }) {
                            timer.Tick += delegate { ConfirmDialog confirm = Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault(); if(confirm != null) { timer.Stop(); Button(confirm, accept ? "删除" : "取消").PerformClick(); } };
                            timer.Start(); ClickMenu(history.ContextMenuStrip, "删除这条消息");
                        }
                    };
                    deleteLatest(false); Check(store.History(peer.Id, 20).Count == 6, "取消确认仍删除消息");
                    deleteLatest(true); Application.DoEvents(); Check(store.History(peer.Id, 20).Count == 5 && !history.Text.Contains("消息 5"), "单条删除未同步界面与存储");
                    Check(store.LoadSettings().Conversations.Single().Preview.EndsWith("消息 4"), "删除最新消息后会话预览仍显示旧内容");
                    mouse(0, MouseButtons.Right); history.ContextMenuStrip.Show(history, new Point(40, 40)); Application.DoEvents(); ClickMenu(history.ContextMenuStrip, "选择多条消息"); Application.DoEvents();
                    mouse(1, MouseButtons.Left); Check(history.SelectionCount == 2 && Find<TableLayoutPanel>(chat, "消息多选操作栏").Visible, "多选计数或操作栏未出现");
                    Render(main, "preview-messages-multi-select");
                    using(System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 20 }) {
                        timer.Tick += delegate { ConfirmDialog confirm = Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault(); if(confirm != null) { timer.Stop(); Button(confirm, "删除").PerformClick(); } };
                        timer.Start(); Find<TableLayoutPanel>(chat, "消息多选操作栏").Controls.OfType<Button>().Single(button=>button.Text=="删除").PerformClick();
                    }
                    Check(store.History(peer.Id, 20).Count == 3 && !history.SelectionMode && !history.Text.Contains("消息 0") && !history.Text.Contains("消息 1"), "批量删除结果不符");
                    MethodInfo select = typeof(BubbleHistory).GetMethod("SelectMessage", BindingFlags.Instance | BindingFlags.NonPublic);
                    select.Invoke(history, new object[] { 0, MouseButtons.Left, Keys.None }); select.Invoke(history, new object[] { 1, MouseButtons.Left, Keys.Control }); Check(history.SelectionCount == 2, "Ctrl 多选未保留前一条");
                    history.EndSelection(); select.Invoke(history, new object[] { 0, MouseButtons.Left, Keys.None }); select.Invoke(history, new object[] { 2, MouseButtons.Left, Keys.Shift }); Check(history.SelectionCount == 3, "Shift 区间选择不符");
                    history.SelectAllMessages(); Check(history.SelectionCount == 3, "全选数量错误"); history.EndSelection();
                    node.Settings.DarkMode = true; Theme.Change(true, "blue"); history.SelectAllMessages(); Render(main, "preview-messages-multi-select-dark"); history.EndSelection(); Theme.Change(false, "blue");
                    main.ExitApplication();
                }
                Check(new LocalStore(folder).History(settings.Conversations.Single().Id, 20).Count == 3, "关闭重启后恢复已删除消息");
            });
            test("多选附件：点击不打开文件、取消和新消息不破坏选区", () => {
                using(Form form = new Form { ClientSize = new Size(600, 440) }) using(BubbleHistory history = new BubbleHistory { Dock = DockStyle.Fill }) {
                    form.Controls.Add(history); form.Show();
                    ChatRecord file = new ChatRecord { PeerId = "peer", Packet = 1, Text = "附件", Time = DateTime.Now, Transfers = new[] { new FileTransferState { Id = 0, Name = "文件.txt", Size = 12, Status = "待接收 · 点击接收" } } };
                    history.SetRecords(new[] { file }); history.Refresh(); history.BeginSelection();
                    var hits = (List<Tuple<Rectangle, ChatRecord, int>>)typeof(BubbleHistory).GetField("fileHits", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(history);
                    Rectangle area = hits.Single().Item1; int requested = 0; history.FileRequested += delegate { requested++; };
                    foreach(string method in new[] { "OnMouseDown", "OnMouseUp" }) typeof(BubbleHistory).GetMethod(method, BindingFlags.Instance | BindingFlags.NonPublic).Invoke(history, new object[] { new MouseEventArgs(MouseButtons.Left, 1, area.X + 10, area.Y + 10, 0) });
                    Check(requested == 0 && history.SelectionCount == 1, "多选时触发了附件接收");
                    history.Append(new ChatRecord { PeerId = "peer", Packet = 2, Text = "新消息", Time = DateTime.Now }); Check(history.SelectionCount == 1, "新消息改变选区");
                    typeof(BubbleHistory).GetMethod("OnKeyDown", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(history, new object[] { new KeyEventArgs(Keys.Escape) });
                    Check(!history.SelectionMode && history.SelectionCount == 0, "Esc 未退出多选"); form.Close();
                }
            });
            test("消息删除保护：待接收与传输中阻断，未传出站邀请允许删除", () => {
                LocalStore store = new LocalStore(Path.Combine(directory, "delete-pending"));
                AppSettings settings = new AppSettings { Notifications = false, CloseToTray = false, AutoReceiveFiles = false, Conversations = new[] { new SavedConversation { Endpoint = "127.0.0.1:" + Port(), Login = "pending-peer", Nickname = "文件任务" } } };
                using(LanService node = new LanService(settings, Port(), true, "pending-local")) using(MainForm main = new MainForm(node, store)) {
                    Peer peer = node.Peers.Single();
                    ChatRecord outgoingSending = new ChatRecord { PeerId = peer.Id, Packet = 20, Text = "发送中的文件", State = "已送达", Outgoing = true, Time = DateTime.Now, Transfers = new[] { new FileTransferState { Id = 0, Name = "文件.txt", Status = "发送中", Percent = 40 } } };
                    ChatRecord outgoingWaiting = new ChatRecord { PeerId = peer.Id, Packet = 22, Text = "等待对方接收的邀请", State = "已送达", Outgoing = true, Time = DateTime.Now, Transfers = new[] { new FileTransferState { Id = 0, Name = "等待.txt", Status = "等待对方接收", Percent = 0 } } };
                    ChatRecord incoming = new ChatRecord { PeerId = peer.Id, Packet = 21, Text = "收到的邀请", Time = DateTime.Now };
                    store.Append(outgoingSending); store.Append(outgoingWaiting); store.AppendIncoming(incoming); main.Show(); main.OpenChat(peer);
                    main.ActiveChat.AddAttachments(new IncomingMessage { Peer = peer, Record = incoming, Files = new List<Attachment> { new Attachment { Id = 0, Name = "待接收.txt", Size = 12 } } });
                    foreach(ChatRecord record in new[] { outgoingSending, incoming }) {
                        bool noticed = false;
                        using(System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 20 }) {
                            timer.Tick += delegate {
                                NoticeDialog notice = Application.OpenForms.OfType<NoticeDialog>().FirstOrDefault();
                                if(notice != null) { noticed = true; timer.Stop(); Button(notice, "确定").PerformClick(); }
                                ConfirmDialog confirm = Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault();
                                if(confirm != null) { timer.Stop(); Button(confirm, "取消").PerformClick(); }
                            };
                            timer.Start(); Check(!main.DeleteMessages(peer, new[] { record }), "删除了待接收或正在传输中的文件消息");
                        }
                        Check(noticed && store.History(peer.Id, 10).Count == 3, "文件任务保护提示或历史保留错误");
                    }
                    bool confirmed = false;
                    using(System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 20 }) {
                        timer.Tick += delegate {
                            ConfirmDialog confirm = Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault();
                            if(confirm != null) { confirmed = true; timer.Stop(); Button(confirm, "删除").PerformClick(); }
                        };
                        timer.Start(); Check(main.DeleteMessages(peer, new[] { outgoingWaiting }), "未在传输中的出站邀请仍被错误阻断删除");
                    }
                    Check(confirmed && store.History(peer.Id, 10).Count == 2, "删除未传出站邀请后历史数量错误");
                    main.ExitApplication();
                }
            });
            test("多选删除滚动：删除大量旧消息后退出多选不会使用旧布局索引", () => {
                using(Form form=new Form { ClientSize=new Size(560,400) }) using(BubbleHistory history=new BubbleHistory { Dock=DockStyle.Fill }) {
                    Panel bar=new Panel { Dock=DockStyle.Top, Height=56, Visible=false };form.Controls.Add(history);form.Controls.Add(bar);history.SelectionChanged+=delegate {bar.Visible=history.SelectionMode;};form.Show();
                    ChatRecord[] rows=Enumerable.Range(0,180).Select(i=>new ChatRecord { PeerId="peer",Packet=i,Text=new string('a',80),Time=DateTime.Now }).ToArray();history.SetRecords(rows);history.BeginSelection();
                    history.AutoScrollPosition=new Point(0,history.AutoScrollMinSize.Height-history.Height*2);
                    history.RemoveRecords(rows.Take(170));Application.DoEvents();
                    Check(!history.SelectionMode&&history.Text.Split('\n').Length==10,"删除后选区或记录数量错误");Check(history.AutoScrollPosition.Y<=0,"删除后滚动位置越界");form.Close();
                }
            });
        }
        private static void QueuedReceiveRegression(string directory)
        {
            foreach (bool dark in new[] { false, true })
            {
                Theme.Configure(dark, "blue");
                string folder = Path.Combine(directory, "receive-queue-" + dark);
                var store = new LocalStore(folder);
                var settings = new AppSettings { Notifications=false, CloseToTray=false, AutoReceiveFiles=true,
                    ConcurrentReceiveLimit=1, ReceiveFolder=Path.Combine(folder, "received") };
                using (var node = new LanService(settings, Port(), true, "receive-queue"))
                using (var main = new MainForm(node, store))
                {
                    node.ConfigureSecurity(folder, (name, code) => true);
                    main.ShowInTaskbar=false; main.Opacity=0; main.Show();
                    ((NotifyIcon)typeof(MainForm).GetField("tray", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(main)).Visible=false;
                    var peer = new Peer { DeviceId=new string('a',32), Fingerprint=new string('b',64), Login="queue",
                        Nickname="排队检查 中文 English", Endpoint=new IPEndPoint(IPAddress.Loopback,Port()) };
                    peer.Online=true;node.Security.EnsureTrusted(peer.DeviceId,peer.Fingerprint,peer.Nickname);
                    var held = new TaskCompletionSource<bool>();
                    Task holder = main.Receives.Enqueue("held", () => held.Task, true);
                    try
                    {
                        main.OpenChat(peer); ChatForm chat=main.ActiveChat;
                        var record = new ChatRecord { PeerId=peer.Id, Packet=41, Sender=peer.Nickname, Time=DateTime.Now,
                            Text="[文件] 取消.txt、manual.txt、长文件名 中文 English.txt", State="已收到", HasAttachments=true,
                            Transfers=new[]{"取消.txt","manual.txt","长文件名 中文 English.txt"}.Select((name,id)=>new FileTransferState {
                                Id=id, Name=name, Size=1, Sha256=new string('c',64), Status="待接收 · 点击接收"
                            }).ToArray() };
                        store.Append(record); main.TrackTransfer(record); chat.Append(record);
                        var incoming = new IncomingMessage { Peer=peer, Record=record };
                        incoming.Files.AddRange(record.Transfers.Select(file=>new Attachment { Id=file.Id, Name=file.Name, Size=file.Size, Sha256=file.Sha256 }));
                        Directory.CreateDirectory(settings.ReceiveFolder);
                        string partial=LanService.PartialPath(peer,record.Packet,incoming.Files[0],Path.Combine(settings.ReceiveFolder,incoming.Files[0].Name));
                        File.WriteAllBytes(partial,new byte[]{1});
                        chat.AddAttachments(incoming);
                        Check(!chat.TaskReceiving(record.Packet,0)&&record.Transfers.All(file=>file.Status=="排队中"),"测试文件没有进入真实聊天等待队列");
                        Task canceled=chat.CancelReceiveTask(record,0);
                        Pump(()=>canceled.IsCompleted,"排队取消没有完成");canceled.GetAwaiter().GetResult();
                        Check(!File.Exists(partial)&&record.Transfers[0].Status=="已取消 · 点击重试","排队取消未清理断点或回写终态");
                        Check(store.History(peer.Id,20).Single(row=>row.Packet==record.Packet).Transfers[0].Status=="已取消 · 点击重试","取消终态未持久化");
                        int started=0;
                        node.ReceiveAvailableSpace=path=>{Interlocked.Increment(ref started);throw new IOException("测试在文件连接前阻止写入");};
                        settings.AutoReceiveFiles=false;main.ReceiveAutomatically();held.SetResult(true);
                        Pump(()=>holder.IsCompleted&&main.Receives.ActiveCount==0,"占用接收槽位未归还");
                        Check(started==0&&record.Transfers[1].Status=="排队中"&&record.Transfers[2].Status=="排队中","关闭自动接收后启动了等待中的自动任务");
                        Render(main,"preview-receive-queue-"+(dark?"dark":"light"));
                        chat.QueueTask(record,1);
                        Pump(()=>started==1&&main.Receives.ActiveCount==0,"手动接管已有自动等待项没有启动");
                        Check(record.Transfers[2].Status=="排队中","手动接管同时启动了其他自动任务");
                        var fresh = new ChatRecord { PeerId=peer.Id, Packet=42, Sender=peer.Nickname, Time=DateTime.Now, Text="[文件] fresh.txt", State="已收到", HasAttachments=true,
                            Transfers=new[]{new FileTransferState { Id=0, Name="fresh.txt", Size=1, Sha256=new string('c',64), Status="待接收 · 点击接收" }} };
                        store.Append(fresh);main.TrackTransfer(fresh);chat.Append(fresh);
                        chat.AddAttachments(new IncomingMessage { Peer=peer, Record=fresh, Files=new List<Attachment>{new Attachment { Id=0, Name="fresh.txt", Size=1, Sha256=new string('c',64) }} });
                        chat.QueueTask(fresh,0);
                        Pump(()=>started==2&&main.Receives.ActiveCount==0,"关闭自动接收后新手动排队任务没有启动");
                        settings.AutoReceiveFiles=true;main.ReceiveAutomatically();
                        Pump(()=>started==3&&main.Receives.ActiveCount==0,"重新开启自动接收没有恢复原等待项");
                        main.ReceiveAutomatically();Application.DoEvents();
                        Check(started==3&&record.Transfers[0].Status=="已取消 · 点击重试","重复调度重收了取消项或重复启动了文件");
                    }
                    finally { held.TrySetResult(true); main.ExitApplication(); }
                }
            }
        }
        public static void Run(string directory, Action<string, Action> test)
        {
            test("剪贴板原因：真实TLS细化、旧端降级与离线暂存提示", () => {
                string folder = Path.Combine(directory, "clipboard-reasons");
                var store = new LocalStore(folder);
                using (var a = new LanService(new AppSettings { Notifications = false }, Port(), true, "reason-a"))
                using (var b = new LanService(new AppSettings { Notifications = false }, Port(), true, "reason-b"))
                {
                    a.ConfigureSecurity(Path.Combine(folder, "a"), (name, code) => true);
                    b.ConfigureSecurity(Path.Combine(folder, "b"), (name, code) => true);
                    a.Start();
                    b.Start();
                    a.Probe(new IPEndPoint(IPAddress.Loopback, b.Port));
                    Pump(() => a.Peers.Count == 1, "原因回归节点未发现");
                    Peer peer = a.Peers.Single();
                    a.VerifyPeer(peer);
                    b.Settings.AllowLanClipboardPush = true;
                    var identity = new Packet {
                        DeviceId = a.Settings.DeviceId, Fingerprint = a.Security.Fingerprint,
                        Login = a.Login, Body = "旧客户端"
                    };
                    var accept = typeof(LanService).GetMethod("AcceptClipboard",
                        BindingFlags.Instance | BindingFlags.NonPublic);
                    foreach (string reason in new[] { "LOCKED", "NOTIFY_DISABLED", "INVALID", "UNAVAILABLE" })
                    {
                        string result = reason;
                        b.ReceiveClipboard = (sender, content, authorized) => authorized() ? result : "REJECTED";
                        Check(a.PushClipboard(peer, "新客户端") == result, "TLS 未保留细化结果 " + reason);
                        using (var frame = new MemoryStream())
                        using (var client = new TcpClient())
                        {
                            SecureIdentity.WriteText(frame, "旧客户端");
                            frame.Position = 0;
                            var input = new RequestInput(client, frame);
                            input.Begin(5000);
                            Check((string)accept.Invoke(b, new object[] { identity, input }) == "REJECTED",
                                "旧端未降级 " + reason);
                        }
                        Check(!ClipboardDelivery.ResultText(result).Contains("不支持"), "细化结果误报版本不支持");
                    }
                    Check(ClipboardDelivery.ResultText("FUTURE") == ClipboardDelivery.ResultText("REJECTED"),
                        "未知结果误报版本不支持");
                    IDataObject original = CaptureClipboard();
                    try
                    {
                        a.Settings.ClipboardSyncPeers = new[] { peer.DeviceId + "|" + peer.Fingerprint };
                        var notices = new List<string>();
                        using (var sync = new ClipboardSync(a, store, notices.Add))
                        {
                            Clipboard.SetText("离线的新剪贴板");
                            peer.Online = false;
                            var poll = typeof(ClipboardSync).GetMethod("Poll", BindingFlags.Instance | BindingFlags.NonPublic);
                            poll.Invoke(sync, null);
                            poll.Invoke(sync, null);
                            Check(notices.Count(value => value.Contains("已暂存 1 分钟")) == 1, "离线未提示或重复提示");
                        }
                    }
                    finally
                    {
                        if (original != null) Clipboard.SetDataObject(original, true, 10, 100);
                        else Clipboard.Clear();
                    }
                }
            });
            test("图片剪贴板：截图同步、真实粘贴、去重回传与关闭",()=>{
                IDataObject original=CaptureClipboard();
                try {
                    foreach(bool dark in new[]{false,true}) {
                        Theme.Configure(dark,"blue");string folder=Path.Combine(directory,"clipboard-image-sync-"+dark);var store=new LocalStore(folder);
                        using(var a=new LanService(new AppSettings{Notifications=false},Port(),true,"image-a"))
                        using(var b=new LanService(new AppSettings{Notifications=false},Port(),true,"image-b"))
                        using(var owner=new Form{Text="图片剪贴板同步",ClientSize=new Size(560,340),BackColor=Theme.Surface})
                        using(var preview=new PictureBox{Dock=DockStyle.Fill,SizeMode=PictureBoxSizeMode.Zoom}) {
                            owner.Controls.Add(preview);owner.Show();
                            a.ConfigureSecurity(Path.Combine(folder,"a"),(name,code)=>true);b.ConfigureSecurity(Path.Combine(folder,"b"),(name,code)=>true);
                            a.Start();b.Start();a.Probe(new IPEndPoint(IPAddress.Loopback,b.Port));Pump(()=>a.Peers.Count==1&&b.Peers.Count==1,"图片同步节点未发现");
                            Peer peer=a.Peers.Single();a.VerifyPeer(peer);Peer reverse=b.Peers.Single();b.VerifyPeer(reverse);
                            b.Settings.ClipboardSyncPeers=new[]{reverse.DeviceId+"|"+reverse.Fingerprint};
                            int messages=0;b.MessageReceived+=message=>Interlocked.Increment(ref messages);
                            var received=new System.Collections.Concurrent.ConcurrentQueue<byte[]>();
                            Clipboard.Clear();
                            using(var sync=new ClipboardSync(a,store,message=>{})) {
                                b.ReceiveClipboardImage=(sender,png,authorized)=>{
                                    string result=ClipboardDelivery.ReceiveImage(owner,sender,png,authorized,message=>{},sync.ReceivedImage);
                                    if(result=="OK")received.Enqueue(png);return result;
                                };
                                sync.SetEnabled(peer,true);
                                using(var screenshot=new Bitmap(320,180)) {
                                    using(Graphics graphics=Graphics.FromImage(screenshot)){graphics.Clear(Color.Coral);graphics.FillRectangle(Brushes.RoyalBlue,20,20,140,80);}
                                    Clipboard.SetImage(screenshot);Pump(()=>received.Count==1,"复制截图未自动同步");
                                }
                                using(Image pasted=Clipboard.GetImage()){Check(pasted!=null&&pasted.Width==320&&pasted.Height==180,"系统剪贴板无法粘贴图片");preview.Image=new Bitmap(pasted);}
                                Render(owner,"clipboard-image-"+(dark?"dark":"light"));
                                byte[] first=received.Single();using(var encoded=new MemoryStream(first))using(Image image=Image.FromStream(encoded)){Check(((Bitmap)image).GetPixel(30,30).ToArgb()==Color.RoyalBlue.ToArgb(),"截图像素被改变");}
                                typeof(ClipboardSync).GetMethod("ReadCurrent",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(sync,null);
                                peer.Online=false;typeof(ClipboardSync).GetMethod("Poll",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(sync,null);
                                peer.Online=true;typeof(ClipboardSync).GetMethod("Poll",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(sync,null);
                                Stopwatch wait=Stopwatch.StartNew();while(wait.ElapsedMilliseconds<1400){Application.DoEvents();Thread.Sleep(10);}
                                Check(received.Count==1,"图片回传或重连重复覆盖剪贴板");
                                if(!dark) {
                                    using(var large=new Bitmap(2048,1024,System.Drawing.Imaging.PixelFormat.Format24bppRgb)) {
                                        var pixels=large.LockBits(new Rectangle(0,0,large.Width,large.Height),System.Drawing.Imaging.ImageLockMode.WriteOnly,large.PixelFormat);
                                        try {byte[] noise=new byte[pixels.Stride*large.Height];new Random(73).NextBytes(noise);Marshal.Copy(noise,0,pixels.Scan0,noise.Length);}
                                        finally {large.UnlockBits(pixels);}
                                        byte[] png=ClipboardDelivery.ImagePng(large);Check(png.Length>4*1024*1024&&png.Length<Protocol.MaxClipboardImageBytes,"大图片未覆盖 4–8 MiB 传输范围");
                                        bool bounded=false;try{using(var frame=new MemoryStream())SecureIdentity.WriteFrame(frame,png);}catch(IOException){bounded=true;}Check(bounded,"普通安全帧限额被图片功能放宽");
                                        var result=Task.Run(()=>a.PushClipboardImage(peer,png));Pump(()=>result.IsCompleted,"大图片推送未结束");Check(result.Result=="OK"&&received.Count==2,"4–8 MiB 图片未写入系统剪贴板");
                                        Check(SecureIdentity.Hash(received.Last())==SecureIdentity.Hash(png),"图片传输字节不一致");
                                    }
                                }
                                int delivered=received.Count;sync.SetEnabled(peer,false);
                                using(var image=new Bitmap(16,16)){Clipboard.SetImage(image);}
                                wait.Restart();while(wait.ElapsedMilliseconds<900){Application.DoEvents();Thread.Sleep(10);}
                                Check(received.Count==delivered,"关闭同步后仍发送图片");
                                b.Settings.ClipboardSyncPeers=new string[0];Check(a.PushClipboardImage(peer,first)=="DISABLED","关闭联系人同步仍接收图片");
                                bool rejected=false;try{a.PushClipboardImage(peer,new byte[Protocol.MaxClipboardImageBytes+1]);}catch(IOException){rejected=true;}Check(rejected,"超限图片未拒绝");
                                Check(messages==0&&store.History(peer.Id,20).Count==0,"图片剪贴板混入聊天记录");
                            }
                            if(preview.Image!=null)preview.Image.Dispose();
                        }
                    }
                } finally {if(original!=null)Clipboard.SetDataObject(original,true,10,100);else Clipboard.Clear();Theme.Configure(false,"blue");}
            });
            test("自动重试：附件身份拒绝不会再次入队",()=>{
                var store=new LocalStore(Path.Combine(directory,"receive-identity"));var settings=new AppSettings{AutoReceiveFiles=false,AutoRetryTransfers=true,Notifications=false,CloseToTray=false,ReceiveFolder=Path.Combine(store.Root,"received")};
                using(var receiver=new LanService(settings,Port(),true,"identity-receiver"))
                using(var sender=new LanService(new AppSettings(),Port(),true,"identity-sender"))
                using(var impostor=new LanService(new AppSettings(),Port(),true,"identity-other")) {
                    receiver.ConfigureSecurity(store.Root,(name,code)=>true);sender.ConfigureSecurity(Path.Combine(store.Root,"sender"),(name,code)=>true);impostor.ConfigureSecurity(Path.Combine(store.Root,"other"),(name,code)=>true);
                    receiver.Start();sender.Start();impostor.Start();receiver.Probe(new IPEndPoint(IPAddress.Loopback,sender.Port));Pump(()=>receiver.Peers.Count==1&&sender.Peers.Count==1,"身份拒绝节点未发现");
                    Peer peer=receiver.Peers.Single();receiver.VerifyPeer(peer);IncomingMessage invite=null;receiver.MessageReceived+=message=>invite=message;
                    string source=Path.Combine(store.Root,"original.bin");File.WriteAllBytes(source,new byte[]{1,3,5,7});sender.SendMessage(sender.Peers.Single(),"",new[]{source});Pump(()=>invite!=null,"身份拒绝邀请未到达");
                    ChatRecord record=invite.Record;Attachment file=invite.Files.Single();record.Transfers=new[]{new FileTransferState{Id=file.Id,Name=file.Name,Size=file.Size,Modified=file.Modified,Sha256=file.Sha256,Status="接收失败 · 点击续传"}};store.AppendIncoming(record);
                    sender.Dispose();peer.Endpoint=new IPEndPoint(IPAddress.Loopback,impostor.Port);peer.Online=true;
                    using(var main=new MainForm(receiver,store)) {
                        main.Show();main.NetworkStarted();Pump(()=>store.AttachmentHistory(peer.Id).Single(r=>r.Packet==record.Packet).Transfers[0].Status=="设备身份核对未通过","证书不符仍被记为可自动重试的接收失败");
                        Check(!AppSettings.AutoRetryReceiveState("设备身份核对未通过",true),"附件身份错误仍可自动重试");
                        main.TriggerAutoRetry();Application.DoEvents();Check(store.AttachmentHistory(peer.Id).Single(r=>r.Packet==record.Packet).Transfers[0].Status=="设备身份核对未通过","自动扫描重新拉起了身份拒绝项");main.ExitApplication();
                    }
                }
            });
            test("图片剪贴板：繁忙后重新复制同图可补发且不回传",()=>{
                IDataObject original=CaptureClipboard();string folder=Path.Combine(directory,"image-busy");var store=new LocalStore(folder);
                try {
                    using(var a=new LanService(new AppSettings(),Port(),true,"busy-a"))
                    using(var b=new LanService(new AppSettings{AllowLanClipboardPush=true},Port(),true,"busy-b"))
                    using(var owner=new Form()) {
                        owner.Show();a.ConfigureSecurity(Path.Combine(folder,"a"),(name,code)=>true);b.ConfigureSecurity(Path.Combine(folder,"b"),(name,code)=>true);a.Start();b.Start();a.Probe(new IPEndPoint(IPAddress.Loopback,b.Port));Pump(()=>a.Peers.Count==1&&b.Peers.Count==1,"繁忙图片节点未发现");Peer peer=a.Peers.Single();a.VerifyPeer(peer);
                        Clipboard.Clear();int attempts=0,delivered=0;
                        using(var sync=new ClipboardSync(a,store,message=>{})) {
                            b.ReceiveClipboardImage=(sender,png,authorized)=>{
                                if(Interlocked.Increment(ref attempts)==1)return "BUSY";
                                string result=ClipboardDelivery.ReceiveImage(owner,sender,png,authorized,message=>{},sync.ReceivedImage);if(result=="OK")Interlocked.Increment(ref delivered);return result;
                            };
                            sync.SetEnabled(peer,true);byte[] image;
                            using(var bitmap=new Bitmap(32,24)){using(Graphics graphics=Graphics.FromImage(bitmap))graphics.Clear(Color.Coral);image=ClipboardDelivery.ImagePng(bitmap);}
                            Action copy=()=>{using(var encoded=new MemoryStream(image)){var data=new DataObject();data.SetData("PNG",false,encoded);Clipboard.SetDataObject(data,true,10,100);}};
                            copy();Pump(()=>attempts==1,"首张图片未产生繁忙反馈");Stopwatch wait=Stopwatch.StartNew();while(wait.ElapsedMilliseconds<200){Application.DoEvents();Thread.Sleep(10);}
                            Check(delivered==0,"繁忙请求被记为已写入");copy();Pump(()=>delivered==1,"再次复制同图没有补发未确认内容");
                            copy();wait.Restart();while(wait.ElapsedMilliseconds<1400){Application.DoEvents();Thread.Sleep(10);}
                            Check(attempts==2&&delivered==1,"收到图片后又回传或重复投递");
                        }
                    }
                } finally {if(original!=null)Clipboard.SetDataObject(original,true,10,100);else Clipboard.Clear();}
            });
            test("剪贴板同步：开关持久化、去重回传、关闭与后台推送",()=>{
                IDataObject original=CaptureClipboard();
                string folder=Path.Combine(directory,"clipboard-sync");var store=new LocalStore(folder);
                try {
                    using(var a=new LanService(new AppSettings{Notifications=false,CloseToTray=false},Port(),true,"sync-a"))
                    using(var b=new LanService(new AppSettings{Notifications=false},Port(),true,"sync-b"))
                    using(var owner=new Form()) {
                        owner.Show();a.ConfigureSecurity(Path.Combine(folder,"a"),(name,code)=>true);b.ConfigureSecurity(Path.Combine(folder,"b"),(name,code)=>true);
                        a.Start();b.Start();a.Probe(new IPEndPoint(IPAddress.Loopback,b.Port));Pump(()=>a.Peers.Count==1&&b.Peers.Count==1,"同步测试发现失败");
                        Peer peer=a.Peers[0];a.VerifyPeer(peer);Peer reverse=b.Peers[0];b.VerifyPeer(reverse);
                        b.Settings.ClipboardSyncPeers=new[]{reverse.DeviceId+"|"+reverse.Fingerprint};
                        var received=new System.Collections.Concurrent.ConcurrentQueue<string>();
                        b.ReceiveClipboard=(sender,text,authorized)=>{if(!authorized())return "REJECTED";received.Enqueue(text);return "OK";};
                        using(var sync=new ClipboardSync(a,store,message=>{})) {
                            Clipboard.SetText("启用同步 中文😀");sync.SetEnabled(peer,true);
                            Check(new LocalStore(folder).LoadSettings().ClipboardSyncPeers.SequenceEqual(a.Settings.ClipboardSyncPeers),"同步开关未持久化");
                            Pump(()=>received.Count==1,"开启后未发送当前文本");
                            Stopwatch confirmed=Stopwatch.StartNew();while(confirmed.ElapsedMilliseconds<200){Application.DoEvents();Thread.Sleep(10);}
                            peer.Online=false;typeof(ClipboardSync).GetMethod("Poll",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(sync,null);
                            peer.Online=true;typeof(ClipboardSync).GetMethod("Poll",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(sync,null);
                            confirmed.Restart();while(confirmed.ElapsedMilliseconds<900){Application.DoEvents();Thread.Sleep(10);}
                            Check(received.Count==1,"重连重发已确认内容，会覆盖对端新复制的文本");
                            Clipboard.SetText("后台更新 English\n第二行");owner.Hide();Pump(()=>received.Count==2,"窗口隐藏后没有同步");
                            Clipboard.SetText("来自对端");sync.Received("来自对端");
                            Action wait=()=>{Stopwatch watch=Stopwatch.StartNew();while(watch.ElapsedMilliseconds<1500){Application.DoEvents();Thread.Sleep(10);}};
                            wait();Check(received.Count==2,"远端剪贴板被回传");
                            Clipboard.SetText("再次复制");Pump(()=>received.Count==3,"新复制文本没有同步");
                            Clipboard.SetText("再次复制");wait();Check(received.Count==3,"相同文本重复推送");
                            sync.SetEnabled(peer,false);Clipboard.SetText("关闭后不发");wait();Check(received.Count==3&&store.LoadSettings().ClipboardSyncPeers.Length==0,"关闭后仍发送或未保存");
                            Check(a.PushClipboard(peer,"单独接收授权")=="OK","按联系人接收授权未生效");
                            b.Settings.ClipboardSyncPeers=new string[0];Check(a.PushClipboard(peer,"接收已关闭")=="DISABLED","关闭联系人同步仍接收");
                            a.Security.Forget(peer.DeviceId);bool refused=false;try{sync.SetEnabled(peer,true);}catch(IOException){refused=true;}Check(refused,"撤信设备仍可开启同步");
                        }
                    }
                }finally{if(original!=null)Clipboard.SetDataObject(original,true,10,100);else Clipboard.Clear();}
            });
            test("剪贴板文本同步：繁忙与超时未确认时再次复制可补发，已确认与远端写入不回传",
                () => CheckClipboardRetry(directory));
            test("历史分类：统一入口、空态、搜索与窗口尺寸记忆",()=>{
                foreach(bool dark in new[]{false,true}){
                    Theme.Configure(dark,"blue");string folder=Path.Combine(directory,"history-tabs-"+dark);var store=new LocalStore(folder);
                    using(var node=new LanService(new AppSettings{Notifications=false,CloseToTray=false},Port(),true,"history"))
                    using(var main=new MainForm(node,store)){
                        node.ConfigureSecurity(folder,(name,code)=>true);main.Show();
                        Peer peer=new Peer{Nickname="中文 English 很长的联系人名称",Login="peer",Endpoint=new IPEndPoint(IPAddress.Loopback,Port())};
                        store.Append(new ChatRecord{PeerId=peer.Id,Packet=1,Text="中文 https://example.com",Sender="对端",Time=DateTime.Now,Transfers=new[]{new FileTransferState{Id=0,Name="中文-photo.png",Status="待接收"}}});
                        using(var dialog=new HistoryDialog(store,peer,main)){
                            dialog.Show(main);Application.DoEvents();Check(dialog.Width>760,"聊天记录默认宽度没有增加");
                            Find<Button>(dialog,"图片 / 视频").PerformClick();Application.DoEvents();
                            MediaBrowserGrid grid = All(dialog).OfType<MediaBrowserGrid>().Single();
                            Pump(() => grid.Visible && grid.AccessibilityObject.GetChildCount() == 1, "媒体分类没有在聊天记录内显示");
                            Button filter=Find<Button>(dialog,"图片 / 视频");SearchBox searchRow=All(dialog).OfType<SearchBox>().Single();
                            Check(filter.RectangleToScreen(filter.ClientRectangle).Bottom<=grid.RectangleToScreen(grid.ClientRectangle).Top,"筛选图标被媒体内容覆盖");
                            Check(Math.Abs(searchRow.PointToScreen(Point.Empty).Y-filter.PointToScreen(Point.Empty).Y)<10,"分类图标没有与搜索框同行");
                            Check(grid.TileBounds(0).Bottom - grid.PreviewBounds(0).Bottom >= Theme.Small.Height,
                                "缩略图遮住文件名");
                            Render(dialog,"preview-history-media-"+(dark?"dark":"light"));
                            Find<TextBox>(dialog,"搜索聊天记录").Text="不存在 empty";
                            Pump(() => grid.AccessibilityObject.GetChildCount() == 0, "媒体搜索仍显示旧结果");
                            Find<Button>(dialog,"全部记录").PerformClick();Find<TextBox>(dialog,"搜索聊天记录").Clear();
                            Pump(() => !grid.Visible && Find<BubbleHistory>(dialog, "聊天记录").Records.Length == 1,
                                "返回全部丢失消息");
                            dialog.Size=dialog.MinimumSize;Application.DoEvents();Button link=Find<Button>(dialog,"链接");Check(link.Right<=link.Parent.ClientSize.Width,"窄窗分类图标被裁掉");
                            dialog.Size=new Size(880,690);dialog.Close();
                        }
                        using(var reopened=new HistoryDialog(store,peer,main)){reopened.Show(main);Application.DoEvents();Check(reopened.Size==new Size(880,690),"窗口重开丢失宽高");reopened.Close();}
                        Check(store.LoadSettings().HistoryWindow.Width==880&&store.LoadSettings().HistoryWindow.Height==690,"窗口尺寸未落盘");
                    }
                }
            });
            test("接收排队：取消终态、自动开关、手动接管与恢复",()=>QueuedReceiveRegression(directory));
            test("接收恢复：早期邀请动态恢复、切网保留七项断点且静默续传",()=>{
                var store=new LocalStore(Path.Combine(directory,"network-receive"));var settings=new AppSettings{AutoReceiveFiles=false,AutoRetryTransfers=false,ConcurrentReceiveLimit=2,CloseToTray=false,Notifications=false,ReceiveFolder=Path.Combine(store.Root,"received")};
                using(var a=new LanService(settings,Port(),true,"recovery-a"))using(var b=new LanService(new AppSettings{AutoReceiveFiles=false},Port(),true,"recovery-b")) {
                    a.ConfigureSecurity(store.Root,(name,code)=>true);b.ConfigureSecurity(Path.Combine(store.Root,"b"),(name,code)=>true);a.Start();b.Start();a.Probe(new IPEndPoint(IPAddress.Loopback,b.Port));Pump(()=>a.Peers.Count==1&&b.Peers.Count==1,"恢复节点未发现");Peer peer=a.Peers.Single();a.VerifyPeer(peer);
                    var incoming=new ConcurrentQueue<IncomingMessage>();a.MessageReceived+=incoming.Enqueue;
                    string source=Path.Combine(store.Root,"source.bin");File.WriteAllBytes(source,Enumerable.Range(0,131072).Select(i=>(byte)i).ToArray());b.SendMessage(b.Peers.Single(),"",new[]{source});Pump(()=>incoming.Count==1,"早期邀请未收到");IncomingMessage old;incoming.TryDequeue(out old);
                    old.Record.Transfers=old.Files.Select(file=>new FileTransferState{Id=file.Id,Name=file.Name,Size=file.Size,Modified=file.Modified,Sha256=file.Sha256,Status="待接收 · 点击接收"}).ToArray();store.AppendIncoming(old.Record);
                    for(int i=0;i<160;i++)store.Append(new ChatRecord{PeerId=peer.Id,Packet=old.Record.Packet+1000+i,Text="后续消息",Time=DateTime.Now});
                    using(var main=new MainForm(a,store)) {
                        main.Show();main.PrepareNetworkCallbacks();main.NetworkStarted();main.OpenChat(peer);ChatForm chat=main.ActiveChat;Check(chat.PendingFileCount==0,"早期邀请不应依赖150条预加载");
                        BubbleHistory history=Find<BubbleHistory>(chat,"聊天记录");var request=(Action<ChatRecord,int>)typeof(BubbleHistory).GetField("FileRequested",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);request(old.Record,0);
                        Pump(()=>store.History(peer.Id,1000).Any(row=>row.Packet==old.Record.Packet&&row.Transfers!=null&&row.Transfers[0].Status=="已保存"),"早期附件点击未动态恢复");
                        var paths = Enumerable.Range(0, 7).Select(i => Path.Combine(store.Root, "incoming-" + i + ".bin")).ToArray();
                        foreach (string path in paths) File.Copy(source, path);
                        b.SendMessage(b.Peers.Single(), "", paths);
                        Pump(() => incoming.Count == 1 && chat.PendingFileCount == 7, "七项邀请未提交到接收列表");
                        IncomingMessage batch;
                        incoming.TryDequeue(out batch);
                        var partials = new List<string>();
                        foreach (Attachment file in batch.Files)
                        {
                            string destination = SendBatch.Destination(settings.ReceiveFolder, file);
                            string part = LanService.PartialPath(peer, batch.Record.Packet, file, destination);
                            File.WriteAllBytes(part, File.ReadAllBytes(source).Take(32).ToArray());
                            partials.Add(part);
                        }
                        int entered=0;using(var release=new ManualResetEventSlim()) {
                            a.VerificationRead=count=>{Interlocked.Increment(ref entered);Check(release.Wait(10000),"未释放接收测试门闩");};
                            try {
                                foreach(Attachment file in batch.Files)chat.QueueTask(batch.Record,file.Id);Pump(()=>Volatile.Read(ref entered)==2,"没有两路实际接收占位");
                                Stopwatch elapsed=Stopwatch.StartNew();typeof(LanService).GetMethod("ResetNetwork",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(a,null);
                                Pump(()=>batch.Record.Transfers.All(file=>file.Status=="连接已断开"),"切网未收敛全部七项");Check(elapsed.ElapsedMilliseconds<1000&&partials.All(path=>new FileInfo(path).Length>0),"切网收敛过慢或删除断点");
                                Check(!Application.OpenForms.OfType<NoticeDialog>().Any(),"切网弹出模态错误窗");
                            }finally{release.Set();}
                            Pump(()=>main.Receives.ActiveCount==0,"旧接收任务没有结束");
                        }
                        a.VerificationRead=null;a.VerifyPeer(peer);settings.AutoRetryTransfers=true;main.TriggerAutoRetry();
                        Pump(()=>batch.Record.Transfers.All(file=>file.Status=="已保存"),"七项断点未自动恢复");Check(partials.All(path=>!File.Exists(path)),"恢复后仍留下断点");main.ExitApplication();
                    }
                }
            });
            test("引用快查：5万行冷读、跨块UTF8与删除失效",()=>{
                var store=new LocalStore(Path.Combine(directory,"reply-fast"));store.AutomaticHistoryCompaction=false;
                string path=(string)typeof(LocalStore).GetMethod("HistoryPath",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(store,new object[]{"peer"});
                var serializer=new System.Web.Script.Serialization.JavaScriptSerializer{MaxJsonLength=8*1024*1024};
                using(var writer=new StreamWriter(path,false,new System.Text.UTF8Encoding(false)))for(int i=1;i<=50000;i++)writer.WriteLine(serializer.Serialize(new ChatRecord{PeerId="peer",Packet=i,Sender="发送者",Text=i==25000?String.Concat(Enumerable.Repeat("中文😀",20000)):"消息 "+i+new string('x',480),Time=DateTime.Now}));
                Stopwatch elapsed=Stopwatch.StartNew();ChatRecord first=store.FindReplyTarget("peer",1,false);elapsed.Stop();
                Check(first!=null&&first.Text.StartsWith("消息 1"),"冷读未找到最早消息");Console.WriteLine("METRIC reply_50000_cold_ms="+elapsed.ElapsedMilliseconds);Check(elapsed.ElapsedMilliseconds<100,"引用冷读超过100ms");
                Check(store.FindReplyTarget("peer",25000,false).Text.StartsWith("中文😀"),"跨块UTF8内容损坏");Check(store.FindReplyTarget("peer",50000,false).Text.StartsWith("消息 50000"),"最新消息查找失败");
                var incomingStore=new LocalStore(store.Root);var latencies=new ConcurrentQueue<long>();var queries=new ConcurrentQueue<long>();var submits=new List<long>();var started=new ConcurrentDictionary<string,Stopwatch>();
                using(var sender=new LanService(new AppSettings{Notifications=false},Port(),true,"reply-sender"))using(var receiver=new LanService(new AppSettings{Notifications=false},Port(),true,"reply-receiver")) {
                    sender.ConfigureSecurity(Path.Combine(store.Root,"a"),(name,code)=>true);receiver.ConfigureSecurity(Path.Combine(store.Root,"b"),(name,code)=>true);sender.Start();receiver.Start();sender.Probe(new IPEndPoint(IPAddress.Loopback,receiver.Port));Pump(()=>sender.Peers.Count==1,"引用延迟节点未发现");Peer target=sender.Peers.Single();sender.VerifyPeer(target);
                    // 先完成发送路径首次JIT；引用缓存仍为空，计时包含真实TLS与第一次全文件查询。
                    int warmCount = 0;
                    receiver.MessageReceived += message => {
                        if (message.Record.ReplyPacket == 0) { Interlocked.Increment(ref warmCount); return; }
                        var query = Stopwatch.StartNew();
                        ChatRecord reference = incomingStore.FindReplyTarget("peer", message.Record.ReplyPacket, false);
                        queries.Enqueue(query.ElapsedMilliseconds);
                        Check(reference != null && reference.Sender == "发送者" &&
                            reference.Text.StartsWith("消息 " + message.Record.ReplyPacket), "引用正文或发送者错误");
                    };
                    ChatRecord warm = sender.SendMessage(target, "预热发送路径", null);
                    Pump(() => warm.State == "已送达" && Volatile.Read(ref warmCount) == 1, "发送路径预热未确认");
                    sender.DeliveryChanged+=record=>{Stopwatch timer;if(record.State=="已送达"&&started.TryRemove(record.Text,out timer))latencies.Enqueue(timer.ElapsedMilliseconds);};
                    for(int i=0;i<20;i++){long number=i%2==0?1:50000;string text="引用检查 "+i;var submit=Stopwatch.StartNew();started[text]=submit;sender.SendReply(target,text,null,new ChatRecord{Packet=number,Outgoing=true,Text="引用目标"});submits.Add(submit.ElapsedMilliseconds);int expected=i+1;Pump(()=>latencies.Count==expected,"引用消息ACK超时");}
                }
                Console.WriteLine("METRIC reply_20_tls_ack_ms="+String.Join(",",latencies)+" query_ms="+String.Join(",",queries)+" submit_ms="+String.Join(",",submits));Check(latencies.Max()<100,"引用消息P99 ACK超过100ms");
                store.DeleteRecords("peer",new[]{new ChatRecord{PeerId="peer",Packet=1}});Check(store.FindReplyTarget("peer",1,false)==null,"删除后引用缓存没有失效");
                // 旧历史可能含重复快照和删除后的迟到行。倒序读块时仍要保留最新同方向快照，并尊重较早的删除记录。
                using (var writer = new StreamWriter(path, true, new System.Text.UTF8Encoding(false)))
                {
                    foreach (var row in new[] {
                        new ChatRecord { PeerId="peer", Packet=91, Text="较早快照" },
                        new ChatRecord { PeerId="peer", Packet=910, Text="编号前缀相同" },
                        new ChatRecord { PeerId="peer", Packet=91, Text="最新快照" },
                        new ChatRecord { PeerId="peer", Packet=91, Outgoing=true, Text="同号出站" },
                        new ChatRecord { PeerId="peer", Packet=92, Deleted=true, Text="已删除" },
                        new ChatRecord { PeerId="peer", Packet=93, Text=new string('x', 70000) },
                        new ChatRecord { PeerId="peer", Packet=92, Text="迟到快照" } }) writer.WriteLine(serializer.Serialize(row));
                }
                var reopened = new LocalStore(store.Root);
                Check(reopened.FindReplyTarget("peer", 91, false).Text == "最新快照" &&
                    reopened.FindReplyTarget("peer", 91, true).Text == "同号出站", "引用混淆方向、前缀或快照顺序");
                Check(reopened.FindReplyTarget("peer", 92, false) == null, "较早块中的删除记录被迟到快照覆盖");
            });
            test("消息回调异常回滚去重键与引用查询IOException降级不丢消息",()=>{
                string folder=Path.Combine(directory,"seen-rollback-reply-io");
                using(var sender=new LanService(new AppSettings{Notifications=false,CloseToTray=false},Port(),true,"seen-a"))
                using(var receiver=new LanService(new AppSettings{Notifications=false,CloseToTray=false},Port(),true,"seen-b")) {
                    sender.ConfigureSecurity(Path.Combine(folder,"a"),(name,code)=>true);receiver.ConfigureSecurity(Path.Combine(folder,"b"),(name,code)=>true);
                    sender.Start();receiver.Start();sender.Probe(new IPEndPoint(IPAddress.Loopback,receiver.Port));Pump(()=>sender.Peers.Count==1&&receiver.Peers.Count==1,"回滚去重测试节点未发现");
                    Peer target=sender.Peers.Single();sender.VerifyPeer(target);
                    int calls=0;var delivered=new ConcurrentQueue<string>();
                    receiver.MessageReceived+=msg=>{if(Interlocked.Increment(ref calls)==1)throw new IOException("模拟首轮回调异常");delivered.Enqueue(msg.Record.Text);};
                    ChatRecord sent=sender.SendMessage(target,"回滚去重重试必达",null);
                    Pump(()=>sent.State=="已送达"&&delivered.Count==1,"回调异常后重试未真正送达或误判送达");
                    Check(calls>=2&&delivered.ToArray().Single()=="回滚去重重试必达","首轮失败后未触发重试或内容不符");
                }
                var mainStore=new LocalStore(Path.Combine(folder,"main-store"));
                using(var sender=new LanService(new AppSettings{Notifications=false,CloseToTray=false},Port(),true,"reply-io-a"))
                using(var receiver=new LanService(new AppSettings{Notifications=false,CloseToTray=false},Port(),true,"reply-io-b"))
                using(var main=new MainForm(receiver,mainStore)) {
                    sender.ConfigureSecurity(Path.Combine(folder,"ma"),(name,code)=>true);receiver.ConfigureSecurity(Path.Combine(folder,"mb"),(name,code)=>true);
                    main.Show();sender.Start();receiver.Start();sender.Probe(new IPEndPoint(IPAddress.Loopback,receiver.Port));Pump(()=>sender.Peers.Count==1&&receiver.Peers.Count==1,"引用降级节点未发现");
                    Peer target=sender.Peers.Single();sender.VerifyPeer(target);Peer senderOnReceiver=receiver.Peers.Single();
                    string historyPath=(string)typeof(LocalStore).GetMethod("HistoryPath",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(mainStore,new object[]{senderOnReceiver.Id});
                    mainStore.AppendIncoming(new ChatRecord { PeerId = senderOnReceiver.Id, Packet = 17,
                        Time = DateTime.Now, Sender = "测试", Text = "已有历史", State = "已收到" });
                    ChatRecord replySent;
                    // 仅锁住历史首字节。引用查询无法读取旧行，新记录仍能读取末尾换行并追加。
                    using(var held = new FileStream(historyPath, FileMode.Open, FileAccess.Read, FileShare.ReadWrite)) {
                        held.Lock(0, 1);
                        bool readFailed = false;
                        try { mainStore.FindReplyTarget(senderOnReceiver.Id, 999, false); }
                        catch (IOException) { readFailed = true; }
                        Check(readFailed, "夹具未触发独立的引用读取故障");
                        replySent=sender.SendReply(target,"引用读取失败仍应送达",null,new ChatRecord{Packet=999,Outgoing=true,Text="原消息"});
                        Stopwatch ackWait=Stopwatch.StartNew();
                        while(replySent.State!="已送达"&&ackWait.ElapsedMilliseconds<5000)Thread.Sleep(10);
                        Check(replySent.State=="已送达","FindReplyTarget 抛出 IOException 导致回复消息未送达");
                    }
                    Pump(()=>mainStore.History(senderOnReceiver.Id,10).Any(r=>r.Text=="引用读取失败仍应送达"),"回复消息确认后未落盘");
                    var saved=mainStore.History(senderOnReceiver.Id,10);
                    ChatRecord received=saved.SingleOrDefault(r=>r.Text=="引用读取失败仍应送达");
                    Check(received!=null&&received.ReplyPacket==999&&received.ReplyPreview=="原消息未在本机历史中","回复消息丢失或未降级预览");
                    main.ExitApplication();
                }
            });
            test("重试合并：早ACK、实时进度与取消终态不倒退",()=>{
                var store=new LocalStore(Path.Combine(directory,"retry-merge"));
                using(var node=new LanService(new AppSettings{CloseToTray=false,Notifications=false},Port(),true,"retry-merge"))using(var main=new MainForm(node,store)) {
                    main.Show();var source=new ChatRecord{PeerId="merge",Packet=1,Outgoing=true,State="发送失败",Text="附件",Time=DateTime.Now,HasAttachments=true,Transfers=new[]{new FileTransferState{Id=8,Name="waiting",Session="old",Status="等待对方接收"},new FileTransferState{Id=3,Name="sending",Session="old",Status="发送中"},new FileTransferState{Id=4,Name="canceled",Status="已取消发送"}}};main.TrackTransfer(source);
                    ChatRecord snapshot=main.BeginRetry(source);snapshot.RetrySubmitted=true;snapshot.State="已送达";foreach(var file in snapshot.Transfers){file.MarkCurrent();if(file.Id!=4)file.Status="等待对方接收";}
                    source.Transfers[1].MarkCurrent();source.Transfers[1].Percent=63;source.Transfers[1].Status="发送中";source.State="已送达";main.TrySave(source);
                    main.MergeRetry(source,snapshot);Check(source.State=="已送达"&&source.Transfers[0].DisplayStatus()=="等待对方接收","早ACK导致跳过附件合并");
                    Check(source.Transfers[1].Status=="发送中"&&source.Transfers[1].Percent==63&&source.Transfers[2].Status=="已取消发送","重试合并倒退实时进度或取消终态");
                    Check(source.Transfers.Select(file=>file.Id).SequenceEqual(new[]{8,3,4}),"合并改变原附件顺序");main.ExitApplication();
                }
            });
            test("批量接收调度：2000项合批入队、三态开关与手动FIFO",()=>{
                bool retry=true,automatic=false,online=false;var order=new List<string>();var held=new TaskCompletionSource<bool>();
                var scheduler=new ReceiveCoordinator(()=>1,()=>automatic,()=>retry);
                Task holder=scheduler.Enqueue("hold",()=>held.Task,true);
                Task deferred=scheduler.Enqueue("offline",()=>{order.Add("offline");return Task.FromResult(true);},ReceiveCoordinator.Source.AutoRetry,()=>online);
                Task first=scheduler.Enqueue("first",()=>{order.Add("first");return Task.FromResult(true);},true);
                Task second=scheduler.Enqueue("second",()=>{order.Add("second");return Task.FromResult(true);},true);
                held.SetResult(true);Pump(()=>first.IsCompleted&&second.IsCompleted,"离线自动项阻塞手动接收");Check(order.SequenceEqual(new[]{"first","second"}),"手动任务顺序不是FIFO");
                online=true;scheduler.Drain();Pump(()=>deferred.IsCompleted,"关闭自动接收阻止了独立自动重试");
                Check(holder.IsCompleted&&order.Last()=="offline","自动重试没有恢复");
                var blocker=new TaskCompletionSource<bool>();scheduler.Enqueue("hold-again",()=>blocker.Task,true);bool dropped=false;
                Task dropping=scheduler.Enqueue("drop",()=>Task.FromResult(true),ReceiveCoordinator.Source.AutoRetry,()=>true,()=>dropped=true);
                retry=false;scheduler.Drain();Check(dropped&&dropping.IsCompleted&&!blocker.Task.IsCompleted,"关闭重试未立即收敛等待项");blocker.SetResult(true);
                var store=new LocalStore(Path.Combine(directory,"queue-performance"));var settings=new AppSettings{AutoReceiveFiles=false,AutoRetryTransfers=true,Notifications=false,CloseToTray=false};
                using(var node=new LanService(settings,Port(),true,"queue-performance"))using(var main=new MainForm(node,store)) {
                    main.ShowInTaskbar=false;main.Opacity=0;main.Show();var peer=new Peer{Endpoint=new IPEndPoint(IPAddress.Loopback,Port()),Login="offline",Nickname="离线设备",DeviceId=new string('a',32),Fingerprint=new string('b',64)};main.OpenChat(peer);ChatForm chat=main.ActiveChat;
                    var records=Enumerable.Range(0,100).Select(packet=>new ChatRecord{PeerId=peer.Id,Packet=packet+1,Time=DateTime.Now,Text="恢复文件",Transfers=Enumerable.Range(0,20).Select(id=>new FileTransferState{Id=id,Name="file-"+id,Size=1,Sha256=new string('c',64),Status="连接已断开"}).ToArray()}).ToArray();
                    Stopwatch elapsed=Stopwatch.StartNew();foreach(ChatRecord record in records)foreach(FileTransferState file in record.Transfers)Check(chat.QueueAutoRetryTask(record,file.Id),"待恢复附件没有入队");elapsed.Stop();
                    Console.WriteLine("METRIC Windows queue_2000_ms="+elapsed.ElapsedMilliseconds);Check(elapsed.ElapsedMilliseconds<200,"2000项入队阻塞超过200ms");Check(chat.PendingFileCount==2000&&main.Receives.ActiveCount==0,"离线自动项启动了网络请求");
                    settings.AutoRetryTransfers=false;main.ReceiveAutomatically();Check(records.All(record=>record.Transfers.All(file=>file.Status=="连接已断开")),"关闭开关未立即还原轻量等待项");main.ExitApplication();
                }
            });
            test("协作界面：引用草稿、分类二维码及手动并发补位",()=>{
                foreach(bool dark in new[]{false,true}) {
                    Theme.Configure(dark,"blue");string folder=Path.Combine(directory,"collaboration-"+dark);var store=new LocalStore(folder);
                    using(var node=new LanService(new AppSettings{Notifications=false,CloseToTray=false,AutoReceiveFiles=false},Port(),true,"collaboration"))
                    using(var main=new MainForm(node,store)) {
                        node.ConfigureSecurity(folder,(name,code)=>true);node.Start();main.Show();main.NetworkStarted();
                        Peer peer=new Peer{DeviceId=new string('a',32),Nickname="长联系人 中文 English",Endpoint=new IPEndPoint(IPAddress.Loopback,Port()),Fingerprint=new string('b',64)};
                        var record=new ChatRecord{PeerId=peer.Id,Packet=19,Text="原消息 中文 English https://example.com/a(b)",Sender="联系人",Time=DateTime.Now,State="已收到"};store.Append(record);
                        main.OpenChat(peer);ChatForm chat=main.ActiveChat;RichTextBox editor=Find<RichTextBox>(chat,"消息输入框");editor.Text="未发草稿\n第二行\n第三行\n第四行\n第五行\n第六行\n第七行\n第八行";
                        typeof(ChatForm).GetMethod("SetReply",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(chat,new object[]{record});Application.DoEvents();
                        Control shell=editor.Parent;Control compose=(Control)typeof(ChatForm).GetField("compose",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(chat);
                        Check(compose.Bottom==shell.ClientSize.Height-shell.Padding.Bottom,"引用条切换后输入卡片没有重新布局");
                        int sevenLines=editor.GetPositionFromCharIndex(editor.GetFirstCharIndexFromLine(7)).Y-editor.GetPositionFromCharIndex(0).Y;
                        Check(editor.Height<=sevenLines+2&&editor.Text.EndsWith("第八行"),"输入区未限制七行或截断草稿");
                        Check(editor.Text.StartsWith("未发草稿")&&All(chat).Any(c=>c.Visible&&c.AccessibleName=="引用回复预览"),"引用条未显示或清空草稿");Render(main,"preview-collaboration-"+(dark?"dark":"light"));
                        Find<Button>(chat,"取消引用回复").PerformClick();Check(editor.Text.StartsWith("未发草稿"),"取消引用清空了草稿");
                        using(var qr=new ConnectionCodeDialog("feiq://pair/v1?id="+new string('a',32)+"&fp="+new string('b',64)+"&ep=192.168.1.8:2425")){qr.Show(main);Application.DoEvents();Render(qr,"preview-connection-code-"+(dark?"dark":"light"));qr.Close();}
                        using(var browser=new HistoryDialog(store,peer,main,"",true)){browser.Show(main);Application.DoEvents();Render(browser,"preview-categories-empty-"+(dark?"dark":"light"));browser.Close();}
                        node.Settings.ConcurrentReceiveLimit=1;var first=new TaskCompletionSource<bool>();bool second=false;var coordinator=main.Receives;
                        Task a=coordinator.Enqueue("a",()=>first.Task,true),b=coordinator.Enqueue("b",()=>{second=true;return Task.FromResult(true);},true);
                        Check(!second,"测试队列未等待");node.Settings.ConcurrentReceiveLimit=6;main.ReceiveAutomatically();Pump(()=>second,"关闭自动接收时调大并发没有补位");first.SetResult(true);Pump(()=>a.IsCompleted&&b.IsCompleted,"协调器未收尾");
                        main.ExitApplication();
                    }
                }
            });
            test("自动重试：默认值、设置回显、未打开会话断点恢复及原号幂等重发",()=>AutoRetryRegression(directory));
            test("聊天文件徽章：六类格式浅深配色及各传输状态渲染",()=>BadgeRegression(directory));
            test("文件夹准备：连接等待可取消、原文件草稿保留及按钮恢复",()=>CancelFolderPreparation(directory));
            test("发送解耦：附件哈希期间文字送达、取消恢复附件且保留新草稿",()=>{
                var store=new LocalStore(Path.Combine(directory,"send-independent"));string source=Path.Combine(store.Root,"large.bin");File.WriteAllBytes(source,new byte[1024]);
                using(var a=new LanService(new AppSettings{CloseToTray=false,Notifications=false,AutoReceiveFiles=false},Port(),true,"send-independent-a"))using(var b=new LanService(new AppSettings{AutoReceiveFiles=false},Port(),true,"send-independent-b"))using(var main=new MainForm(a,store))using(var hashing=new ManualResetEventSlim())using(var release=new ManualResetEventSlim()) {
                    a.ConfigureSecurity(store.Root,(name,code)=>true);b.ConfigureSecurity(Path.Combine(store.Root,"b"),(name,code)=>true);a.Start();b.Start();a.Probe(new IPEndPoint(IPAddress.Loopback,b.Port));Pump(()=>a.Peers.Count==1&&b.Peers.Count==1,"发送测试节点未发现");Peer peer=a.Peers.Single();a.VerifyPeer(peer);main.Show();main.NetworkStarted();main.OpenChat(peer);
                    var received=new ConcurrentQueue<IncomingMessage>();b.MessageReceived+=received.Enqueue;ChatForm chat=main.ActiveChat;RichTextBox editor=Find<RichTextBox>(chat,"消息输入框");Button send=Find<Button>(chat,"发送消息");
                    a.HashOutgoingFile=path=>{hashing.Set();Check(release.Wait(10000),"准备测试未释放");return SecureIdentity.HashFile(path);};
                    editor.Text="附件的配文";chat.QueueSharedFiles(new[]{source});send.PerformClick();Pump(()=>hashing.IsSet,"附件未进入哈希");Check(editor.TextLength==0&&send.Enabled,"附件准备未腾出编辑器");
                    editor.Text="先发一句文字";send.PerformClick();Pump(()=>received.Any(message=>message.Record.Text=="先发一句文字"),"哈希期间纯文本未送达");Pump(()=>send.Enabled,"文字发送未恢复按钮");
                    editor.Text="后输入的新草稿";var history=Find<BubbleHistory>(chat,"聊天记录");var preparations=(BubbleHistory.Preparation[])typeof(BubbleHistory).GetField("preparations",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);preparations.Single().Cancel();release.Set();Pump(()=>!chat.HasPreparingSends,"取消后准备任务未结束");
                    Check(editor.Text=="后输入的新草稿"&&File.Exists(source),"取消附件覆盖新草稿或删除原文件");preparations=(BubbleHistory.Preparation[])typeof(BubbleHistory).GetField("preparations",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);Check(preparations.Single().ActionText=="重发此批","取消的附件与配文未保留重发入口");
                    Check(received.Count==1,"取消附件仍提交了邀请");main.ExitApplication();
                    Check(store.LoadDraft(peer.Id)=="后输入的新草稿","退出丢失新草稿");var preserved=store.LoadPreparationDrafts(peer.Id).Values.Single();Check(preserved.Text=="附件的配文"&&preserved.GetLocalFiles().SequenceEqual(new[]{source}),"退出丢失准备卡片的配文或附件");
                }
            });
            test("取消准备：编辑器附件与配文跨退出恢复",()=>{
                var store=new LocalStore(Path.Combine(directory,"cancel-editor-draft"));string source=Path.Combine(store.Root,"source.bin");File.WriteAllBytes(source,new byte[1024]);Peer peer;
                using(var a=new LanService(new AppSettings{CloseToTray=false,Notifications=false,AutoReceiveFiles=false},Port(),true,"cancel-editor-a"))using(var b=new LanService(new AppSettings{AutoReceiveFiles=false},Port(),true,"cancel-editor-b"))using(var main=new MainForm(a,store))using(var hashing=new ManualResetEventSlim())using(var release=new ManualResetEventSlim()) {
                    a.ConfigureSecurity(store.Root,(name,code)=>true);b.ConfigureSecurity(Path.Combine(store.Root,"b"),(name,code)=>true);a.Start();b.Start();a.Probe(new IPEndPoint(IPAddress.Loopback,b.Port));Pump(()=>a.Peers.Count==1&&b.Peers.Count==1,"草稿节点未发现");peer=a.Peers.Single();a.VerifyPeer(peer);main.Show();main.NetworkStarted();main.OpenChat(peer);
                    ChatForm chat=main.ActiveChat;RichTextBox editor=Find<RichTextBox>(chat,"消息输入框");a.HashOutgoingFile=path=>{hashing.Set();Check(release.Wait(10000),"草稿准备测试未释放");return SecureIdentity.HashFile(path);};
                    editor.Text="取消前的配文";chat.QueueSharedFiles(new[]{source});Find<Button>(chat,"发送消息").PerformClick();Pump(()=>hashing.IsSet,"草稿未进入准备");
                    var history=Find<BubbleHistory>(chat,"聊天记录");var preparations=(BubbleHistory.Preparation[])typeof(BubbleHistory).GetField("preparations",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);preparations.Single().Cancel();release.Set();Pump(()=>!chat.HasPreparingSends,"取消准备未结束");
                    var attachments=(List<string>)typeof(ChatForm).GetField("attachments",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(chat);Check(editor.Text=="取消前的配文"&&attachments.SequenceEqual(new[]{source}),"取消后未恢复编辑器附件与配文");
                    editor.Text="取消后修改的配文";chat.SaveDraft();main.ExitApplication();
                }
                ChatRecord saved=store.LoadPreparationDrafts(peer.Id).Values.Single();Check(saved.Text=="取消后修改的配文"&&saved.GetLocalFiles().SequenceEqual(new[]{source})&&File.Exists(source),"退出丢失编辑器附件或最后配文");
                using(var resumed=new LanService(store.LoadSettings(),Port(),true,"cancel-editor-resumed"))using(var main=new MainForm(resumed,store)) {
                    main.Show();main.OpenChat(peer);var history=Find<BubbleHistory>(main.ActiveChat,"聊天记录");var preparations=(BubbleHistory.Preparation[])typeof(BubbleHistory).GetField("preparations",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);Check(preparations.Single().ActionText=="重发此批","重开后未恢复附件草稿入口");main.ExitApplication();
                }
            });
            RunSettingsMessageTests(directory, test);
            test("图片粘贴：快捷键与右键、真实 PNG 传输、移除清理及已发保留",()=>{
                string folder=Path.Combine(directory,"clipboard-image");LocalStore store=new LocalStore(Path.Combine(folder,"profile"));
                IDataObject clipboard=CaptureClipboard();
                try {
                    using(LanService a=new LanService(new AppSettings {Notifications=false,CloseToTray=false,AutoReceiveFiles=false},Port(),true,"paste-a"))
                    using(LanService b=new LanService(new AppSettings {Notifications=false,AutoReceiveFiles=false},Port(),true,"paste-b"))
                    using(MainForm main=new MainForm(a,store)) {
                        a.ConfigureSecurity(Path.Combine(folder,"paste-a"),(name,code)=>true);b.ConfigureSecurity(Path.Combine(folder,"paste-b"),(name,code)=>true);a.Start();b.Start();main.Show();main.NetworkStarted();a.Probe(new IPEndPoint(IPAddress.Loopback,b.Port));Pump(()=>a.Peers.Any(p=>p.Login=="paste-b"),"图片节点未发现");Peer peer=a.Peers.Single(p=>p.Login=="paste-b");main.OpenChat(peer);
                        ChatForm chat=main.ActiveChat;RichTextBox editor=Find<RichTextBox>(chat,"消息输入框");editor.Text="保留图片草稿";
                        using(Bitmap image=new Bitmap(40,30)){using(Graphics g=Graphics.FromImage(image))g.Clear(Color.Coral);Clipboard.SetDataObject(new DataObject(DataFormats.Bitmap,image),true,25,100);}
                        typeof(Control).GetMethod("OnKeyDown",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(editor,new object[]{new KeyEventArgs(Keys.Control|Keys.V)});
                        List<string> queued=(List<string>)typeof(ChatForm).GetField("attachments",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(chat);
                        Check(queued.Count==1&&editor.Text=="保留图片草稿"&&store.History(peer.Id,20).Count==0,"粘贴图片夹带发送或损坏草稿");string removed=queued[0];Check(File.Exists(removed),"图片未落盘");
                        AttachmentQueueStrip strip=(AttachmentQueueStrip)typeof(ChatForm).GetField("attachmentStrip",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(chat);
                        Pump(()=>strip.ItemCount==1&&strip.CachedThumbnailCount==1,"待发附件条未展示图片缩略图");
                        Rectangle chip0=strip.GetChipBounds(0);
                        Check(!chip0.IsEmpty,"待发附件芯片缺少布局区域");
                        typeof(Control).GetMethod("OnMouseMove",BindingFlags.Instance|BindingFlags.NonPublic)
                            .Invoke(strip,new object[]{new MouseEventArgs(MouseButtons.None,0,chip0.Left+chip0.Width/2,chip0.Top+chip0.Height/2,0)});
                        FieldInfo hoverField=typeof(AttachmentQueueStrip).GetField("hoverChip",BindingFlags.Instance|BindingFlags.NonPublic);
                        Check((int)hoverField.GetValue(strip)==0,"待发附件芯片未进入悬停态");
                        editor.Text="保留图片草稿+打字不重建";
                        Check((int)hoverField.GetValue(strip)==0,"输入文字重复重建待发附件条并清空悬停态");
                        string brokenImage=Path.Combine(folder,"broken.png");File.WriteAllBytes(brokenImage,new byte[]{1,2,3,4});
                        chat.QueueSharedFiles(new[]{brokenImage});
                        Pump(()=>strip.ItemCount==2&&strip.PendingThumbnailCount==0&&strip.FailedThumbnailCount==1,"损坏图片未记录失败缓存");
                        string secondFile=Path.Combine(folder,"extra.txt");File.WriteAllText(secondFile,"extra");
                        chat.QueueSharedFiles(new[]{secondFile});
                        Check(strip.PendingThumbnailCount==0&&strip.FailedThumbnailCount==1,"新增其他文件后不应重复解码已失败图片");
                        Rectangle brokenRemove=strip.GetRemoveBounds(1);
                        typeof(Control).GetMethod("OnMouseDown",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(strip,new object[]{new MouseEventArgs(MouseButtons.Left,1,brokenRemove.Left+brokenRemove.Width/2,brokenRemove.Top+brokenRemove.Height/2,0)});
                        typeof(Control).GetMethod("OnMouseUp",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(strip,new object[]{new MouseEventArgs(MouseButtons.Left,1,brokenRemove.Left+brokenRemove.Width/2,brokenRemove.Top+brokenRemove.Height/2,0)});
                        Check(strip.FailedThumbnailCount==0,"移除损坏图片后未清理失败缓存");
                        using(AttachmentQueueStrip transient=new AttachmentQueueStrip()){
                            transient.SetItems(new[]{removed},false);
                            transient.Dispose();
                            Thread.Sleep(40);Application.DoEvents();
                            Check(transient.CachedThumbnailCount==0,"异步缩略图未在释放时清理缓存");
                        }
                        string batchDir=Path.Combine(folder,"resize-batch");Directory.CreateDirectory(batchDir);
                        byte[] tinyBytes=File.ReadAllBytes(removed);
                        string[] manyImages=Enumerable.Range(0,56).Select(idx=>{
                            string p=Path.Combine(batchDir,"img-"+idx+".png");File.WriteAllBytes(p,tinyBytes);return p;
                        }).ToArray();
                        using(Form host=new Form{ShowInTaskbar=false,StartPosition=FormStartPosition.Manual,Location=new Point(-3000,-3000),ClientSize=new Size(320,44)})
                        using(AttachmentQueueStrip resizeStrip=new AttachmentQueueStrip{Dock=DockStyle.Fill}){
                            host.Controls.Add(resizeStrip);host.Show();
                            resizeStrip.SetItems(manyImages,false);
                            Pump(()=>resizeStrip.CachedThumbnailCount==48&&resizeStrip.PendingThumbnailCount==0,"未达到 48 张缩略图缓存上限");
                            int narrowW=Math.Max(120,resizeStrip.GetChipBounds(2).Left-4);
                            int wideW=Math.Max(narrowW+200,resizeStrip.GetChipBounds(6).Left);
                            host.ClientSize=new Size(narrowW,44);Application.DoEvents();
                            MethodInfo scrollTo=typeof(AttachmentQueueStrip).GetMethod("ScrollTo",BindingFlags.Instance|BindingFlags.NonPublic);
                            scrollTo.Invoke(resizeStrip,new object[]{resizeStrip.GetChipBounds(45).Left});
                            Pump(()=>resizeStrip.PendingThumbnailCount==0,"滚动到尾部前段后缩略图队列未排空");
                            var cacheDict=(System.Collections.IDictionary)typeof(AttachmentQueueStrip).GetField("thumbnails",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(resizeStrip);
                            FieldInfo offsetField=typeof(AttachmentQueueStrip).GetField("offset",BindingFlags.Instance|BindingFlags.NonPublic);
                            int offsetBefore=(int)offsetField.GetValue(resizeStrip);
                            Check(!cacheDict.Contains(manyImages[49]),"拉宽前离屏第 50 张图片不应提前入缓存");
                            host.ClientSize=new Size(wideW,44);Application.DoEvents();
                            Check((int)offsetField.GetValue(resizeStrip)==offsetBefore,"拉宽验证需保持滚动偏移不变");
                            Pump(()=>cacheDict.Contains(manyImages[49])&&resizeStrip.PendingThumbnailCount==0,"拉宽窗口且偏移未变时未补调度新露出的缩略图");
                        }
                        Label queueSummary=(Label)typeof(ChatForm).GetField("queued",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(chat);
                        Check(strip.ItemCount==2&&queued.Count==2&&queueSummary.Text=="2 项","待发附件条项数统计异常："+queueSummary.Text);
                        Rectangle removeRect=strip.GetRemoveBounds(0);
                        Check(!removeRect.IsEmpty,"待发附件芯片缺少单项移除按钮");
                        typeof(Control).GetMethod("OnMouseDown",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(strip,new object[]{new MouseEventArgs(MouseButtons.Left,1,removeRect.Left+removeRect.Width/2,removeRect.Top+removeRect.Height/2,0)});
                        typeof(Control).GetMethod("OnMouseUp",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(strip,new object[]{new MouseEventArgs(MouseButtons.Left,1,removeRect.Left+removeRect.Width/2,removeRect.Top+removeRect.Height/2,0)});
                        Check(!File.Exists(removed)&&queued.SequenceEqual(new[]{secondFile})&&strip.ItemCount==1&&strip.CachedThumbnailCount==0,"单项移除未清理粘贴图片或未释放缩略图");
                        Find<Button>(chat,"移除附件").PerformClick();Check(queued.Count==0&&strip.ItemCount==0,"清空附件未移除剩余项");
                        editor.ContextMenuStrip.Show(editor,new Point(2,2));Check(editor.ContextMenuStrip.Items.Cast<ToolStripItem>().Single(i=>i.Text=="粘贴").Enabled,"图片右键粘贴被禁用");ClickMenu(editor.ContextMenuStrip,"粘贴");
                        string sentPath=queued.Single();IncomingMessage incoming=null;b.MessageReceived+=m=>incoming=m;Find<Button>(chat,"发送消息").PerformClick();Pump(()=>incoming!=null,"图片邀请未送达");
                        Task<string> transfer=b.ReceiveFileAsync(incoming.Peer,incoming.Record.Packet,incoming.Files.Single(),Path.Combine(folder,"received.png"),null,CancellationToken.None);Pump(()=>transfer.IsCompleted,"图片下载未完成");
                        using(Bitmap decoded=new Bitmap(transfer.Result))Check(decoded.Size==new Size(40,30)&&decoded.GetPixel(4,4).ToArgb()==Color.Coral.ToArgb(),"PNG 内容不一致");
                        Check(File.ReadAllBytes(sentPath).SequenceEqual(File.ReadAllBytes(transfer.Result)),"PNG 字节不一致");main.ExitApplication();Check(File.Exists(sentPath),"已发图片随会话退出被删除");
                    }
                } finally {if(clipboard!=null)Clipboard.SetDataObject(clipboard,true,25,100);else Clipboard.Clear();}
            });
            test("文件外拖：图片卡片与旧预览命中、FileDrop 数据及无效路径拒绝",()=>{
                string folder=Path.Combine(directory,"drag-out");Directory.CreateDirectory(folder);string imagePath=Path.Combine(folder,"image.png");using(Bitmap bitmap=new Bitmap(20,20))bitmap.Save(imagePath,ImageFormat.Png);
                Check(BubbleHistory.FileDragData("relative.png")==null&&BubbleHistory.FileDragData(Path.Combine(folder,"missing.png"))==null,"发布了不存在或相对路径");
                using(Form form=new Form {Size=new Size(600,500)})using(BubbleHistory history=new BubbleHistory {Dock=DockStyle.Fill}) {
                    form.Controls.Add(history);form.Show();Application.DoEvents();int requests=0;history.FileRequested+=(r,id)=>requests++;
                    history.Append(new ChatRecord {Packet=1,Text="",Sender="对端",State="已保存",Time=DateTime.Now,Transfers=new[]{new FileTransferState {Id=0,Name="image.png",LocalPath=imagePath,Percent=100,Status="已保存"}}});history.Refresh();
                    var cards=(List<Tuple<Rectangle,ChatRecord,int>>)typeof(BubbleHistory).GetField("fileHits",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);Point p=new Point(cards.Single().Item1.Left+10,cards.Single().Item1.Top+35);
                    MethodInfo down=typeof(BubbleHistory).GetMethod("OnMouseDown",BindingFlags.Instance|BindingFlags.NonPublic),move=typeof(BubbleHistory).GetMethod("OnMouseMove",BindingFlags.Instance|BindingFlags.NonPublic);
                    down.Invoke(history,new object[]{new MouseEventArgs(MouseButtons.Left,1,p.X,p.Y,0)});
                    Check((string)typeof(BubbleHistory).GetField("dragFilePath",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history)==imagePath,"图片预览按下未准备外拖");
                    move.Invoke(history,new object[]{new MouseEventArgs(MouseButtons.Left,0,p.X,p.Y,0)});Check(!history.IsDraggingFile&&requests==0,"按下误启动拖动或接收");
                    DataObject data=BubbleHistory.FileDragData(imagePath);Check(((string[])data.GetData(DataFormats.FileDrop)).SequenceEqual(new[]{imagePath}),"FileDrop 路径不一致");
                    history.Clear();history.Append(new ChatRecord {Packet=2,Text="旧图片",Sender="文件",State="已保存",Time=DateTime.Now,LocalFiles=new[]{imagePath}});history.Refresh();
                    var media=(List<Tuple<Rectangle,string>>)typeof(BubbleHistory).GetField("mediaHits",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);p=media.Single().Item1.Location;down.Invoke(history,new object[]{new MouseEventArgs(MouseButtons.Left,1,p.X+4,p.Y+4,0)});
                    Check((string)typeof(BubbleHistory).GetField("dragFilePath",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history)==imagePath,"旧历史预览不支持外拖");form.Close();
                }
            });
            test("历史搜索：换行高亮、重复/表情/文件名、摘要外命中与独立边框",()=>{
                string folder=Path.Combine(directory,"highlight-history");LocalStore store=new LocalStore(folder);Peer peer=new Peer {Nickname="测试联系人",Login="history",Endpoint=new IPEndPoint(IPAddress.Loopback,Port())};
                foreach(var record in new[]{new ChatRecord {Packet=1,Text="搜索关键词重复 关键词\n换行后仍能高亮关键词 😊",Sender="对端",State="已收到",Time=DateTime.Now},new ChatRecord {Packet=2,Text="[文件] 关键词.png",Sender="我",Outgoing=true,State="已送达",Time=DateTime.Now,Transfers=new[]{new FileTransferState {Id=0,Name="关键词.png",Status="待接收"}}},new ChatRecord {Packet=3,Text=new string('长',650)+"摘要尾部",Sender="对端",State="已收到",Time=DateTime.Now}}){record.PeerId=peer.Id;store.Append(record);}
                MessageLayout layout=new MessageLayout("xx ABCabc 😊\nabc",Theme.Body,45,"abc");Check(String.Join("",layout.Runs.Where(r=>r.Highlight).Select(r=>r.Text))=="ABCabcabc","换行或大小写高亮不完整");Check(new MessageLayout("😊😊",Theme.Body,100,"😊").Runs.All(r=>r.Highlight),"表情未高亮");
                try {foreach(bool dark in new[]{false,true}) {Theme.Change(dark,"blue");using(HistoryDialog dialog=new HistoryDialog(store,peer)) {
                    dialog.Show();Application.DoEvents();TextBox input=Find<TextBox>(dialog,"搜索聊天记录");BubbleHistory body=Find<BubbleHistory>(dialog,"聊天记录");input.Text="关键词";Pump(()=>body.HighlightText=="关键词"&&Find<Label>(dialog,"聊天记录搜索结果").Text.Contains("2 条"),"搜索防抖后未更新结果");body.Refresh();
                    foreach (int width in new[] { dialog.ClientSize.Width, dialog.MinimumSize.Width })
                    {
                        dialog.ClientSize = new Size(width, dialog.ClientSize.Height);
                        Application.DoEvents();
                        Button[] tabs = new[] { "全部记录", "图片 / 视频", "文件", "链接" }
                            .Select(name => Find<Button>(dialog, name))
                            .ToArray();
                        FlowLayoutPanel tabBar = (FlowLayoutPanel)tabs[0].Parent;
                        bool tabsOk = tabs.All(tab =>
                            tab.Visible &&
                            tab.Width == tabs[0].Width &&
                            tab.Height == tabs[0].Height &&
                            tabBar.ClientRectangle.Contains(tab.Bounds));
                        Check(tabsOk,
                            "聊天记录分类按钮尺寸或边界异常：bar=" + tabBar.ClientRectangle +
                            ", tabs=" + String.Join(",", tabs.Select(tab => tab.Bounds.ToString())));
                        int trailing = tabBar.ClientSize.Width - tabs[tabs.Length - 1].Right;
                        Check(trailing <= 1, "聊天记录分类按钮右侧留有多余空白：剩余=" + trailing);
                    }
                    Check(body.HighlightText=="关键词"&&Find<Label>(dialog,"聊天记录搜索结果").Text.Contains("2 条"),"搜索数量或高亮未绑定");Check(dialog.Padding.Left>=6&&dialog.Text.Contains(peer.DisplayName)&&(bool)typeof(ModernWindow).GetField("secondaryWindow",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(dialog),"记录窗口缺少缩放区域或独立边框");
                    Render(dialog,"preview-history-highlight-"+(dark?"dark":"light"));input.Text="摘要尾部";Pump(()=>body.Text.Contains("摘要尾部"),"摘要外结果消失");body.Refresh();
                    var layouts=(List<MessageLayout>)typeof(BubbleHistory).GetField("textLayouts",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(body);Check(layouts.Single().Runs.Any(r=>r.Highlight),"摘要外命中未展示高亮");input.Text="不存在";Pump(()=>Find<Label>(dialog,"聊天记录搜索结果").Text.Contains("0 条"),"空结果未提示");dialog.Close();
                }}}finally {Theme.Change(false,"blue");}
            });
            test("拖入设置：旧配置默认关闭、保存持久化与取消",()=>{
                string folder=Path.Combine(directory,"drop-settings");LocalStore store=new LocalStore(folder);Directory.CreateDirectory(folder);File.WriteAllText(Path.Combine(folder,"settings.json"),"{\"Nickname\":\"旧配置\"}");
                AppSettings settings=store.LoadSettings();Check(!settings.AutoSendDroppedFiles,"旧配置意外启用自动发送");settings.ReceiveFolder=Path.Combine(folder,"received");
                using(SettingsDialog dialog=new SettingsDialog(settings,folder,2425)) {dialog.Show();Application.DoEvents();SettingsTab(dialog,"文件");ToggleSwitch drop=Find<ToggleSwitch>(dialog,"拖入文件自动发送");Check(drop.Visible&&!drop.Checked,"文件页开关不可见或默认开启");drop.Checked=true;SettingsTab(dialog,"通用");SettingsTab(dialog,"文件");Check(drop.Checked,"切页丢失开关状态");Render(dialog,"preview-drop-settings");Button(dialog,"保存").PerformClick();Check(dialog.Value.AutoSendDroppedFiles,"未保存开关");store.SaveSettings(dialog.Value);}
                Check(store.LoadSettings().AutoSendDroppedFiles,"重新读取丢失设置");
                using(SettingsDialog dialog=new SettingsDialog(store.LoadSettings(),folder,2425)){dialog.Show();Application.DoEvents();SettingsTab(dialog,"文件");Find<ToggleSwitch>(dialog,"拖入文件自动发送").Checked=false;Button(dialog,"取消").PerformClick();}Check(store.LoadSettings().AutoSendDroppedFiles,"取消修改了配置");
            });
            test("无边框窗口：Shell 最小化样式、系统命令恢复及关于页明暗渲染",()=>{
                using(ModernWindow window=new ModernWindow()) {window.Show();Application.DoEvents();Check((GetWindowLong(window.Handle,-16)&0x000A0000)==0x000A0000,"缺少任务栏最小化样式");SendMessage(window.Handle,0x112,new IntPtr(0xF020),IntPtr.Zero);Application.DoEvents();Check(window.WindowState==FormWindowState.Minimized,"系统最小化命令无效");SendMessage(window.Handle,0x112,new IntPtr(0xF120),IntPtr.Zero);Application.DoEvents();Check(window.WindowState==FormWindowState.Normal,"系统恢复命令无效");}
                foreach(bool dark in new[]{false,true}) {Theme.Change(dark,"blue");using(AboutDialog dialog=new AboutDialog()){dialog.Show();Application.DoEvents();LinkLabel link=Find<LinkLabel>(dialog,"GitHub 仓库：github.com/noway1467/fq");Check(link.Width>220&&link.Height>=44,"仓库地址空间不足");Check((GetWindowLong(dialog.Handle,-16)&0x00020000)==0,"关于页意外带最小化样式");Render(dialog,"preview-about-"+(dark?"dark":"light"));dialog.Close();}}Theme.Change(false,"blue");
            });
            test("文件准备气泡：校验前可见、连续拖放与跨会话草稿隔离",()=>{
                try { foreach (bool dark in new[]{false,true}) FilePreparationRegression(directory,dark,false); }
                finally { Theme.Configure(false,"blue"); }
            });
            test("文件准备队列：部分失败继续、切网及撤信不提交旧批次",()=>FilePreparationRegression(directory,false,true));
            test("文件拖放：输入区接收、默认排队、自动只发本批及真实传输",()=>{
                string folder=Path.Combine(directory,"drop-transfer");Directory.CreateDirectory(folder);string first=Path.Combine(folder,"queued.txt"),second=Path.Combine(folder,"automatic.txt");File.WriteAllText(first,"等待手动发送");File.WriteAllText(second,"拖放真实回环内容");
                LocalStore store=new LocalStore(Path.Combine(folder,"profile"));
                using(LanService a=new LanService(new AppSettings {Notifications=false,CloseToTray=false,AutoReceiveFiles=false,ReceiveFolder=Path.Combine(folder,"rx-a")},Port(),true,"drop-a"))using(LanService b=new LanService(new AppSettings {Notifications=false,AutoReceiveFiles=false,ReceiveFolder=Path.Combine(folder,"rx-b")},Port(),true,"drop-b"))using(MainForm main=new MainForm(a,store)) {
                    a.ConfigureSecurity(Path.Combine(folder,"drop-a"),(name,code)=>true);b.ConfigureSecurity(Path.Combine(folder,"drop-b"),(name,code)=>true);a.Start();b.Start();main.Show();main.NetworkStarted();a.Probe(new IPEndPoint(IPAddress.Loopback,b.Port));Pump(()=>a.Peers.Any(p=>p.Login=="drop-b"),"拖放测试未发现节点");Peer peer=a.Peers.Single(p=>p.Login=="drop-b");main.OpenChat(peer);ChatForm chat=main.ActiveChat;RichTextBox editor=Find<RichTextBox>(chat,"消息输入框");editor.Text="不应自动发出的草稿";
                    Check(All(chat).All(c=>c.AllowDrop)&&chat.AllowDrop&&!editor.EnableAutoDragDrop,"输入或子控件未接入文件拖放");
                    Action<Control,string[]> drop=NativeFileDrop;
                    drop(editor,new[]{first});Check(store.History(peer.Id,20).Count==0,"默认拖入竟然发送");
                    List<string> queued=(List<string>)typeof(ChatForm).GetField("attachments",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(chat);Check(queued.SequenceEqual(new[]{first}),"输入区没有排队");
                    drop(editor.Parent,new[]{first});drop(Find<Button>(chat,"发送消息"),new[]{first});drop(All(chat).OfType<BubbleHistory>().Single(),new[]{first});Check(queued.Count==1&&editor.Text=="不应自动发出的草稿","原生拖放重复入队或改动草稿");
                    IncomingMessage incoming=null;b.MessageReceived+=message=>incoming=message;a.Settings.AutoSendDroppedFiles=true;drop(editor,new[]{second,second});Pump(()=>incoming!=null,"自动拖入未发送");
                    Check(incoming.Files.Count==1&&incoming.Files[0].Name=="automatic.txt"&&!incoming.Record.Text.Contains("草稿"),"自动发送夹带草稿或已有附件");Check(editor.Text=="不应自动发出的草稿"&&queued.SequenceEqual(new[]{first}),"自动发送清空草稿或已有附件：text=["+editor.Text+"] queued="+queued.Count);
                    string received=Path.Combine(folder,"received.txt");Task<string> transfer=b.ReceiveFileAsync(incoming.Peer,incoming.Record.Packet,incoming.Files[0],received,null,CancellationToken.None);Pump(()=>transfer.IsCompleted,"拖入文件下载未完成");Check(File.ReadAllText(transfer.Result)==File.ReadAllText(second),"拖入附件实际内容错误");
                    Pump(()=>Find<Button>(chat,"发送消息").Enabled,"自动发送动作未结束");a.Settings.AutoSendDroppedFiles=false;drop(chat,new[]{second});Check(queued.Count==2,"关闭开关后未恢复排队");Find<Button>(chat,"发送消息").PerformClick();Pump(()=>store.History(peer.Id,20).Count==2&&Find<Button>(chat,"发送消息").Enabled,"手动发送未成功");Check(editor.TextLength==0&&queued.Count==0,"手动发送后未清空");main.ExitApplication();
                }
            });
            test("会话排序：置顶优先、在线自动靠前、上下线不串会话或草稿",()=>{
                string folder=Path.Combine(directory,"online-order");LocalStore store=new LocalStore(folder);long now=DateTime.UtcNow.Ticks;
                AppSettings settings=new AppSettings {CloseToTray=false,ReceiveFolder=Path.Combine(folder,"received"),Conversations=Enumerable.Range(0,4).Select(i=>new SavedConversation {Endpoint="127.0.0.1:"+(33425+i),Login="sort-"+i,Nickname="联系人 "+i,Pinned=i==0,MessageUtcTicks=now-TimeSpan.FromMinutes(i==1?0:i==2?20:i==3?10:30).Ticks}).ToArray()};
                using(LanService node=new LanService(settings,Port(),true,"sort-ui"))using(MainForm main=new MainForm(node,store)) {
                    Peer[] peers=node.Peers.OrderBy(p=>p.Login).ToArray();peers[2].Online=true;peers[3].Online=true;
                    main.Show();main.NetworkStarted();Application.DoEvents();ConversationList list=Find<ConversationList>(main,"会话列表");
                    Check(list.Items.Select(i=>i.Peer.Login).SequenceEqual(new[]{"sort-0","sort-3","sort-2","sort-1"}),"置顶/在线/最近消息顺序错误");
                    main.OpenChat(peers[1]);ChatForm active=main.ActiveChat;RichTextBox editor=Find<RichTextBox>(active,"消息输入框");editor.Text="排序不能丢的草稿";
                    peers[3].Online=false;main.NetworkStarted();Application.DoEvents();Check(list.Items.Select(i=>i.Peer.Login).SequenceEqual(new[]{"sort-0","sort-2","sort-1","sort-3"}),"离线未回到普通离线组");
                    Check(main.ActiveChat==active&&list.SelectedId==peers[1].Id&&editor.Text=="排序不能丢的草稿","重排切换了会话或丢了草稿");
                    typeof(MainForm).GetMethod("ShowConversationMenu",BindingFlags.Instance|BindingFlags.NonPublic,null,new[]{typeof(Peer)},null).Invoke(main,new object[]{peers[1]});ContextMenuStrip menu=(ContextMenuStrip)typeof(MainForm).GetField("conversationMenu",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(main);menu.Items.Cast<ToolStripItem>().Single(i=>i.Text=="置顶会话").PerformClick();menu.Close();Application.DoEvents();
                    Check(list.Items[0].Peer==peers[1]&&store.LoadSettings().Conversations.Single(c=>c.Login=="sort-1").Pinned,"置顶入口未即时排序或持久化");
                    TextBox query=All(main).OfType<TextBox>().Single();query.Text="联系人";Check(list.Items[0].Peer==peers[1],"搜索打乱置顶顺序");query.Clear();
                    Render(main,"preview-online-pinned-order");main.ExitApplication();
                }
                using(LanService restored=new LanService(store.LoadSettings(),Port(),true,"sort-restored"))Check(restored.Peers.Single(p=>p.Login=="sort-1").Pinned,"重启丢失置顶");
            });
            test("设置标签页：独立内容、跨页保留、错误定位及保存取消", () => CheckSettingsTabs(directory));
            test("全文窗口：只读选段复制、尾部可达、气泡有界折叠",()=>{
                string text=String.Concat(Enumerable.Repeat("首行 中文 👩🏽‍💻\n第二行  保留空格\n",2000));
                using(Form host=new Form{ClientSize=new Size(560,450)})using(BubbleHistory history=new BubbleHistory{Dock=DockStyle.Fill}) {
                    host.Controls.Add(history);host.Show();history.Append(new ChatRecord{Text=text,Time=DateTime.Now,State="已收到"});Application.DoEvents();
                    Check(history.Text.Contains(text),"折叠改写了原文");Check(history.AutoScrollMinSize.Height<800,"摘要没有限制高度");Render(host,"preview-collapsed-text");
                    var rectangles=(List<Rectangle>)typeof(BubbleHistory).GetField("bounds",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);Rectangle bubble=rectangles[0];
                    history.AutoScrollPosition=Point.Empty;Application.DoEvents();MouseEventArgs click=new MouseEventArgs(MouseButtons.Left,2,bubble.Left+30,bubble.Top+20,0);
                    typeof(BubbleHistory).GetMethod("OnMouseDown",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(history,new object[]{click});
                    bool opened=false;using(System.Windows.Forms.Timer timer=new System.Windows.Forms.Timer{Interval=50}) {
                        timer.Tick+=delegate {MessageTextDialog full=Application.OpenForms.OfType<MessageTextDialog>().FirstOrDefault();if(full!=null){opened=true;full.Close();}};timer.Start();
                        typeof(BubbleHistory).GetMethod("OnMouseDoubleClick",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(history,new object[]{click});timer.Stop();
                    }
                    Check(opened,"双击气泡没有打开全文");host.Close();
                }
                using(MessageTextDialog dialog=new MessageTextDialog(text)) {
                    dialog.Show();Application.DoEvents();RichTextBox content=Find<RichTextBox>(dialog,"消息全文（可选择复制）");
                    Check(content.ReadOnly&&content.Text==text,"全文截断或可编辑");content.Select(3,2);Check(content.SelectedText=="中文","选区不是指定文字");
                    IDataObject clipboard=CaptureClipboard();try{content.Copy();Check(Clipboard.GetText()=="中文","复制了全文而非选区");}finally{if(clipboard!=null)Clipboard.SetDataObject(clipboard,true,10,100);else Clipboard.Clear();}
                    content.Select(content.TextLength,0);content.ScrollToCaret();Point end=content.GetPositionFromCharIndex(content.TextLength-1);Check(end.Y>=0&&end.Y<content.ClientSize.Height,"全文不能滚到尾部");
                    content.Select(0,0);content.ScrollToCaret();Button close=All(dialog).OfType<Button>().Single(b=>b.Text=="关闭");Check(!All(dialog).OfType<Label>().Any(l=>l.Parent==close.Parent&&l.Bounds.IntersectsWith(close.Bounds)),"全文底栏遮住关闭按钮");Render(dialog,"preview-full-text-selection");dialog.Close();
                }
            });
            test("同名会话界面：五条 phone 区分、筛选不改名、标题与历史及转发一致",()=>{
                string folder=Path.Combine(directory,"duplicate-names");LocalStore store=new LocalStore(folder);
                AppSettings settings=new AppSettings {CloseToTray=false,ReceiveFolder=Path.Combine(folder,"received"),Conversations=Enumerable.Range(1,5).Select(i=>new SavedConversation {Endpoint="127.0.0.1:"+(32424+i),Login="phone",Nickname="phone",Preview="历史 "+i}).ToArray()};
                using(LanService network=new LanService(settings,Port(),true,"name-test"))using(MainForm main=new MainForm(network,store)) {
                    main.Show();main.NetworkStarted();Application.DoEvents();ConversationList list=Find<ConversationList>(main,"会话列表");
                    Peer[] peers=network.Peers.OrderBy(p=>p.ConversationNumber).ToArray();Check(peers.Select(p=>p.DisplayName).Distinct().Count()==5,"五条 phone 仍无法区分");
                    foreach(Peer peer in peers)store.Append(new ChatRecord {PeerId=peer.Id,Packet=1,Text="历史 #"+peer.ConversationNumber,Sender="phone",State="已收到",Time=DateTime.Now});
                    for(int i=0;i<list.Items.Count;i++){Peer target=list.Items[i].Peer;list.ActivatePeer(i);Check(main.ActiveChat.Text==target.DisplayName,"点击后标题不是同一编号");Check(store.History(target.Id,10).Single().Text=="历史 #"+target.ConversationNumber,"同名会话历史串线");}
                    TextBox query=All(main).OfType<TextBox>().Single();query.Text="#"+peers[0].ConversationNumber;Application.DoEvents();Check(list.Items.Count==1&&list.Items[0].Peer==peers[0],"搜索编号未命中原会话");query.Clear();Application.DoEvents();
                    using(ForwardDialog dialog=new ForwardDialog(peers)) {ListBox targets=All(dialog).OfType<ListBox>().Single();Check(targets.Items.Cast<string>().All(t=>t.Contains(" · #")),"转发入口丢失编号");}
                    Render(main,"preview-duplicate-conversations");
                    using(Form narrow=new Form {ClientSize=new Size(330,520)})using(ConversationList preview=new ConversationList {Dock=DockStyle.Fill}) {
                        narrow.Controls.Add(preview);preview.SetItems(list.Items);narrow.Show();Application.DoEvents();Render(narrow,"preview-duplicate-list");
                        foreach(Peer peer in peers)peer.Note="很长很长的同名手机联系人备注";Peer.UpdateConversationNames(peers);preview.Invalidate();Application.DoEvents();Render(narrow,"preview-duplicate-long-names");narrow.Close();
                    }
                    foreach(Peer peer in peers)peer.Note=null;main.Close();
                }
                Peer[] reloaded=store.LoadSettings().Conversations.Select(c=>c.OfflinePeer()).ToArray();Peer.UpdateConversationNames(reloaded);Check(reloaded.All(p=>p.DisplayName=="phone · #"+p.ConversationNumber),"重启未恢复编号");
            });
            test("文件进度卡片：逐文件渲染、方向隔离与更新不抢滚动", () => {
                using(Form window=new Form {ClientSize=new Size(620,660)})
                using(BubbleHistory history=new BubbleHistory {Dock=DockStyle.Fill}) {
                    window.Controls.Add(history);window.Show();
                    ChatRecord sent=new ChatRecord {Packet=42,PeerId="progress",Text="[文件] 大文件.zip、报告.pdf",Sender="本机",Outgoing=true,State="已确认送达",Time=DateTime.Now,
                        Transfers=new[]{new FileTransferState{Id=0,Name="大文件.zip",Size=1073741824,Percent=47,Status="发送中"},new FileTransferState{Id=1,Name="报告.pdf",Size=2048,Percent=0,Status="等待对方接收"}}};
                    history.Append(sent);
                    ChatRecord received=new ChatRecord {Packet=42,PeerId="progress",Text="",Sender="对端",State="已收到",Time=DateTime.Now,
                        Transfers=new[]{new FileTransferState{Id=0,Name="接收文件.mp4",Size=1073741824,Percent=26,Status="接收中 · 点击取消"}}};
                    history.Append(received);Application.DoEvents();Render(window,"preview-file-progress-light");
                    var rectangles=(List<Rectangle>)typeof(BubbleHistory).GetField("bounds",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);
                    // 与自绘控件相同，使用实际 Graphics DPI；系统缩放下 DeviceDpi 不一定等于绘图 DPI。
                    using(Graphics graphics=history.CreateGraphics())Check(rectangles[0].Height<=220*graphics.DpiY/96F&&rectangles[1].Height<=135*graphics.DpiY/96F,"文件气泡残留过大固定空白");
                    var hits=(System.Collections.ICollection)typeof(BubbleHistory).GetField("fileHits",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);Check(hits.Count==3,"缺少每个文件的独立卡片");
                    var cards = (List<Tuple<Rectangle, ChatRecord, int>>)hits;
                    int shortHeight = cards[0].Item1.Height;
                    sent.Transfers[0].Name = "Windows-Android-2026-交付资料.zip";
                    sent.Transfers[1].Name = new string('W', 70) + ".pdf";
                    sent.Text = "[文件] " + String.Join("、", sent.Transfers.Select(file => file.Name));
                    sent.Transfers[1].SetOutgoingProgress(100, "对方已校验保存", 0);
                    history.Delivery(sent);
                    history.Refresh();
                    var measureTitle = typeof(BubbleHistory).GetMethod("MeasureFileTitle", BindingFlags.Instance | BindingFlags.NonPublic);
                    int offset = (int)typeof(BubbleHistory).GetProperty("FileLabelOffset",
                        BindingFlags.Instance | BindingFlags.NonPublic).GetValue(history, null);
                    for (int i = 0; i < 2; i++)
                    {
                        var file = sent.Transfers[i];
                        Rectangle card = cards[i].Item1;
                        object title = measureTitle.Invoke(history, new object[] { file, Theme.Section, card.Width - offset });
                        string firstLine = (string)title.GetType().GetField("FirstLine", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(title);
                        string secondLine = (string)title.GetType().GetField("SecondLine", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(title);
                        Check(card.Height > shortHeight && !String.IsNullOrEmpty(secondLine), "长文件名未撑开第二行");
                        Check(i == 0 ? firstLine + secondLine == file.Name : secondLine.EndsWith("…"), "文件名省略位置错误");
                    }
                    Check(cards[0].Item1.Bottom < cards[1].Item1.Top, "换行后文件点击区域重叠");
                    Render(window, "preview-file-titles-light");
                    try
                    {
                        I18n.Configure(I18n.En);
                        Theme.Change(true, "blue");
                        history.RefreshLanguage();
                        Check(history.FileProgressLabel(sent, sent.Transfers[1]).Contains("Saved by peer"), "英文回执丢失");
                        Render(window, "preview-file-titles-dark-en");
                    }
                    finally
                    {
                        I18n.Configure(I18n.Zh);
                        Theme.Change(false, "blue");
                        history.RefreshLanguage();
                    }
                    for(int i=0;i<12;i++)history.Append(new ChatRecord{Packet=100+i,Text="旧消息阅读位置",Sender="测试",Time=DateTime.Now});
                    history.AutoScrollPosition=new Point(0,40);int y=history.AutoScrollPosition.Y;sent.Transfers[0].Percent=83;history.Delivery(sent);Application.DoEvents();
                    Check(history.AutoScrollPosition.Y==y,"发送进度抢走旧消息位置");Check(received.Transfers[0].Percent==26,"同号入站进度被出站覆盖");
                    history.Clear();Check(sent.DisplayText()=="","重复显示附件清单");window.Close();
                }
            });
            test("会话菜单：备注、置顶、移除恢复和清空隔离真实控件交互",()=>{
                string folder=Path.Combine(directory,"conversation-ui");LocalStore store=new LocalStore(folder);AppSettings settings=new AppSettings {CloseToTray=false,ReceiveFolder=Path.Combine(folder,"received")};
                settings.Conversations=new[]{new SavedConversation {Endpoint="127.0.0.1:32425",Login="a",Nickname="项目讨论"},new SavedConversation {Endpoint="127.0.0.1:32426",Login="b",Nickname="设计同事"}};
                using(LanService network=new LanService(settings,Port(),true,"contact-ui"))using(MainForm main=new MainForm(network,store)) {
                    Peer a=network.Peers.Single(p=>p.Login=="a"),b=network.Peers.Single(p=>p.Login=="b");
                    store.Append(new ChatRecord {PeerId=a.Id,Packet=1,Text="请看 https://example.com/design?q=1，明天讨论。",Time=DateTime.Now.AddMinutes(-1),Sender="项目讨论",State="已收到"});store.Append(new ChatRecord {PeerId=b.Id,Packet=2,Text="另一会话",Time=DateTime.Now.AddMinutes(-1),Sender="设计同事",State="已收到"});
                    main.Show();main.OpenChat(a);Application.DoEvents();
                    bool deleteWithHistory=false;Action<string,bool> menuAction=delegate(string label,bool editNote){
                        typeof(MainForm).GetMethod("ShowConversationMenu",BindingFlags.Instance|BindingFlags.NonPublic,null,new[]{typeof(Peer)},null).Invoke(main,new object[]{a});ContextMenuStrip menu=(ContextMenuStrip)typeof(MainForm).GetField("conversationMenu",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(main);
                        using(System.Windows.Forms.Timer answer=new System.Windows.Forms.Timer {Interval=30}){
                            answer.Tick+=delegate {ConversationDialog dialog=Application.OpenForms.OfType<ConversationDialog>().FirstOrDefault();if(dialog==null)return;answer.Stop();if(editNote)Find<TextBox>(dialog,"联系人备注").Text="产品负责人";else if(deleteWithHistory)Find<ToggleSwitch>(dialog,"同时删除聊天记录").Checked=true;Button(dialog,editNote?"保存":"确认删除").PerformClick();};
                            if(label.Contains("备注")||label.Contains("删除")||label.Contains("清空"))answer.Start();menu.Items.Cast<ToolStripItem>().Single(i=>i.Text.StartsWith(label)).PerformClick();Application.DoEvents();
                        }
                    };
                    menuAction("设置备注",true);Check(a.DisplayName=="产品负责人"&&a.Nickname=="项目讨论","备注改动了对方身份或未生效");menuAction("置顶",false);
                    ConversationList contacts=All(main).OfType<ConversationList>().Single(c=>c.AccessibleName=="会话列表");Check(contacts.Items[0].Peer.Id==a.Id&&a.Pinned,"置顶排序未生效");Check(store.LoadSettings().Conversations.Single(c=>c.Login=="a").Note=="产品负责人","备注没有持久化");Render(main,"preview-conversation-links");
                    menuAction("删除联系人",false);Check(a.Hidden&&contacts.Items.All(c=>c.Peer.Id!=a.Id),"移除后仍显示");Check(store.History(a.Id,10).Count==1,"仅移除列表误删记录");main.OpenChat(a);Application.DoEvents();Check(!a.Hidden&&main.ActiveChat!=null,"恢复入口失败");
                    menuAction("清空聊天记录",false);Check(store.History(a.Id,10).Count==0&&store.History(b.Id,10).Count==1,"清空影响其他会话");Check(All(main.ActiveChat).OfType<BubbleHistory>().Single().TextLength==0,"清空没有刷新聊天画面");
                    store.Append(new ChatRecord {PeerId=a.Id,Packet=3,Text="删除连同记录",Time=DateTime.Now.AddSeconds(1),Sender="测试",State="已收到"});deleteWithHistory=true;menuAction("删除联系人",false);Check(a.Hidden&&store.History(a.Id,10).Count==0,"删除联系人并清空记录失败");main.ExitApplication();
                }
            });
            test("背景图片：多会话共享、源文件无锁、损坏图片安全回退",()=>{
                string image=Path.Combine(directory,"wallpaper.png");using(Bitmap bitmap=new Bitmap(80,60)){using(Graphics g=Graphics.FromImage(bitmap))g.Clear(Color.SeaGreen);bitmap.Save(image,ImageFormat.Png);}
                using(BubbleHistory first=new BubbleHistory())using(BubbleHistory second=new BubbleHistory()){
                    first.Size=second.Size=new Size(320,240);first.SetWallpaper("image",image);second.SetWallpaper("image",image);
                    FieldInfo asset=typeof(BubbleHistory).GetField("wallpaperImage",BindingFlags.Instance|BindingFlags.NonPublic);Check(asset.GetValue(first)!=null&&Object.ReferenceEquals(asset.GetValue(first),asset.GetValue(second)),"同一背景被重复分配");
                    first.Dispose();using(Bitmap rendered=new Bitmap(320,240))second.DrawToBitmap(rendered,new Rectangle(0,0,320,240));
                    File.WriteAllText(image,"invalid image");second.SetWallpaper("image",image);Check(asset.GetValue(second)==null,"坏图未回退");
                }
                File.Delete(image);
            });
            test("外观设置：预设、字号、背景保存与预览排版",()=>{
                string folder=Path.Combine(directory,"appearance-ui");LocalStore store=new LocalStore(folder);AppSettings settings=new AppSettings {ReceiveFolder=Path.Combine(folder,"received")};
                using(SettingsDialog dialog=new SettingsDialog(settings,folder,2425)){
                    dialog.Show();Application.DoEvents();SettingsTab(dialog,"外观");Panel scroll=(Panel)typeof(SettingsDialog).GetField("body",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(dialog);
                    Control appearance=All(dialog).Single(c=>c.AccessibleName=="聊天外观");scroll.ScrollControlIntoView(appearance);Application.DoEvents();Button(dialog,"薄荷").PerformClick();Find<TrackBar>(dialog,"聊天字号").Value=16;All(dialog).OfType<Button>().Single(b=>b.Text.EndsWith("流线")).PerformClick();foreach(TableLayoutPanel grid in All(appearance).OfType<TableLayoutPanel>()){Button[] buttons=grid.Controls.OfType<Button>().ToArray();for(int i=0;i<buttons.Length;i++)for(int j=i+1;j<buttons.Length;j++){if(buttons[i].Top==buttons[j].Top)Check(Math.Max(buttons[i].Left,buttons[j].Left)-Math.Min(buttons[i].Right,buttons[j].Right)>=10,"外观按钮横向间距不足");if(buttons[i].Left==buttons[j].Left)Check(Math.Max(buttons[i].Top,buttons[j].Top)-Math.Min(buttons[i].Bottom,buttons[j].Bottom)>=10,"外观按钮纵向间距不足");}}Render(dialog,"preview-appearance-settings");
                    Button(dialog,"保存").PerformClick();Check(dialog.Value!=null&&dialog.Value.ChatFontSize==16&&dialog.Value.ChatBackground=="lines"&&dialog.Value.Accent=="green"&&!dialog.Value.DarkMode,"外观设置未保存");store.SaveSettings(dialog.Value);Check(store.LoadSettings().ChatFontSize==16,"字号重启不保留");dialog.Close();
                }
            });
            test("诊断：默认关闭、持久化、轮转限额及清除不影响历史",()=>{
                string folder=Path.Combine(directory,"diagnostic-test");LocalStore store=new LocalStore(folder);AppSettings settings=store.LoadSettings();
                Diagnostics log=new Diagnostics(folder,()=>settings.DiagnosticsEnabled);log.Record(DiagnosticEvent.Started);Check(!Directory.Exists(Path.Combine(folder,"diagnostics")),"默认产生诊断文件");
                settings.DiagnosticsEnabled=true;store.SaveSettings(settings);Check(store.LoadSettings().DiagnosticsEnabled,"诊断开关未持久化");
                for(int i=0;i<4000;i++)log.Record(DiagnosticEvent.FileStatus);
                string[] files=Directory.GetFiles(Path.Combine(folder,"diagnostics"));Check(files.Length==2&&files.All(f=>new FileInfo(f).Length<=Diagnostics.Limit),"诊断轮转超限");
                string text=log.Read();settings.DiagnosticsEnabled=false;log.Record(DiagnosticEvent.NetworkError);Check(text==log.Read(),"关闭后仍在写入");
                string[] lines=text.Split(new[]{'\r','\n'},StringSplitOptions.RemoveEmptyEntries);
                Check(lines[0] == "飞Q " + typeof(Diagnostics).Assembly.GetName().Version + " / Windows / 本机时间" &&
                    !text.Contains(folder), "诊断头部含额外信息或路径");
                // 用户名可能与版本号或时间片段相同；逐字段校验才能准确判断是否写入身份。
                Check(lines.Skip(1).All(line=>{
                    string[] fields=line.Split(' ');DateTime time;
                    return fields.Length == 3 && DateTime.TryParseExact(fields[0] + " " + fields[1],
                        "yyyy-MM-dd HH:mm:ss.fff", System.Globalization.CultureInfo.InvariantCulture,
                        System.Globalization.DateTimeStyles.None, out time) && fields[2] == DiagnosticEvent.FileStatus.ToString();
                }),"诊断包含时间和固定事件码之外的信息");
                log.Clear();Check(Directory.GetFiles(Path.Combine(folder,"diagnostics")).Length==0&&File.Exists(Path.Combine(folder,"settings.json")),"清除误删设置");
                string export = Path.Combine(folder, "report.txt");
                Check(log.BeginRefresh(RefreshSource.Manual) == null && !log.Export(export) && !File.Exists(export),
                    "默认关闭时启动了计时或导出了空文件");
                settings.DiagnosticsEnabled = true;
                var oldTime = new DateTime(2026, 12, 29, 15, 55, 28, 83, DateTimeKind.Utc);
                File.WriteAllText(Path.Combine(folder, "diagnostics", "previous.log"), oldTime.ToString("O") + " Started");
                var fast = log.BeginRefresh(RefreshSource.Manual);
                fast.Finish();
                log.BeginRefresh(RefreshSource.Timer).Finish();
                var culture = System.Globalization.CultureInfo.InvariantCulture;
                string brief = log.Read();
                Check(brief.Contains(oldTime.ToLocalTime().ToString("yyyy-MM-dd HH:mm:ss.fff", culture) + " Started") &&
                    brief.Contains(fast.Started.ToLocalTime().ToString("yyyy-MM-dd HH:mm:ss.fff", culture) + " [手动刷新] 总耗时 ") &&
                    brief.Contains("正常完成") && !brief.Contains("网卡") && !brief.Contains("定时刷新"), "本机时间或简记格式错误");
                var pending = log.BeginRefresh(RefreshSource.Manual);
                var background = log.BeginRefresh(RefreshSource.NetworkChange);
                pending.Step(RefreshPhase.Scan);
                pending.Error(new IOException("私人路径 " + folder));
                Check(log.Export(export) && File.ReadAllText(export).Contains("出错步骤 网卡扫描 错误码 ") &&
                    !File.ReadAllText(export).Contains(folder), "诊断未提供错误位置或包含异常正文");
                string original = File.ReadAllText(export);
                bool refused = false;
                try { log.Export(export); }
                catch (IOException) { refused = true; }
                Check(refused && File.ReadAllText(export) == original, "导出覆盖了已有文件");
                log.Clear();
                pending.Finish();
                background.Finish();
                Check(log.Read() == lines[0] + Environment.NewLine, "清除后在途记录重新出现");
                settings.DiagnosticsEnabled = false;
                settings.ReceiveFolder=Path.Combine(folder,"received");
                using(SettingsDialog dialog=new SettingsDialog(settings,folder,2425)) {
                    dialog.Show();Application.DoEvents();SettingsTab(dialog,"诊断");ToggleSwitch toggle=Find<ToggleSwitch>(dialog,"记录故障诊断");Check(!toggle.Checked,"诊断开关默认不符");toggle.Checked=true;
                    Check(Button(dialog, "导出诊断记录").Visible, "未显示诊断导出入口");
                    Panel scroll=(Panel)typeof(SettingsDialog).GetField("body",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(dialog);scroll.ScrollControlIntoView(Button(dialog,"清除诊断记录"));Application.DoEvents();Render(dialog,"preview-diagnostics-settings");
                    Button(dialog,"保存").PerformClick();Check(dialog.Value!=null&&dialog.Value.DiagnosticsEnabled,"设置页面未保存诊断开关");dialog.Close();
                }
            });
            test("气泡轮廓：左右尾角镜像且圆角留白", () => {
                Rectangle body = new Rectangle(20, 10, 180, 90);
                MethodInfo shape=typeof(BubbleHistory).GetMethod("BubblePath",BindingFlags.Static|BindingFlags.NonPublic);
                using(var outgoing=(System.Drawing.Drawing2D.GraphicsPath)shape.Invoke(null,new object[]{body,14,7,true}))
                using(var incoming=(System.Drawing.Drawing2D.GraphicsPath)shape.Invoke(null,new object[]{body,14,7,false})) {
                    Check(outgoing.GetBounds().Right>body.Right && incoming.GetBounds().Left<body.Left,"缺少气泡尾角");
                    Check(!outgoing.IsVisible(body.Left,body.Top),"圆角退化成直角");
                    PointF[] right=outgoing.PathPoints,left=incoming.PathPoints;
                    for(int i=0;i<right.Length;i++)Check(Math.Abs(right[i].X+left[i].X-220)<.01F&&Math.Abs(right[i].Y-left[i].Y)<.01F,"尾角未镜像");
                }
            });
            test("消息头像：固定圆形尺寸、贴在气泡外侧且两侧可点击", () => {
                using(Form form=new Form { ClientSize=new Size(620,420) }) using(BubbleHistory history=new BubbleHistory { Dock=DockStyle.Fill }) {
                    form.Controls.Add(history);form.Show();history.SetAvatars("peer","builtin:2","self-device","builtin:3");
                    history.SetRecords(new[] {
                        new ChatRecord { PeerId="peer",Packet=1,Sender="对方",Text="短消息",Time=DateTime.Now },
                        new ChatRecord { PeerId="peer",Packet=2,Sender="我",Text="回复",Time=DateTime.Now.AddSeconds(1),Outgoing=true,State="已送达" }
                    });
                    using(Bitmap preview=new Bitmap(history.Width,history.Height)) history.DrawToBitmap(preview,new Rectangle(Point.Empty,preview.Size));
                    Form saved=form;
                    using(Bitmap image=new Bitmap(saved.Width,saved.Height)) saved.DrawToBitmap(image,new Rectangle(Point.Empty,image.Size));
                    var hits=(List<Tuple<Rectangle,bool>>)typeof(BubbleHistory).GetField("avatarHits",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);
                    int expected=(int)Math.Round(54*history.DeviceDpi/96F);
                    Check(hits.Count==2&&hits.All(hit=>hit.Item1.Width==expected&&hit.Item1.Height==expected),"消息头像不是固定圆形尺寸");
                    Check(hits[0].Item2==false&&hits[0].Item1.Left<hits[0].Item1.Right/2,"对方头像不在最左侧");
                    Check(hits[1].Item2&&hits[1].Item1.Right>history.Width/2,"我方头像不在最右侧");
                    List<bool> clicked=new List<bool>();history.AvatarClicked+=outgoing=>clicked.Add(outgoing);
                    foreach(Tuple<Rectangle,bool> hit in hits) {
                        Point center=new Point(hit.Item1.Left+hit.Item1.Width/2,hit.Item1.Top+hit.Item1.Height/2);
                        typeof(BubbleHistory).GetMethod("OnMouseDown",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(history,new object[]{new MouseEventArgs(MouseButtons.Left,1,center.X,center.Y,0)});
                        typeof(BubbleHistory).GetMethod("OnMouseUp",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(history,new object[]{new MouseEventArgs(MouseButtons.Left,1,center.X,center.Y,0)});
                    }
                    Check(clicked.SequenceEqual(new[]{false,true}),"消息头像点击方向错误");
                    form.Close();
                }
            });
            test("离线会话：重启仍显示联系人、预览和未读，历史与草稿可打开", () =>
            {
                LocalStore store=new LocalStore(Path.Combine(directory,"offline-roster"));int aPort=Port(),bPort=Port();string peerId;
                AppSettings remoteSettings=new AppSettings { Nickname="离线测试联系人" };
                using(LanService remote=new LanService(remoteSettings,bPort,true,"offline-peer"))
                using(LanService local=new LanService(new AppSettings { Nickname="本机",Notifications=false },aPort,true,"offline-local"))
                using(MainForm window=new MainForm(local,store))
                {
                    typeof(MainForm).GetMethod("PrepareNetworkCallbacks",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(window,null);
                    remote.ConfigureSecurity(Path.Combine(directory,"offline-peer-security"),(name,code)=>true);local.ConfigureSecurity(store.Root,(name,code)=>true);remote.Start();local.Start();window.NetworkStarted();remote.Probe(new IPEndPoint(IPAddress.Loopback,aPort));
                    Pump(()=>local.Peers.Count==1&&remote.Peers.Count==1,"联系人发现失败");peerId=local.Peers[0].Id;
                    remote.SendMessage(remote.Peers[0],"离线后仍可找到的历史",null);
                    Pump(()=>Find<ConversationList>(window,"会话列表").Items.Any(i=>i.Preview.Contains("仍可找到")),"新消息未显示");
                    Check(!window.Visible,"初始化网络回调不应抢先显示窗口");window.Show();
                    store.SaveDraft(peerId,"尚未发送的草稿");window.ExitApplication();
                }
                using(LanService restarted=new LanService(store.LoadSettings(),aPort,true,"offline-local"))
                using(MainForm window=new MainForm(restarted,store))
                {
                    restarted.ConfigureSecurity(store.Root,(name,code)=>true);restarted.Start();window.Show();window.NetworkStarted();Application.DoEvents();
                    restarted.HeartbeatIdle=TimeSpan.FromMilliseconds(200);restarted.HeartbeatRetry=TimeSpan.FromMilliseconds(200);restarted.IdleMisses=1;restarted.VerifyMisses=1;
                    ConversationList list=Find<ConversationList>(window,"会话列表");
                    Check(list.Items.Count==1,"重启后离线联系人丢失");Check(!list.Items[0].Peer.Online,"历史联系人被当成在线");
                    Check(list.Items[0].Preview.Contains("仍可找到")&&list.Items[0].Unread==1,"预览/未读没有恢复");
                    window.OpenChat(list.Items[0].Peer);Check(Find<BubbleHistory>(window.ActiveChat,"聊天记录").Text.Contains("仍可找到"),"离线历史无法读取");
                    Check(Find<RichTextBox>(window.ActiveChat,"消息输入框").Text=="尚未发送的草稿","离线草稿无法恢复");
                    Check(store.LoadSettings().Conversations.Single(c=>c.Id==peerId).Unread==0,"打开会话后的已读状态未保存");
                    Peer original=list.Items[0].Peer;
                    remoteSettings.Nickname="重新上线并改名";
                    using(LanService remote=new LanService(remoteSettings,bPort,true,"offline-peer"))
                    {
                        remote.ConfigureSecurity(Path.Combine(directory,"offline-peer-security"),(name,code)=>true);remote.Start();restarted.Refresh();Pump(()=>original.Online&&original.Nickname=="重新上线并改名","历史联系人重连后没有原位更新");
                        Pump(()=>Find<Label>(window.ActiveChat,"聊天联系人昵称").Text=="重新上线并改名"&&Find<Label>(window.ActiveChat,"聊天联系人状态").Text=="在线 · TLS 加密","重连后的聊天抬头未刷新");
                        Check(Find<ConversationList>(window,"会话列表").Items.Count==1,"重连产生重复联系人");
                    }
                    Pump(()=>!original.Online&&Find<Label>(window.ActiveChat,"聊天联系人状态").Text=="离线 · TLS 加密","退出后状态未刷新");
                    Render(window,"preview-offline-history");window.ExitApplication();
                }
            });
            test("开机自启动：设置开关、取消不生效、托盘启动与恢复", () =>
            {
                LocalStore store=new LocalStore(Path.Combine(directory,"startup-ui"));
                AppSettings settings=new AppSettings { Nickname="自启动测试",Notifications=false,ReceiveFolder=Path.Combine(directory,"startup-received") };store.SaveSettings(settings);
                int port=Port();WindowsStartup startup=new WindowsStartup(Path.Combine(directory,"startup-links"),typeof(MainForm).Assembly.Location,store.Root,port,true);
                using(LanService node=new LanService(settings,port,true,"startup-ui"))
                using(MainForm window=new MainForm(node,store,startup,true))
                {
                    node.Start();window.NetworkStarted();window.Show();Application.DoEvents();
                    Check(!window.Visible&&window.IsHandleCreated,"自启动应隐藏主窗但保留消息句柄");
                    NotifyIcon tray=(NotifyIcon)typeof(MainForm).GetField("tray",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(window);
                    typeof(NotifyIcon).GetMethod("OnDoubleClick",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(tray,new object[]{EventArgs.Empty});Application.DoEvents();Check(window.Visible,"托盘双击无法恢复窗口");
                    foreach(bool enable in new[]{true,false})
                    {
                        MenuDialog<SettingsDialog>(()=>Find<Button>(window,"菜单").PerformClick(),"设置",dialog=>{
                            ToggleSwitch toggle=Find<ToggleSwitch>(dialog,"开机自启动");Check(toggle.Enabled,"真实启动项适配器下开关不可用");toggle.Checked=enable;
                            if(enable)Render(dialog,"preview-startup-settings");Button(dialog,"保存").PerformClick();
                        });
                        Check(startup.IsEnabled==enable&&store.LoadSettings().StartWithWindows==enable,"设置开关未实际写入/移除启动项");
                        if(enable) {
                            MenuDialog<SettingsDialog>(()=>Find<Button>(window,"菜单").PerformClick(),"设置",dialog=>{Find<ToggleSwitch>(dialog,"开机自启动").Checked=false;Button(dialog,"取消").PerformClick();});
                            Check(startup.IsEnabled&&store.LoadSettings().StartWithWindows,"取消设置仍改变了启动项");
                        }
                    }
                    window.ExitApplication();
                }
            });
            Application.EnableVisualStyles();
            test("窗口持久化：自动保存尺寸位置、重启最大化、托盘与屏幕越界恢复", () =>
            {
                LocalStore placementStore = new LocalStore(Path.Combine(directory, "window-placement"));
                AppSettings settings = new AppSettings { Nickname = "窗口测试", Notifications = false };
                Rectangle area = Screen.PrimaryScreen.WorkingArea;
                Rectangle wanted = new Rectangle(area.Left + 12, area.Top + 12, Math.Min(960, area.Width - 24), Math.Min(640, area.Height - 24));
                using (LanService node = new LanService(settings, Port(), true, "window-test"))
                using (MainForm window = new MainForm(node, placementStore))
                {
                    window.Show(); Application.DoEvents(); window.Bounds = wanted;
                    Pump(() => placementStore.LoadSettings().Window != null && placementStore.LoadSettings().Window.Width == wanted.Width, "移动缩放没有自动落盘");
                    WindowPlacement saved = placementStore.LoadSettings().Window;
                    Check(saved.X == wanted.X && saved.Y == wanted.Y && saved.Height == wanted.Height, "窗口位置或高度未保存");
                    window.WindowState = FormWindowState.Maximized; Application.DoEvents();
                    window.WindowState = FormWindowState.Minimized; Application.DoEvents(); window.Close();
                    Check(placementStore.LoadSettings().Window.Maximized, "最小化/托盘覆盖了最大化状态");
                    window.ExitApplication();
                }
                using (LanService node = new LanService(placementStore.LoadSettings(), Port(), true, "window-restored"))
                using (MainForm window = new MainForm(node, placementStore))
                {
                    window.Show(); Application.DoEvents(); Check(window.WindowState == FormWindowState.Maximized, "重启未恢复最大化");
                    window.WindowState = FormWindowState.Normal; Application.DoEvents(); Check(window.Bounds == wanted, "重启后普通窗口尺寸丢失：actual="+window.Bounds+" wanted="+wanted); window.ExitApplication();
                }
                settings.Window = new WindowPlacement { X = 90000, Y = 90000, Width = 1200, Height = 800 };
                using (LanService node = new LanService(settings, Port(), true, "window-offscreen"))
                using (MainForm window = new MainForm(node, placementStore))
                { window.Show(); Application.DoEvents(); Check(Screen.FromControl(window).WorkingArea.Contains(window.Bounds), "窗口仍在显示器外"); window.ExitApplication(); }
            });
            PersistentIncomingWorkflow(directory, test);
            ReceiveWorkflow(directory, test);
            int portA = Port(), portB = Port(); while (portA == portB) portB = Port();
            LocalStore storeA = new LocalStore(Path.Combine(directory, "ui-a")), storeB = new LocalStore(Path.Combine(directory, "ui-b"));
            using (LanService a = new LanService(new AppSettings { Nickname = "测试节点 A", Group = "界面验证", Signature = "仅回环测试，不连接真实局域网", Notifications = false, AutoReceiveFiles = false, ReceiveFolder = Path.Combine(directory, "received-a") }, portA, true, "ui-a"))
            using (LanService b = new LanService(new AppSettings { Nickname = "测试节点 B", Group = "界面验证", Notifications = false, AutoReceiveFiles = false, ReceiveFolder = Path.Combine(directory, "received-b") }, portB, true, "ui-b"))
            using (MainForm mainA = new MainForm(a, storeA))
            using (MainForm mainB = new MainForm(b, storeB))
            {
                mainA.Text += " · 自动化验证"; mainB.Text += " · 自动化验证";
                a.ConfigureSecurity(storeA.Root,(name,code)=>true);b.ConfigureSecurity(storeB.Root,(name,code)=>true);a.Start(); b.Start(); mainA.Show(); mainB.Show(); mainA.NetworkStarted(); mainB.NetworkStarted();
                ChatForm chatA = null, chatB = null;
                List<ToolStripDropDown> ownedMenus = new List<ToolStripDropDown>();
                try
                {
                    test("自绘 UI：会话列表、空状态与统一控件样式", () =>
                    {
                        Render(mainA, "preview-empty"); a.Probe(new IPEndPoint(IPAddress.Loopback, portB));
                        Pump(() => Find<ConversationList>(mainA, "会话列表").Items.Count == 1, "联系人未呈现");
                        ConversationList list = Find<ConversationList>(mainA, "会话列表"); Check(list.Items[0].Peer.Nickname == "测试节点 B", "联系人显示不正确");
                        Check(!All(mainA).Any(c => c is TreeView || c is TabControl), "统一界面残留原生树或标签页");
                        Check(All(mainA).OfType<Button>().All(c => c is RoundedButton), "按钮未统一自绘");
                        Render(mainA, "preview-main");
                    });
                    a.Probe(new IPEndPoint(IPAddress.Loopback,portB));
                    Pump(()=>Find<ConversationList>(mainA,"会话列表").Items.Count==1 && b.Peers.Any(p=>p.Login=="ui-a"),"设置同步夹具未发现双端节点");
                    test("原生 UI：搜索过滤与恢复", () =>
                    {
                        TextBox search = Find<TextBox>(mainA, "查找联系人"); search.Text = "不存在的联系人";
                        Check(Find<ConversationList>(mainA, "会话列表").Items.Count == 0, "筛选未生效");
                        search.Clear(); Check(Find<ConversationList>(mainA, "会话列表").Items.Count == 1, "清空搜索未恢复");
                    });
                    test("自绘 UI：会话列表点击进入统一主窗口", () =>
                    {
                        ConversationList list = Find<ConversationList>(mainA, "会话列表");
                        // 控件级测试触发真实事件处理器，不替代系统鼠标命中测试。
                        typeof(ConversationList).GetMethod("OnMouseDown", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(list, new object[] { new MouseEventArgs(MouseButtons.Left, 1, 40, 40, 0) });
                        chatA = mainA.ActiveChat;
                        Check(chatA.Visible && Find<RichTextBox>(chatA, "消息输入框").CanFocus, "聊天窗口或输入框不可用");
                        Check(!chatA.TopLevel && chatA.Parent != null, "聊天没有嵌入主窗口");
                        mainB.OpenChat(b.Peers.Single(p => p.Login == "ui-a")); chatB = mainB.ActiveChat;
                    });
                    mainA.OpenChat(a.Peers.Single(p=>p.Login=="ui-b"));
                    mainB.OpenChat(b.Peers.Single(p=>p.Login=="ui-a"));
                    chatA=mainA.ActiveChat; chatB=mainB.ActiveChat;
                    if (chatA != null && chatB != null)
                    {
                        test("Emoji 默认头像：双端映射向量、24 枚彩色资源及改名稳定", () =>
                        {
                            Check(EmojiAvatars.Count==24,"内置头像数量错误");
                            using(Stream stream=typeof(EmojiAvatars).Assembly.GetManifestResourceStream("FeiqLight.Avatars.png")) using(Bitmap atlas=new Bitmap(stream)) {
                                Check(atlas.Width==480&&atlas.Height==320,"图集尺寸错误");
                                for(int y=0;y<atlas.Height;y++)for(int x=0;x<atlas.Width;x++)if(x%80<4||x%80>=76||y%80<4||y%80>=76)Check(atlas.GetPixel(x,y).A==0,"头像透明隔离边丢失，缩放会串色");
                            }
                            string[] identities={"","127.0.0.1:2425/ghost","127.0.0.1:2425/alien","192.168.1.8:2425/测试😀"};
                            int[] expected={0,18,2,17};
                            for(int i=0;i<identities.Length;i++)Check(EmojiAvatars.Index(identities[i])==expected[i],"双端头像映射不一致："+i);
                            Check(EmojiAvatars.Index(null)==0,"空身份没有固定默认头像");
                            foreach(bool dark in new[]{false,true}) {
                                Theme.Change(dark,"blue");
                                using(Bitmap gallery=new Bitmap(720,480)) using(Graphics g=Graphics.FromImage(gallery)) {
                                    g.Clear(Theme.Surface);
                                    for(int i=0;i<24;i++) {
                                        string identity=((char)('0'+i)).ToString();Check(EmojiAvatars.Index(identity)==i,"图集顺序错误");
                                        using(Bitmap image=Theme.ContactAvatar(72,identity,i%2==0)) {
                                            var colors=new HashSet<int>();
                                            for(int y=24;y<64;y++)for(int x=24;x<64;x++)colors.Add(image.GetPixel(x,y).ToArgb());
                                            Check(colors.Count>12,"头像是空白或单色："+i);
                                            Check(image.GetPixel(0,0).A==0,"头像透明边距丢失");
                                            g.DrawImageUnscaled(image,i%6*120+16,i/6*120+5);
                                        }
                                        TextRenderer.DrawText(g,EmojiAvatars.Description(identity),Theme.Small,new Rectangle(i%6*120,i/6*120+94,120,22),Theme.Ink,TextFormatFlags.HorizontalCenter|TextFormatFlags.NoPrefix);
                                    }
                                    gallery.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory,"preview-emoji-avatars-"+(dark?"dark":"light")+".png"),ImageFormat.Png);
                                }
                            }
                            Theme.Change(false,"blue");
                            Peer contact=a.Peers.Single(p=>p.Login=="ui-b");PictureBox portrait=Find<PictureBox>(chatA,"聊天联系人头像");
                            string note=contact.Note,nickname=contact.Nickname;Image original=portrait.Image;
                            try {
                                contact.Note="刚改的备注";contact.Nickname="另一个昵称";chatA.RefreshPeer();
                                Check(Object.ReferenceEquals(original,portrait.Image),"改昵称/备注重新分配了头像");
                                using(Bitmap expectedImage=Theme.ContactAvatar(46,contact.Id,contact.Online)) {
                                    Bitmap actual=(Bitmap)portrait.Image;
                                    for(int y=0;y<actual.Height;y++)for(int x=0;x<actual.Width;x++)Check(actual.GetPixel(x,y)==expectedImage.GetPixel(x,y),"聊天标题未按身份渲染");
                                }
                            } finally {contact.Note=note;contact.Nickname=nickname;chatA.RefreshPeer();}
                        });
                        test("在线头像：绿点标记、离线还原与聊天标题即时更新", () =>
                        {
                            foreach(int size in new[]{46,52,78,104}) using(Bitmap offline=Theme.ContactAvatar(size,"头像",false)) using(Bitmap online=Theme.ContactAvatar(size,"头像",true))
                            {
                                Check(offline.GetPixel(size/2,size/2)==online.GetPixel(size/2,size/2),"在线标记改变了头像中心");
                                int halo=Theme.AvatarHalo(size),center=online.Width/2;
                                // 在线标记是头像右下角的绿色圆点；离线头像同一位置不能出现标记。
                                int dot=(int)Math.Max(9F,size*.3F),markX=halo+size-(int)(dot*.36F),markY=halo+size-(int)(dot*.36F);
                                Check(online.GetPixel(markX,markY).G>online.GetPixel(markX,markY).R+40,"在线头像没有绿点标记");
                                Check(offline.GetPixel(markX,markY).G<=offline.GetPixel(markX,markY).R+40,"离线头像仍带在线标记");
                                for(int y=0;y<offline.Height;y++)for(int x=0;x<offline.Width;x++)if(offline.GetPixel(x,y).A==255&&(x<halo+size-dot||y<halo+size-dot))Check(offline.GetPixel(x,y)==online.GetPixel(x,y),"在线标记染色了头像内部");
                                Check(online.GetPixel(0,0).A==0&&offline.GetPixel(center,halo/2).A==0,"头像外留白被填满");
                            }
                            Peer contact=a.Peers.Single(p=>p.Login=="ui-b"); PictureBox portrait=Find<PictureBox>(chatA,"聊天联系人头像");
                            try {
                                contact.Online=false;chatA.RefreshPeer();Image offline=portrait.Image;
                                Check(portrait.AccessibleDescription=="离线","离线标记未更新");
                                contact.Online=true;chatA.RefreshPeer();Check(!Object.ReferenceEquals(offline,portrait.Image)&&portrait.AccessibleDescription=="在线","上线未刷新头像");
                                Image online=portrait.Image;chatA.RefreshPeer();Check(Object.ReferenceEquals(online,portrait.Image),"未变化的头像仍反复创建位图");
                                foreach(bool dark in new[]{false,true}) {
                                    Theme.Change(dark,"purple");
                                    using(Bitmap preview=new Bitmap(380,140)) using(Graphics g=Graphics.FromImage(preview)) {
                                        g.Clear(Theme.Surface);
                                        for(int i=0;i<2;i++) {using(Bitmap image=Theme.ContactAvatar(64,"联系人",i==0))g.DrawImageUnscaled(image,50+i*180-Theme.AvatarHalo(64),20-Theme.AvatarHalo(64));TextRenderer.DrawText(g,i==0?"在线":"离线",Theme.Body,new Point(64+i*180,100),Theme.Ink);}
                                        preview.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory,"preview-presence-"+(dark?"dark":"light")+".png"),ImageFormat.Png);
                                    }
                                }
                            } finally {contact.Online=true;chatA.RefreshPeer();Theme.Change(false,"blue");}
                        });
                        test("聊天菜单：语义图标、字号单选、鼠标键盘和明暗渲染", () =>
                        {
                            int original=a.Settings.ChatFontSize;
                            try {
                                foreach(bool dark in new[]{false,true}) {
                                    Theme.Change(dark,"blue");Find<Button>(chatA,"会话菜单").PerformClick();ContextMenuStrip menu=(ContextMenuStrip)OpenMenu();
                                    var actions=menu.Items.OfType<ToolStripMenuItem>().ToArray();var glyphs=actions.Select(i=>Theme.MenuGlyph(i.Text)).ToArray();
                                    Check(glyphs.Length==11&&glyphs.All(s=>s.Length>0&&s!="more"),"聊天菜单图标缺失");
                                    Check(actions[0].Text=="设置备注"&&actions[1].Text.Contains("置顶") &&
                                        !actions.Any(i=>i.Text.Contains("聊天记录")),"备注置顶未居前或聊天记录仍重复出现在菜单");
                                    Check(actions.Any(i=>i.Text=="剪贴板同步"&&i.Tag as string=="switch" &&
                                        Theme.MenuGlyph(i.Text)=="paste")&&!actions.Any(i=>i.Text=="媒体、文件与链接"),"同步开关、图标或合并分类入口不正确");
                                    Check(actions.Any(i=>i.Text=="发送文件夹"&&Theme.MenuGlyph(i.Text)=="folder"),"缺少发送文件夹入口或图标");
                                    Check(actions.Any(i=>i.Text=="浏览共享文件"&&Theme.MenuGlyph(i.Text)=="folder"),"缺少共享文件入口或图标");
                                    Check(actions.Any(i=>i.Text=="控制 Android 手机"&&Theme.MenuGlyph(i.Text)=="monitor"),"缺少手机远控入口或图标");
                                    Check(menu.Items.OfType<ToolStripSeparator>().Count()==3&&menu.Width>=220,"菜单分组或宽度未生效");CheckMenuText(menu,"preview-chat-menu-text-"+(dark?"dark":"light"));
                                    ToolStripMenuItem font=actions.Single(i=>i.Text=="字号");font.ShowDropDown();Application.DoEvents();
                                    ToolStripDropDown sizes=font.DropDown;var options=sizes.Items.OfType<ToolStripMenuItem>().ToArray();
                                    Check(options.All(i=>Theme.MenuGlyph(i.Text)=="")&&options.Count(i=>i.Checked)==1,"字号菜单有装饰图标或单选标记错误");
                                    Check(options.Single(i=>i.Checked).Text==a.Settings.ChatFontSize.ToString(),"当前字号标错");
                                    Rectangle bounds=Rectangle.Union(menu.Bounds,sizes.Bounds);
                                    using(Bitmap preview=new Bitmap(bounds.Width,bounds.Height)) {
                                        using(Graphics g=Graphics.FromImage(preview)) g.Clear(Theme.Ice);
                                        menu.DrawToBitmap(preview,new Rectangle(menu.Left-bounds.Left,menu.Top-bounds.Top,menu.Width,menu.Height));
                                        sizes.DrawToBitmap(preview,new Rectangle(sizes.Left-bounds.Left,sizes.Top-bounds.Top,sizes.Width,sizes.Height));
                                        preview.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory,"preview-chat-menu-"+(dark?"dark":"light")+".png"),ImageFormat.Png);
                                    }
                                    if(!dark) ClickMenu(sizes,"11");else {options.Single(i=>i.Text=="15").Select();MenuKey(sizes,Keys.Enter);}
                                    Check(a.Settings.ChatFontSize==(dark?15:11),"字号鼠标或键盘选择没有生效");
                                    Check(storeA.LoadSettings().ChatFontSize==a.Settings.ChatFontSize,"字号未持久化");
                                    menu.Close();
                                }
                                Peer contact=a.Peers.Single(p=>p.Login=="ui-b");
                                Find<Button>(chatA,"会话菜单").PerformClick();ContextMenuStrip syncMenu=(ContextMenuStrip)OpenMenu();
                                Action<bool> clickSync=accept=>{
                                    var timer=new System.Windows.Forms.Timer{Interval=25};
                                    timer.Tick+=delegate {
                                        ConfirmDialog confirm=Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault(f=>f.Text=="开启剪贴板同步");
                                        if(confirm!=null){timer.Stop();Button(confirm,accept?"确认信任":"取消").PerformClick();}
                                    };
                                    timer.Start();
                                    try{ClickMenu(syncMenu,"剪贴板同步");}finally{timer.Stop();timer.Dispose();}
                                };
                                clickSync(false);Check(!a.ClipboardSyncEnabled(contact),"取消确认仍开启了剪贴板同步");
                                Find<Button>(chatA,"会话菜单").PerformClick();syncMenu=(ContextMenuStrip)OpenMenu();
                                clickSync(true);Pump(()=>a.ClipboardSyncEnabled(contact),"确认信任后未开启剪贴板同步");
                                Find<Button>(chatA,"会话菜单").PerformClick();syncMenu=(ContextMenuStrip)OpenMenu();
                                Check(syncMenu.Items.OfType<ToolStripMenuItem>().Single(i=>i.Text=="剪贴板同步").Checked,"开启后菜单开关状态未同步");
                                ClickMenu(syncMenu,"剪贴板同步");Check(!a.ClipboardSyncEnabled(contact),"关闭剪贴板同步未立即生效");
                                using(var settingsDialog=new SettingsDialog(new AppSettings{AllowLanClipboardPush=true},"127.0.0.1",a.Port,false,false,SettingsPage.General,null,null,null)){
                                    settingsDialog.Show();Application.DoEvents();
                                    Check(!All(settingsDialog).OfType<ToggleSwitch>().Any(s=>s.Text.Contains("允许已信任设备推送")),"设置页仍显示重复的剪贴板允许推送开关");
                                    settingsDialog.Close();
                                }
                            } finally {typeof(MainForm).GetMethod("SetChatFontSize",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(mainA,new object[]{original});Theme.Change(false,"blue");}
                        });
                        test("输入菜单：复制、剪切、纯文本粘贴、全选、删除、撤销与菜单复用", () =>
                        {
                            RichTextBox editor = Find<RichTextBox>(chatA, "消息输入框"); ContextMenuStrip menu = editor.ContextMenuStrip; Check(menu != null, "输入框未配置菜单"); ownedMenus.Add(menu);
                            IDataObject clipboard=CaptureClipboard();
                            try
                            {
                                editor.Text = "剪切文本"; editor.Select(0, 2); menu.Show(editor, new Point(2, 2)); CheckMenuText(menu, "preview-edit-menu"); ClickMenu(menu, "复制"); Check(Clipboard.GetText() == "剪切", "复制选区失败");
                                menu.Show(editor, new Point(2, 2)); ClickMenu(menu, "剪切"); Check(editor.Text == "文本", "剪切失败");
                                menu.Show(editor, new Point(2, 2)); ClickMenu(menu, "粘贴"); Check(editor.Text == "剪切文本", "粘贴失败");
                                menu.Show(editor, new Point(2, 2)); ClickMenu(menu, "全选"); Check(editor.SelectionLength == editor.TextLength, "全选失败");
                                menu.Show(editor, new Point(2, 2)); ClickMenu(menu, "删除"); Check(editor.TextLength == 0, "删除失败");
                                menu.Show(editor, new Point(2, 2)); Check(menu.Items[0].Enabled, "撤销状态未启用"); ClickMenu(menu, "撤销"); Check(editor.Text == "剪切文本", "撤销失败");
                                Clipboard.SetText("纯文本😊"); editor.SelectAll(); typeof(Control).GetMethod("OnKeyDown", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(editor, new object[] { new KeyEventArgs(Keys.Control | Keys.V) }); Check(editor.Text == "纯文本😊", "Ctrl+V 未按纯文本粘贴");
                                editor.ReadOnly = true; editor.Select(0, 0); menu.Show(editor, new Point(2, 2)); Check(!menu.Items.Cast<ToolStripItem>().Single(i => i.Text == "粘贴").Enabled && !menu.Items.Cast<ToolStripItem>().Single(i => i.Text == "复制").Enabled, "只读/空选区菜单状态错误"); menu.Close();
                                Check(!menu.IsDisposed && Object.ReferenceEquals(menu, editor.ContextMenuStrip), "输入菜单提前释放或未复用");
                                TextBox search = Find<TextBox>(mainA, "查找联系人"); Check(search.ContextMenuStrip != null, "搜索输入未统一菜单");
                            }
                            finally { editor.ReadOnly = false; editor.Clear(); chatA.SaveDraft(); if (clipboard != null) Clipboard.SetDataObject(clipboard, true,25,100); else Clipboard.Clear(); }
                        });
                        test("原生 UI：发送按钮到远端记录、ACK、历史持久化", () =>
                        {
                            const string text = "你好，飞Q！这是一条真实的回环测试消息。\n中文、换行与表情 😊 都能正常收发。";
                            Find<RichTextBox>(chatA, "消息输入框").Text = text; Find<Button>(chatA, "发送消息").PerformClick();
                            Pump(() => Find<BubbleHistory>(chatB, "聊天记录").Text.Contains(text), "远端界面未出现消息");
                            Pump(() => Find<BubbleHistory>(chatA, "聊天记录").HasDelivery("已送达"), "发送方未显示已送达");
                            Pump(()=>Find<Button>(chatA,"发送消息").Enabled,"发送动作未结束");Check(Find<RichTextBox>(chatA, "消息输入框").TextLength == 0, "发送后未清空输入");
                            Check(storeB.History(b.Peers.Single(p => p.Login == "ui-a").Id, 10).Single().Text == text, "收到的消息未保存");
                            Render(mainA, "preview-chat"); Render(mainB, "preview-received");
                        });
                        test("转发：目标选择、真实文本送达和目标草稿保护", () =>
                        {
                            RichTextBox editor = Find<RichTextBox>(chatA, "消息输入框"); editor.Text = "转发不能清空这份草稿";
                            Exception failure = null;
                            using (System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 100 })
                            {
                                timer.Tick += delegate { ForwardDialog dialog = Application.OpenForms.OfType<ForwardDialog>().FirstOrDefault(); if (dialog == null) return; timer.Stop();
                                    try { All(dialog).OfType<ListBox>().Single().SelectedIndex = 0; Render(dialog, "preview-forward"); Button(dialog, "确认转发").PerformClick(); }
                                    catch (Exception e) { failure = e; dialog.Close(); } };
                                timer.Start(); typeof(MainForm).GetMethod("Forward", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(mainA, new object[] { new ChatRecord { Text = "转发回环验证 😊\n保留换行", Sender = "来源", State = "已收到" } });
                            }
                            if (failure != null) throw failure;
                            Pump(() => Find<BubbleHistory>(chatB, "聊天记录").Text.Contains("转发回环验证"), "转发未送到远端");
                            Pump(()=>Find<Button>(chatA,"发送消息").Enabled,"转发动作未结束");
                            Check(editor.Text == "转发不能清空这份草稿", "转发清空了草稿"); editor.Clear(); chatA.SaveDraft();
                        });
                        test("转发：部分附件拒绝、同名避让后正文正确及普通文本不误判", () =>
                        {
                            string local = Path.Combine(directory,"转发(1).txt"); File.WriteAllText(local,"内容");
                            ChatRecord record = new ChatRecord { Text="正文\n[文件] 原名.txt、另一个.txt",HasAttachments=true,AttachmentNames=new[]{"原名.txt","另一个.txt"},LocalFiles=new[]{local} };
                            bool rejected=false;try{record.ForwardText();}catch(InvalidOperationException){rejected=true;}Check(rejected,"部分接收被当作完整转发");
                            record.AttachmentNames=new[]{"原名.txt"};record.Text="正文\n[文件] 原名.txt";Check(record.ForwardText()=="正文","同名改名后泄漏附件展示标签");
                            Check(new ChatRecord{Text="普通正文 [文件] 不是真附件"}.ForwardText()=="普通正文 [文件] 不是真附件","普通正文被修改");
                        });
                        test("原生 UI：Enter 事件发送与空消息防护", () =>
                        {
                            Pump(()=>Find<Button>(chatB,"发送消息").Enabled,"前一个发送动作未结束");
                            RichTextBox editor = Find<RichTextBox>(chatB, "消息输入框"); editor.Text = "收到！发送确认与本地记录也都正常。";
                            typeof(Control).GetMethod("OnKeyDown", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(editor, new object[] { new KeyEventArgs(Keys.Enter) });
                            Pump(() => Find<BubbleHistory>(chatA, "聊天记录").Text.Contains("收到！"), "Enter 未触发发送");
                            Pump(()=>Find<Button>(chatB,"发送消息").Enabled,"Enter 发送动作未结束");Check(editor.TextLength==0,"Enter 发送后草稿未清空");
                            int length = Find<BubbleHistory>(chatB, "聊天记录").TextLength; Find<Button>(chatB, "发送消息").PerformClick();
                            Check(Find<BubbleHistory>(chatB, "聊天记录").TextLength == length, "空消息被发送");
                            Render(mainA, "preview-chat");
                        });
                        test("滚动：浏览旧消息后发送跳到最新，收到消息不抢位置", () => {
                            BubbleHistory history=Find<BubbleHistory>(chatA,"聊天记录");
                            for(int i=0;i<40;i++) history.Append(new ChatRecord {Packet=100000+i,Text="滚动测试记录 "+i,Sender="测试",State="已收到",Time=DateTime.Now});
                            history.AutoScrollPosition=Point.Empty;history.Append(new ChatRecord {Packet=200000,Text="收到消息不抢位置",Sender="测试",State="已收到"});Check(history.AutoScrollPosition.Y==0,"收到消息强制滚动");
                            Find<RichTextBox>(chatA,"消息输入框").Text="发送后跳到最新";Find<Button>(chatA,"发送消息").PerformClick();Pump(()=>Find<Button>(chatA,"发送消息").Enabled,"发送动作未结束");
                            Check(-history.AutoScrollPosition.Y+history.ClientSize.Height>=history.AutoScrollMinSize.Height-4,"发送后没有滚到最新");
                        });
                        test("原生 UI：最小尺寸布局与关闭后恢复会话", () =>
                        {
                            mainA.Size = mainA.MinimumSize; Application.DoEvents(); Render(mainA, "preview-chat-minimum");
                            Check(Find<Button>(chatA, "发送消息").Bounds.Width >= 38, "最小尺寸下发送按钮丢失");
                            foreach (Button button in All(mainA).OfType<Button>().Where(c => c.Visible)) Check(button.Parent.ClientRectangle.Contains(button.Bounds), "按钮超出容器：" + button.Text);
                            chatA.Close(); Check(!chatA.Visible && !chatA.IsDisposed, "关闭没有收起会话");
                            mainA.OpenChat(a.Peers.Single(p => p.Login == "ui-b")); Check(chatA.Visible, "无法重新打开会话");
                        });
                        test("窗口缩放：连续 80 次、独立双缓冲与最大化恢复", () =>
                        {
                            int regions = 0; EventHandler changed = delegate { regions++; }; mainA.RegionChanged += changed;
                            try
                            {
                                Check((GetWindowLong(mainA.Handle, -20) & 0x02000000) == 0, "主窗口仍强制整树合成");
                                for (int i = 0; i < 80; i++) { mainA.Size = new Size(880 + i % 16 * 18, 580 + i % 10 * 17); Application.DoEvents(); mainA.Update(); }
                                Check(regions == 0 && mainA.Region == null, "缩放仍然重建裁剪区域");
                                mainA.WindowState = FormWindowState.Maximized; Application.DoEvents(); mainA.WindowState = FormWindowState.Normal; mainA.Size = new Size(1120, 760); Application.DoEvents();
                                Check(Find<RichTextBox>(chatA, "消息输入框").CanFocus && Find<BubbleHistory>(chatA, "聊天记录").TextLength > 0, "缩放后输入或记录异常");
                                foreach (Button button in All(mainA).OfType<Button>().Where(c => c.Visible)) Check(button.Parent.ClientRectangle.Contains(button.Bounds), "缩放后按钮越界：" + button.Text);
                                Render(mainA, "preview-resized");
                            }
                            finally { mainA.RegionChanged -= changed; }
                        });
                        test("遮挡恢复：对端断开/重连、输入、菜单、最小化与真实重绘", () =>
                        {
                            RichTextBox input=Find<RichTextBox>(chatA,"消息输入框"); string draft=input.Text;
                            int paints=0; PaintEventHandler painted=delegate { paints++; };
                            mainA.Paint+=painted;
                            try
                            {
                                mainA.Activate(); Application.DoEvents();
                                for(int i=0;i<4;i++)
                                {
                                    int transientPort=Port();
                                    using(LanService transient=new LanService(new AppSettings { Notifications=false },transientPort,true,"occlusion-peer"))
                                    using(Form cover=new Form { StartPosition=FormStartPosition.Manual,Bounds=mainA.Bounds,BackColor=Color.DarkSlateGray,ShowInTaskbar=false })
                                    {
                                        transient.Start();transient.Probe(new IPEndPoint(IPAddress.Loopback,portA));
                                        Pump(()=>a.Peers.Any(p=>p.Login=="occlusion-peer"&&p.Online),"遮挡前临时联系人未上线");
                                        cover.Show(); cover.BringToFront(); Application.DoEvents();
                                        transient.Dispose();
                                        Pump(()=>a.Peers.Where(p=>p.Login=="occlusion-peer").All(p=>!p.Online),"遮挡期间未处理对端退出");
                                        using(LanService restored=new LanService(new AppSettings { Notifications=false },transientPort,true,"occlusion-peer"))
                                        {
                                            restored.Start();a.Refresh();
                                            Pump(()=>a.Peers.Any(p=>p.Login=="occlusion-peer"&&p.Online),"遮挡期间未自动找回重启节点");
                                        }
                                        input.Text="遮挡期间编辑 "+i; Application.DoEvents(); cover.Close();
                                    }
                                    mainA.Activate(); mainA.Invalidate(true); mainA.Update(); Application.DoEvents();
                                    Check(input.Text=="遮挡期间编辑 "+i,"遮挡后输入丢失");
                                    input.ContextMenuStrip.Show(input,new Point(8,8)); Application.DoEvents(); Check(OpenMenu().Visible,"遮挡后菜单失效"); MenuKey(OpenMenu(),Keys.Escape);
                                    mainA.WindowState=FormWindowState.Minimized; Application.DoEvents(); mainA.WindowState=FormWindowState.Normal; Application.DoEvents();
                                }
                                Check(paints>=4,"恢复后没有发生绘制"); a.Refresh();
                                Pump(()=>a.Peers.Any(p=>p.Login=="ui-b"&&p.Online),"遮挡后网络失效");
                                Render(mainA,"preview-occlusion-restored");
                                Check(storeA.LoadSettings().KnownPeers.Contains("127.0.0.1:"+portB),"真实发现的地址未持久化");
                            }
                            finally { input.Text=draft; mainA.Paint-=painted; }
                        });
                        test("菜单视觉：明暗主题、图标留白、快捷键、危险操作与键盘关闭", () =>
                        {
                            try
                            {
                                foreach(bool dark in new[]{false,true})
                                {
                                    Theme.Change(dark,"purple");
                                    using(ContextMenuStrip menu=Theme.Menu())
                                    {
                                        menu.Items.Add(new ToolStripMenuItem("复制消息") { ShortcutKeyDisplayString="Ctrl+C" });
                                        menu.Items.Add("转发");
                                        menu.Items.Add("打开文件所在目录");
                                        menu.Items.Add(new ToolStripSeparator());
                                        menu.Items.Add("删除");
                                        menu.Show(mainA,new Point(70,90));menu.Items[1].Select();Application.DoEvents();
                                        Check(menu.ShowImageMargin&&menu.Items[0].Padding.Vertical>=14,"菜单缺少图标留白或垂直间距");CheckMenuText(menu,"preview-menu-text-"+(dark?"dark":"light"));
                                        using(Bitmap bitmap=new Bitmap(menu.Width,menu.Height)) {menu.DrawToBitmap(bitmap,new Rectangle(Point.Empty,menu.Size));bitmap.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory,"preview-menu-"+(dark?"dark":"light")+".png"),ImageFormat.Png);}
                                        MenuKey(menu,Keys.Escape);Check(!menu.Visible,"菜单无法键盘关闭");
                                    }
                                }
                            }
                            finally { Theme.Change(false,"blue"); }
                        });
                        test("自绘 UI：未读筛选、会话草稿保存与恢复", () =>
                        {
                            RichTextBox input = Find<RichTextBox>(chatA, "消息输入框"); input.Text = "尚未发送的草稿"; chatA.Close();
                            Check(storeA.LoadDraft(a.Peers.Single(p => p.Login == "ui-b").Id) == input.Text, "草稿没有持久化");
                            b.SendMessage(b.Peers.Single(p => p.Login == "ui-a"), "未读筛选验证", null);
                            Pump(() => Find<ConversationList>(mainA, "会话列表").Items.Any(i => i.Unread > 0), "未读数没有更新");
                            Button(mainA, "未读").PerformClick(); Check(Find<ConversationList>(mainA, "会话列表").Items.Count == 1, "未读筛选丢失会话");
                            Find<ConversationList>(mainA, "会话列表").ActivatePeer(0); Check(mainA.ActiveChat == chatA && input.Text == "尚未发送的草稿", "重新打开会话丢失草稿");
                            Check(Find<ConversationList>(mainA, "会话列表").Items.Count == 0, "打开会话后未清除未读");
                            Button(mainA, "全部").PerformClick(); input.Clear(); chatA.SaveDraft(); Check(storeA.LoadDraft(a.Peers.Single(p => p.Login == "ui-b").Id) == "", "空草稿未清理");
                        });
                        test("自绘 UI：聊天无附件抽屉、传输任务拒绝与最小窗口布局", () =>
                        {
                            string file = Path.Combine(directory, "界面附件.txt"); File.WriteAllText(file, "仅用于界面附件验证");
                            b.SendMessage(b.Peers.Single(p => p.Login == "ui-a"), "附件", new[] { file });
                            Pump(()=>chatA.PendingFileCount==1,"附件没有进入内部接收队列");Check(!All(chatA).Any(control=>control.AccessibleName=="收到的文件列表"||control.AccessibleName=="收到的文件"),"聊天仍显示附件抽屉或旧顶栏按钮");
                            Find<Button>(chatA,"传输任务").PerformClick();TransferWindow window=Application.OpenForms.OfType<TransferWindow>().Single();ListBox attachments=Find<ListBox>(window,"传输任务列表");Pump(()=>attachments.Items.Count>0&&attachments.SelectedIndex>=0,"传输任务未自动选中");
                            Check(attachments.DrawMode==DrawMode.OwnerDrawFixed&&attachments.BorderStyle==BorderStyle.None,"传输列表未自绘");Render(window,"preview-files");
                            using(var timer=new System.Windows.Forms.Timer{Interval=40}) {
                                timer.Tick+=delegate {ConfirmDialog confirm=Application.OpenForms.OfType<ConfirmDialog>().FirstOrDefault();if(confirm!=null)Button(confirm,"拒绝").PerformClick();};
                                timer.Start();Button(window,"拒绝").PerformClick();Pump(()=>chatA.PendingFileCount==0,"传输窗口拒绝后队列未移除");
                            }
                            foreach(Button button in All(window).OfType<Button>().Where(control=>control.Visible))Check(button.Parent.ClientRectangle.Contains(button.Bounds),"传输操作按钮越界："+button.Text);window.Close();
                        });
                    }
                    test("菜单回归：主菜单鼠标选择设置并保存", () =>
                    {
                        MenuDialog<SettingsDialog>(() => Find<Button>(mainA, "菜单").PerformClick(), "设置", dialog =>
                        {
                            Find<TextBox>(dialog, "昵称").Text = "菜单设置测试"; Button(dialog, "保存").PerformClick();
                        });
                        Check(storeA.LoadSettings().Nickname == "菜单设置测试", "菜单设置未保存");
                    });
                    test("菜单回归：设置反复打开、取消、键盘选择与菜单复用", () =>
                    {
                        string originalNickname=a.Settings.Nickname;
                        storeA.SaveSettings(a.Settings);
                        ToolStripDropDown first = null;
                        for (int i = 0; i < 8; i++)
                        {
                            MenuDialog<SettingsDialog>(() =>
                            {
                                Find<Button>(mainA, "菜单").PerformClick(); ToolStripDropDown current = OpenMenu();
                                if (first == null) { first = current; ownedMenus.Add(first); }
                                else Check(Object.ReferenceEquals(first, current), "每次打开菜单仍在创建新实例");
                            }, "设置", dialog =>
                            {
                                Check(!first.IsDisposed, "模态窗口的消息循环中菜单被提前释放");
                                Find<TextBox>(dialog, "昵称").Text = "不应保存的修改"; Button(dialog, "取消").PerformClick();
                            }, i % 2 == 1);
                            Check(!first.IsDisposed, "取消设置后菜单被释放");
                        }
                        Check(storeA.LoadSettings().Nickname == originalNickname, "取消设置仍写入了配置");
                        Find<Button>(mainA, "菜单").PerformClick(); MenuKey(OpenMenu(), Keys.Escape);
                        Check(!first.Visible && !first.IsDisposed, "Esc 没有安全关闭菜单");
                    });
                    test("托盘菜单：首次右键贴住点击点、文字完整、窗口与菜单项同宽", () =>
                    {
                        NotifyIcon tray = (NotifyIcon)typeof(MainForm).GetField("tray", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(mainA);
                        ContextMenuStrip menu = tray.ContextMenuStrip;
                        Check(Object.ReferenceEquals(tray.Icon, Theme.TrayIcon) && tray.Icon.Size == SystemInformation.SmallIconSize, "托盘图标没有使用系统小图标尺寸");
                        Rectangle area = Screen.PrimaryScreen.WorkingArea; Point click = new Point(area.Right - 160, area.Bottom - 8);
                        Point previousCursor = Cursor.Position;
                        Point openingCursor=Point.Empty;Rectangle openedBounds=Rectangle.Empty;
                        System.ComponentModel.CancelEventHandler opening=delegate { openingCursor=Cursor.Position; };
                        EventHandler opened=delegate { openedBounds=menu.Bounds; };
                        menu.Opening+=opening;menu.Opened+=opened;
                        try
                        {
                            // 走真实托盘入口设置前台窗口；直接调用 ShowInTaskbar 会被前一模态窗口的失焦消息关闭。
                            Cursor.Position = click;
                            Check(Cursor.Position==click,"桌面光标未移动到测试位置：实际="+Cursor.Position+"，目标="+click);
                            typeof(NotifyIcon).GetMethod("ShowContextMenu", BindingFlags.Instance | BindingFlags.NonPublic).Invoke(tray, null);
                            Application.DoEvents();
                            Check(menu.Visible && menu.Bounds.Right == click.X && menu.Bounds.Bottom == click.Y, "托盘菜单首次弹出没有贴住点击点：" + menu.Bounds + "，点击点=" + click + "，Opening光标="+openingCursor+"，Opened边界="+openedBounds+"，当前光标="+Cursor.Position+"，可见=" + menu.Visible);
                            CheckMenuText(menu, "preview-tray-menu");
                        }
                        finally { menu.Opening-=opening;menu.Opened-=opened;menu.Close(); if (Cursor.Position == click) Cursor.Position = previousCursor; Application.DoEvents(); }
                    });
                    test("菜单回归：托盘菜单设置、添加联系人和关于设置页", () =>
                    {
                        NotifyIcon tray = (NotifyIcon)typeof(MainForm).GetField("tray", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(mainA);
                        ownedMenus.Add(tray.ContextMenuStrip);
                        MenuDialog<SettingsDialog>(() => tray.ContextMenuStrip.Show(mainA, new Point(20, 60)), "设置", dialog => Button(dialog, "取消").PerformClick());
                        MenuDialog<AddressDialog>(() => Find<Button>(mainA, "菜单").PerformClick(), "添加联系人", dialog => { Check(dialog.Visible, "添加联系人未显示"); });
                        MenuDialog<SettingsDialog>(() => Find<Button>(mainA, "菜单").PerformClick(), "关于", dialog =>
                        {
                            Check(All(dialog).OfType<Button>().Any(button => button.Visible
                                && button.AccessibleName == "GitHub 仓库：github.com/noway1467/fq"),
                                "关于设置页未显示项目入口");
                            Check(All(dialog).OfType<ToggleSwitch>().Any(toggle => toggle.Text == "自动检查更新" && toggle.Visible),
                                "主菜单关于没有进入关于设置页");
                            Button(dialog, "取消").PerformClick();
                        });
                    });
                    if (chatA != null)
                    {
                        test("菜单回归：聊天记录独立窗口、关闭和恢复会话", () =>
                            CheckHistoryMenu(mainA, chatA, a.Peers.Single(p => p.Login == "ui-b"), ownedMenus));
                        test("菜单回归：表情插入、嵌套字号菜单及重复打开", () =>
                        {
                            RichTextBox editor = Find<RichTextBox>(chatA, "消息输入框"); editor.Clear();
                            ToolStripDropDown first = null;
                            for (int i = 0; i < 6; i++)
                            {
                                Find<Button>(chatA, "表情").PerformClick(); ToolStripDropDown menu = OpenMenu();
                                if (first == null) { first = menu; ownedMenus.Add(first); } else Check(Object.ReferenceEquals(first, menu), "表情菜单未复用");
                                Check(((EmojiPicker)menu).PickItemByText("😊"), "表情面板点击 😊 失败"); Check(!menu.Visible&&!menu.IsDisposed, "选择表情后未关闭或错误释放面板");
                            }
                            Check(editor.Text == String.Concat(Enumerable.Repeat("😊", 6)), "表情漏插入或重复绑定事件");
                            Find<Button>(chatA, "会话菜单").PerformClick(); ToolStripDropDown parent = OpenMenu();
                            ToolStripMenuItem size = (ToolStripMenuItem)parent.Items.Cast<ToolStripItem>().Single(i => i.Text == "字号");
                            size.ShowDropDown(); ownedMenus.Add(size.DropDown); ClickMenu(size.DropDown, "14");
                            Check(editor.Font.Size == 14F && !parent.IsDisposed, "字号选择失败或父菜单被释放");
                            Find<Button>(chatA, "会话菜单").PerformClick(); size.ShowDropDown(); ClickMenu(size.DropDown, "10");
                            Check(editor.Font.Size == 10F, "字号子菜单无法再次使用"); editor.Clear(); chatA.SaveDraft();
                        });
                    }
                    test("原生 UI：个人设置保存与网络同步", () =>
                    {
                        Exception callbackError = null;
                        using (System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 100 })
                        {
                            timer.Tick += delegate
                            {
                                SettingsDialog dialog = Application.OpenForms.OfType<SettingsDialog>().FirstOrDefault(); if (dialog == null) return;
                                timer.Stop();
                                try { Find<TextBox>(dialog, "昵称").Text = "研发测试 A"; Render(dialog, "preview-settings"); Button(dialog, "保存").PerformClick(); }
                                catch (Exception e) { callbackError = e; dialog.Close(); }
                            };
                            timer.Start(); Button(mainA, "设置").PerformClick();
                        }
                        if (callbackError != null) throw callbackError;
                        Check(storeA.LoadSettings().Nickname == "研发测试 A", "设置没有持久化");
                        Pump(() => b.Peers.Any(p => p.Nickname == "研发测试 A"), "资料更改未同步");
                    });
                    test("失败文本重发：真实收发与重复点击保护",()=>{
                        Peer remote=a.Peers.Single(p=>p.Login=="ui-b");
                        ChatRecord failed=new ChatRecord {PeerId=remote.Id,Packet=800000,Text="手动重发 [文件] 只是文字 👩🏽‍💻 (๑•̀ㅂ•́)و✧\n末尾换行\n",Outgoing=true,State="未确认送达，请检查网络后重发",Time=DateTime.Now};chatA.Append(failed);
                        MethodInfo retry=typeof(ChatForm).GetMethod("RetryMessage",BindingFlags.Instance|BindingFlags.NonPublic);retry.Invoke(chatA,new object[]{failed});
                        Pump(()=>Find<BubbleHistory>(chatB,"聊天记录").Text.Contains(failed.Text)&&failed.State=="已送达","重发没有到达对端或 ACK 未更新原记录");
                        Check(storeA.History(remote.Id,150).Count(r=>r.Text==failed.Text)==1,"重发产生第二条气泡");
                        int count=storeA.History(remote.Id,150).Count(r=>r.Text==failed.Text);retry.Invoke(chatA,new object[]{failed});Check(storeA.History(remote.Id,150).Count(r=>r.Text==failed.Text)==count,"同一记录被重复发送");
                    });
                    test("表情分类与组合 emoji 不截断",()=>{
                        RichTextBox input=Find<RichTextBox>(chatA,"消息输入框");input.Text="前后";input.Select(1,0);
                        // 同时支持源码同程序集测试和引用交付 EXE 的外部包测试，不扩大产品 API 可见性。
                        MethodInfo insert=typeof(ChatForm).GetMethod("InsertEmoji",BindingFlags.Instance|BindingFlags.NonPublic);
                        Check((bool)insert.Invoke(chatA,new object[]{"👨‍👩‍👧‍👦"}),"插入失败");Check(input.Text=="前👨‍👩‍👧‍👦后","光标插入错误");
                        input.Text=new string('x',(input.MaxLength-1));input.Select(input.TextLength,0);Check(!(bool)insert.Invoke(chatA,new object[]{"😀"}),"边界插入截断了 emoji");Check(input.TextLength==(input.MaxLength-1),"拒绝后内容被修改");input.Clear();
                        // 大输入产生的布局消息先完成，再让被测窗口获得焦点；菜单测试不能依赖桌面当前前台窗口。
                        mainA.Activate();input.Focus();Application.DoEvents();
                        Find<Button>(chatA,"表情").PerformClick();Application.DoEvents();
                        EmojiPicker menu=(EmojiPicker)OpenMenu();Control panel=((ToolStripControlHost)menu.Items[0]).Control;
                        Control grid=Find<Control>(panel,"表情网格");
                        Check(!All(panel).OfType<ComboBox>().Any(),"表情仍使用下拉选择");
                        Check(grid.Controls.Count==0,"表情画布仍创建大量子控件");
                        Check(menu.CategoryCount==7&&menu.ItemCount==152,"连续表情列表不完整");
                        Check(menu.FirstGroupColumnCount>=6,"表情仍然排成长竖条");
                        Check(!menu.HasHorizontalOverflow,"表情列表横向溢出");
                        input.Text="👩🏽‍💻 👨‍👩‍👧‍👦 🇨🇳 1️⃣ (๑•̀ㅂ•́)و✧";Render(mainA,"preview-emoji-chat");
                        using(Bitmap preview=new Bitmap(menu.Width,menu.Height)) {menu.DrawToBitmap(preview,new Rectangle(Point.Empty,preview.Size));preview.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory,"preview-emoji-grid.png"),ImageFormat.Png);}
                        Check(menu.ScrollToLastAndCheckVisible(),"无法显示末尾表情");
                        string lastText=menu.LastItemText;
                        input.Clear();Check(menu.PickItemByText(lastText)&&input.Text==lastText,"选择末尾颜文字失败");
                        menu.Close();input.Clear();
                    });
                    test("表情网格：缩放尺寸约束、屏幕边缘与颜文字",()=>{
                        using(EmojiPicker picker=new EmojiPicker(delegate(string value){})) {
                            picker.Prepare(new Size(1280,720),96);picker.PerformLayout();
                            Check(picker.AllItemsVisibleWithoutScroll&&!picker.NeedsScroll,"常规桌面工作区未能一页显示全部表情");
                            foreach(int dpi in new[]{96,144,192}) {
                                picker.Prepare(new Size(320,220),dpi);picker.PerformLayout();
                                Check(picker.Width<=320&&picker.Height<=220,"小工作区弹层越界");Check(!picker.HasHorizontalOverflow,"网格产生横向溢出");
                                Check(picker.ScrollToLastAndCheckVisible(),"小工作区平滑滚动无法到达末尾颜文字");
                                Rectangle work=new Rectangle(-320,20,320,220);Point location=EmojiPicker.Fit(new Rectangle(-8,230,8,8),picker.Size,work);Check(work.Contains(new Rectangle(location,picker.Size)),"负坐标屏幕边缘弹层出界");
                            }
                        }
                    });
                    test("彩色表情：面板与气泡使用彩色像素且不改变原始文字",()=>{
                        string text="😀 ❤️ 👩‍💻 👍🏽 🇨🇳";
                        foreach(bool dark in new[]{false,true}) {
                            Theme.Change(dark,"blue");using(Form host=new Form{ClientSize=new Size(460,220)})using(BubbleHistory history=new BubbleHistory{Dock=DockStyle.Fill}) {
                                host.Controls.Add(history);host.Show();history.Append(new ChatRecord{Text=text,Sender="彩色表情",State="已送达",Outgoing=true,Time=DateTime.Now});Application.DoEvents();
                                using(Bitmap bitmap=new Bitmap(host.Width,host.Height)){host.DrawToBitmap(bitmap,new Rectangle(Point.Empty,bitmap.Size));int warm=0;for(int y=0;y<bitmap.Height;y++)for(int x=0;x<bitmap.Width;x++){Color c=bitmap.GetPixel(x,y);if(c.R>180&&c.G>90&&c.G<220&&c.B<100)warm++;}Check(warm>20,"消息表情仍是单色字形");bitmap.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory,"preview-color-emoji-"+(dark?"dark":"light")+".png"),ImageFormat.Png);}
                                Check(history.Text.Contains(text),"彩色绘制改变了消息原文");host.Close();
                            }
                        }Theme.Change(false,"blue");
                    });
                    test("输入字体生命周期：相同字号反复应用、输入和缩放不使用已释放字体",()=>{
                        RichTextBox input=Find<RichTextBox>(chatA,"消息输入框");int original=a.Settings.ChatFontSize;
                        MethodInfo appearance=typeof(ChatForm).GetMethod("ApplyAppearance",BindingFlags.Instance|BindingFlags.NonPublic),setSize=typeof(MainForm).GetMethod("SetChatFontSize",BindingFlags.Instance|BindingFlags.NonPublic);
                        try {foreach(int size in new[]{9,10,14,18,10}) {setSize.Invoke(mainA,new object[]{size});Font font=input.Font;for(int i=0;i<6;i++){appearance.Invoke(chatA,null);Check(Object.ReferenceEquals(font,input.Font),"相同字号仍更换字体");Check(input.Font.Height>0,"当前字体已失效");input.Text="重复应用 "+i+"\n继续输入 😀";Application.DoEvents();input.Select(input.TextLength,0);input.ScrollToCaret();using(Bitmap bitmap=new Bitmap(chatA.Width,chatA.Height))chatA.DrawToBitmap(bitmap,new Rectangle(Point.Empty,bitmap.Size));}}}
                        finally {input.Clear();setSize.Invoke(mainA,new object[]{original});}
                    });
                    test("输入区：短文本无滚动箭头、长文本滚轮直滚、多行首行可见与按钮不变形",()=>{
                        RichTextBox input=Find<RichTextBox>(chatA,"消息输入框");
                        Button emoji=Find<Button>(chatA,"表情"),attach=Find<Button>(chatA,"发送文件"),send=Find<Button>(chatA,"发送消息");
                        input.Text="短消息";Application.DoEvents();int first=input.Height,buttonHeight=send.Height,emojiHeight=emoji.Height,attachHeight=attach.Height;
                        Check(input.ScrollBars==RichTextBoxScrollBars.None,"短输入仍有原生滚动箭头");
                        input.Text="第一行内容保留可见\n第二行测试\n安卓和win长按消息卡片空白没有进入选中状态";Application.DoEvents();
                        Check((int)SendMessage(input.Handle,0x00CE,IntPtr.Zero,IntPtr.Zero)==0&&input.GetPositionFromCharIndex(0).Y>=0,"多行增高后首行被滚出顶部");
                        Check(send.Height==buttonHeight&&emoji.Height==emojiHeight&&attach.Height==attachHeight&&send.Width>=send.Height,"多行输入拉伸了两侧按钮");
                        input.Text=String.Join("\n",Enumerable.Range(0,25).Select(i=>"第 "+i+" 行输入"));Application.DoEvents();
                        Check(input.Height>first&&send.Height==buttonHeight&&emoji.Height==emojiHeight,"长文本输入区未增高或按钮变形");
                        SendMessage(input.Handle,0x020A,new IntPtr(unchecked((int)(0xFF880000))),IntPtr.Zero);
                        SendMessage(input.Handle,0x020A,new IntPtr(unchecked((int)(0xFF880000))),IntPtr.Zero);Application.DoEvents();
                        int wheeled=(int)SendMessage(input.Handle,0x00CE,IntPtr.Zero,IntPtr.Zero);
                        Check(wheeled>0,"输入框鼠标滚轮无法直接向下滚动");
                        for(int i=0;i<10;i++)SendMessage(input.Handle,0x020A,new IntPtr(120<<16),IntPtr.Zero);
                        Application.DoEvents();Check((int)SendMessage(input.Handle,0x00CE,IntPtr.Zero,IntPtr.Zero)==0,"输入框鼠标滚轮无法直接滚回首行");
                        input.SelectionStart=input.TextLength;input.ScrollToCaret();Point end=input.GetPositionFromCharIndex(input.TextLength-1);Check(end.Y>=0&&end.Y<input.ClientSize.Height,"长输入不能到达末尾");
                        BubbleHistory history=Find<BubbleHistory>(chatA,"聊天记录");
                        history.Append(new ChatRecord{Packet=900001,Text="https://coarena.ai/",Sender="对端",State="已收到",Time=DateTime.Today.AddHours(21).AddMinutes(28)});
                        history.AutoScrollPosition=new Point(0,history.AutoScrollMinSize.Height);history.Refresh();Application.DoEvents();
                        var links=(List<Tuple<Rectangle,string>>)typeof(BubbleHistory).GetField("linkHits",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);
                        var stamps=(List<Tuple<Rectangle,ChatRecord>>)typeof(BubbleHistory).GetField("stampHits",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);
                        Rectangle linkRect=links.Last(l=>l.Item2.Contains("coarena.ai")).Item1,stampRect=stamps.Last(s=>s.Item2.Packet==900001).Item1;
                        Check(!linkRect.IntersectsWith(stampRect)&&stampRect.Top>=linkRect.Bottom+3,"链接气泡文字与时间重叠：link="+linkRect+" stamp="+stampRect);
                        input.Text="😀 发送消息";Render(mainA,"preview-compose-clean");input.Clear();
                    });
                    test("长提示可滚动、只读且确认按钮不被挤走",()=>{
                        string text=String.Concat(Enumerable.Repeat("文件路径很长，需要完整展示错误原因 👩🏽‍💻\r\n",80));
                        using(NoticeDialog dialog=new NoticeDialog("长错误信息",text)) {
                            dialog.Show(mainA);Application.DoEvents();RichTextBox details=Find<RichTextBox>(dialog,"提示详情");Check(details.ReadOnly&&details.Text.Replace("\r","")==text.Replace("\r",""),"提示被截断或可编辑");
                            details.SelectionStart=details.TextLength;details.ScrollToCaret();Point end=details.GetPositionFromCharIndex(details.TextLength-1);Check(end.Y>=0&&end.Y<details.ClientSize.Height,"不能滚到提示末尾");
                            Check(Button(dialog,"确定").Parent.ClientRectangle.Contains(Button(dialog,"确定").Bounds),"确认按钮越界");Render(dialog,"preview-long-notice");dialog.Close();
                        }
                    });
                    test("窄聊天气泡：长单词、路径、昵称与状态不横向越界",()=>{
                        using(Form host=new Form{ClientSize=new Size(280,420)})using(BubbleHistory history=new BubbleHistory{Dock=DockStyle.Fill}) {
                            host.Controls.Add(history);host.Show();history.Append(new ChatRecord{Text=new string('W',3000)+"\n"+String.Concat(Enumerable.Repeat("👩🏽‍💻中文",100)),Sender=new string('名',80),State=new string('状',80),Time=DateTime.Now,Outgoing=true});Application.DoEvents();
                            var bounds=(List<Rectangle>)typeof(BubbleHistory).GetField("bounds",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(history);
                            Check(bounds.All(r=>r.Left>=0&&r.Right<=history.ClientSize.Width),"气泡横向越界");Check(history.AutoScrollMinSize.Height>1000,"长单词未换行");Render(host,"preview-narrow-long-bubble");host.Close();
                        }
                    });
                    test("多文件位置菜单：长文件名省略显示，完整路径不丢失",()=>{
                        using(Form host=new Form{ClientSize=new Size(500,400)})using(BubbleHistory history=new BubbleHistory{Dock=DockStyle.Fill}) {
                            // 真实文件路径避开 .NET Framework 的 MAX_PATH，名称仍必须超过 48 字的菜单省略阈值。
                            host.Controls.Add(history);host.Show();int nameLength=Math.Min(180,240-directory.Length);
                            Check(nameLength>48,"测试资料路径过长，无法构造超过菜单省略阈值的真实文件");
                            string path=Path.Combine(directory,new string('w',nameLength)+".txt"),other=Path.Combine(directory,"普通.txt");
                            // 单选菜单过滤缺失文件；创建真实附件，保留长文件名省略与完整路径的原断言。
                            File.WriteAllText(path,"long name");File.WriteAllText(other,"ordinary");
                            history.Append(new ChatRecord{Text="两个文件",LocalFiles=new[]{path,other},Sender="测试",State="已送达",Time=DateTime.Now});
                            typeof(BubbleHistory).GetField("selected",BindingFlags.Instance|BindingFlags.NonPublic).SetValue(history,0);
                            history.ContextMenuStrip.Show(history,new Point(8,8));Application.DoEvents();ToolStripMenuItem folder=history.ContextMenuStrip.Items.OfType<ToolStripMenuItem>().Single(item=>item.Text=="打开文件所在目录");
                            Check(folder.DropDownItems[0].Text.Length<=49&&folder.DropDownItems[0].Text.EndsWith("…"),"长文件名菜单未限制宽度");Check(folder.DropDownItems[0].ToolTipText==path,"完整路径丢失");history.ContextMenuStrip.Close();host.Close();
                        }
                    });
                    test("转发附件：真实新邀请与文件字节一致", () => {
                        string source=Path.Combine(directory,"转发附件.txt"),destination=Path.Combine(directory,"转发验证保存.txt");File.WriteAllText(source,"真实转发文件 😊");
                        IncomingMessage incoming=null;Action<IncomingMessage> handler=message=>{if(message.Files.Any(f=>f.Name=="转发附件.txt"))incoming=message;};b.MessageReceived+=handler;
                        try {
                            using(System.Windows.Forms.Timer timer=new System.Windows.Forms.Timer{Interval=100}) {
                                timer.Tick+=delegate{ForwardDialog dialog=Application.OpenForms.OfType<ForwardDialog>().FirstOrDefault();if(dialog==null)return;timer.Stop();All(dialog).OfType<ListBox>().Single().SelectedIndex=0;Button(dialog,"确认转发").PerformClick();};timer.Start();
                                typeof(MainForm).GetMethod("Forward",BindingFlags.Instance|BindingFlags.NonPublic).Invoke(mainA,new object[]{new ChatRecord{Text="附件正文\n[文件] 转发附件.txt",Outgoing=true,LocalFiles=new[]{source}}});
                            }
                            Pump(()=>incoming!=null,"未收到转发附件邀请");Check(incoming.Record.Text.StartsWith("附件正文"),"转发丢失正文");
                            Task<string> task=b.ReceiveFileAsync(incoming.Peer,incoming.Record.Packet,incoming.Files.Single(),destination,null,CancellationToken.None);Pump(()=>task.IsCompleted,"转发附件下载超时");task.GetAwaiter().GetResult();
                            Check(File.ReadAllBytes(source).SequenceEqual(File.ReadAllBytes(destination)),"转发附件内容不同");
                        }finally{b.MessageReceived-=handler;}
                    });
                    test("夜间主题：保存立即生效、聊天与设置渲染、恢复浅色", () => {
                        MenuDialog<SettingsDialog>(()=>Find<Button>(mainA,"菜单").PerformClick(),"设置",dialog=>{
                            SettingsTab(dialog,"外观");Control accent=Find<TableLayoutPanel>(dialog,"主题颜色");((ScrollableControl)accent.Parent.Parent).ScrollControlIntoView(accent);Application.DoEvents();Render(dialog,"preview-settings-appearance");
                            Check(!All(dialog).OfType<ComboBox>().Any(),"设置仍使用默认下拉框");
                            Find<ToggleSwitch>(dialog,"夜间模式").Checked=true;Find<Button>(dialog,"紫罗兰").PerformClick();Button(dialog,"保存").PerformClick();
                        });Check(storeA.LoadSettings().DarkMode&&storeA.LoadSettings().Accent=="purple","主题保存失败");Check(mainA.BackColor==Theme.Surface&&Theme.Surface.GetBrightness()<.3,"夜间背景未生效");Render(mainA,"preview-night");
                        MenuDialog<SettingsDialog>(()=>Find<Button>(mainA,"菜单").PerformClick(),"设置",dialog=>{SettingsTab(dialog,"外观");Render(dialog,"preview-night-settings");Find<ToggleSwitch>(dialog,"夜间模式").Checked=false;Find<Button>(dialog,"经典蓝").PerformClick();Button(dialog,"保存").PerformClick();});
                        Check(!storeA.LoadSettings().DarkMode&&Theme.Ink.GetBrightness()<.3,"浅色恢复失败");
                    });
                    test("统一视觉：三色明暗选中态、按钮与设置小窗口", () => {
                        try {
                            foreach(bool dark in new[]{false,true}) foreach(string accent in new[]{"blue","green","purple"}) {
                                Theme.Change(dark,accent);
                                Check(Theme.Sky == Theme.Blend(Theme.Blue,Theme.Surface,dark?.30F:.17F),"选中态未随强调色变化");
                                using(Button primary=Theme.Button("主操作",null,true))using(Button secondary=Theme.Button("次操作",null,false))using(Button icon=Theme.IconButton("more","菜单",null,false)) {
                                    Check(primary.BackColor==Theme.Blue&&secondary.BackColor==Theme.Ice&&icon.BackColor==Theme.Surface,"按钮视觉角色混乱");
                                    Check(((RoundedButton)secondary).Radius==Theme.ControlRadius&&((RoundedButton)icon).Radius==Theme.ControlRadius,"普通按钮圆角不一致");
                                }
                            }
                            Theme.Change(false,"blue");
                            foreach(string accent in new[]{"blue","green","purple","amber","rose","slate"})foreach(bool dark in new[]{false,true}) {
                                Theme.Change(dark,accent);Check(Theme.AccentKey==accent,"强调色未应用："+accent);
                                Check(Theme.Sky==Theme.Blend(Theme.Blue,Theme.Surface,dark?.30F:.17F),"扩展配色选中态公式不一致："+accent);
                            }
                            Theme.Change(false,"blue");
                            foreach(string pat in new[]{"grid","aurora"}) {
                                using(Bitmap wall=ChatWallpaper.Render(new Size(180,120),pat,null,1F)) {
                                    HashSet<int> tones=new HashSet<int>();for(int y=0;y<wall.Height;y+=6)for(int x=0;x<wall.Width;x+=6)tones.Add(wall.GetPixel(x,y).ToArgb());
                                    Check(tones.Count>6,"新增壁纸图案没有有效纹理："+pat);
                                }
                            }
                            using(SettingsDialog dialog=new SettingsDialog(new AppSettings { AutoReceiveFiles = false },storeA.Root,a.Port)) {
                                dialog.Show();Application.DoEvents();SettingsTab(dialog,"外观");
                                Button(dialog,"石墨").PerformClick();Button(dialog,"保存").PerformClick();
                                Check(dialog.Value!=null&&dialog.Value.DarkMode&&dialog.Value.Accent=="slate"&&dialog.Value.ChatBackground=="grid","新增预设未正确保存");
                                dialog.Close();
                            }
                            using(SettingsDialog dialog=new SettingsDialog(new AppSettings { AutoReceiveFiles = false },storeA.Root,a.Port)) {
                                dialog.Show(mainA);dialog.Size=new Size(470,500);Application.DoEvents();SettingsTab(dialog,"外观");Control accent=Find<TableLayoutPanel>(dialog,"主题颜色");((ScrollableControl)accent.Parent.Parent).ScrollControlIntoView(accent);Application.DoEvents();
                                Check(Button(dialog,"保存").Parent.ClientRectangle.Contains(Button(dialog,"保存").Bounds),"小窗口保存按钮不可见");Render(dialog,"preview-unified-small-settings");dialog.Close();
                            }
                        }finally {Theme.Change(false,"blue");}
                    });
                    test("彩色表情与热刷新：输入框与侧边栏彩色绘制、模态关闭不掉激活且非主题修改不重置Theme",()=>{
                        string sample="🤝 🙌 😇 😂 😀";
                        using(Form host=new Form{ClientSize=new Size(460,260)})using(ChatEditor editor=new ChatEditor{Dock=DockStyle.Top,Height=80,Font=new Font(Theme.Body.FontFamily,10F)})using(ConversationList list=new ConversationList{Dock=DockStyle.Fill}) {
                            list.SetItems(new[]{new ConversationList.Item{Peer=new Peer{Endpoint=new IPEndPoint(IPAddress.Loopback,2425),Login="emoji",Host="host",DeviceId="emoji-peer",Nickname="🤝 测试联系人",Online=true},Preview="你：😂 开心测试",Time=DateTime.Now}});
                            host.Controls.Add(list);host.Controls.Add(editor);host.Show();editor.Text=sample;Application.DoEvents();
                            using(Bitmap edBmp=new Bitmap(editor.Width,editor.Height)) {
                                editor.DrawToBitmap(edBmp,new Rectangle(Point.Empty,edBmp.Size));
                                int warm=0;for(int y=0;y<edBmp.Height;y++)for(int x=0;x<edBmp.Width;x++){Color c=edBmp.GetPixel(x,y);if(c.R>180&&c.G>90&&c.G<220&&c.B<100)warm++;}
                                Check(warm>10,"输入框表情仍为单色轮廓：warm="+warm);
                                Check(editor.Text==sample,"输入框绘制改变了原文");
                                edBmp.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory,"preview-editor-emoji.png"),ImageFormat.Png);
                            }
                            using(Bitmap listBmp=new Bitmap(list.Width,list.Height)) {
                                list.DrawToBitmap(listBmp,new Rectangle(Point.Empty,listBmp.Size));
                                int warm=0;for(int y=0;y<listBmp.Height;y++)for(int x=0;x<listBmp.Width;x++){Color c=listBmp.GetPixel(x,y);if(c.R>180&&c.G>90&&c.G<220&&c.B<100)warm++;}
                                Check(warm>10,"侧边会话列表表情仍为单色：warm="+warm);
                                listBmp.Save(Path.Combine(AppDomain.CurrentDomain.BaseDirectory,"preview-sidebar-emoji.png"),ImageFormat.Png);
                            }
                            host.Close();
                        }
                        int themeVersion=Theme.Version;
                        MenuDialog<SettingsDialog>(()=>Find<Button>(mainA,"菜单").PerformClick(),"设置",dialog=>{
                            using(System.Windows.Forms.Timer timer=new System.Windows.Forms.Timer{Interval=40}) {
                                timer.Tick+=delegate {
                                    AvatarPickerDialog picker=Application.OpenForms.OfType<AvatarPickerDialog>().FirstOrDefault();
                                    if(picker==null)return;timer.Stop();
                                    Find<Control>(picker,"内置头像列表").Controls.OfType<Button>().ElementAt(3).PerformClick();
                                    Button(picker,"使用此头像").PerformClick();
                                };
                                timer.Start();
                                Button(dialog,"更换头像").PerformClick();
                            }
                            Application.DoEvents();Check(dialog.Enabled,"关闭头像弹窗后设置窗仍被禁用");
                            Button(dialog,"保存").PerformClick();
                        });
                        Application.DoEvents();
                        Check(mainA.Enabled,"保存设置后主窗口仍被禁用");
                        Check(Theme.Version==themeVersion,"仅更换头像不应触发全量 Theme.Version 重建");
                        Check(storeA.LoadSettings().Avatar=="builtin:3","仅更换头像未保存");
                    });
                    test("联系人资料：改名、下线和重新打开会话同步抬头", () =>
                    {
                        Peer peer = a.Peers.Single(p => p.Login == "ui-b"); mainA.OpenChat(peer);
                        b.Settings.Nickname = "新昵称 B"; b.Refresh();
                        Pump(() => Find<Label>(chatA, "聊天联系人昵称").Text == "新昵称 B", "改名未刷新聊天抬头");
                        a.HeartbeatIdle=TimeSpan.FromMilliseconds(200);a.HeartbeatRetry=TimeSpan.FromMilliseconds(200);a.IdleMisses=1;a.VerifyMisses=1;
                        b.Dispose(); Pump(() => !peer.Online && Find<Label>(chatA, "聊天联系人状态").Text == "离线 · TLS 加密", "离线未刷新聊天抬头");
                        chatA.Close(); mainA.OpenChat(peer);
                        Check(Find<Label>(chatA, "聊天联系人状态").Text == "离线 · TLS 加密" && Find<Label>(chatA, "聊天联系人昵称").Text == peer.Nickname, "恢复会话显示旧资料");
                    });
                    test("视觉布局：聊天气泡头像放大与底栏边线按钮无悬停底色", () =>
                    {
                        Button refreshBtn = Find<Button>(mainA, "刷新"), settingsBtn = Find<Button>(mainA, "设置");
                        Control footer = refreshBtn.Parent;
                        Check(footer.Padding.Top >= 1, "底栏顶部未留出边线空间，子控件会遮住边线");
                        Check(refreshBtn.Top >= 1 && settingsBtn.Top >= 1, "刷新/设置按钮遮住了底栏边线");
                        Check(((RoundedButton)refreshBtn).PlainHover && ((RoundedButton)settingsBtn).PlainHover, "刷新/设置按钮仍带有悬停底色");
                        BubbleHistory history = Find<BubbleHistory>(chatA, "聊天记录");
                        int avatarSize = (int)typeof(BubbleHistory).GetProperty("AvatarSize", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(history, null);
                        Check(avatarSize >= (int)Math.Round(54 * history.DeviceDpi / 96F), "Windows 聊天头像未调大");
                    });
                    test("菜单回归：退出释放菜单并保存未确认消息终态", () =>
                    {
                        using (var allowAck = new ManualResetEventSlim())
                        using (var target = new LanService(new AppSettings { Notifications = false }, Port(), true, "exit-receiver"))
                        {
                        target.ConfigureSecurity(Path.Combine(storeA.Root, "exit-receiver"), (name, code) => true);
                        target.Security.EnsureTrusted(a.Settings.DeviceId, a.Security.Fingerprint, "发送方");
                        a.Security.EnsureTrusted(target.Settings.DeviceId, target.Security.Fingerprint, "接收方");
                        target.MessageReceived += msg => { if (!allowAck.Wait(15000)) throw new IOException("退出测试没有释放回执"); };
                        target.Start();
                        a.Probe(new IPEndPoint(IPAddress.Loopback, target.Port));
                        Pump(() => a.Peers.Any(p => p.DeviceId == target.Settings.DeviceId && p.Online), "退出测试接收方未上线");
                        Peer recipient = a.Peers.Single(p => p.DeviceId == target.Settings.DeviceId);
                        mainA.OpenChat(recipient);
                        chatA = mainA.ActiveChat;
                        a.Settings.AutoRetryTransfers = false;
                        try {
                        ownedMenus.Add(Find<RichTextBox>(chatA,"消息输入框").ContextMenuStrip);
                        ownedMenus.Add(Find<BubbleHistory>(chatA,"聊天记录").ContextMenuStrip);
                        ownedMenus.Add(((NotifyIcon)typeof(MainForm).GetField("tray",BindingFlags.Instance|BindingFlags.NonPublic).GetValue(mainA)).ContextMenuStrip);
                        foreach(Button button in new[]{Find<Button>(mainA,"菜单"),Find<Button>(chatA,"会话菜单"),Find<Button>(chatA,"表情")}) {
                            button.PerformClick();ToolStripDropDown opened=OpenMenu();ownedMenus.Add(opened);opened.Close();
                        }
                        Find<RichTextBox>(chatA, "消息输入框").Text = "退出前未收到 ACK"; Find<Button>(chatA, "发送消息").PerformClick();
                        Pump(() => storeA.History(recipient.Id, 20).Any(row => row.Text == "退出前未收到 ACK" && row.State == "等待确认"),
                            "退出前未进入等待确认状态");
                        Find<Button>(mainA, "菜单").PerformClick(); ToolStripDropDown menu = OpenMenu(); ClickMenu(menu, "退出");
                        Check(!menu.IsDisposed, "退出操作在菜单事件派发中直接销毁了菜单");
                        Pump(() => mainA.IsDisposed, "菜单退出未结束主窗口");
                        Check(ownedMenus.Count >= 5 && ownedMenus.All(m => m.IsDisposed), "窗口退出后仍有菜单未释放");
                        Check(new LocalStore(storeA.Root).History(recipient.Id, 20).Last().State == "已退出，未确认送达", "窗口正常退出未保存待确认终态");
                        } finally { allowAck.Set(); }
                        }
                    });
                }
                finally { if (!mainA.IsDisposed) mainA.ExitApplication(); if (!mainB.IsDisposed) mainB.ExitApplication(); Application.DoEvents(); }
            }
        }
    }
}
