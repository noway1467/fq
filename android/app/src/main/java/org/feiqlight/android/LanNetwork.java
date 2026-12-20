package org.feiqlight.android;

import android.net.*;
import org.feiqlight.android.core.LanNode;
import java.io.IOException;
import java.net.*;
import java.util.*;

/** 仅绑定飞Q自己的套接字，不更改系统代理、VPN 或其他应用的路由。 */
final class LanNetwork implements LanNode.SocketBinding {
    static final String DISCONNECTED_STATUS = "网络已断开，等待 Wi-Fi、热点或以太网";
    static final class LocalLink {
        final Inet4Address address;
        final int prefix;
        LocalLink(Inet4Address address,int prefix) { this.address=address; this.prefix=prefix; }
    }
    static final class LocalInterface {
        final String name;
        final boolean up, loopback, pointToPoint, virtual;
        final List<LocalLink> links;
        LocalInterface(String name,boolean up,boolean loopback,boolean pointToPoint,boolean virtual,List<LocalLink> links) {
            this.name=name; this.up=up; this.loopback=loopback; this.pointToPoint=pointToPoint; this.virtual=virtual;
            this.links=Collections.unmodifiableList(new ArrayList<>(links));
        }
    }
    interface InterfaceLookup { List<LocalInterface> list() throws IOException; }
    interface DatagramFactory { DatagramSocket create(InetSocketAddress source) throws SocketException; }
    private static final String[] HOTSPOT_PREFIXES={"ap","swlan","softap","wlan","wifi","hotspot","tether","rndis","usb","ncm","p2p","eth"};
    private static final String[] BLOCKED_PREFIXES={"rmnet","ccmni","pdp","wwan","clat","v4-","tun","tap","ppp","ipsec","wg","sit","ip6tnl","gre","dummy","lo","svnet","seth","qmi","clash","meta","mihomo","sing","v2ray","neko","tailscale","zerotier","utun"};
    private final ConnectivityManager manager;
    private final InterfaceLookup interfaceLookup;
    private final DatagramFactory datagramFactory;
    private final Map<DatagramSocket,Network> bound=new WeakHashMap<>();
    private final Set<Network> trackedNetworks=new LinkedHashSet<>();
    private Network cachedNetwork;
    private LinkProperties cachedLinks;
    private boolean cachedLocal,cachedVpn,cachedBindSocketBlocked;
    private List<LocalLink> cachedLocalLinks=Collections.emptyList();
    private List<InetAddress> cachedLocalBroadcasts=Collections.emptyList();
    private Object cachedKey;
    private final java.util.concurrent.atomic.AtomicLong revision=new java.util.concurrent.atomic.AtomicLong(1);
    private long checkedRevision;
    private long checkedAt;
    private IOException cachedFailure;
    LanNetwork(ConnectivityManager manager) { this(manager,LanNetwork::systemInterfaces); }
    LanNetwork(ConnectivityManager manager,InterfaceLookup interfaceLookup) { this(manager,interfaceLookup,DatagramSocket::new); }
    LanNetwork(ConnectivityManager manager,InterfaceLookup interfaceLookup,DatagramFactory datagramFactory) { this.manager=manager; this.interfaceLookup=interfaceLookup;this.datagramFactory=datagramFactory; }
    @Override public void changed() {revision.incrementAndGet();}
    synchronized void track(Network network) {trackedNetworks.add(network);changed();}
    synchronized void lost(Network network) {trackedNetworks.remove(network);changed();}
    synchronized void clearTrackedNetworks() {trackedNetworks.clear();bound.clear();cachedBindSocketBlocked=false;changed();}
    static boolean physical(NetworkCapabilities capabilities) {
        return capabilities!=null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            && (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)||capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
    }
    private static List<LocalInterface> systemInterfaces() throws IOException {
        Enumeration<NetworkInterface> interfaces=NetworkInterface.getNetworkInterfaces();
        if(interfaces==null) return Collections.emptyList();
        List<LocalInterface> result=new ArrayList<>();
        while(interfaces.hasMoreElements()) {
            NetworkInterface net=interfaces.nextElement();
            try {
                List<LocalLink> links=new ArrayList<>();
                for(InterfaceAddress item:net.getInterfaceAddresses())
                    if(item.getAddress() instanceof Inet4Address) links.add(new LocalLink((Inet4Address)item.getAddress(),item.getNetworkPrefixLength()));
                result.add(new LocalInterface(net.getName(),net.isUp(),net.isLoopback(),net.isPointToPoint(),net.isVirtual(),links));
            } catch(SocketException ignored) {
                // 跳过瞬态不可读网卡，避免单个接口波动影响其他可用热点或网卡。
            }
        }
        return result;
    }
    private static boolean hasPrefix(String name,String[] prefixes) {
        for(String prefix:prefixes) if(name.startsWith(prefix)) return true;
        return false;
    }
    private static boolean isHotspotInterface(LocalInterface item,Set<String> excluded) {
        if(!item.up || item.loopback || item.pointToPoint || item.virtual || item.name==null) return false;
        String name=item.name.trim().toLowerCase(Locale.ROOT);
        if(name.isEmpty() || excluded.contains(name) || hasPrefix(name,BLOCKED_PREFIXES)) return false;
        return hasPrefix(name,HOTSPOT_PREFIXES);
    }
    private static InetAddress broadcastAddress(Inet4Address address,int prefix,int minPrefix) throws UnknownHostException {
        if(prefix<minPrefix || prefix>30) return null;
        byte[] bytes=address.getAddress();
        for(int i=0;i<4;i++) {int bits=Math.max(0,Math.min(8,prefix-i*8));bytes[i]|=(byte)(255>>>bits);}
        return InetAddress.getByAddress(bytes);
    }
    synchronized Network select() throws IOException {
        long version=revision.get();
        if(version!=checkedRevision || System.nanoTime()-checkedAt>java.util.concurrent.TimeUnit.SECONDS.toNanos(5)) {
            // 网络回调主动失效，短 TTL 补漏；同一批发现/ACK 不再逐包调用系统 Binder。
            Object previousKey=cachedKey;
            checkedRevision=version;checkedAt=System.nanoTime();cachedFailure=null;cachedNetwork=null;cachedLinks=null;cachedLocal=false;cachedVpn=false;cachedLocalLinks=Collections.emptyList();cachedLocalBroadcasts=Collections.emptyList();cachedKey=null;
            try {
                scan();
            }
            catch(IOException e){cachedFailure=e;}
            catch(RuntimeException e){cachedFailure=new IOException("无法读取局域网状态，请检查系统网络权限",e);}
            if(!Objects.equals(previousKey,cachedKey))cachedBindSocketBlocked=false;
        }
        if(cachedFailure!=null)throw new IOException(cachedFailure.getMessage(),cachedFailure);
        return cachedNetwork;
    }
    @Override public synchronized Object networkKey() throws IOException {select();return cachedKey;}

