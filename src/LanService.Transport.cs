using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Net.Security;
using System.Security.Cryptography;
using System.Threading;
using System.Threading.Tasks;

namespace FeiqLight
{
    public sealed partial class LanService
    {
        // 全部 socket 仍归同一注册表；分类额度防止长文件流挤掉消息与撤销通知。
        private bool RegisterConnection(TcpClient client,ConnectionClass kind,bool outbound=true)
        {
            lock(gate)
            {
                if(disposed)return false;
                if(kind==ConnectionClass.Data)
                    while(dataActive>=12&&idleFileConnections.Count>0)CloseFileConnection(idleFileConnections[0]);
                if(kind==ConnectionClass.Control&&(controlActive>=32||outbound&&outboundControls.Count>=16)
                    ||kind==ConnectionClass.Data&&dataActive>=12||kind==ConnectionClass.Tool&&toolActive>=12)return false;
                connections.Add(client);connectionClasses.Add(client,kind);
                if(kind==ConnectionClass.Control){controlActive++;if(outbound)outboundControls.Add(client);}
                else if(kind==ConnectionClass.Data)dataActive++;
                else toolActive++;
                return true;
            }
        }
        private bool MoveConnection(TcpClient client,ConnectionClass kind)
        {
            lock(gate)
            {
                ConnectionClass previous;
                if(disposed||!connectionClasses.TryGetValue(client,out previous))return false;
                if(previous==kind)return true;
                if(kind==ConnectionClass.Data)
                    while(dataActive>=12&&idleFileConnections.Count>0)CloseFileConnection(idleFileConnections[0]);
                if(kind==ConnectionClass.Data&&dataActive>=12||kind==ConnectionClass.Tool&&toolActive>=12)return false;
                if(previous==ConnectionClass.Control){controlActive--;outboundControls.Remove(client);}
                else if(previous==ConnectionClass.Data)dataActive--;
                else toolActive--;
                connectionClasses[client]=kind;
                if(kind==ConnectionClass.Control)controlActive++;
                else if(kind==ConnectionClass.Data)dataActive++;
                else toolActive++;
                return true;
            }
        }
        private void CancelReverseRequests()
        {
            CloseFileBatches(null);
            transportEpoch++;
            RemoveReleases(item => item.IsPause);
            foreach (ReverseRequest request in reverseRequests.Values) request.Ready.Set();
            reverseRequests.Clear();
        }

        internal Func<UdpClient, byte[], IPEndPoint, Task<int>> SendDatagram =
            (socket, bytes, target) => socket.SendAsync(bytes, bytes.Length, target);
        private int postingDatagrams, postingInterface;

        private void Send(byte[] bytes, IPEndPoint endpoint, RefreshTiming timing = null, bool broadcast = false)
        {
            StartDatagram(bytes, endpoint, timing, broadcast, TransportEpoch).GetAwaiter().GetResult();
        }

        private Task<int> StartDatagram(byte[] bytes, IPEndPoint endpoint, RefreshTiming timing, bool broadcast, int epoch)
        {
            if (timing != null) timing.Step(RefreshPhase.SendWait);
            lock (sendGate)
            {
                while (true)
                {
                    if (epoch != TransportEpoch) throw new TransportUnavailableException("网络已切换，连接已中断。");
                    int index = DatagramInterface(endpoint);
                    if (postingDatagrams == 0)
                    {
                        if (timing != null) timing.Step(RefreshPhase.Route);
                        SelectDatagramInterface(index);
                        postingInterface = index;
                    }
                    if (postingInterface == index) break;
                    Monitor.Wait(sendGate);
                }
                postingDatagrams++;
            }
            try
            {
                // 驱动也可能在返回 Task 前阻塞。同一网卡可以并发提交，切换共用套接字的接口须等提交退出。
                if (timing != null && broadcast) timing.Step(RefreshPhase.BroadcastUdp);
                return SendDatagram(udp, bytes, endpoint);
            }
            finally
            {
                lock (sendGate)
                {
                    postingDatagrams--;
                    if (postingDatagrams == 0) Monitor.PulseAll(sendGate);
                }
            }
        }

