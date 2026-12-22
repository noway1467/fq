package org.feiqlight.android.core;

import java.io.IOException;
import java.net.*;
import java.util.*;
import javax.net.ssl.SSLSocket;

public final class PairingCode {
    public static Runnable watchScannedPairing(LanNode node, Runnable completed) {
        node.sessions.scannedPairingCompleted.set(completed);
        return () -> node.sessions.scannedPairingCompleted.compareAndSet(completed, null);
    }

    public final String deviceId,fingerprint;
    public final List<InetSocketAddress> endpoints;
    PairingCode(String id,String fingerprint,List<InetSocketAddress> endpoints){this.deviceId=id;this.fingerprint=fingerprint;this.endpoints=Collections.unmodifiableList(new ArrayList<>(endpoints));}
    public static PairingCode parse(String text)throws IOException {
        String prefix="feiq://pair/v1?";
        if(text==null||text.length()>1024||!text.startsWith(prefix)||!text.matches("[!-~]+"))throw new IOException("连接码格式无效");
        String[] fields=text.substring(prefix.length()).split("&",-1);
        if(fields.length!=3||!fields[0].startsWith("id=")||!fields[1].startsWith("fp=")||!fields[2].startsWith("ep="))throw new IOException("连接码字段无效");
        String id=fields[0].substring(3),fingerprint=fields[1].substring(3);
        if(!id.equals(Protocol.normalizeDeviceId(id))||!SecureIdentity.validFingerprint(fingerprint))throw new IOException("连接码设备身份无效");
        String[] entries=fields[2].substring(3).split(",",-1);
        if(entries.length<1||entries.length>4)throw new IOException("连接码应包含 1 至 4 个局域网地址");
        List<InetSocketAddress> endpoints=new ArrayList<>();
        for(String entry:entries){
            if(!entry.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}:[0-9]{1,5}"))throw new IOException("连接码地址格式无效");
            InetSocketAddress endpoint=LanNode.endpoint(entry);
            String host=entry.substring(0,entry.indexOf(':'));
            if (!host.equals(endpoint.getAddress().getHostAddress()) || !privateAddress(endpoint.getAddress())
                    || endpoints.contains(endpoint)) throw new IOException("连接码中的局域网地址无效或重复");
            endpoints.add(endpoint);
        }
        return new PairingCode(id,fingerprint,endpoints);
    }
    public static String create(String id,String fingerprint,List<String> addresses,int port)throws IOException {
        List<String> entries=new ArrayList<>();
        for(String address:addresses){if(entries.size()==4)break;if(address.matches("[0-9]+(\\.[0-9]+){3}")&&privateAddress(InetAddress.getByName(address))&&!entries.contains(address+":"+port))entries.add(address+":"+port);}
        return parse("feiq://pair/v1?id="+id+"&fp="+fingerprint+"&ep="+String.join(",",entries)).toString();
    }
    public static boolean privateAddress(InetAddress address){byte[] b=address.getAddress();return b.length==4&&(b[0]==10||(b[0]&255)==172&&(b[1]&255)>=16&&(b[1]&255)<=31||(b[0]&255)==192&&(b[1]&255)==168);}
    @Override public String toString(){List<String> entries=new ArrayList<>();for(InetSocketAddress endpoint:endpoints)entries.add(endpoint.getAddress().getHostAddress()+":"+endpoint.getPort());return "feiq://pair/v1?id="+deviceId+"&fp="+fingerprint+"&ep="+String.join(",",entries);}
    public LanNode.Peer connect(LanNode node)throws IOException {
        int epoch = node.transportEpoch();
        node.security.checkScannedIdentity(deviceId,fingerprint);
        if(deviceId.equals(node.deviceId))throw new IOException("这是本机的连接码");
        IOException last=null;
        for(InetSocketAddress endpoint:endpoints){
            if(node.loopback?!endpoint.getAddress().isLoopbackAddress():!privateAddress(endpoint.getAddress())||node.socketBinding==null||!node.socketBinding.allows(endpoint.getAddress()))continue;
            Socket raw=null;
            try {
                raw=node.secureConnect(endpoint);
                try(SSLSocket socket=node.sessions.authenticatedClient(raw,fingerprint)) {
                    Protocol.Packet remote=node.sessions.authenticateSecureClient(socket,deviceId,fingerprint,"扫码设备",false,false,true);
                    SecureIdentity.writeText(socket.getOutputStream(),"V\n"+node.port);SecureIdentity.writeFrame(socket.getOutputStream(),node.sessions.secureHello());
                    if(!"OK".equals(SecureIdentity.readText(socket.getInputStream(),16)))throw new IOException("对方未确认连接");
                    return node.discovery.verifyInEpoch(remote, endpoint, epoch);
                }
            }catch(SecureIdentity.TrustException denied){throw denied;}
            catch(IOException error){last=error;}
            finally{LanNode.closeSocket(raw);if(raw!=null)node.releaseConnection(raw);}
        }
        throw new IOException("无法连接对方，请确认双方在同一局域网", last);
    }
}
