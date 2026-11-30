using System;
using System.Collections;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;
using Timer=System.Windows.Forms.Timer;

namespace FeiqLight.Tests
{
    internal static class GroupBWindowTests
    {
        private const BindingFlags Private=BindingFlags.Instance|BindingFlags.NonPublic;
        private static string output;
        private static int failed;
        private static void Check(bool condition,string message) { if(!condition)throw new Exception(message); }
        private static T Field<T>(object target,string name) { return (T)target.GetType().GetField(name,Private).GetValue(target); }
        private static object Call(object target,string name,params object[] args) { return target.GetType().GetMethod(name,Private).Invoke(target,args); }
        private static void Tick(Timer timer) { typeof(Timer).GetMethod("OnTick",Private).Invoke(timer,new object[]{EventArgs.Empty}); }
        private static void Pump(int milliseconds) { var clock=Stopwatch.StartNew();while(clock.ElapsedMilliseconds<milliseconds){Application.DoEvents();Thread.Sleep(5);} }
        private static void Run(string name,Action test) {try{test();Console.WriteLine("PASS "+name);}catch(Exception error){failed++;Console.WriteLine("FAIL "+name+": "+error);} }
        [DllImport("user32.dll",EntryPoint="SendMessageW")] private static extern IntPtr SendMessage(IntPtr window,int message,IntPtr wparam,IntPtr lparam);
        private sealed class Reads : NativeWindow,IDisposable
        {
            internal readonly List<Point> Ranges=new List<Point>();
            internal int Full,SelectionWrites;
            internal Reads(Control editor){AssignHandle(editor.Handle);}
            protected override void WndProc(ref Message message)
            {
                if(message.Msg==0x045e||message.Msg==0x000d||message.Msg==0x044a)Full++;
                if(message.Msg==0x0437||message.Msg==0x00b1)SelectionWrites++;
                if(message.Msg==0x044b)Ranges.Add(new Point(Marshal.ReadInt32(message.LParam),Marshal.ReadInt32(message.LParam,4)));
                base.WndProc(ref message);
            }
            public void Dispose(){ReleaseHandle();}
        }
        private static void LongDraft()
        {
            string raw=String.Concat(Enumerable.Repeat("👨‍👩‍👧‍👦 混合\r\n英文 English 😀\v测\u2028试\r",9000));
            string text=MessageText.NormalizeLineBreaks(raw);
            using(Form host=new Form{ClientSize=new Size(390,180)})using(ChatEditor editor=new ChatEditor{Dock=DockStyle.Fill,MaxLength=MessageText.InputLimit}){
                host.Controls.Add(editor);host.Show();editor.Text=raw;editor.Select(text.Length-13,5);editor.ScrollToCaret();Application.DoEvents();
                Check(text.Length>=200000&&editor.Text==text,"长草稿夹具错误");
                int at=editor.GetCharIndexFromPosition(new Point(2,4)),tail=editor.GetPositionFromCharIndex(text.Length-1).Y+editor.Font.Height;
                int selection=editor.SelectionStart,selectedLength=editor.SelectionLength;
                Check(at>65535,"未滚动到 16 位原生索引以外");
                using(Graphics graphics=editor.CreateGraphics())using(Reads reads=new Reads(editor)){
                    Call(editor,"PaintColorEmojis",graphics);
                    Check(reads.Full==0&&reads.SelectionWrites==0,"绘制导出全文或改变选区");
                    Check(reads.Ranges.Count>=1&&reads.Ranges.Count<=2 && reads.Ranges.All(part=>part.Y-part.X<3000),"视口绘制读取了多余范围");Point range=reads.Ranges.Last();
                    Check(range.X>65535 && range.X<=at && range.Y<=text.Length&&!Char.IsLowSurrogate(text[range.X])&&!Char.IsHighSurrogate(text[range.Y-1]),"错误的可见 UTF-16 区间："+range+" at="+at);
                    reads.Ranges.Clear();Check((int)Call(editor,"LastLineTop")==tail,"末尾换行位置错位");
                    Check(reads.Ranges.SequenceEqual(new[]{new Point(text.Length-1,text.Length)})&&reads.Full==0,"尾行不是只读最后一个字符");
                }
                Check(editor.SelectionStart==selection&&editor.SelectionLength==selectedLength&&editor.Text==text,"绘制或尾行定位改变原文或选区");
                SendMessage(editor.Handle,0x010d,IntPtr.Zero,IntPtr.Zero);
                using(Reads reads=new Reads(editor)){
                    using(Bitmap bitmap=new Bitmap(editor.Width,editor.Height))editor.DrawToBitmap(bitmap,editor.ClientRectangle);
                    Check(reads.Ranges.Count==0&&reads.Full==0,"IME 组合期仍读取草稿");
                }
                SendMessage(editor.Handle,0x010e,IntPtr.Zero,IntPtr.Zero);
            }
        }
        private static void LayoutAndTheme()
        {
            using(Font font=new Font(Theme.Body.FontFamily,18))foreach(int dpi in new[]{96,120,144,192})using(Bitmap image=new Bitmap(1000,400)){
                image.SetResolution(dpi,dpi);
                using(Graphics graphics=Graphics.FromImage(image)){
                    Rectangle left,right,area=new Rectangle(0,0,380*dpi/96,110*dpi/96);SettingsDialog.PreviewBounds(graphics,area.Size,font,out left,out right);
                    Check(area.Contains(left)&&area.Contains(right)&&!left.IntersectsWith(right)&&left.Height>=Math.Ceiling(font.GetHeight(graphics)),"18pt 预览溢出或重叠："+dpi);
                    Check(Math.Abs((float)typeof(ThemedSlider).GetMethod("Pad",BindingFlags.NonPublic|BindingFlags.Static).Invoke(null,new object[]{graphics})-12*dpi/96f)<.1f,"滑块未使用绘制 DC DPI");
                }
            }
            Theme.Configure(false,"blue");using(ToolsWindow window=new ToolsWindow(-1,true)){
                window.Show();Field<ToolsService>(window,"service").AllowRemote();window.MinimumSize=Size.Empty;
                foreach(bool dark in new[]{true,false})foreach(Size size in new[]{new Size(640,560),new Size(540,510)}){
                    window.ClientSize=size;Theme.Change(dark,dark?"purple":"green");Application.DoEvents();Label code=Field<Label>(window,"remoteCode");
                    using(Graphics graphics=code.CreateGraphics()){
                        Size need=TextRenderer.MeasureText(graphics,"000000",code.Font,Size.Empty,TextFormatFlags.SingleLine|TextFormatFlags.NoPrefix);
                        Check(code.ClientSize.Width>=need.Width+Math.Floor(8*graphics.DpiX/96F)&&code.ClientSize.Height>=need.Height,"实测六位码或内边距裁切："+code.Bounds+" / "+need);
                    }
                    Check(Field<RoundedButton>(window,"copyCode").Border==Theme.Blend(Theme.Blue,Theme.Line,.35F),"复制边框未随主题更新");
                    Check(Field<Button>(window,"stopControl").ForeColor==Theme.Danger && Field<RoundedButton>(window,"stopControl").Border==Theme.Blend(Theme.Danger,Theme.Line,.45F),"停止操作丢失危险色");
                    using(Bitmap image=new Bitmap(window.Width,window.Height)){window.DrawToBitmap(image,new Rectangle(Point.Empty,image.Size));image.Save(Path.Combine(output,"tools-"+size.Width+"-"+dark+".png"));}
                }
            }
            using(AboutDialog about=new AboutDialog())using(SettingsDialog settings=new SettingsDialog(new AppSettings(),output,2425)){
                foreach(Form form in new Form[]{about,settings}){
                    Font owned=Field<Font>(form,"titleFont");Check(owned.GetHeight(96)>0,"专用字体未创建");form.Dispose();bool released=false;try{owned.GetHeight(96);}catch(ArgumentException){released=true;}
                    Check(released&&Theme.Body.GetHeight(96)>0&&Theme.Title.GetHeight(96)>0,"未释放专用字体或释放了共享字体");
                }
            }
        }
        private static void Transfers()
        {
            var store=new LocalStore(Path.Combine(output,"tasks"));var settings=new AppSettings{CloseToTray=false,AutoReceiveFiles=false,Notifications=false,ReceiveFolder=Path.Combine(store.Root,"received"),Conversations=new[]{new SavedConversation{Endpoint="127.0.0.1:31003",Login="task-peer",Nickname="设备"}}};
            using(LanService network=new LanService(settings,LoopbackPorts.Chat(),true,"group-b-tasks"))using(MainForm main=new MainForm(network,store))using(TransferWindow window=new TransferWindow(main)){
                main.Show();window.Show();Pump(250);Timer timer=Field<Timer>(window,"timer"),storage=Field<Timer>(window,"storageTimer");
                Check(!timer.Enabled&&storage.Enabled&&storage.Interval==3000,"空闲或后台查盘定时器错误");object before=Field<ChatRecord[]>(window,"lastRecords");Pump(650);Check(ReferenceEquals(before,Field<ChatRecord[]>(window,"lastRecords")),"空闲仍在排序重建");
                string local=Path.Combine(store.Root,"file.txt");File.WriteAllText(local,"ok");DateTime time=DateTime.Now;
                var first=new ChatRecord{PeerId=network.Peers.Single().Id,Packet=11,Time=time,Sender="设备",Transfers=new[]{new FileTransferState{Id=3,Name="保存.txt",LocalPath=local,Size=2,Status="已保存"}}};
                main.TrackTransfer(first);window.NotifyRecordsChanged();window.NotifyRecordsChanged();Check(timer.Enabled,"事件没有唤醒刷新");Tick(timer);Check(!timer.Enabled,"完成项未重新休眠");
                ListBox list=Field<ListBox>(window,"list");Check(list.Items.Count==1,"事件未加入新任务");Field<Button>(window,"action").Focus();File.Delete(local);Tick(timer);Check(Field<Button>(window,"action").Text=="打开文件位置","500ms 路径重复访问磁盘");
                Tick(storage);Pump(250);Check(main.IsLocalFileMissing(local),"3s 后台检查未发现外部删除");
                window.LocalNow=()=>time.AddDays(1);Tick(storage);Check(Field<DateTime>(window,"lastListDate")==time.Date.AddDays(1),"空闲跨日未刷新");
                var queued=new FileTransferState{Id=4,Name="排队.txt",Size=2,Status="排队中"};var next=new ChatRecord{PeerId=first.PeerId,Packet=12,Sender="设备",Time=time.AddMinutes(1),Transfers=new[]{queued}};
                main.TrackTransfer(next);Tick(storage);list.SelectedIndex=0;Button action=Field<Button>(window,"action");Check(action.Text=="暂停排队" && timer.Enabled,"排队任务没有暂停操作");action.PerformClick();
                Check(queued.Status=="已暂停"&&first.Transfers[0].Status=="已保存","暂停未精确作用于排队项");window.Close();main.ExitApplication();
            }
        }
        private static void Guests()
        {
            var store=new LocalStore(Path.Combine(output,"guest"));var settings=new AppSettings{CloseToTray=false,Notifications=false,ReceiveFolder=Path.Combine(store.Root,"received")};
            using(LanService network=new LanService(settings,LoopbackPorts.Chat(),true,"group-b-guest"))using(MainForm main=new MainForm(network,store))using(GuestWindow window=new GuestWindow(main,network)){
                main.Show();window.Show();Pump(60);Field<ToggleSwitch>(window,"allowText").Checked=true;Field<Button>(window,"start").PerformClick();GuestTransfer first=Field<GuestTransfer>(window,"session");
                System.Threading.Tasks.Task.Run(()=>Call(window,"CloseNetworkSession")).Wait();Check(!first.Active,"切网未立即撤销旧会话");window.Stop();
                Check(Field<Label>(window,"state").Text.Contains("网络已切换"),"旧会话原因被手动停止覆盖");
                Field<ToggleSwitch>(window,"allowText").Checked=true;Field<Button>(window,"start").PerformClick();GuestTransfer next=Field<GuestTransfer>(window,"session");Application.DoEvents();
                Check(next!=first&&ReferenceEquals(Field<GuestTransfer>(window,"session"),next)&&next.Active,"旧切网回调误停新会话");
                IDictionary uploads=Field<IDictionary>(next,"uploads");object pending=Activator.CreateInstance(typeof(GuestTransfer).GetNestedType("Upload",BindingFlags.NonPublic),true);pending.GetType().GetField("Partial",Private).SetValue(pending,store.Root);uploads.Add("cleanup-test",pending);
                typeof(GuestTransfer).GetField("lifetimeMilliseconds",Private).SetValue(next,0L);Tick(Field<Timer>(window,"timer"));
                Check(next.EndReason==GuestTransfer.StopReason.Expired&&next.CleanupError!=null && Field<Label>(window,"state").Text==next.CleanupError,"到期提示覆盖了清理失败");
                Field<ToggleSwitch>(window,"allowText").Checked=true;Field<Button>(window,"start").PerformClick();Field<Button>(window,"start").PerformClick();Check(Field<Label>(window,"state").Text.Contains("完整文件已保留"),"手动停止状态不正确");window.Close();main.ExitApplication();
            }
        }
        [STAThread] public static int Main(string[] args)
        {
            output=Directory.CreateDirectory(args[0]).FullName;Application.EnableVisualStyles();Application.SetCompatibleTextRenderingDefault(false);Application.SetUnhandledExceptionMode(UnhandledExceptionMode.ThrowException);
            Run("长草稿原生视口、尾字符、选区与 IME",LongDraft);Run("四档 DPI、18pt、连接码实测、主题与字体所有权",LayoutAndTheme);Run("传输队列暂停、事件唤醒、外部删除与跨日",Transfers);Run("访客按实例与原因收尾并保留清理错误",Guests);
            return failed==0?0:1;
        }
    }
}