        private int DatagramInterface(IPEndPoint endpoint)
        {
            if (disposed) throw new ObjectDisposedException("LanService");
            if (LoopbackOnly && !IPAddress.IsLoopback(endpoint.Address))
                throw new InvalidOperationException("回环测试模式不能连接局域网。");
            if (LoopbackOnly) return 0;
            LanNetwork.Link route = LanNetwork.Route(links, endpoint.Address);
            if (route == null) throw new IOException("目标不在当前物理局域网内，请重新发现设备。");
            return route.Index;
        }

        private void SelectDatagramInterface(int index)
        {
            // 只约束本应用的发送接口，VPN 开启时仍优先使用物理局域网。
            if (!LoopbackOnly)
                udp.Client.SetSocketOption(SocketOptionLevel.IP, (SocketOptionName)31, IPAddress.HostToNetworkOrder(index));
        }

        private void SendExitNotifications()
        {
            if (udp == null || !Monitor.TryEnter(sendGate)) return;
            try
            {
                if (postingDatagrams != 0) return;
                List<Peer> known;
                if (!Monitor.TryEnter(gate)) return;
                try { known = peers.Values.ToList(); }
                finally { Monitor.Exit(gate); }
                UdpClient sender = udp;
                foreach (Peer peer in known)
                {
                    try
                    {
                        SelectDatagramInterface(DatagramInterface(peer.Endpoint));
                        byte[] bytes = Encode(Protocol.Exit, Settings.Nickname, null);
                        sender.BeginSend(bytes, bytes.Length, peer.Endpoint, result => {
                            try { sender.EndSend(result); }
                            catch (SocketException) { }
                            catch (ObjectDisposedException) { }
                        }, null);
                    }
                    catch (SocketException) { }
                    catch (ObjectDisposedException) { }
                    catch (IOException) { }
                    catch (ArgumentException) { }
                    catch (InvalidOperationException) { }
                }
            }
            finally { Monitor.Exit(sendGate); }
        }

        private void AcceptLoop()
        {
            while (!disposed)
            {
                try
                {
                    TcpClient client = tcp.AcceptTcpClient();
                    if(!RegisterConnection(client,ConnectionClass.Control,false)){client.Close();continue;}
                    Task.Run(() => DispatchConnection(client));
                }
                catch (ObjectDisposedException) { break; }
                catch (SocketException e) { if (!disposed) Report("文件服务错误：" + e.Message); }
            }
        }

