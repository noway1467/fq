import org.feiqlight.android.core.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;

public final class ReverseInterop {
    private static void waitFor(BooleanSupplier done)throws Exception{for(int i=0;i<600;i++){if(done.getAsBoolean())return;Thread.sleep(100);}throw new IOException("互通等待超时");}
    private static String call(int port,String path,String cookie,String body)throws IOException{
        return new String(callBytes(port,path,cookie,body),StandardCharsets.UTF_8);
    }
    private static byte[] callBytes(int port,String path,String cookie,String body)throws IOException{
        try(Socket socket=new Socket("127.0.0.1",port)){
            socket.setSoTimeout(20000);byte[] content=body==null?new byte[0]:body.getBytes(StandardCharsets.UTF_8);
            socket.getOutputStream().write(((body==null?"GET":"POST")+" "+path+" HTTP/1.1\r\nHost: 127.0.0.1:"+port+"\r\nCookie: "+cookie+"\r\nContent-Type: application/json\r\nContent-Length: "+content.length+"\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));socket.getOutputStream().write(content);
            return socket.getInputStream().readAllBytes();
        }
    }
    private static final byte[] DELTA_FRAME={70,81,70,49,0,0,0,0,1,2,(byte)255,4,1,(byte)144,1,44,0,0};
    private static final byte[] CLIPBOARD_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aJwAAAABJRU5ErkJggg==");
    public static void main(String[] args)throws Exception {
        Path root=Paths.get(args[0]);int port=Integer.parseInt(args[1]),windows=Integer.parseInt(Files.readString(root.resolve("windows-ready")));
        try(LanNode node=new LanNode(port,true,"java","android","Java","test",new LanNode.Listener(){public void peersChanged(){}public void message(LanNode.Peer p,LanNode.Message m,boolean u){}public void error(String text){}})){
            List<String> clipboardText = new java.util.concurrent.CopyOnWriteArrayList<>();
            List<byte[]> clipboardImages = new java.util.concurrent.CopyOnWriteArrayList<>();
            node.allowClipboardPush = true;
            node.clipboardReceiver = new LanClipboard.Receiver() {
                public String receive(LanNode.Peer sender, String text, BooleanSupplier authorized) {
                    if (!authorized.getAsBoolean()) return "REJECTED";
                    clipboardText.add(text);
                    return "OK";
                }
                public String receiveImage(LanNode.Peer sender, byte[] png, BooleanSupplier authorized) {
                    if (!authorized.getAsBoolean()) return "REJECTED";
                    clipboardImages.add(png);
                    return "OK";
                }
            };
            node.setDeviceId("22222222222222222222222222222222");node.configureSecurity(root.resolve("java-security").toFile(),(name,code)->true);node.start();
            ToolsHttp.Handler handler=(request,response)->{if(!node.security().isTrustedFingerprint(request.fingerprint))throw new IOException("未认证请求");response.bytes(200,request.path.equals("/api/screen")?"application/octet-stream":"text/plain",request.path.equals("/api/screen")?DELTA_FRAME:request.method.equals("POST")?request.body:"j".repeat(131077).getBytes(StandardCharsets.UTF_8),"");};
            try(ToolsHttp share=new ToolsHttp(port+1,true,handler,node.security());ToolsHttp remote=new ToolsHttp(port+2,true,handler,node.security())){
                Files.writeString(root.resolve("java-ready"),Integer.toString(port));waitFor(()->Files.exists(root.resolve("windows-done")));
                LanNode.Peer peer=node.peers().stream().filter(p->"11111111111111111111111111111111".equals(p.deviceId)).findFirst().orElseThrow();
                java.lang.reflect.Field connector=LanNode.class.getDeclaredField("peerConnector");connector.setAccessible(true);connector.set(node,java.lang.reflect.Proxy.newProxyInstance(LanNode.class.getClassLoader(),new Class<?>[]{connector.getType()},(proxy,method,values)->{throw new ConnectException("模拟单向阻断");}));
                node.verifyPeer(peer);
                if (clipboardText.size() != 1 ||
                        !"Windows 回连剪贴板 中文 English 😀".equals(clipboardText.get(0)) ||
                        clipboardImages.size() != 1 || !Arrays.equals(CLIPBOARD_PNG, clipboardImages.get(0)))
                    throw new IOException("Windows 反向剪贴板内容不符或重复提交");
                if (!"OK".equals(LanClipboard.push(node, peer, "Android 回连剪贴板 中文 English 😀")) ||
                        !"OK".equals(LanClipboard.pushImage(node, peer, CLIPBOARD_PNG, () -> true)))
                    throw new IOException("Android 反向文字或图片剪贴板失败");
                System.out.println("PASS Windows -> Android: 单向阻断下文字与图片剪贴板各提交一次且内容一致");
                for(int targetPort:new int[]{windows+1,windows+2})try(ToolsGateway gateway=new ToolsGateway(node.security(),peer,targetPort,null,node)){
                    URI uri=URI.create(gateway.url());String redirect=call(uri.getPort(),uri.getRawPath()+"?"+uri.getRawQuery(),"",null);String cookie=Arrays.stream(redirect.split("\r\n")).filter(s->s.startsWith("Set-Cookie: ")).findFirst().orElseThrow().substring(12).split(";")[0];
                    if(!call(uri.getPort(),"/",cookie,null).endsWith("w".repeat(131077)))throw new IOException("Java -> Windows 共享/画面不完整");
                    if(!call(uri.getPort(),"/api/input",cookie,"{\"text\":\"中文😀\"}").endsWith("{\"text\":\"中文😀\"}"))throw new IOException("Java -> Windows 输入丢失");
                    byte[] delta=callBytes(uri.getPort(),"/api/screen?delta=1&since=16973572",cookie,null);
                    if(!Arrays.equals(Arrays.copyOfRange(delta,delta.length-DELTA_FRAME.length,delta.length),DELTA_FRAME)||!new String(delta,StandardCharsets.US_ASCII).contains("application/octet-stream"))throw new IOException("Java网关改变了FQF1二进制元数据");
                    if(!call(uri.getPort(),"/api/clipboard",cookie,"{\"text\":\"单次剪贴板😀\"}").endsWith("{\"text\":\"单次剪贴板😀\"}"))throw new IOException("Java网关剪贴板正文丢失");
                }
                System.out.println("PASS Java -> Windows: 回连身份核验、共享/远控双端口、多段正文、UTF-8 POST、FQF1二进制和剪贴板正文");Files.writeString(root.resolve("java-done"),"done");
            }
        }
    }
}
