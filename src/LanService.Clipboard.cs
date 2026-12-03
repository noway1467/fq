using System;
using System.IO;
using System.Net.Security;
using System.Net.Sockets;
using System.Text;

namespace FeiqLight
{
    public sealed partial class LanService
    {
        public Func<Peer,string,Func<bool>,string> ReceiveClipboard;

        internal bool ClipboardSyncEnabled(Peer peer)
        {
            return peer!=null && SecureIdentity.ValidFingerprint(peer.Fingerprint) &&
                Array.IndexOf(Settings.ClipboardSyncPeers??new string[0],peer.DeviceId+"|"+peer.Fingerprint)>=0;
        }
        public string PushClipboard(Peer peer,string text,Func<bool> current=null)
        {
            Protocol.ClipboardText(text);
            RequireSecurePeer(peer.DeviceId,peer.Fingerprint);
            if(!Security.IsTrusted(peer.DeviceId,peer.Fingerprint))throw new IOException("请先与此设备完成配对。");
            using(TcpClient client=SecurePeerConnect(peer))try {
                using(SslStream stream=Security.Client(client,peer.Fingerprint)) {
                    AuthenticateSecureClient(stream,peer.DeviceId,peer.Fingerprint,peer.DisplayName,true,true);
                    if(current!=null&&!current())throw new OperationCanceledException();
                    SecureIdentity.WriteText(stream,"C\n"+Port);
                    SecureIdentity.WriteFrame(stream,new UTF8Encoding(false,true).GetBytes(text));
                    stream.ReadTimeout=6000;
                    try {return SecureIdentity.ReadText(stream,32);}
                    catch(EndOfStreamException){throw new IOException("对方版本不支持直接推送剪贴板。");}
                }
            } finally {ReleaseConnection(client);}
        }

        private string AcceptClipboard(Packet identity,RequestInput input)
        {
            byte[] bytes=SecureIdentity.ReadFrame(input,16384);
            var peer=new Peer{DeviceId=identity.DeviceId,Fingerprint=identity.Fingerprint,Nickname=identity.Body};
            if(!Settings.AllowLanClipboardPush&&!ClipboardSyncEnabled(peer))return "DISABLED";
            string text;
            try {text=new UTF8Encoding(false,true).GetString(bytes);Protocol.ClipboardText(text);}
            catch(DecoderFallbackException){return "REJECTED";}
            catch(IOException){return "REJECTED";}
            int epoch=TransportEpoch;
            Func<bool> authorized=()=>!disposed&&epoch==TransportEpoch&&(Settings.AllowLanClipboardPush||ClipboardSyncEnabled(peer))&&Security.IsTrusted(identity.DeviceId,identity.Fingerprint);
            var receive=ReceiveClipboard;
            if(!authorized()||receive==null)return "REJECTED";
            return receive(peer,text,authorized);
        }
    }
}
