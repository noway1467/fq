import org.feiqlight.android.core.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public final class AndroidInterop {
    private static void sync(LanNode node,LanNode.Peer peer)throws Exception {var method=LanNode.class.getDeclaredMethod("syncPeer",LanNode.Peer.class);method.setAccessible(true);method.invoke(node,peer);}
    private static void waitFor(java.util.function.BooleanSupplier condition,String reason)throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);while(!condition.getAsBoolean()&&System.nanoTime()<until)Thread.sleep(10);
        if(!condition.getAsBoolean())throw new AssertionError(reason);
    }
    private static final String UNICODE=String.join("",Collections.nCopies(400,"𠮷 e\u0301 👩🏽‍💻 👨‍👩‍👧‍👦 🇨🇳 1️⃣ (๑•̀ㅂ•́)و✧\t\r\n"));
    public static void main(String[] args) throws Exception {
        java.util.concurrent.atomic.AtomicReference<Runnable> cancelAction=new java.util.concurrent.atomic.AtomicReference<>();
        int port=Integer.parseInt(args[0]), windows=Integer.parseInt(args[1]); Path root=Paths.get(args[2]);
        byte[] history=HistoryCipher.decode(Files.readAllBytes(root.resolve("windows-history.fqh")));
        String historyText=new String(history,java.nio.charset.StandardCharsets.UTF_8);
        if(!historyText.contains("跨端压缩加密")||!historyText.contains("English"))throw new AssertionError("Windows→Android 加密历史不兼容");
        Files.write(root.resolve("android-history.fqh"),HistoryCipher.encode(history));
        String password = "跨端恢复🔑 test 42";
        byte[] locked = Files.readAllBytes(root.resolve("windows-protected.fqh"));
        if (!Arrays.equals(history, HistoryCipher.decode(locked, password))) throw new AssertionError("口令备份正文不一致");
        Files.write(root.resolve("android-protected.fqh"), HistoryCipher.encode(history, password));
        locked[48] ^= 1;
        for (byte[] invalid : new byte[][]{locked, Arrays.copyOf(locked, locked.length - 1)}) {
            try {
                HistoryCipher.decode(invalid, password);
                throw new AssertionError("损坏或截断的口令备份通过了校验");
            } catch (IOException expected) {
                if (expected.getMessage() == null) throw expected;
            }
        }
        BlockingQueue<LanNode.Message> incoming=new LinkedBlockingQueue<>(), updates=new LinkedBlockingQueue<>();
        java.util.concurrent.atomic.AtomicBoolean outgoingRate=new java.util.concurrent.atomic.AtomicBoolean(),incomingRate=new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicLong pauseFromWindowsPacket=new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicBoolean pauseFromWindowsSaved=new java.util.concurrent.atomic.AtomicBoolean();
        LanNode.Listener listener=new LanNode.Listener() {
            public void peersChanged() { }
            public void offerCanceled(LanNode.Peer peer,long packet) {Runnable action=cancelAction.get();if(action!=null)action.run();}
            public void error(String text) { System.out.println("NOTICE "+text); }
            public void message(LanNode.Peer peer,LanNode.Message message,boolean update) { if(!message.outgoing) incoming.add(message); if(update) updates.add(message); }
            public void fileProgress(LanNode.Peer peer,long packet,long file,int percent,String state,double rate) {
                if(rate>0)outgoingRate.set(true);
                if(packet==pauseFromWindowsPacket.get()&&file==0) {
                    if("对方已暂停".equals(state)) {
                        try { Files.writeString(root.resolve("pause-from-windows-ok"),"OK"); }
                        catch(IOException ignored) { }
                    } else if("对方已校验保存".equals(state)) {
                        pauseFromWindowsSaved.set(true);
                    }
                }
            }
        };
        try(LanNode node=new LanNode(port,true,"android-test","JVM-Android-Core","安卓测试😀","互通验证",listener)) {
            node.setDeviceId("0123456789abcdef0123456789abcdef");
            java.util.concurrent.atomic.AtomicInteger manualPrompts=new java.util.concurrent.atomic.AtomicInteger(),scanPrompts=new java.util.concurrent.atomic.AtomicInteger();
            node.configureSecurity(root.resolve("android-security").toFile(),(name,code)->{if(code.startsWith("QR\n"))scanPrompts.incrementAndGet();else manualPrompts.incrementAndGet();return true;});
            node.setAvatar("builtin:5");
            node.start();verifyPlaintextBoundary(node);if(!incoming.isEmpty()||!updates.isEmpty())throw new AssertionError("明文业务进入消息状态");
            node.probe(LanNode.endpoint("127.0.0.1:"+windows)); LanNode.Peer peer=null;
            for(int i=0;i<500&&peer==null;i++) { for(LanNode.Peer p:node.peers()) if(p.login.equals("windows-test")) peer=p; Thread.sleep(10); }
            if(peer==null) throw new AssertionError("Windows 发现失败");
            if(peer.deviceId==null || !peer.id().startsWith("device:"))throw new AssertionError("Windows 稳定身份未互通");
            if(!peer.name.equals("Windows 测试👩🏽‍💻")) throw new AssertionError("Windows 昵称乱码");
            if(!"builtin:15".equals(peer.avatar))throw new AssertionError("Windows 内置头像未同步");
            // 人工身份核对不属于已连接后的空闲消息延迟；先完成首次 TLS 配对。
            var codeConstructor=PairingCode.class.getDeclaredConstructor(String.class,String.class,List.class);codeConstructor.setAccessible(true);
            PairingCode code=codeConstructor.newInstance(peer.deviceId,peer.fingerprint,Collections.singletonList(peer.endpoint));code.connect(node);
            if(manualPrompts.get()!=0||!Files.exists(root.resolve("scan-receiver-ok")))throw new AssertionError("Android扫码未免核对或Windows未收到确认");
            node.sendMessage(peer,"SCAN_BACK_PREPARE",Collections.emptyList());LanNode.Message scanReady=incoming.poll(10,TimeUnit.SECONDS);updates.poll(10,TimeUnit.SECONDS);
            if(scanReady==null||!scanReady.text.equals("SCAN_BACK_READY"))throw new AssertionError("反向扫码准备失败");
            node.security().forget(peer.deviceId);Files.writeString(root.resolve("scan-back-go"),"OK");
            LanNode.Message scanDone=incoming.poll(15,TimeUnit.SECONDS);if(scanDone==null||!scanDone.text.equals("SCAN_BACK_DONE")||scanPrompts.get()!=1)throw new AssertionError("Windows扫码Android确认失败：收到="+(scanDone==null?"无":scanDone.text)+"，扫码确认="+scanPrompts.get()+"，人工确认="+manualPrompts.get());
            for(boolean own:new boolean[]{true,false}) {
                LanNode.Message reference=new LanNode.Message();reference.number=777;reference.outgoing=own;reference.text="原消息";
                String text=own?"M3_REFERENCE_SELF":"M3_REFERENCE_PEER";node.sendReply(peer,text,Collections.emptyList(),reference,null);
                LanNode.Message quote=incoming.poll(5,TimeUnit.SECONDS);updates.poll(5,TimeUnit.SECONDS);
                if(quote==null||!quote.text.equals(text+"_OK")||quote.replyPacket!=777||quote.replyOutgoing!=own)throw new AssertionError("双向引用消息号或方向不一致");
            }
            if(!"DISABLED".equals(LanClipboard.push(node,peer,"默认关闭")))throw new AssertionError("Windows剪贴板默认未关闭");
            java.util.concurrent.atomic.AtomicReference<String> clipboard=new java.util.concurrent.atomic.AtomicReference<>();node.allowClipboardPush=true;
            node.clipboardReceiver=(sender,text,authorized)->{if(!authorized.getAsBoolean())return "REJECTED";clipboard.set(text);return "OK";};
            node.sendMessage(peer,"M3_CLIPBOARD_ENABLE",Collections.emptyList());LanNode.Message clipboardReady=incoming.poll(5,TimeUnit.SECONDS);updates.poll(5,TimeUnit.SECONDS);
            if(clipboardReady==null||!clipboardReady.text.equals("M3_CLIPBOARD_READY")||!"Windows 剪贴板😀\n第二行".equals(clipboard.get()))throw new AssertionError("Windows→Android剪贴板失败");
            if(!"OK".equals(LanClipboard.push(node,peer,"Android 剪贴板😀\n第二行")))throw new AssertionError("Android→Windows剪贴板失败");
            node.sendMessage(peer,"M3_CLIPBOARD_CHECK",Collections.emptyList());LanNode.Message clipboardDone=incoming.poll(5,TimeUnit.SECONDS);updates.poll(5,TimeUnit.SECONDS);
            if(clipboardDone==null||!clipboardDone.text.equals("M3_CLIPBOARD_OK"))throw new AssertionError("Windows未验证剪贴板");
            System.out.println("COLLABORATION_INTEROP PASS: 双向扫码确认、同号不同方向引用、默认关闭与双向中文Emoji剪贴板");
            verifyWindowsClientWithTrustedIssuerList(node, peer, root, args[4]);
            for(int i=0;i<5;i++) {
                Thread.sleep(150);long started=System.nanoTime();node.sendMessage(peer,"0",Collections.emptyList());
                LanNode.Message echo=incoming.poll(2,TimeUnit.SECONDS),confirm=updates.poll(2,TimeUnit.SECONDS);
                long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
                if(echo==null||!echo.text.equals("IDLE_ECHO:0")||confirm==null||!confirm.state.equals("已送达")||elapsed>=1000)throw new AssertionError("空闲单字符往返延迟 "+elapsed+" ms");
                System.out.println("WINDOWS_ZERO_ROUNDTRIP_MS="+elapsed);
            }
            node.sendMessage(peer,"REQUEST_AVATAR_IMAGE",Collections.emptyList());LanNode.Message avatarReady=incoming.poll(5,TimeUnit.SECONDS);updates.poll(5,TimeUnit.SECONDS);
            if(avatarReady==null||!avatarReady.text.equals("AVATAR_IMAGE_READY"))throw new AssertionError("Windows 图片头像未发送");
            String avatar="image:"+Base64.getEncoder().encodeToString(Files.readAllBytes(root.resolve("avatar.jpg")));
            for(int i=0;i<200&&!avatar.equals(peer.avatar);i++)Thread.sleep(10);
            if(!avatar.equals(peer.avatar))throw new AssertionError("Windows 图片头像解析不一致");
            node.setAvatar(avatar);node.refresh();node.sendMessage(peer,"VERIFY_AVATAR_IMAGE",Collections.emptyList());LanNode.Message avatarDone=incoming.poll(5,TimeUnit.SECONDS);updates.poll(5,TimeUnit.SECONDS);
            if(avatarDone==null||!avatarDone.text.equals("AVATAR_IMAGE_OK"))throw new AssertionError("Android 图片头像未同步到 Windows");
            System.out.println("AVATAR_INTEROP PASS: 双向内置头像与 JPEG 图片头像一致");
            long size=Long.parseLong(args[3]); byte[] bytes=new byte[65536]; for(int i=0;i<bytes.length;i++) bytes[i]=(byte)(i*17+3);
            File source=root.resolve("安卓资料👩🏽‍💻.bin").toFile();
            try(OutputStream out=new BufferedOutputStream(new FileOutputStream(source))) { for(long left=size;left>0;) { int count=(int)Math.min(left,bytes.length);out.write(bytes,0,count);left-=count; } }
            File second=root.resolve("安卓第二份.txt").toFile();Files.write(second.toPath(),"多文件邀请验证 😀".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            node.sendMessage(peer,"安卓→Windows："+UNICODE,Arrays.asList(source,second));
            LanNode.Message ack=updates.poll(8,TimeUnit.SECONDS); if(ack==null||!ack.state.equals("已送达")) throw new AssertionError("Windows ACK 失败");
            LanNode.Message reply=incoming.poll(120,TimeUnit.SECONDS); if(reply==null||!reply.text.equals("Windows→安卓："+UNICODE)||reply.files.size()!=1||!reply.files.get(0).name.equals("Windows资料😀.bin")) throw new AssertionError("Windows 消息或附件解析失败");
            File destination=root.resolve("android-received.bin").toFile();
            long prefix=Math.min(8L*1024*1024,size/2);
            try(OutputStream out=new FileOutputStream(LanNode.partialFile(peer,reply.number,reply.files.get(0),destination))) { for(long left=prefix;left>0;) {int count=(int)Math.min(left,bytes.length);out.write(bytes,0,count);left-=count;} }
            java.util.concurrent.atomic.AtomicReference<Exception> syncError=new java.util.concurrent.atomic.AtomicReference<>();
            LanNode.Peer syncedPeer=peer;Thread frequentSync=new Thread(()->{try{for(int i=0;i<8;i++){sync(node,syncedPeer);Thread.sleep(50);}}catch(Exception error){syncError.set(error);}},"interop-sync");frequentSync.start();
            boolean capped = size < 64L * 1024 * 1024;
            if (capped) node.setDownloadLimitKiB(1024);
            long download = System.nanoTime();
            node.receiveFile(peer, reply.number, reply.files.get(0), destination,
                    new LanNode.Transfer(), new LanNode.Progress() {
                public void update(int percent) { update(percent,0); }
                public void update(int percent,double rate) {
                    if(rate>0)incomingRate.set(true);
                    if(size>64L*1024*1024)try {Thread.sleep(8);}catch(InterruptedException error){Thread.currentThread().interrupt();throw new IllegalStateException(error);}
                }
            });
            node.setDownloadLimitKiB(0);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - download);
            if (capped && elapsedMs < 1450) throw new AssertionError("Android 限速未生效");
            System.out.println("ANDROID_DOWNLOAD_MS=" + elapsedMs);
            frequentSync.join(10000);
            if (frequentSync.isAlive()) throw new AssertionError("高频同步线程未退出");
            if(syncError.get()!=null)throw syncError.get();
            if(destination.length()!=size||!Arrays.equals(hash(source),hash(destination))) throw new AssertionError("Windows→Android 文件不一致");
            if(size>64L*1024*1024) {if(!outgoingRate.get()||!incomingRate.get())throw new AssertionError("Android 双向传输缺少实际速率");System.out.println("ANDROID_RATE PASS: 收发两端均报告正速率，非零断点续传");}
            node.sendMessage(peer,"REQUEST_TEXT_FILE",Collections.emptyList());
            LanNode.Message textFile=incoming.poll(10,TimeUnit.SECONDS);
            if(textFile==null||textFile.files.size()!=1||!textFile.files.get(0).name.endsWith(".txt"))throw new AssertionError("Windows 自动 TXT 邀请失败");
            File textTarget=root.resolve("android-long-text.txt").toFile();node.receiveFile(peer,textFile.number,textFile.files.get(0),textTarget,new LanNode.Transfer(),null);
            if(!new String(Files.readAllBytes(textTarget.toPath()),java.nio.charset.StandardCharsets.UTF_8).equals("Windows 自动 TXT："+UNICODE))throw new AssertionError("Windows 自动 TXT 原文不一致");
            File androidText=root.resolve("安卓长文本.txt").toFile();Files.write(androidText.toPath(),("Android 自动 TXT："+UNICODE).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            node.sendMessage(peer,"ANDROID_TXT",Collections.singletonList(androidText));LanNode.Message textDone=incoming.poll(10,TimeUnit.SECONDS);
            if(textDone==null||!textDone.text.equals("ANDROID_TXT_OK"))throw new AssertionError("Android TXT 接收验证失败");
            System.out.println("LONG_TEXT_INTEROP PASS: Windows 自动 TXT 与 Android TXT 双向传输，Unicode 原文一致");
            java.net.InetSocketAddress original=peer.endpoint;
            node.sendMessage(peer,"REQUEST_CANCEL_CONTROL",Collections.emptyList());LanNode.Message canceled=incoming.poll(8,TimeUnit.SECONDS);
            if(canceled==null||!canceled.text.equals("CANCEL_CONTROL"))throw new AssertionError("取消邀请未到达");
            java.nio.file.Path canceledSignal=root.resolve("canceled-control");
            File canceledTarget=root.resolve("canceled-control.bin").toFile(),canceledPart=LanNode.partialFile(peer,canceled.number,canceled.files.get(0),canceledTarget);
            Files.write(canceledPart.toPath(),new byte[]{1,2,3});LanNode.Peer canceledPeer=peer;
            cancelAction.set(()->{try{LanNode.discardPartial(canceledPeer,canceled.number,canceled.files.get(0),canceledTarget);Files.writeString(canceledSignal,"OK");}catch(IOException error){throw new UncheckedIOException(error);}});
            node.sendMessage(peer,"CANCEL_CONTROL_START",Collections.emptyList());Thread.sleep(150);sync(node,peer);
            waitFor(()->Files.exists(canceledSignal),"Windows取消未经Android S同步到达");
            if(canceledPart.exists())throw new AssertionError("取消未清理断点");
            peer.endpoint=original;node.sendMessage(peer,"REQUEST_REJECT_CONTROL",Collections.emptyList());LanNode.Message refused=incoming.poll(8,TimeUnit.SECONDS);
            if(refused==null||!refused.text.equals("REJECT_CONTROL"))throw new AssertionError("拒收邀请未到达");
            File retained=root.resolve("retained-control.bin").toFile();node.receiveFile(peer,refused.number,refused.files.get(0),retained,new LanNode.Transfer(),null);
            node.sendMessage(peer,"REJECT_CONTROL_START",Collections.emptyList());peer.endpoint=new java.net.InetSocketAddress("127.0.0.1",1);node.reject(peer,refused.number,refused.files.get(1).id);
            waitFor(()->Files.exists(root.resolve("reject-control-ok")),"Android拒收未经Windows S同步到达");
            if(!retained.isFile())throw new AssertionError("拒收破坏同批已保存项");
            peer.endpoint=original;File sibling=root.resolve("single-reject-sibling.bin").toFile();node.receiveFile(peer,refused.number,refused.files.get(2),sibling,new LanNode.Transfer(),null);
            if(!Arrays.equals(hash(source),hash(sibling)))throw new AssertionError("Android 单件拒收后同批文件下载错误");
            LanNode.Message outbound=node.sendMessage(peer,"ANDROID_REJECT_CONTROL",Arrays.asList(source,source));LanNode.Peer outgoingPeer=peer;
            Thread.sleep(150);sync(node,peer);waitFor(()->!node.offering(outgoingPeer.id(),outbound.number,0),"Windows拒收未经Android S同步到达");
            LanNode.Message kept=incoming.poll(10,TimeUnit.SECONDS);if(kept==null||!kept.text.equals("SINGLE_REJECT_RETAINED"))throw new AssertionError("Windows 单件拒收后同批文件下载失败");
            System.out.println("CONTROL_SYNC_INTEROP PASS: Windows取消、双向逐文件拒收经反方向S同步到达，其他附件继续下载且SHA-256一致");
            peer.endpoint=original;
            long pauseSize=2L*1024*1024+7;
            File pauseSource=root.resolve("安卓暂停互通.bin").toFile();
            try(OutputStream out=new BufferedOutputStream(new FileOutputStream(pauseSource))) { for(long left=pauseSize;left>0;) { int count=(int)Math.min(left,bytes.length);out.write(bytes,0,count);left-=count; } }
            node.sendMessage(peer,"REQUEST_PAUSE_FROM_ANDROID",Collections.emptyList());
            LanNode.Message pauseFromAndroid=incoming.poll(8,TimeUnit.SECONDS);
            if(pauseFromAndroid==null||!pauseFromAndroid.text.equals("PAUSE_FROM_ANDROID")||pauseFromAndroid.files.size()!=1)
                throw new AssertionError("Android 暂停互通邀请未到达");
            File androidPausedTarget=root.resolve("android-paused-resumed.bin").toFile();
            node.setDownloadLimitKiB(512);
            try {
                try(LanNode.Transfer transfer=new LanNode.Transfer()) {
                    try {
                        node.receiveFile(peer,pauseFromAndroid.number,pauseFromAndroid.files.get(0),androidPausedTarget,transfer,percent->{
                            if(percent>0&&percent<100)transfer.pause();
                        });
                        throw new AssertionError("Android 暂停后不应直接完成");
                    } catch(IOException stopped) {
                        if(!transfer.isPaused())throw stopped;
                    }
                }
            } finally { node.setDownloadLimitKiB(0); }
            long androidPausedBytes=LanNode.partialLength(peer,pauseFromAndroid.number,pauseFromAndroid.files.get(0),androidPausedTarget);
            if(androidPausedBytes<=0||androidPausedBytes>=pauseSize)throw new AssertionError("Android 暂停断点长度异常："+androidPausedBytes);
            node.notifyReceivePaused(peer,pauseFromAndroid.number,pauseFromAndroid.files.get(0).id);
            waitFor(()->Files.exists(root.resolve("pause-from-android-ok")),"Windows 未收到 Android 暂停通知");
            node.receiveFile(peer,pauseFromAndroid.number,pauseFromAndroid.files.get(0),androidPausedTarget,new LanNode.Transfer(),null);
            if(androidPausedTarget.length()!=pauseSize||!Arrays.equals(hash(pauseSource),hash(androidPausedTarget)))
                throw new AssertionError("Android 暂停续传后文件哈希不一致");
            waitFor(()->Files.exists(root.resolve("pause-from-android-saved")),"Windows 未收到 Android 续传保存确认");
            LanNode.Message pauseFromWin=node.sendMessage(peer,"PAUSE_FROM_WINDOWS",Collections.singletonList(pauseSource));
            pauseFromWindowsPacket.set(pauseFromWin.number);
            waitFor(()->Files.exists(root.resolve("pause-from-windows-ok")),"Android 未收到 Windows 暂停通知");
            LanNode.Message winResumed=incoming.poll(15,TimeUnit.SECONDS);
            if(winResumed==null||!winResumed.text.equals("PAUSE_FROM_WINDOWS_RESUMED"))
                throw new AssertionError("Windows 暂停续传未完成");
            waitFor(pauseFromWindowsSaved::get,"Android 未收到 Windows 续传保存确认");
            System.out.println("PAUSE_NOTIFY_INTEROP PASS: Windows与Android双向暂停通知显示对方已暂停，续传后保存确认与SHA-256一致");
            node.sendMessage(peer,"ANDROID_COMPLETE",Collections.emptyList());
            LanNode.Message done=incoming.poll(10,TimeUnit.SECONDS); if(done==null||!done.text.equals("WINDOWS_COMPLETE")) throw new AssertionError("Android→Windows 文件验证未完成");
            System.out.println("INTEROP PASS: 发现、双向中文/表情/换行、ACK、Android 多附件同条邀请、双向 "+size+" 字节文件非零偏移续传，SHA-256 一致");
        }
    }
    @SuppressWarnings("unchecked") static void verifyPlaintextBoundary(LanNode node)throws Exception {
        java.net.InetSocketAddress endpoint=LanNode.endpoint("127.0.0.1:"+node.port());
        java.lang.reflect.Method handle=LanNode.class.getDeclaredMethod("handle",Protocol.Packet.class,java.net.InetSocketAddress.class);handle.setAccessible(true);
        var gate=LanNode.class.getDeclaredField("gate");gate.setAccessible(true);var queue=LanNode.class.getDeclaredField("pending");queue.setAccessible(true);
        Map<Long,Object> pending=(Map<Long,Object>)queue.get(node);Class<?> type=Class.forName(LanNode.class.getName()+"$Pending");
        var create=type.getDeclaredConstructor(LanNode.Peer.class);create.setAccessible(true);Object item=create.newInstance(new LanNode.Peer(endpoint,"old-fixture","test","旧端",""));
        LanNode.Message waiting=new LanNode.Message();waiting.number=1;waiting.state="等待确认";var record=type.getDeclaredField("message");record.setAccessible(true);record.set(item,waiting);
        synchronized(gate.get(node)){
            pending.put(1L,item);
            try{
                for(int mode:new int[]{Protocol.MESSAGE,Protocol.ACK,Protocol.RELEASE})handle.invoke(node,Protocol.parse(Protocol.encode(1,"old-fixture","test",mode,"1",null)),endpoint);
                if(!pending.containsKey(1L)||!"等待确认".equals(waiting.state))throw new AssertionError("明文 ACK 修改了待确认消息");
            }finally{pending.remove(1L);}
        }
        if(node.peers().stream().anyMatch(peer->peer.login.equals("old-fixture")))throw new AssertionError("明文业务进入联系人状态");
        for(byte[] request:new byte[][]{new byte[]{'1'},Protocol.encode(1,"old-fixture","test",Protocol.GET_FILE,"1:0:0:",null)})try(java.net.Socket socket=new java.net.Socket(endpoint.getAddress(),endpoint.getPort())) {
            socket.setSoTimeout(1500);socket.getOutputStream().write(request);
            try{if(socket.getInputStream().read()!=-1)throw new AssertionError("明文文件入口返回了内容");}catch(java.net.SocketException closed){if(socket.isClosed())throw closed;}
        }
        System.out.println("PASS Android 拒绝明文 SENDMSG / ACK / RELEASE / GET_FILE");
    }
    private static void verifyWindowsClientWithTrustedIssuerList(
            LanNode node, LanNode.Peer peer, Path root, String windowsHost) throws Exception {
        java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        java.security.KeyPair caPair = generator.generateKeyPair();
        java.lang.reflect.Method derMethod = SecureIdentity.class.getDeclaredMethod("der", int.class, byte[].class);
        java.lang.reflect.Method joinMethod = SecureIdentity.class.getDeclaredMethod("join", byte[][].class);
        derMethod.setAccessible(true);
        joinMethod.setAccessible(true);
        byte[] alg = (byte[]) derMethod.invoke(null, 0x30, joinMethod.invoke(null, (Object) new byte[][]{
                (byte[]) derMethod.invoke(null, 6, new byte[]{42, (byte) 134, 72, (byte) 134, (byte) 247, 13, 1, 1, 11}),
                (byte[]) derMethod.invoke(null, 5, new byte[0])}));
        byte[] caName = (byte[]) derMethod.invoke(null, 0x30, derMethod.invoke(null, 0x31, derMethod.invoke(null, 0x30,
                joinMethod.invoke(null, (Object) new byte[][]{
                        (byte[]) derMethod.invoke(null, 6, new byte[]{85, 4, 3}),
                        (byte[]) derMethod.invoke(null, 12,
                                "Windows7TrustedRootCA".getBytes(java.nio.charset.StandardCharsets.UTF_8))}))));
        java.text.SimpleDateFormat format = new java.text.SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        long now = System.currentTimeMillis();
        byte[] dates = (byte[]) derMethod.invoke(null, 0x30, joinMethod.invoke(null, (Object) new byte[][]{
                (byte[]) derMethod.invoke(null, 24,
                        format.format(new Date(now - 86400000L)).getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
                (byte[]) derMethod.invoke(null, 24,
                        format.format(new Date(now + 20L * 365 * 86400000L))
                                .getBytes(java.nio.charset.StandardCharsets.US_ASCII))}));
        byte[] serial = new java.math.BigInteger(120, new java.security.SecureRandom())
                .add(java.math.BigInteger.ONE).toByteArray();
        byte[] body = (byte[]) derMethod.invoke(null, 0x30, joinMethod.invoke(null, (Object) new byte[][]{
                (byte[]) derMethod.invoke(null, 2, serial), alg, caName, dates, caName,
                caPair.getPublic().getEncoded()}));
        java.security.Signature sign = java.security.Signature.getInstance("SHA256withRSA");
        sign.initSign(caPair.getPrivate());
        sign.update(body);
        byte[] encoded = (byte[]) derMethod.invoke(null, 0x30, joinMethod.invoke(null, (Object) new byte[][]{
                body, alg, (byte[]) derMethod.invoke(null, 3,
                        joinMethod.invoke(null, (Object) new byte[][]{new byte[]{0}, sign.sign()}))}));
        java.security.cert.X509Certificate unrelatedCa = (java.security.cert.X509Certificate)
                java.security.cert.CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(encoded));

        java.lang.reflect.Field keysField = SecureIdentity.class.getDeclaredField("keys");
        keysField.setAccessible(true);
        javax.net.ssl.KeyManager[] serverKeys = (javax.net.ssl.KeyManager[]) keysField.get(node.security());
        javax.net.ssl.SSLContext serverContext = javax.net.ssl.SSLContext.getInstance("TLS");
        serverContext.init(serverKeys, new javax.net.ssl.TrustManager[]{new javax.net.ssl.X509TrustManager() {
            public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                return new java.security.cert.X509Certificate[]{unrelatedCa};
            }
            public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String auth)
                    throws java.security.cert.CertificateException {
                if (chain == null || chain.length == 0) {
                    throw new java.security.cert.CertificateException("缺少客户端证书");
                }
                chain[0].checkValidity();
            }
            public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String auth) { }
        }}, new java.security.SecureRandom());

        try (java.net.ServerSocket listener = new java.net.ServerSocket(
                0, 4, java.net.InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(10000);
            // 使用独立进程，避免扫码和剪贴板留下的 Schannel 凭据掩盖首次选证失败。
            Process client = new ProcessBuilder(windowsHost, "--issuer-list", root.toString(),
                    Integer.toString(listener.getLocalPort()), node.security().fingerprint).inheritIO().start();
            try {
                for (int attempt = 1; attempt <= 3; attempt++) {
                    try (java.net.Socket raw = listener.accept();
                         javax.net.ssl.SSLSocket tls = (javax.net.ssl.SSLSocket) serverContext.getSocketFactory()
                                 .createSocket(raw, null, raw.getPort(), true)) {
                        tls.setSoTimeout(5000);
                        tls.setEnabledProtocols(new String[]{"TLSv1.2"});
                        tls.setUseClientMode(false);
                        tls.setNeedClientAuth(true);
                        if (attempt == 3) {
                            // 第三次传入错误指纹，Windows 进程负责断言具体异常类型。
                            try {
                                tls.startHandshake();
                            } catch (IOException expected) {
                                // 客户端可能在服务端握手返回前断开。
                            }
                            continue;
                        }
                        tls.startHandshake();
                        if (!peer.fingerprint.equals(SecureIdentity.remoteFingerprint(tls))) {
                            throw new AssertionError("服务端收到的 Windows 客户端证书与配对身份不一致");
                        }
                        SecureIdentity.writeText(tls.getOutputStream(), "ISSUER_OK");
                    }
                }
                if (!client.waitFor(10, TimeUnit.SECONDS) || client.exitValue() != 0) {
                    throw new AssertionError("Windows 首次选证、重复握手或错误指纹校验失败");
                }
            } finally {
                if (client.isAlive() && !client.waitFor(2, TimeUnit.SECONDS)) {
                    client.destroyForcibly().waitFor();
                }
            }
            System.out.println("ISSUER_LIST_TLS_INTEROP PASS: Windows 独立进程首次及重复选证成功，错误指纹已拒绝");
        }
    }

    private static byte[] hash(File file)throws Exception {
        java.security.MessageDigest digest=java.security.MessageDigest.getInstance("SHA-256");
        try(InputStream in=new BufferedInputStream(new FileInputStream(file))) { byte[] buffer=new byte[65536];int count;while((count=in.read(buffer))!=-1)digest.update(buffer,0,count); } return digest.digest();
    }
}