    static final class GuestNetwork {
        static final GuestNetwork LOOPBACK = new GuestNetwork("loopback", false, null);
        final String key;
        private final boolean wifi;
        private final Object connectionKey;

        GuestNetwork(String key, boolean wifi, Object connectionKey) {
            this.key = key;
            this.wifi = wifi;
            this.connectionKey = connectionKey;
        }

        boolean sameConnection(GuestNetwork other) {
            return wifi == other.wifi && key.equals(other.key) && Objects.equals(connectionKey, other.connectionKey);
        }

        // 旧清单把身份、接口、网关、带前缀的 IPv4 列表写在同一行。只允许人工核对缺失的 Wi-Fi 身份。
        boolean canConfirm(String saved) {
            if (!wifi || key.equals(saved)) return false;
            int split = saved.indexOf('/');
            int current = key.indexOf('/');
            if (split < 0 || current < 0 || !saved.substring(split).equals(key.substring(current))) return false;
            String identity = saved.substring(0, split);
            if (identity.matches("network:-?[0-9]+")) return true;
            return identity.matches("wifi:[0-9]+") && key.startsWith("network:");
        }

        static String originalAddress(String saved) {
            String[] parts = saved.split("/", 5);
            if (parts.length != 5 || !parts[0].matches("(network:-?|wifi:)[0-9]+")) return "";
            return parts[3].matches("[0-9]+[.][0-9]+[.][0-9]+[.][0-9]+") ? parts[3] : "";
        }
    }