        private bool DispatchConnection(TcpClient client)
        {
            bool handedOff=false;
            try {
                if(!LoopbackOnly&&LanNetwork.Route(links,((IPEndPoint)client.Client.RemoteEndPoint).Address)==null)return false;
                RequestInput prefix=new RequestInput(client);prefix.Begin(5000);
                if(prefix.ReadByte()!='F'||prefix.ReadByte()!='Q')return false;
                int operation=prefix.ReadByte();if(prefix.ReadByte()!='\n')return false;
                if(operation=='D')ServeDiscovery(client,prefix);
                else if(operation=='2'&&Security!=null)handedOff=ServeSecure(client);
                else if(operation=='R'&&Security!=null)handedOff=AcceptReverse(client,prefix);
            }
            catch(IOException e) {
                // 切网、对端取消及回连抢占会关闭单条连接，不代表监听或联系人已离线。
                // 文件中断仍由传输任务反馈；协议、身份和本地 IO 错误继续向用户报告。
                if(e is EndOfStreamException || e.GetBaseException() is SocketException)ReportConnectionInterrupted();
                else Report("安全连接未完成："+e.Message);
            }
            catch(SocketException) {ReportConnectionInterrupted();}
            catch(System.Security.Authentication.AuthenticationException e) {
                if(e.GetBaseException() is SocketException)ReportConnectionInterrupted();
                else Report("TLS 握手未通过："+e.GetBaseException().Message);
            }
            catch(ObjectDisposedException) {}
            catch(System.ComponentModel.Win32Exception e){Report("TLS 系统凭据失败："+e.NativeErrorCode+" "+e.Message);}
            catch(CryptographicException e){Report("TLS 证书失败："+e.Message);}
            finally {if(!handedOff){client.Close();ReleaseConnection(client);}}
            return handedOff;
        }
        private bool AcceptReverse(TcpClient client,Stream input)
        {
            string ticket = System.Text.Encoding.ASCII.GetString(SecureIdentity.ReadBytes(input, 32));
            lock (gate)
            {
                ReverseRequest request;
                if (!reverseRequests.TryGetValue(ticket, out request) ||
                    !Security.IsTrusted(request.DeviceId, request.Fingerprint)) return false;
                reverseRequests.Remove(ticket);
                // 直连仍在拨号时，其槽位在同一把锁内交给回连；直连已失败时才可能没有空位。
                ReleaseConnection(request.Direct);
                if (MoveConnection(client, request.Kind))
                {
                    request.Client = client;
                    RegisterConnectionFingerprint(client, request.Fingerprint);
                    request.Direct.Close();
                }
                else request.AtCapacity = true;
                request.Ready.Set();
                return request.Client != null;
            }
        }
        // 回连只改变 TCP 建连方向，调用方仍执行原有 TLS、设备配对和业务权限检查。
        internal TcpClient ConnectPeer(Peer peer,int port,CancellationToken cancellation = default(CancellationToken),bool control=false)
        {
            cancellation.ThrowIfCancellationRequested();
            int epoch = TransportEpoch;
            TcpClient direct=new TcpClient(AddressFamily.InterNetwork);ReverseRequest request=null;string ticket=Guid.NewGuid().ToString("N");
            lock(gate){if(!RegisterConnection(direct,control?ConnectionClass.Control:ConnectionClass.Tool)){direct.Close();if(disposed)throw new ObjectDisposedException("LanService");throw new ConnectionCapacityException();}
                RegisterConnectionFingerprint(direct,peer.Fingerprint);
                if(Security.IsTrusted(peer.DeviceId,peer.Fingerprint)){
                    request=new ReverseRequest{
                        DeviceId=peer.DeviceId,Fingerprint=peer.Fingerprint,Port=port,Direct=direct,Kind=control?ConnectionClass.Control:ConnectionClass.Tool
                    };
                    reverseRequests.Add(ticket,request);
                }
                }
            CancellationTokenRegistration registration=cancellation.Register(()=>{
                lock(gate)
                {
                    reverseRequests.Remove(ticket);direct.Close();ReleaseConnection(direct);
                    if(request!=null){if(request.Client!=null){request.Client.Close();ReleaseConnection(request.Client);}request.Ready.Set();}
                }
            });
            try {
                cancellation.ThrowIfCancellationRequested();
                if(LoopbackOnly&&!IPAddress.IsLoopback(peer.Endpoint.Address))throw new IOException("回环模式禁止连接局域网。");
                var destination = new IPEndPoint(peer.Endpoint.Address, port);
                BindClient(direct, destination);
                if(request!=null)Task.Delay(150).ContinueWith(_=>{
                    lock(gate)if(cancellation.IsCancellationRequested||!reverseRequests.ContainsKey(ticket))return;
                    try{
                        Probe(peer.Endpoint);
                    }
                    catch(IOException){
                    }
                    catch(SocketException){
                    }
                    catch(ObjectDisposedException){
                    }
                },TaskScheduler.Default);
                Exception failure=null;
                try{PeerConnector(direct, destination);}
                catch(Exception e){if(!(e is SocketException||e is IOException||e is AggregateException||e is ObjectDisposedException))throw;failure=e;}
                cancellation.ThrowIfCancellationRequested();
                if(failure==null){lock(gate){cancellation.ThrowIfCancellationRequested();reverseRequests.Remove(ticket);if(request==null||request.Client==null){direct.ReceiveTimeout=45000;direct.SendTimeout=15000;return direct;}}}
                direct.Close();ReleaseConnection(direct);
                if(request==null)throw new IOException("无法连接对方。",failure);
                if(!request.Ready.Wait(8000))throw new IOException("无法连接对方，请确认双方已升级并允许局域网连接。",failure);
                cancellation.ThrowIfCancellationRequested();
                lock (gate)
                {
                    if (epoch != transportEpoch) throw new IOException("网络已切换，连接已中断。");
                    if (disposed) throw new IOException("连接已取消。");
                    if (!Security.IsTrusted(request.DeviceId, request.Fingerprint))
                        throw new SecureIdentity.TrustException("设备信任已撤销。");
                    if (request.AtCapacity) throw new ConnectionCapacityException();
                    if (request.Client == null) throw new IOException("对方未建立回连，请等待设备重新上线。");
                }
                request.Client.ReceiveTimeout=45000;request.Client.SendTimeout=15000;return request.Client;
            }catch{direct.Close();ReleaseConnection(direct);lock(gate)if(request!=null&&request.Client!=null){request.Client.Close();ReleaseConnection(request.Client);}throw;}
            finally{registration.Dispose();lock(gate)reverseRequests.Remove(ticket);}
        }
        internal void ReleaseConnection(TcpClient client)
        {
            lock(gate)
            {
                ConnectionClass kind;
                if(connectionClasses.TryGetValue(client,out kind))
                {
                    if(kind==ConnectionClass.Control)controlActive--;
                    else if(kind==ConnectionClass.Data)dataActive--;
                    else toolActive--;
                    connectionClasses.Remove(client);
                }
                outboundControls.Remove(client);connections.Remove(client);connectionFingerprints.Remove(client);probeSockets.Remove(client);
            }
        }
        private void ServeReverse(IPEndPoint endpoint,int servicePort,string ticket,string id,string fingerprint,int epoch)
        {
            int sharePort=Port==65535?65534:Port+1,phonePort=Port>=65534?Port-2:Port+2;
            if(servicePort!=Port&&servicePort!=sharePort&&servicePort!=phonePort)return;
            TcpClient client=new TcpClient(AddressFamily.InterNetwork);
            lock(gate){if(disposed||epoch!=transportEpoch||!Security.IsTrusted(id,fingerprint)||!RegisterConnection(client,servicePort==Port?ConnectionClass.Control:ConnectionClass.Tool)){client.Close();return;}}
            RegisterConnectionFingerprint(client,fingerprint);
            bool handedOff=false;
            try {
                BindClient(client, endpoint);
                if (!client.ConnectAsync(endpoint.Address, endpoint.Port).Wait(8000)) throw new IOException("回连超时。");
                client.ReceiveTimeout=5000;client.SendTimeout=15000;
                byte[] prefix=System.Text.Encoding.ASCII.GetBytes("FQR\n"+ticket);client.GetStream().Write(prefix,0,prefix.Length);
                if(servicePort==Port)handedOff=DispatchConnection(client);else Security.AcceptReverse(servicePort,client);
            }catch(IOException){}catch(SocketException){}catch(ObjectDisposedException){}catch(AggregateException){}
            finally{if(!handedOff){client.Close();ReleaseConnection(client);}}
        }

