import org.feiqlight.android.core.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;

public final class Zip64HttpInterop {
    private static void check(boolean value,String reason)throws IOException{if(!value)throw new IOException(reason);}
    public static void main(String[] args)throws Exception {
        Path root=Files.createDirectories(Path.of(args[0]));SecureIdentity host=new SecureIdentity(root.resolve("host").toFile()),client=new SecureIdentity(root.resolve("client").toFile());host.confirmation=client.confirmation=(name,code)->true;
        String hostId="1".repeat(32),clientId="2".repeat(32);check(host.ensureTrusted(clientId,client.fingerprint,"fixture")&&client.ensureTrusted(hostId,host.fingerprint,"fixture"),"夹具信任建立失败");
        LanNode.SocketBinding binding=new LanNode.SocketBinding(){public void bind(DatagramSocket socket){throw new AssertionError("HTTP 夹具不使用 UDP");}public void bind(Socket socket)throws IOException{socket.bind(new InetSocketAddress("127.0.0.1",0));}};
        for(long length:new long[]{(long)Integer.MAX_VALUE+1,StoreZipWriter.ZIP32_SENTINEL+64,StoreZipWriter.MAX_BYTES})
        try(ToolsHttp upstream=new ToolsHttp(0,true,(request,response)->{check(request.method.equals("HEAD"),"长度夹具不能请求大正文");response.begin(200,"application/zip",length,"");},host)) {
            LanNode.Peer peer=new LanNode.Peer(new InetSocketAddress("127.0.0.1",upstream.port()),"host","host","fixture","");peer.deviceId=hostId;peer.fingerprint=host.fingerprint;
            try(ToolsGateway gateway=new ToolsGateway(client,peer,upstream.port(),binding)) {
                URI url=URI.create(gateway.url());String token=url.getRawQuery().substring("access=".length());HttpURLConnection request=(HttpURLConnection)new URL("http://127.0.0.1:"+url.getPort()+"/file?archive=store&gateway="+token).openConnection(Proxy.NO_PROXY);request.setRequestMethod("HEAD");request.setConnectTimeout(3000);request.setReadTimeout(10000);
                try{check(request.getResponseCode()==200,"64 位文件响应被拒绝");check(request.getContentLengthLong()==length&&Long.toString(length).equals(request.getHeaderField("Content-Length")),"网关响应长度溢出");try(InputStream input=request.getInputStream()){check(input.read()==-1,"HEAD 输出了正文");}}finally{request.disconnect();}
            }
            System.out.println("PASS Android TLS gateway HEAD Content-Length="+length);
        }
    }
}