    synchronized GuestNetwork guestNetwork() throws IOException {
        Network network = select();
        if (cachedLocal) return new GuestNetwork(cachedKey.toString(), false, cachedKey);
        if (network == null) throw new IOException("没有可用于分享的局域网地址");
        List<String> routes = new ArrayList<>();
        for (RouteInfo route : cachedLinks.getRoutes()) {
            if (route.getGateway() instanceof Inet4Address && route.isDefaultRoute())
                routes.add(route.getGateway().getHostAddress());
        }
        Collections.sort(routes);
        // Network 句柄只在本次连接内稳定，不能仅凭相同子网自动认定是原 Wi-Fi。
        String identity = "network:" + network.getNetworkHandle();
        NetworkCapabilities caps = manager.getNetworkCapabilities(network);
        if (!physical(caps)) throw new IOException("局域网已切换，请稍后重试");
        if (android.os.Build.VERSION.SDK_INT >= 29
                && caps.getTransportInfo() instanceof android.net.wifi.WifiInfo) {
            int id = ((android.net.wifi.WifiInfo) caps.getTransportInfo()).getNetworkId();
            if (id >= 0) identity = "wifi:" + id;
        }
        String addresses = cachedLinks.getLinkAddresses().stream()
                .filter(link -> link.getAddress() instanceof Inet4Address)
                .map(LinkAddress::toString).sorted().collect(java.util.stream.Collectors.joining(","));
        String name = cachedLinks.getInterfaceName();
        boolean wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) && name != null && !name.isEmpty();
        return new GuestNetwork(identity + "/" + name + "/" + routes + "/" + addresses, wifi, cachedKey);
    }
    private void scan() throws IOException {
        Network chosen=null; LinkProperties chosenLinks=null; int best=-1;
        Set<String> nonLanInterfaces=new HashSet<>();
        if(manager!=null) {
            // 回调中的底层网络可能尚未出现在全量快照中，合并后再读取当前能力，不能使用失效网络。
            Set<Network> networks=new LinkedHashSet<>();
            Network[] snapshot=manager.getAllNetworks();
            if(snapshot!=null)networks.addAll(Arrays.asList(snapshot));
            networks.addAll(trackedNetworks);
            for(Network network:networks) {
                NetworkCapabilities capabilities=manager.getNetworkCapabilities(network);
                if(capabilities==null){trackedNetworks.remove(network);continue;}
                if(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN))cachedVpn=true;
                LinkProperties links=manager.getLinkProperties(network);
                String name=links==null||links.getInterfaceName()==null?"":links.getInterfaceName().trim().toLowerCase(Locale.ROOT);
                if(!physical(capabilities)) {
                    // 部分 VPN 的 LinkProperties 报告底层 wlan/eth；只排除确属蜂窝或隧道的接口。
                    boolean cellular=!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)&&capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
                    if(!name.isEmpty()&&(cellular||hasPrefix(name,BLOCKED_PREFIXES)))nonLanInterfaces.add(name);
                    continue;
                }
                if(links==null || links.getLinkAddresses().stream().noneMatch(a->a.getAddress() instanceof Inet4Address)) {
                    if(!name.isEmpty())nonLanInterfaces.add(name);
                    continue;
                }
                // 无互联网的局域网也能通信，不要求 INTERNET / VALIDATED 能力。
                int score=capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)?2:1;
                if(score>best) {chosen=network;chosenLinks=links;best=score;}
            }
        }
        if(chosen!=null) {
            List<String> addresses=new ArrayList<>();
            List<LocalLink> chosenLocalLinks=new ArrayList<>();
            Set<InetAddress> chosenLocalBroadcasts=new LinkedHashSet<>();
            for(LinkAddress link:chosenLinks.getLinkAddresses())if(link.getAddress() instanceof Inet4Address){
                addresses.add(link.toString());
                Inet4Address ipv4=(Inet4Address)link.getAddress();
                if(ipv4.isSiteLocalAddress()){
                    int first=ipv4.getAddress()[0]&255;
                    InetAddress broadcast=broadcastAddress(ipv4,link.getPrefixLength(),first==10?8:first==172?12:16);
                    if(broadcast!=null){chosenLocalLinks.add(new LocalLink(ipv4,link.getPrefixLength()));chosenLocalBroadcasts.add(broadcast);}
                }
            }
            Collections.sort(addresses);
            cachedNetwork=chosen;cachedLinks=chosenLinks;
            cachedLocalLinks=Collections.unmodifiableList(chosenLocalLinks);
            cachedLocalBroadcasts=Collections.unmodifiableList(new ArrayList<>(chosenLocalBroadcasts));
            cachedKey=Arrays.asList(chosen,chosenLinks.getInterfaceName(),addresses);
            return;
        }
        // Android 个人热点/USB 共享不作为客户端 Network 出现在 ConnectivityManager 中，回退识别本地共享私网接口。
        List<String> localKeys=new ArrayList<>();
        List<LocalLink> localLinks=new ArrayList<>();
        Set<InetAddress> localBroadcasts=new LinkedHashSet<>();
        for(LocalInterface item:interfaceLookup.list()) {
            if(!isHotspotInterface(item,nonLanInterfaces)) continue;
            String normalizedName=item.name.trim().toLowerCase(Locale.ROOT);
            for(LocalLink link:item.links) {
                if(link.address==null || !link.address.isSiteLocalAddress()) continue;
                int first=link.address.getAddress()[0]&255;
                // 子网也必须完整位于 RFC 1918 内，避免错误掩码把广播扩展到公网。
                InetAddress broadcast=broadcastAddress(link.address,link.prefix,first==10?8:first==172?12:16);
                if(broadcast==null) continue;
                localKeys.add(normalizedName+":"+link.address.getHostAddress()+"/"+link.prefix);
                localLinks.add(link);
                localBroadcasts.add(broadcast);
            }
        }
        if(!localKeys.isEmpty()) {
            Collections.sort(localKeys);
            cachedLocal=true;
            cachedLocalLinks=Collections.unmodifiableList(localLinks);
            cachedLocalBroadcasts=Collections.unmodifiableList(new ArrayList<>(localBroadcasts));
            cachedKey=Arrays.asList("local",localKeys);
            return;
        }
        if (cachedVpn) throw new IOException("未找到局域网，请检查网络和 VPN 的局域网访问权限");
    }
    private LocalLink localLink(InetAddress destination) {
        if(!(destination instanceof Inet4Address))return null;
        byte[] target=destination.getAddress();
        LocalLink best=null;
        for(LocalLink link:cachedLocalLinks) {
            byte[] local=link.address.getAddress();boolean same=true;
            for(int i=0;i<4;i++) {
                int bits=Math.max(0,Math.min(8,link.prefix-i*8)),mask=(255<<(8-bits))&255;
                if((target[i]&mask)!=(local[i]&mask)){same=false;break;}
            }
            if(same && (best==null || link.prefix>best.prefix))best=link;
        }
        return best;
    }
    @Override public synchronized boolean allows(InetAddress destination) throws IOException {
        Network network=select();
        // 没有 Network 绑定的热点 socket 会使用系统路由；历史地址只能在当前共享子网内探测。
        if(network!=null){if(!(destination instanceof Inet4Address)||cachedLinks==null)return false;for(LinkAddress link:cachedLinks.getLinkAddresses())if(link.getAddress() instanceof Inet4Address){byte[] a=link.getAddress().getAddress(),b=destination.getAddress();boolean same=true;for(int i=0;i<4;i++){int bits=Math.max(0,Math.min(8,link.getPrefixLength()-i*8)),mask=(255<<(8-bits))&255;if((a[i]&mask)!=(b[i]&mask))same=false;}if(same)return true;}return false;}
        return cachedLocal && localLink(destination)!=null;
    }
    @Override public synchronized void bind(DatagramSocket socket) throws IOException {
        Network network=select();
        if(network==null) {
            if(cachedLocal) return;
            throw new IOException(DISCONNECTED_STATUS);
        }
        if(network.equals(bound.get(socket)))return;
        try {network.bindSocket(socket);bound.put(socket,network);cachedBindSocketBlocked=false;} catch(IOException e) {
            cachedBindSocketBlocked=true;
            bound.remove(socket);
            if(!cachedLocalLinks.isEmpty())return;
            changed();throw blocked(e);
        }
    }
    @Override public synchronized void bind(Socket socket) throws IOException {
        Network network=select();
        if(network==null) {
            if(cachedLocal) return;
            throw new IOException(DISCONNECTED_STATUS);
        }
        try {network.bindSocket(socket);cachedBindSocketBlocked=false;} catch(IOException e) {
            cachedBindSocketBlocked=true;
            if(!cachedLocalLinks.isEmpty())return;
            changed();throw blocked(e);
        }
    }
    @Override public synchronized void bindAccepted(Socket socket) {
        try {
            Network network=select();if(network!=null)network.bindSocket(socket);
        } catch(Throwable ignored) { }
    }
    @Override public synchronized void bind(Socket socket,InetAddress destination) throws IOException {
        Network network=select();
        if(network!=null){
            if (!allows(destination)) throw new IOException("对方不在当前局域网");
            try {network.bindSocket(socket);cachedBindSocketBlocked=false;return;}
            catch(IOException e) {
                cachedBindSocketBlocked=true;
                LocalLink link=localLink(destination);
                if(link!=null){socket.bind(new InetSocketAddress(link.address,0));return;}
                changed();throw blocked(e);
            }
        }
        LocalLink link=localLink(destination);
        if (link == null) throw new IOException("对方不在当前子网，请刷新联系人");
        socket.bind(new InetSocketAddress(link.address,0));
    }
    @Override public synchronized boolean shouldRetryWithoutSourceBind(InetAddress destination)throws IOException {
        select();
        return cachedVpn&&(cachedBindSocketBlocked||cachedLocal)&&localUnicast(destination)&&allows(destination);
    }
    private boolean localUnicast(InetAddress destination) {
        LocalLink link=localLink(destination);
        if(link==null||cachedLocalBroadcasts.contains(destination)||"255.255.255.255".equals(destination.getHostAddress()))return false;
        for(LocalLink local:cachedLocalLinks)if(local.address.equals(destination))return false;
        byte[] network=link.address.getAddress();
        for(int i=0;i<4;i++){int bits=Math.max(0,Math.min(8,link.prefix-i*8)),mask=(255<<(8-bits))&255;network[i]=(byte)(network[i]&mask);}
        return !Arrays.equals(network,destination.getAddress());
    }
    @Override public synchronized void send(DatagramSocket receiver,byte[] bytes,InetSocketAddress destination)throws IOException {
        Network network=select();
        // 扫描缓存刷新不能把之前绑定失败的 socket 误认为已绑定，导致广播重新走 VPN。
        IOException boundFailure=null;
        if(network!=null && network.equals(bound.get(receiver))) {
            try {receiver.send(new DatagramPacket(bytes,bytes.length,destination));return;}
            catch(IOException error) {
                if(receiver.isClosed())throw error;
                boundFailure=error;
            }
        }
        LocalLink link=localLink(destination.getAddress());
        if(link==null) {
            if(boundFailure!=null)throw blocked(boundFailure);
            throw new IOException("对方不在当前共享网络");
        }
        // 发送 socket 绑定热点本地地址，应用只使用当前共享子网；回复端口由发现报文明确提供。
        try(DatagramSocket sender=datagramFactory.create(new InetSocketAddress(link.address,0))){sender.setBroadcast(true);sender.send(new DatagramPacket(bytes,bytes.length,destination));}
        catch(IOException error){
            if(boundFailure!=null)error.addSuppressed(boundFailure);
            InetAddress target=destination.getAddress();
            // 无源地址的默认路由仅用于 VPN 允许的当前私网单播；广播绝不进入 TUN 或默认网关。
            if(cachedVpn&&localUnicast(target)&&allows(target)) {
                try(DatagramSocket sender=datagramFactory.create(null)){sender.send(new DatagramPacket(bytes,bytes.length,destination));return;}
                catch(IOException retryError){retryError.addSuppressed(error);throw blocked(retryError);}
            }
            throw blocked(error);
        }
    }
    private IOException blocked(IOException cause) {
        return new IOException(cachedVpn ? "连接受限，请在 VPN 中允许局域网访问" : "连接受限，请检查网络权限", cause);
    }
    @Override public synchronized Collection<InetAddress> broadcasts() throws IOException {
        select();
        return cachedLocalBroadcasts;
    }
    @Override public synchronized String description()throws IOException{
        Network network=select();List<String> addresses=new ArrayList<>();
        if(network!=null&&cachedLinks!=null){for(LinkAddress link:cachedLinks.getLinkAddresses())if(link.getAddress() instanceof Inet4Address)addresses.add(link.toString());return "Wi-Fi / 以太网 · "+String.join("、",addresses);}
        for(LocalLink link:cachedLocalLinks)addresses.add(link.address.getHostAddress()+"/"+link.prefix);
        return addresses.isEmpty()?DISCONNECTED_STATUS:"热点 / USB 共享 · "+String.join("、",addresses);
    }
    @Override public synchronized boolean isLocalAddress(InetAddress address) throws IOException {
        select();
        if (cachedLinks != null && cachedLinks.getLinkAddresses().stream()
                .anyMatch(link -> address.equals(link.getAddress()))) return true;
        return cachedLocalLinks.stream().anyMatch(link -> address.equals(link.address));
    }

    synchronized List<String> addresses()throws IOException {
        Network network=select();List<String> addresses=new ArrayList<>();
        if(network!=null&&cachedLinks!=null){for(LinkAddress link:cachedLinks.getLinkAddresses())if(link.getAddress() instanceof Inet4Address)addresses.add(link.getAddress().getHostAddress());}
        else for(LocalLink link:cachedLocalLinks)addresses.add(link.address.getHostAddress());return addresses;
    }
}
