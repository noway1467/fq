using System;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal static class ClipboardDelivery
    {
        internal static string Receive(Control owner,Peer peer,string text,Func<bool> authorized,Action<string> status,Action<string> received=null)
        {
            if(owner.IsDisposed||!owner.IsHandleCreated)return "REJECTED";
            var completion=new TaskCompletionSource<string>();
            int pending=0;
            try {owner.BeginInvoke(new Action(()=>{
                // 超时和 UI 执行竞争同一状态，已经撤回的请求不能在稍后覆盖剪贴板。
                if(Interlocked.CompareExchange(ref pending,1,0)!=0)return;
                string result="REJECTED";
                try {
                    if(authorized()) {
                        RemoteDesktop.EnsureDesktop();Clipboard.SetText(text);
                        if(received!=null)received(text);
                        status("已收到 "+peer.DisplayName+" 推送的剪贴板文本");result="OK";
                    }
                } catch(ExternalException) { }
                  catch(ToolsHttp.HttpError) { }
                completion.TrySetResult(result);
            }));}catch(InvalidOperationException){return "REJECTED";}
            if(!((IAsyncResult)completion.Task).AsyncWaitHandle.WaitOne(4000)) {
                Interlocked.CompareExchange(ref pending,2,0);return "REJECTED";
            }
            return completion.Task.Result;
        }
        internal static string ResultText(string result)
        {
            if(result=="OK")return "已写入对方剪贴板";
            if(result=="PENDING")return "对方应用在后台，已通知对方点击复制";
            if(result=="DISABLED")return "对方未开启与你的剪贴板同步或接收推送";
            if(result=="REJECTED")return "对方未写入剪贴板，请确认未锁屏且剪贴板可用";
            return "对方版本不支持直接推送剪贴板";
        }
    }
}
