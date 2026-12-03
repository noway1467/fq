package org.feiqlight.android.core;

import java.io.IOException;
import java.io.EOFException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLSocket;
import java.util.function.BooleanSupplier;

public final class LanClipboard {
    private LanClipboard() { }
    public interface Receiver {String receive(LanNode.Peer peer,String text,BooleanSupplier authorized);}
    public static byte[] encode(String text)throws IOException {
        if(text==null||text.isEmpty()||text.length()>4000||text.indexOf(0)>=0)
            throw new IOException("剪贴板文字须为 1 至 4000 字，不能包含空字符");
        ByteBuffer encoded=StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text));
        if(encoded.remaining()>12000)throw new IOException("剪贴板文字超过 12000 字节，请用文件传输");
        byte[] bytes=new byte[encoded.remaining()];encoded.get(bytes);return bytes;
    }
    static String receive(LanNode node,Protocol.Packet identity,RequestInput input)throws IOException {
        byte[] bytes=SecureIdentity.readFrame(input,16384);
        LanNode.Peer peer=new LanNode.Peer(null,identity.login,identity.host,identity.body,identity.extra);peer.deviceId=identity.deviceId;peer.fingerprint=identity.fingerprint;
        if(!node.allowClipboardPush&&!node.clipboardSyncAllowed.test(peer))return "DISABLED";
        String text;
        try {text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();encode(text);}
        catch(IOException invalid){return "REJECTED";}
        int epoch=node.transportEpoch();
        BooleanSupplier authorized=()->!node.closed&&epoch==node.transportEpoch()&&(node.allowClipboardPush||node.clipboardSyncAllowed.test(peer))&&node.security.isTrusted(identity.deviceId,identity.fingerprint);
        Receiver receiver=node.clipboardReceiver;
        if(receiver==null||!authorized.getAsBoolean())return "REJECTED";
        return receiver.receive(peer,text,authorized);
    }
    public static String push(LanNode node,LanNode.Peer peer,String text)throws IOException {
        return push(node,peer,text,()->true);
    }
    public static String push(LanNode node,LanNode.Peer peer,String text,BooleanSupplier current)throws IOException {
        byte[] bytes=encode(text);
        if(!node.isPeerTrusted(peer))throw new IOException("请先与此设备完成配对");
        Socket raw=node.secureConnect(peer.endpoint);
        try(SSLSocket socket=node.sessions.authenticatedClient(raw,peer.fingerprint)) {
            node.sessions.authenticateSecureClient(socket,peer.deviceId,peer.fingerprint,peer.name,true,true);
            if(!current.getAsBoolean())throw new java.util.concurrent.CancellationException();
            SecureIdentity.writeText(socket.getOutputStream(),"C\n"+node.port);
            SecureIdentity.writeFrame(socket.getOutputStream(),bytes);socket.setSoTimeout(6000);
            try{return SecureIdentity.readText(socket.getInputStream(),32);}
            catch(EOFException unsupported){throw new IOException("对方版本不支持直接推送剪贴板",unsupported);}
        } finally {LanNode.closeSocket(raw);node.releaseConnection(raw);}
    }
}
