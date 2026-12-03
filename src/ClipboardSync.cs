using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    // 只保留最近一分钟的当前内容，不把剪贴板写入配置或历史。
    internal sealed class ClipboardSync : IDisposable
    {
        private readonly LanService network;
        private readonly LocalStore store;
        private readonly Action<string> status;
        private readonly Timer timer=new Timer{Interval=650};
        private readonly HashSet<string> attempted=new HashSet<string>();
        private readonly HashSet<string> delivered=new HashSet<string>();
        private HashSet<string> online=new HashSet<string>();
        private uint sequence;
        private string pending,lastHash;
        private DateTime expires;
        private volatile int revision;
        private bool busy;
        private volatile bool disposed;
        [DllImport("user32.dll")] private static extern uint GetClipboardSequenceNumber();

        internal ClipboardSync(LanService network,LocalStore store,Action<string> status)
        {
            this.network=network;this.store=store;this.status=status;
            sequence=GetClipboardSequenceNumber();
            timer.Tick+=delegate { Poll(); };timer.Start();
        }
        internal void SetEnabled(Peer peer,bool enabled)
        {
            if(enabled&&!network.Security.IsTrusted(peer.DeviceId,peer.Fingerprint))throw new IOException("请先与此设备完成配对，再开启同步。");
            string key=peer.DeviceId+"|"+peer.Fingerprint;
            string[] previous=network.Settings.ClipboardSyncPeers;
            var selected=new HashSet<string>(previous??new string[0]);
            if(enabled)selected.Add(key);else selected.Remove(key);
            network.Settings.ClipboardSyncPeers=selected.ToArray();
            try {store.SaveSettings(network.Settings);}
            catch {network.Settings.ClipboardSyncPeers=previous;throw;}
            revision++;pending=null;attempted.Clear();delivered.Clear();lastHash=null;
            if(enabled)ReadCurrent();
            status(enabled?"已开启与 "+peer.DisplayName+" 的剪贴板同步；对方也须开启同步或允许接收":"已关闭与 "+peer.DisplayName+" 的剪贴板同步");
        }
        internal void Received(string text)
        {
            // 远端写入不能再广播给原设备或第三台设备，避免环路。
            sequence=GetClipboardSequenceNumber();lastHash=SecureIdentity.Hash(System.Text.Encoding.UTF8.GetBytes(text));pending=null;revision++;attempted.Clear();delivered.Clear();
        }
        private void ReadCurrent()
        {
            try {
                RemoteDesktop.EnsureDesktop();
                string text=Clipboard.ContainsText()?Clipboard.GetText():null;
                sequence=GetClipboardSequenceNumber();
                string hash=text==null?null:SecureIdentity.Hash(System.Text.Encoding.UTF8.GetBytes(text));
                if(hash==lastHash)return;
                lastHash=hash;pending=null;revision++;attempted.Clear();delivered.Clear();
                if(String.IsNullOrEmpty(text))return;
                Protocol.ClipboardText(text);pending=text;expires=DateTime.UtcNow.AddMinutes(1);
            }
            catch(ExternalException) { /* 剪贴板短暂占用，下个轮询重试。 */ }
            catch(ToolsHttp.HttpError) { pending=null; }
            catch(IOException error) {status("剪贴板未同步："+error.Message);}
        }
        private async void Poll()
        {
            if(disposed)return;
            if((network.Settings.ClipboardSyncPeers??new string[0]).Length==0){pending=null;sequence=GetClipboardSequenceNumber();return;}
            if(sequence!=GetClipboardSequenceNumber())ReadCurrent();
            if(pending!=null&&DateTime.UtcNow>=expires)pending=null;
            if(pending==null)return;
            Peer[] peers=network.Peers.Where(peer=>peer.Online&&!peer.Hidden&&network.ClipboardSyncEnabled(peer)&&network.Security.IsTrusted(peer.DeviceId,peer.Fingerprint)).ToArray();
            var available=new HashSet<string>(peers.Select(peer=>peer.DeviceId+"|"+peer.Fingerprint));
            foreach(string key in available.Except(online))attempted.RemoveWhere(value=>value.StartsWith(key+"|",StringComparison.Ordinal));
            online=available;
            if(busy)return;
            string text=pending;int version=revision,epoch=network.TransportEpoch;
            busy=true;
            try {
                foreach(Peer peer in peers) {
                    string recipient=peer.DeviceId+"|"+peer.Fingerprint;
                    if(delivered.Contains(recipient))continue;
                    string key=recipient+"|"+epoch;
                    if(!attempted.Add(key))continue;
                    Func<bool> current=()=>!disposed&&revision==version&&epoch==network.TransportEpoch&&DateTime.UtcNow<expires&&network.ClipboardSyncEnabled(peer);
                    if(!current())break;
                    try {
                        string result=await Task.Run(()=>network.PushClipboard(peer,text,current));
                        // 成功接收不会因切网失效；只重试未确认项，避免旧内容覆盖对端新复制的文本。
                        if(!disposed&&revision==version&&(result=="OK"||result=="PENDING"))delivered.Add(recipient);
                        if(current()&&result!="OK")status(peer.DisplayName+"："+ClipboardDelivery.ResultText(result));
                    }
                    catch(OperationCanceledException) { }
                    catch(Exception error) {if(current())status(peer.DisplayName+" 的剪贴板未同步："+error.Message);}
                    if(!current())break;
                }
            } finally {busy=false;}
        }
        public void Dispose(){disposed=true;revision++;pending=null;timer.Dispose();}
    }
}
