using System;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;

namespace FeiqLight
{
    internal sealed class PairingCode
    {
        internal string DeviceId,Fingerprint;
        internal IPEndPoint[] Endpoints;
        internal static PairingCode Parse(string value)
        {
            const string prefix="feiq://pair/v1?";
            if(value==null||value.Length>1024||!value.StartsWith(prefix,StringComparison.Ordinal)||value.Any(c=>c<33||c>126))throw new IOException("连接码格式无效。");
            string[] fields=value.Substring(prefix.Length).Split('&');
            if(fields.Length!=3||!fields[0].StartsWith("id=")||!fields[1].StartsWith("fp=")||!fields[2].StartsWith("ep="))throw new IOException("连接码字段无效。");
            string id=fields[0].Substring(3),fingerprint=fields[1].Substring(3);
            if(Protocol.NormalizeDeviceId(id)!=id||!SecureIdentity.ValidFingerprint(fingerprint))throw new IOException("连接码设备身份无效。");
            string[] entries=fields[2].Substring(3).Split(',');
            if(entries.Length<1||entries.Length>4)throw new IOException("连接码应包含 1 至 4 个局域网地址。");
            var endpoints=entries.Select(entry=>{
                string[] parts=entry.Split(':');IPAddress ip;int port;
                if(parts.Length!=2||!IPAddress.TryParse(parts[0],out ip)||ip.ToString()!=parts[0]||!Private(ip)||
                    !Int32.TryParse(parts[1],NumberStyles.None,CultureInfo.InvariantCulture,out port)||port<1024||port>65535)
                    throw new IOException("连接码中的局域网地址或端口无效。");
                return new IPEndPoint(ip,port);
            }).ToArray();
            if(endpoints.Distinct().Count()!=endpoints.Length)throw new IOException("连接码地址重复。");
            return new PairingCode{DeviceId=id,Fingerprint=fingerprint,Endpoints=endpoints};
        }
        internal static bool Private(IPAddress ip){byte[] b=ip.GetAddressBytes();return b.Length==4&&(b[0]==10||b[0]==172&&b[1]>=16&&b[1]<=31||b[0]==192&&b[1]==168);}
        public override string ToString(){return "feiq://pair/v1?id="+DeviceId+"&fp="+Fingerprint+"&ep="+String.Join(",",Endpoints.Select(e=>e.ToString()));}
    }
    public sealed partial class LanService
    {
        internal string ConnectionCode()
        {
            if (Security == null || !NetworkAvailable) throw new IOException("请先连接局域网。");
            IPEndPoint[] endpoints=links.Select(link=>link.Address).Where(PairingCode.Private).Distinct().Take(4).Select(ip=>new IPEndPoint(ip,Port)).ToArray();
            if (endpoints.Length == 0) throw new IOException("未找到局域网地址。");
            return new PairingCode{DeviceId=Settings.DeviceId,Fingerprint=Security.Fingerprint,Endpoints=endpoints}.ToString();
        }
        internal Peer PairFromCode(PairingCode code)
        {
            int epoch = TransportEpoch;
            Security.CheckScannedIdentity(code.DeviceId,code.Fingerprint);
            if(code.DeviceId==Settings.DeviceId)throw new IOException("这是本机的连接码。");
            Exception last=null;
            foreach(IPEndPoint endpoint in code.Endpoints) {
                if(LoopbackOnly?!IPAddress.IsLoopback(endpoint.Address):!PairingCode.Private(endpoint.Address)||LanNetwork.Route(links,endpoint.Address)==null)continue;
                Peer target=new Peer{DeviceId=code.DeviceId,Fingerprint=code.Fingerprint,Endpoint=endpoint,Nickname="扫码设备"};
                try {
                    using(TcpClient client=SecurePeerConnect(target))try {
                        using(System.Net.Security.SslStream stream=Security.Client(client,code.Fingerprint)) {
                            Packet remote=AuthenticateSecureClient(stream,code.DeviceId,code.Fingerprint,target.DisplayName,false,false,true);
                            SecureIdentity.WriteText(stream,"V\n"+Port);SecureIdentity.WriteFrame(stream,SecureHello());
                            if(SecureIdentity.ReadText(stream,16)!="OK")throw new IOException("对方未确认连接。");
                            return VerifyInEpoch(remote, endpoint, epoch);
                        }
                    } finally{ReleaseConnection(client);}
                }catch(SecureIdentity.TrustException){throw;}
                catch (System.Security.Authentication.AuthenticationException)
                {
                    throw new IOException("设备与连接码不符，已阻止连接。");
                }
                catch(IOException error){last=error;}
                catch(System.Net.Sockets.SocketException error){last=error;}
            }
            throw new IOException("无法连接对方，请确认双方在同一局域网。", last);
        }
    }
}
