using System;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;

namespace FeiqLight.Tests
{
    internal static class Zip64HttpTests
    {
        private static void Check(bool value,string reason){if(!value)throw new Exception(reason);}
        private static int Main(string[] args)
        {
            try
            {
                string root=Path.GetFullPath(args[0]);Directory.CreateDirectory(root);
                using(var serverIdentity=new SecureIdentity(Path.Combine(root,"host")))using(var clientIdentity=new SecureIdentity(Path.Combine(root,"client")))
                {
                    serverIdentity.ConfirmPeer=clientIdentity.ConfirmPeer=(name,code)=>true;
                    string host=new string('1',32),client=new string('2',32);Check(serverIdentity.EnsureTrusted(client,clientIdentity.Fingerprint,"fixture")&&clientIdentity.EnsureTrusted(host,serverIdentity.Fingerprint,"fixture"),"夹具信任建立失败");
                    foreach(long length in new[]{(long)Int32.MaxValue+1,StoreZipStream.Zip32Sentinel+64,StoreZipStream.MaxBytes})
                    using(var upstream=new ToolsHttp(0,true,(request,response)=>{Check(request.Method=="HEAD","长度夹具不能请求大正文");response.Begin(200,"application/zip",length,"");},serverIdentity))
                    {
                        var peer=new Peer{DeviceId=host,Fingerprint=serverIdentity.Fingerprint,Endpoint=new IPEndPoint(IPAddress.Loopback,upstream.Port)};
                        using(var gateway=new ToolsGateway(clientIdentity,peer,upstream.Port,true))
                        {
                            var uri=new Uri(gateway.Url);string token=uri.Query.Substring("?access=".Length);
                            using(var tcp=new TcpClient("127.0.0.1",uri.Port))
                            {
                                tcp.ReceiveTimeout=10000;byte[] head=Encoding.ASCII.GetBytes("HEAD /file?archive=store&gateway="+token+" HTTP/1.1\r\nHost: 127.0.0.1:"+uri.Port+"\r\nConnection: close\r\n\r\n");tcp.GetStream().Write(head,0,head.Length);
                                using(var bytes=new MemoryStream()){tcp.GetStream().CopyTo(bytes);string response=Encoding.ASCII.GetString(bytes.ToArray());Check(response.StartsWith("HTTP/1.1 200 ",StringComparison.Ordinal),"64 位文件响应被拒绝");Check(response.Contains("Content-Length: "+length.ToString(CultureInfo.InvariantCulture)+"\r\n"),"网关响应长度溢出");Check(response.EndsWith("\r\n\r\n",StringComparison.Ordinal),"HEAD 夹具输出了正文");}
                            }
                        }
                        Console.WriteLine("PASS Windows TLS gateway HEAD Content-Length="+length);
                    }
                }
                return 0;
            }catch(Exception error){Console.WriteLine("FAIL ZIP64 HTTP "+error);return 1;}
        }
    }
}