        private TcpClient SecureConnect(IPEndPoint endpoint, Action<TcpClient> beforeConnect = null,ConnectionClass kind=ConnectionClass.Control)
        {
            if(LoopbackOnly&&!IPAddress.IsLoopback(endpoint.Address))throw new IOException("回环模式禁止连接局域网。");
            TcpClient client=new TcpClient(AddressFamily.InterNetwork);
            if(!RegisterConnection(client,kind)){client.Close();if(disposed)throw new ObjectDisposedException("LanService");throw new ConnectionCapacityException();}
            try {
                if(beforeConnect!=null)beforeConnect(client);
                BindClient(client, endpoint);
                Task connecting=client.ConnectAsync(endpoint.Address,endpoint.Port);
                connecting.ContinueWith(t => { var unused = t.Exception; }, TaskContinuationOptions.OnlyOnFaulted);
                if(!connecting.Wait(8000))throw new IOException("加密连接超时。");
                client.ReceiveTimeout=5000;client.SendTimeout=15000;client.GetStream().Write(new byte[]{70,81,50,10},0,4);return client;
            }
            catch{client.Close();ReleaseConnection(client);throw;}
        }
        internal sealed class TransportUnavailableException : IOException
        {
            internal TransportUnavailableException(string message) : base(message) { }
        }
        internal sealed class SourceChangedException : IOException
        {
            internal readonly int[] FileIds;
            internal SourceChangedException(string message, int[] fileIds) : base(message)
            {
                FileIds = fileIds ?? new int[0];
            }
        }

        private void BindClient(TcpClient client, IPEndPoint destination)
        {
            if (LoopbackOnly) return;
            var current = links;
            if (destination.Port == Port && current.Any(link => link.Address.Equals(destination.Address)))
                throw new TransportUnavailableException("目标地址是本机聊天端口，请等待对方重新上线。");
            LanNetwork.Link route = LanNetwork.Route(current, destination.Address);
            if (route == null) throw new TransportUnavailableException("目标不在当前物理局域网内。");
            client.Client.Bind(new IPEndPoint(route.Address, 0));
            try
            {
                client.Client.SetSocketOption(SocketOptionLevel.IP, (SocketOptionName)31, IPAddress.HostToNetworkOrder(route.Index));
            }
            catch (SocketException) { }
        }
    }
}
