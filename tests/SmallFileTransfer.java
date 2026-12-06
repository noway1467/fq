import org.feiqlight.android.core.*;
import org.feiqlight.android.TestPorts;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.SSLSocket;

public final class SmallFileTransfer {
    private static final String A_ID="11111111111111111111111111111111",B_ID="22222222222222222222222222222222";
    private static int passed,failed;
    private interface Test {void run()throws Exception;}
    private interface Condition {boolean get()throws Exception;}
    private static void check(boolean value,String reason){if(!value)throw new AssertionError(reason);}
    private static Object field(Object object,String name)throws Exception {Field field=object.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(object);}
    private static Object idle(LanNode node)throws Exception {synchronized(field(node,"gate")){List<?> pool=(List<?>)field(node,"idleFileConnections");return pool.isEmpty()?null:pool.get(0);}}
    private static void waitFor(Condition condition,String reason)throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while(!condition.get()){if(System.nanoTime()>=until)throw new AssertionError(reason);Thread.sleep(5);}
    }
    private static final LanNode.Listener QUIET=new LanNode.Listener(){public void peersChanged(){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){}public void error(String text){}};
    private static LanNode node(Path root,String id,boolean start,LanNode.Listener listener)throws Exception {
        LanNode node=new LanNode(TestPorts.chat(),true,"wp5-"+id.substring(0,2),"test","WP5","",listener);
        try{node.setDeviceId(id);node.configureSecurity(root.toFile(),(name,code)->true);if(start)node.start();return node;}catch(Exception error){node.close();throw error;}
    }
    private static LanNode.Peer find(LanNode from,LanNode to,String id)throws Exception {
        from.probe(LanNode.endpoint("127.0.0.1:"+to.port()));
        waitFor(()->from.peers().stream().anyMatch(peer->id.equals(peer.deviceId)),"发现超时");
        return from.peers().stream().filter(peer->id.equals(peer.deviceId)).findFirst().orElseThrow();
    }
    private static final class Item {final long packet;final Protocol.Attachment file;Item(long packet,Protocol.Attachment file){this.packet=packet;this.file=file;}}
    private static final class Pair implements AutoCloseable {
        final LanNode a,b;
        final LanNode.Peer target,back;
        final BlockingQueue<LanNode.Message> incoming=new LinkedBlockingQueue<>();
        final Set<Long> delivered=ConcurrentHashMap.newKeySet();
        final Path root,source;
        volatile Runnable completionHook;
        volatile java.util.function.BiConsumer<Integer,String> progressHook;
        volatile java.util.function.LongConsumer canceledHook;
        volatile java.util.function.BiConsumer<Long,Integer> canceledFileHook;
        Pair(Path root)throws Exception {
            this.root=Files.createDirectories(root);source=root.resolve("source.bin");Files.write(source,new byte[]{3,5,7,11});
            LanNode.Listener sender=new LanNode.Listener() {
                public void peersChanged(){}public void error(String text){}
                public void message(LanNode.Peer peer,LanNode.Message message,boolean update){if(message.outgoing&&update&&"已送达".equals(message.state))delivered.add(message.number);}
                public void fileProgress(LanNode.Peer peer,long packet,long file,int percent,String state,double rate){if(progressHook!=null)progressHook.accept(percent,state);if("对方已校验保存".equals(state)&&completionHook!=null)completionHook.run();}
            };
            a=node(root.resolve("a"),A_ID,true,sender);
            b=node(root.resolve("b"),B_ID,true,new LanNode.Listener(){public void peersChanged(){}public void error(String text){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){if(!message.outgoing)incoming.add(message);}
                public void offerCanceled(LanNode.Peer peer,long packet){if(canceledHook!=null)canceledHook.accept(packet);}
                public void offerFileCanceled(LanNode.Peer peer,long packet,int file){if(canceledFileHook!=null)canceledFileHook.accept(packet,file);}});
            target=find(a,b,B_ID);a.verifyPeer(target);back=find(b,a,A_ID);
        }
        List<Item> send(int count)throws Exception {
            List<Long> packets=new ArrayList<>();List<Item> files=new ArrayList<>();
            for(int offset=0;offset<count;offset+=20)packets.add(a.sendMessage(target,"",Collections.nCopies(Math.min(20,count-offset),source.toFile())).number);
            for(int index=0;index<packets.size();index++) {
                LanNode.Message message=incoming.poll(10,TimeUnit.SECONDS);check(message!=null,"邀请没有到达");
                for(Protocol.Attachment file:message.files)files.add(new Item(message.number,file));
            }
            waitFor(()->delivered.containsAll(packets),"邀请未确认送达");return files;
        }
        @Override public void close(){b.close();a.close();}
    }
    private static int offers(LanNode node)throws Exception {synchronized(field(node,"gate")){return ((Map<?,?>)field(node,"offers")).size();}}
    @SuppressWarnings("unchecked")
    private static void holdReverseSync(LanNode node,String deviceId)throws Exception {
        waitFor(()->{synchronized(field(node,"gate")){return ((Set<String>)field(node,"activeSyncPeers")).add(deviceId);}},"已有同步连接未结束");
    }
    private static int completed(LanNode node)throws Exception {
        synchronized(field(node,"gate")) {
            int count=0;for(Object offer:((Map<?,?>)field(node,"offers")).values())if((boolean)field(offer,"stored"))count++;return count;
        }
    }
    private static void run(String name,Test test) {
        try{test.run();passed++;System.out.println("PASS "+name);}catch(Exception|AssertionError error){failed++;System.out.println("FAIL "+name+"："+error);error.printStackTrace();}
    }
    private static void invitationBoundaries(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            LanNode.Message text=pair.a.sendMessage(pair.target,"仅文本",Collections.emptyList());
            check(pair.incoming.poll(5,TimeUnit.SECONDS).number==text.number,"文本未到达");waitFor(()->pair.delivered.contains(text.number),"文本未确认");
            check(!Files.exists(root.resolve("a/transfer-offers.dat")),"纯文本写入了邀请快照");
            List<Item> files=pair.send(2);Item first=files.get(0);File dest=root.resolve("saved.bin").toFile();
            File part=LanNode.partialFile(pair.back,first.packet,first.file,dest);
            LanNode.Peer renamed=new LanNode.Peer(pair.back.endpoint,"me","新主机名","测试","");renamed.deviceId=pair.back.deviceId;renamed.fingerprint=pair.back.fingerprint;
            check(part.equals(LanNode.partialFile(renamed,first.packet,first.file,dest)),"改名丢失断点");renamed.fingerprint="a".repeat(64);
            check(!part.equals(LanNode.partialFile(renamed,first.packet,first.file,dest)),"不同证书共用断点");
            pair.b.receiveFile(pair.back,first.packet,first.file,dest,new LanNode.Transfer(),null);
            Map<?,?> grants=(Map<?,?>)field(pair.a,"offers");Object originalGrant;Object gate=field(pair.a,"gate");synchronized(gate){originalGrant=grants.get(first.packet+":"+first.file.id);}
            LanNode.Message retry=((LanNode.Message)field(originalGrant,"message")).copy();retry.state="发送失败";
            retry.localPaths.set(0,root.resolve("已移走的已保存文件").toString());pair.a.retryMessage(pair.target,retry);
            synchronized(gate){check(grants.get(first.packet+":"+first.file.id)==originalGrant,"混合重发替换了已完成邀请");}
            List<Integer> notices=new ArrayList<>();pair.progressHook=(percent,state)->{
                if(state.contains("信任已撤销")){check(!Thread.holdsLock(gate),"撤信监听器位于节点锁内");notices.add(percent);}
            };
            Path blocker=Files.createDirectory(root.resolve("a/trusted-devices.properties.new"));boolean rejected=false;
            try{pair.a.forgetSecurity(pair.target);}catch(IOException expected){rejected=true;}finally{Files.delete(blocker);}
            check(rejected&&notices.isEmpty()&&pair.a.isPeerTrusted(pair.target)&&offers(pair.a)==2,"撤信写盘失败发布了状态");
            pair.a.forgetSecurity(pair.target);pair.a.forgetSecurity(pair.target);check(notices.equals(Collections.singletonList(0)),"撤信重复、遗漏或覆写已保存项");
        }
    }
    public static void main(String[] args)throws Exception {
        Path root=Files.createDirectories(Paths.get(args[0]));
        if(args.length>1&&"crash-writer".equals(args[1])){crashWriter(root);System.exit(1);return;}
        String selected=args.length>1?args[1]:"all";
        if("all".equals(selected)||"cancel-retry".equals(selected)) {
            run("逐文件拒收跨重启重试不重新授权，其他文件继续下载",()->refusedRetry(root.resolve("refused-retry")));
            for(boolean automatic:new boolean[]{false,true})for(boolean textOnly:new boolean[]{false,true})
                run((automatic?"自动":"手动")+"原号重试跨重启保留"+(textOnly?"最后一件取消与正文":"单附件取消及剩余编号"),
                    ()->cancelledRetry(root.resolve("cancel-retry-"+automatic+"-"+textOnly),automatic,textOnly));
        }
        if("all".equals(selected)||"m1".equals(selected)) {
            run("同包单文件取消断流且保留其余四件与完成授权",()->singleFileCancellation(root.resolve("file-cancel")));
            run("零偏移免重读、续传全量校验与坏断点清理",()->streamingHash(root.resolve("stream-hash")));
        }
        if("all".equals(selected)||"progress".equals(selected))run("真实续传、再次拉取都从实际断点报告到保存确认",()->progressStages(root.resolve("progress")));
        if("all".equals(selected)||"progress".equals(selected)||"sync".equals(selected)) {
            run("并发落败流不报中断且存活流保存确认必达",()->concurrentStreams(root.resolve("streams")));
            run("取消拒收经S补发、撤信清队列及通知有界",()->reliableReleases(root.resolve("releases")));
            run("落盘后丢回执经S补确认且拒绝伪造摘要",()->lostStored(root.resolve("lost-stored")));
            if(!"sync".equals(selected))run("写完后等待STORED超过60秒不被写停滞看门狗关闭",()->storedWatchdog(root.resolve("stored-watchdog")));
        }
        if("all".equals(selected)||"batch".equals(selected))run("独立能力、64件连接上限、逐件授权与撤信立即断连",()->batch(root.resolve("batch")));
        if("all".equals(selected)||"boundary".equals(selected))run("批量连接拒绝非F下一帧",()->boundary(root.resolve("boundary")));
        if("all".equals(selected)||"recovery".equals(selected))run("真实进程崩溃、截断确认日志恢复与损坏日志拒绝",()->recovery(root.resolve("recovery")));
        if("all".equals(selected)||"eviction".equals(selected))run("1105完成项淘汰与100待处理额度跨重启",()->eviction(root.resolve("eviction")));
        if("all".equals(selected)||"phase2".equals(selected)) {
            run("纯文本不写邀请、稳定断点与锁外撤信",()->invitationBoundaries(root.resolve("invitation-boundaries")));
            run("快照提交后日志清理失败仍保持发送撤销状态一致",()->journalCleanup(root.resolve("cleanup")));
            run("确认日志失败不发送NEXT且保留本机已保存文件",()->journalFailure(root.resolve("journal-failure")));
            run("关闭快照失败后迟到补刷不清空邀请及确认日志",()->closeFailure(root.resolve("close-failure")));
            run("取消单邀请保留同联系人正反向批量连接",()->cancelIsolation(root.resolve("cancel-isolation")));
            run("拨号及回连等待取消立即归还连接和票据",()->connectCancellation(root.resolve("connect-cancel")));
            run("旧批量连接断开后单次操作经反向P完成",()->staleReverse(root.resolve("stale-reverse")));
        }
        System.out.println("ANDROID SMALL FILE: "+passed+" passed, "+failed+" failed");System.exit(failed==0?0:1);
    }
    private static void refusedRetry(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            LanNode.Message original=pair.a.sendMessage(pair.target,"",Collections.nCopies(3,pair.source.toFile()));LanNode.Message stale=original.copy();stale.state="发送失败";
            LanNode.Message received=pair.incoming.poll(10,TimeUnit.SECONDS);check(received!=null,"拒收测试邀请未到达");waitFor(()->pair.delivered.contains(original.number),"邀请未确认");
            File saved=root.resolve("saved.bin").toFile();pair.b.receiveFile(pair.back,original.number,received.files.get(0),saved,new LanNode.Transfer(),null);
            pair.b.reject(pair.back,original.number,1);waitFor(()->!pair.a.offering(pair.target.id(),original.number,1),"单项拒收未撤授权");
            check(pair.a.offering(pair.target.id(),original.number,2),"拒收误撤其他附件");File sibling=root.resolve("sibling.bin").toFile();pair.b.receiveFile(pair.back,original.number,received.files.get(2),sibling,new LanNode.Transfer(),null);
            check(saved.isFile()&&Arrays.equals(Files.readAllBytes(pair.source),Files.readAllBytes(sibling.toPath())),"拒收破坏已保存项或剩余文件");
            pair.a.close();stale.localPaths.set(1,null);
            try(LanNode restored=node(root.resolve("a"),A_ID,true,QUIET)) {
                LanNode.Peer offline=new LanNode.Peer(new InetSocketAddress("127.0.0.1",1),pair.target.login,pair.target.host,pair.target.name,pair.target.group);offline.deviceId=pair.target.deviceId;offline.fingerprint=pair.target.fingerprint;
                LanNode.Message retry=restored.retryMessage(offline,stale,restored.transportEpoch(),false,()->true);
                check(retry.canceledFileIds.contains(1)&&!restored.offering(offline.id(),retry.number,1),"重启重试重新授权了拒收文件");
                Protocol.Packet packet=Protocol.parse((byte[])field(((Map<?,?>)field(restored,"pending")).get(retry.number),"bytes"));
                check(Protocol.parseFiles(packet.extra).stream().map(file->file.id).collect(java.util.stream.Collectors.toList()).equals(Arrays.asList(0,2)),"重试报文包含拒收项或改变原编号");
            }
        }
    }
    private static void cancelledRetry(Path root,boolean automatic,boolean textOnly)throws Exception {
        Files.createDirectories(root);Path first=root.resolve("取消的原文件.txt"),second=root.resolve("remaining.txt");
        Files.writeString(first,"取消的内容");Files.writeString(second,"保留的内容");
        try(LanNode other=node(root.resolve("b"),B_ID,false,QUIET)) {
            LanNode.Peer peer=new LanNode.Peer(new InetSocketAddress("127.0.0.1",other.port()),"offline","test","离线接收端","");
            peer.deviceId=B_ID;peer.fingerprint=other.security().fingerprint;LanNode.Message stale;
            try(LanNode sender=node(root.resolve("a"),A_ID,true,QUIET)) {
                sender.security().ensureTrusted(peer.deviceId,peer.fingerprint,peer.name);
                LanNode.Message record=sender.sendMessage(peer,textOnly?"保留这段正文":"",textOnly?Collections.singletonList(first.toFile()):Arrays.asList(first.toFile(),second.toFile()));
                stale=record.copy();
                if(!automatic&&!textOnly) {
                    Path saved=root.resolve("a/transfer-offers.dat"),blocker=Paths.get(saved+".new");byte[] before=Files.readAllBytes(saved);Files.createDirectory(blocker);boolean rejected=false;
                    try{sender.cancelOutgoingFile(peer.id(),record.number,0,null,false);}catch(IOException expected){rejected=true;}finally{Files.delete(blocker);}
                    check(rejected&&sender.canCancelOutgoingFile(peer.id(),record.number,0)&&Arrays.equals(before,Files.readAllBytes(saved)),"撤销写盘失败改变了授权或快照");
                }
                check(sender.cancelOutgoingFile(peer.id(),record.number,0,null,false),"无法取消第一件");
                check(!sender.canCancelOutgoingFile(peer.id(),record.number,0),"取消未撤销授权");
            }
            Files.delete(first);stale.localPaths.set(0,null);stale.state="发送失败";
            try(LanNode restored=node(root.resolve("a"),A_ID,true,QUIET)) {
                check(!restored.canCancelOutgoingFile(peer.id(),stale.number,0),"重启恢复了已取消授权");
                LanNode.Message retry=restored.retryMessage(peer,stale,restored.transportEpoch(),automatic,()->true);
                check(retry.number==stale.number&&retry.time==stale.time&&retry.canceledFileIds.contains(0),"重试改变了消息身份或取消状态");
                check(!restored.canCancelOutgoingFile(peer.id(),retry.number,0),"重试重新授权了已取消文件");
                Protocol.Packet packet=Protocol.parse((byte[])field(((Map<?,?>)field(restored,"pending")).get(retry.number),"bytes"));
                List<Protocol.Attachment> files=Protocol.parseFiles(packet.extra);
                check((textOnly?files.isEmpty():files.size()==1&&files.get(0).id==1)&&packet.body.equals(textOnly?"保留这段正文":""),"重试报文包含取消项、重排剩余编号或丢失正文");
                if(!textOnly)check(restored.canCancelOutgoingFile(peer.id(),retry.number,1),"重试遗漏未取消文件");
                check(!restored.cancelOutgoingFile(peer.id(),retry.number,0,null,false),"重复取消重新登记已结束项");
            }
        }
    }
    private static void singleFileCancellation(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            List<Item> files=pair.send(5);Item one=files.get(0),two=files.get(1);
            List<Integer> notifications=new CopyOnWriteArrayList<>();pair.canceledFileHook=(packet,id)->{try{check(!Thread.holdsLock(field(pair.b,"gate")),"取消回调持有网络锁");notifications.add(id);}catch(Exception error){throw new IllegalStateException(error);}};
            holdReverseSync(pair.a,B_ID);holdReverseSync(pair.b,A_ID);
            try(SSLSocket first=fileRequest(pair,one,0,true);SSLSocket second=fileRequest(pair,two,0,true)) {
                check(pair.a.cancelOutgoingFile(pair.target.id(),two.packet,two.file.id,null,true),"无法取消第二件");
                waitFor(()->notifications.contains(two.file.id),"单附件取消未送达");
                second.setSoTimeout(2000);boolean ended=false;try{ended=second.getInputStream().read()<0;}catch(IOException expected){ended=true;}check(ended,"被取消的流仍活跃");
                SecureIdentity.writeText(first.getOutputStream(),"STORED\n"+one.file.sha256);check("NEXT".equals(SecureIdentity.readText(first.getInputStream(),16)),"兄弟文件边界被取消破坏");
            }
            for(int index=2;index<files.size();index++){Item item=files.get(index);pair.b.receiveFile(pair.back,item.packet,item.file,root.resolve("saved-"+index+".bin").toFile(),new LanNode.Transfer(),null);}
            waitFor(()->completed(pair.a)==4,"兄弟文件保存确认丢失");check(offers(pair.a)==4,"取消移除了其他文件授权");
            check(!pair.a.cancelOutgoingFile(pair.target.id(),one.packet,one.file.id,null,true),"迟到取消移除了完成授权");
            File target=root.resolve("revoked.bin").toFile();boolean revoked=false;
            try{pair.b.receiveFile(pair.back,two.packet,two.file,target,new LanNode.Transfer(),null);}catch(LanNode.OfferRevokedException expected){revoked=true;}
            check(revoked&&!target.exists()&&!LanNode.partialFile(pair.back,two.packet,two.file,target).exists(),"撤销文件未拒绝或断点残留");
        }
    }
    private static void streamingHash(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            java.util.concurrent.atomic.AtomicLong read=new java.util.concurrent.atomic.AtomicLong();Field observer=LanNode.class.getDeclaredField("verificationRead");observer.setAccessible(true);observer.set(pair.b,(java.util.function.LongConsumer)read::addAndGet);
            Item file=pair.send(1).get(0);pair.b.receiveFile(pair.back,file.packet,file.file,root.resolve("first.bin").toFile(),new LanNode.Transfer(),null);check(read.get()==0,"从头接收仍重读");
            File target=root.resolve("resumed.bin").toFile(),part=LanNode.partialFile(pair.back,file.packet,file.file,target);Files.write(part.toPath(),new byte[]{3,5});List<String> stages=new CopyOnWriteArrayList<>();
            pair.b.receiveFile(pair.back,file.packet,file.file,target,new LanNode.Transfer(),new LanNode.Progress(){public void update(int value){}public void stage(String value){stages.add(value);}});
            check(read.get()==file.file.size&&stages.contains("正在校验 100%"),"续传未完整重读或缺进度");
            File broken=root.resolve("broken.bin").toFile(),bad=LanNode.partialFile(pair.back,file.packet,file.file,broken);Files.write(bad.toPath(),new byte[]{99,5});boolean rejected=false;
            try{pair.b.receiveFile(pair.back,file.packet,file.file,broken,new LanNode.Transfer(),null);}catch(IOException expected){rejected=true;}check(rejected&&!broken.exists()&&!bad.exists(),"坏断点未检出或清除");
            Files.write(pair.source,new byte[0]);Item zero=pair.send(1).get(0);read.set(0);pair.b.receiveFile(pair.back,zero.packet,zero.file,root.resolve("empty.bin").toFile(),new LanNode.Transfer(),null);
            check(read.get()==0&&zero.file.sha256.equals(SecureIdentity.hash(new byte[0])),"空文件摘要或零重读错误");
        }
    }
    private static byte[] capability(byte[] hello,String value) {
        byte[] suffix=(value+'\0').getBytes(StandardCharsets.US_ASCII),result=Arrays.copyOf(hello,hello.length+suffix.length);System.arraycopy(suffix,0,result,hello.length,suffix.length);return result;
    }
    private static Object invoke(LanNode node,String name,Class<?>[] types,Object... args)throws Exception {
        Method method=LanNode.class.getDeclaredMethod(name,types);method.setAccessible(true);
        try{return method.invoke(node,args);}catch(InvocationTargetException error){throw (Exception)error.getCause();}
    }
    private static void sync(LanNode node,LanNode.Peer peer)throws Exception {invoke(node,"syncPeer",new Class<?>[]{LanNode.Peer.class},peer);}
    private static SSLSocket fileRequest(Pair pair,Item item,long offset)throws Exception {
        return fileRequest(pair,item,offset,false);
    }
    private static SSLSocket fileRequest(Pair pair,Item item,long offset,boolean batch)throws Exception {
        Socket raw=new Socket("127.0.0.1",pair.a.port());raw.setSoTimeout(3000);raw.getOutputStream().write(new byte[]{'F','Q','2','\n'});
        SSLSocket tls=pair.b.security().client(raw,pair.a.security().fingerprint);tls.setSoTimeout(3000);
        byte[] hello=Protocol.encode(0,"wp5-22","test",Protocol.ENTRY|Protocol.UTF8,"","",B_ID,null,pair.b.security().fingerprint);
        SecureIdentity.writeFrame(tls.getOutputStream(),batch?capability(hello,"FQBATCH=1"):hello);
        SecureIdentity.readFrame(tls.getInputStream(),4096);SecureIdentity.writeText(tls.getOutputStream(),"YES");check("YES".equals(SecureIdentity.readText(tls.getInputStream(),16)),"认证失败");
        SecureIdentity.writeText(tls.getOutputStream(),"F\n"+pair.b.port());
        SecureIdentity.writeFrame(tls.getOutputStream(),Protocol.encode(1,"wp5-22","test",Protocol.GET_FILE|Protocol.UTF8,Long.toHexString(item.packet)+":"+item.file.id+":"+Long.toHexString(offset)+":",null,B_ID,null,pair.b.security().fingerprint));
        check(SecureIdentity.readText(tls.getInputStream(),256).startsWith("OK\n"),"文件请求失败");
        if(offset==0)check(tls.getInputStream().readNBytes((int)item.file.size).length==item.file.size,"字节未读完");return tls;
    }
    private static void concurrentStreams(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            Item item=pair.send(1).get(0);List<String> events=new CopyOnWriteArrayList<>();pair.progressHook=(pct,state)->events.add(state);
            try(SSLSocket first=fileRequest(pair,item,0)) {
                try(SSLSocket second=fileRequest(pair,item,0)){second.close();}
                waitFor(()->{synchronized(field(pair.a,"gate")){Object offer=((Map<?,?>)field(pair.a,"offers")).get(item.packet+":0");return ((Map<?,?>)field(offer,"activeStreams")).size()==1;}},"落败流没有释放");
                check(!events.contains("传输中断或保存确认未送达"),"存活流被误报中断");
                SecureIdentity.writeText(first.getOutputStream(),"STORED\n"+item.file.sha256);waitFor(()->events.contains("对方已校验保存"),"存活流完成事件被吞掉");
                check(completed(pair.a)==1,"完成确认没有持久化");
            }
            Method timeout=LanNode.class.getDeclaredMethod("storedTimeoutMilliseconds",long.class);timeout.setAccessible(true);
            check((int)timeout.invoke(null,0L)==45000&&(int)timeout.invoke(null,8L*1024*1024)==46000&&(int)timeout.invoke(null,Long.MAX_VALUE)==600000,"校验超时边界或溢出错误");
        }
    }
    private static void reliableReleases(Path root)throws Exception {
        try(Pair pair=new Pair(root.resolve("cancel"))) {
            Item item=pair.send(1).get(0);holdReverseSync(pair.a,B_ID);holdReverseSync(pair.b,A_ID);
            ((ServerSocket)field(pair.b,"tcp")).close();Set<Long> canceled=ConcurrentHashMap.newKeySet();pair.canceledHook=canceled::add;
            Object offer=((Map<?,?>)field(pair.a,"offers")).get(item.packet+":0");((LanNode.Message)field(offer,"message")).state="未确认送达";
            check(pair.a.cancelOutgoing(pair.target.id(),item.packet,"未确认送达",true),"本地取消失败");
            check(!pair.a.canCancelOutgoing(pair.target.id(),item.packet),"未立即撤授权");sync(pair.b,pair.back);waitFor(()->canceled.contains(item.packet),"S未补发取消");
            pair.target.online=false;pair.target.endpoint=new InetSocketAddress("192.0.2.1",pair.b.port());
            invoke(pair.a,"queueRelease",new Class<?>[]{LanNode.Peer.class,String.class},pair.target,"cancel:98765");invoke(pair.a,"queueRelease",new Class<?>[]{LanNode.Peer.class,String.class},pair.target,"cancel:98765");
            check(((Map<?,?>)field(pair.a,"pendingReleases")).size()==1,"通知未去重");
            Object queued=((Map<?,?>)field(pair.a,"pendingReleases")).values().iterator().next();
            Field created=queued.getClass().getDeclaredField("createdAt");created.setAccessible(true);created.setLong(queued,System.nanoTime()-TimeUnit.MINUTES.toNanos(11));
            invoke(pair.a,"retryReleases",new Class<?>[0]);check(((Map<?,?>)field(pair.a,"pendingReleases")).isEmpty(),"通知TTL未清理");
            LanNode.Message silent=pair.a.sendMessage(pair.target,"",Collections.singletonList(pair.source.toFile()));pair.a.cancelOutgoing(pair.target.id(),silent.number,"未确认送达",false);
            check(((Map<?,?>)field(pair.a,"pendingReleases")).isEmpty(),"notify=false仍发送通知");
            for(int i=0;i<1030;i++)invoke(pair.a,"queueRelease",new Class<?>[]{LanNode.Peer.class,String.class},pair.target,"cancel:"+(200000+i));
            check(((Map<?,?>)field(pair.a,"pendingReleases")).size()==1024,"通知队列超上限");
            pair.a.security().forget(B_ID);check(((Map<?,?>)field(pair.a,"pendingReleases")).isEmpty(),"撤信未清通知");
        }
        try(Pair pair=new Pair(root.resolve("reject"))) {
            List<Item> items=pair.send(2);holdReverseSync(pair.a,B_ID);holdReverseSync(pair.b,A_ID);Item first=items.get(0),second=items.get(1);
            pair.b.receiveFile(pair.back,first.packet,first.file,root.resolve("saved.bin").toFile(),new LanNode.Transfer(),null);
            ((ServerSocket)field(pair.a,"tcp")).close();pair.b.reject(pair.back,second.packet);sync(pair.a,pair.target);
            waitFor(()->offers(pair.a)==1,"S未补发拒收或完成项被移除");check(completed(pair.a)==1,"拒收破坏完成项");
        }
    }
    private static void lostStored(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            Item item=pair.send(1).get(0);holdReverseSync(pair.a,B_ID);holdReverseSync(pair.b,A_ID);File destination=root.resolve("saved.bin").toFile();
            pair.b.receiveFile(pair.back,item.packet,item.file,destination,new LanNode.Transfer(),new LanNode.Progress(){public void update(int pct){}
                public void stage(String value){try {((ServerSocket)field(pair.a,"tcp")).close();synchronized(field(pair.b,"gate")){for(Object socket:((Set<?>)field(pair.b,"connections")).toArray())((Socket)socket).close();}}catch(Exception error){throw new IllegalStateException(error);}}});
            waitFor(()->!pair.a.hasActiveOutgoingTransfer(pair.target.id(),item.packet),"主连接未释放");
            check(Arrays.equals(Files.readAllBytes(destination.toPath()),Files.readAllBytes(pair.source))&&completed(pair.a)==0,"丢回执夹具无效");
            for(String body:new String[]{"stored:"+item.packet+":0:"+"0".repeat(64),"stored:-1:0:"+item.file.sha256,"stored:"+item.packet+":-1:"+item.file.sha256})
                invoke(pair.a,"handle",new Class<?>[]{Protocol.Packet.class,InetSocketAddress.class,boolean.class},Protocol.parse(Protocol.encode(1,"wp5-22","test",Protocol.RELEASE,body,null,B_ID,null,pair.b.security().fingerprint)),pair.target.endpoint,true);
            invoke(pair.a,"handle",new Class<?>[]{Protocol.Packet.class,InetSocketAddress.class,boolean.class},Protocol.parse(Protocol.encode(1,"wp5-22","test",Protocol.RELEASE,"stored:"+item.packet+":0:"+item.file.sha256,null,B_ID,null,"a".repeat(64))),pair.target.endpoint,true);
            check(completed(pair.a)==0,"伪造确认被接受");sync(pair.a,pair.target);waitFor(()->completed(pair.a)==1,"S未补发已保存确认");
        }
    }
    private static void storedWatchdog(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            Item item=pair.send(1).get(0);long size=512L*1024*1024;Object offer=((Map<?,?>)field(pair.a,"offers")).get(item.packet+":0");
            long modified=(long)field(offer,"modified");
            LanNode.Source source=new LanNode.Source(){public String key(){return "watchdog";}public String name(){return "watchdog.bin";}public long size(){return size;}public long modified(){return modified;}public InputStream open(long offset){return new ByteArrayInputStream(new byte[0]);}};
            Field sourceField=offer.getClass().getDeclaredField("source"),sizeField=offer.getClass().getDeclaredField("size");sourceField.setAccessible(true);sizeField.setAccessible(true);sourceField.set(offer,source);sizeField.setLong(offer,size);
            try(SSLSocket tls=fileRequest(pair,item,size)) {
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(66);
                while(System.nanoTime()<until)Thread.sleep(100);
                check(pair.a.hasActiveOutgoingTransfer(pair.target.id(),item.packet),"写完后的等待仍被60秒看门狗关闭");
                SecureIdentity.writeText(tls.getOutputStream(),"STORED\n"+item.file.sha256);waitFor(()->completed(pair.a)==1,"长等待后的保存确认未接受");
            }
        }
    }
    private static void progressStages(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            Item item=pair.send(1).get(0); List<String> stages=new CopyOnWriteArrayList<>();
            pair.progressHook=(percent,state)->stages.add(percent+"% "+state);
            for(int attempt=0;attempt<2;attempt++) {
                File target=root.resolve("copy-"+attempt+".bin").toFile();
                Files.write(LanNode.partialFile(pair.back,item.packet,item.file,target).toPath(),Arrays.copyOf(Files.readAllBytes(pair.source),2-attempt));
                pair.b.receiveFile(pair.back,item.packet,item.file,target,new LanNode.Transfer(),null);
                waitFor(()->stages.contains("100% 对方已校验保存"),"没有收到保存确认");System.out.println(String.join(" -> ",stages));
                check(stages.get(0).equals(attempt==0?"50% 发送中":"25% 重新发送中"),"首个发送进度没有使用真实断点");
                check(stages.contains(attempt==0?"100% 已发送，等待校验保存":"100% 重新发送完毕，等待校验保存")&&stages.get(stages.size()-1).equals("100% 对方已校验保存"),"数据发完与保存确认没有分开");
                check(Arrays.equals(Files.readAllBytes(target.toPath()),Files.readAllBytes(pair.source)),"续传副本内容错误"); stages.clear();
            }
            LanNode.Transfer cancel=new LanNode.Transfer();
            pair.progressHook=(percent,state)->{stages.add(percent+"% "+state);if(state.equals("重新发送中"))cancel.close();};
            File target=root.resolve("canceled.bin").toFile();boolean stopped=false;
            try{pair.b.receiveFile(pair.back,item.packet,item.file,target,cancel,null);}catch(IOException error){if(!cancel.isCancelled())throw error;stopped=true;}
            waitFor(()->stages.stream().anyMatch(stage->stage.endsWith("重新发送中断，保留上次结果")),"重收取消没有结束瞬时进度");
            check(stopped&&!target.exists()&&completed(pair.a)==1&&!stages.contains("100% 对方已校验保存"),"取消重收伪造了保存确认或破坏了历史完成项");
        }
    }
    private static void batch(Path root)throws Exception {
        byte[] hello=Protocol.encode(0,"test","host",Protocol.ENTRY|Protocol.UTF8,"","",A_ID,null,"a".repeat(64));
        Protocol.Packet reverse=Protocol.parse(capability(hello,"FQREV=1")),batch=Protocol.parse(capability(hello,"FQBATCH=1"));
        check(reverse.reverseConnections&&!reverse.batchFiles&&batch.batchFiles&&!batch.reverseConnections,"FQBATCH 与 FQREV 未隔离");
        try(Pair pair=new Pair(root)) {
            List<Item> files=pair.send(80);Set<Object> clients=new HashSet<>();Path received=Files.createDirectories(root.resolve("received"));
            for(int index=0;index<files.size();index++) {
                Item item=files.get(index);pair.b.receiveFile(pair.back,item.packet,item.file,received.resolve(index+".bin").toFile(),new LanNode.Transfer(),null);
                Object channel=idle(pair.b);if(channel!=null)clients.add(field(channel,"raw"));
            }
            check(clients.size()==2,"80件没有按64件上限复用为两条连接");
            Item legacy=pair.send(1).get(0);Object legacyOffer;
            synchronized(field(pair.a,"gate")) {
                legacyOffer=((Map<?,?>)field(pair.a,"offers")).get(legacy.packet+":"+legacy.file.id);
                Field state=legacyOffer.getClass().getDeclaredField("state");state.setAccessible(true);state.set(legacyOffer,"已发送（非保存确认）");
                Field percent=legacyOffer.getClass().getDeclaredField("percent");percent.setAccessible(true);percent.set(legacyOffer,100);
            }
            legacy.file.sha256="0".repeat(64);
            try{pair.b.receiveFile(pair.back,legacy.packet,legacy.file,root.resolve("legacy-failed.bin").toFile(),new LanNode.Transfer(),null);throw new AssertionError("错误摘要未被拒绝");}catch(IOException expected){}
            waitFor(()->!pair.a.hasActiveOutgoingTransfer(pair.target.id(),legacy.packet),"错误摘要连接没有释放");
            check("已发送（非保存确认）".equals(field(legacyOffer,"state")),"历史完成项在失败重收后退回待处理");pair.a.setPendingFileLimit(100);pair.a.checkOfferCapacity(100);
            try(LanNode other=node(root.resolve("c"),"33333333333333333333333333333333",true,QUIET)) {
                LanNode.Peer sender=find(other,pair.a,A_ID);other.verifyPeer(sender);boolean denied=false;
                try{other.receiveFile(sender,files.get(0).packet,files.get(0).file,root.resolve("unauthorized.bin").toFile(),new LanNode.Transfer(),null);}catch(IOException expected){denied=true;}
                check(denied&&!Files.exists(root.resolve("unauthorized.bin")),"其他已信任设备取得未授权附件");
            }
            Item fresh=pair.send(1).get(0);pair.b.receiveFile(pair.back,fresh.packet,fresh.file,root.resolve("fresh.bin").toFile(),new LanNode.Transfer(),null);
            Socket socket=(Socket)field(idle(pair.b),"raw");pair.b.discardFileBatch(pair.back);check(socket.isClosed(),"SAF 导出阶段取消未关闭闲置批量连接");
            fresh=pair.send(1).get(0);pair.b.receiveFile(pair.back,fresh.packet,fresh.file,root.resolve("fresh-after-cancel.bin").toFile(),new LanNode.Transfer(),null);
            Socket active;
            synchronized(field(pair.a,"gate")){active=(Socket)((Map<?,?>)field(pair.a,"fileBatchPeers")).keySet().stream().filter(key->!((Socket)key).isClosed()).findFirst().orElseThrow();}
            check(!active.isClosed(),"撤信前批量连接已经关闭");
            waitFor(()->completed(pair.a)==82,"撤信前 82 件附件未取得保存确认");
            pair.a.security().confirmation=(name,code)->false;long started=System.nanoTime();pair.a.security().forget(B_ID);
            check(active.isClosed()&&System.nanoTime()-started<TimeUnit.SECONDS.toNanos(1),"撤信未立即关闭批量连接");
            check(offers(pair.a)==0,"撤信后仍保留该指纹的发送授权");
            byte[] expected=Files.readAllBytes(pair.source);
            try(var entries=Files.list(received)) {
                List<Path> saved=new ArrayList<>(entries.toList());
                check(saved.size()==80,"批量接收文件数量改变");
                saved.add(root.resolve("fresh.bin"));
                saved.add(root.resolve("fresh-after-cancel.bin"));
                for(Path file:saved)check(Arrays.equals(expected,Files.readAllBytes(file)),"撤信改写了已保存的文件");
            }
        }
    }
    private static void boundary(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            Item item=pair.send(1).get(0);
            try(Socket raw=new Socket("127.0.0.1",pair.a.port())) {
                raw.setSoTimeout(2000);raw.getOutputStream().write(new byte[]{'F','Q','2','\n'});
                try(SSLSocket tls=pair.b.security().client(raw,pair.a.security().fingerprint)) {
                    tls.setSoTimeout(2000);
                    byte[] hello=Protocol.encode(0,"wp5-22","test",Protocol.ENTRY|Protocol.UTF8,"","",B_ID,null,pair.b.security().fingerprint);
                    SecureIdentity.writeFrame(tls.getOutputStream(),capability(hello,"FQBATCH=1"));SecureIdentity.readFrame(tls.getInputStream(),4096);
                    SecureIdentity.writeText(tls.getOutputStream(),"YES");check("YES".equals(SecureIdentity.readText(tls.getInputStream(),16)),"认证失败");
                    SecureIdentity.writeText(tls.getOutputStream(),"F\n"+pair.b.port());
                    SecureIdentity.writeFrame(tls.getOutputStream(),Protocol.encode(1,"wp5-22","test",Protocol.GET_FILE|Protocol.UTF8,Long.toHexString(item.packet)+":"+Integer.toHexString(item.file.id)+":0:",null,B_ID,null,pair.b.security().fingerprint));
                    check(SecureIdentity.readText(tls.getInputStream(),256).startsWith("OK\n"),"授权请求失败");
                    byte[] bytes=tls.getInputStream().readNBytes((int)item.file.size);check(Arrays.equals(bytes,new byte[]{3,5,7,11}),"正文损坏");
                    SecureIdentity.writeText(tls.getOutputStream(),"STORED\n"+item.file.sha256);check("NEXT".equals(SecureIdentity.readText(tls.getInputStream(),16)),"未确认批量边界");
                    SecureIdentity.writeText(tls.getOutputStream(),"M\n"+pair.b.port());
                    SecureIdentity.writeFrame(tls.getOutputStream(),Protocol.encode(2,"wp5-22","test",Protocol.MESSAGE|Protocol.UTF8,"invalid-batch-message",null,B_ID,null,pair.b.security().fingerprint));
                    boolean rejected=false;try{SecureIdentity.readText(tls.getInputStream(),16);}catch(IOException expected){rejected=true;}
                    check(rejected,"批量通道接受非F帧或保持异常连接");
                }
            }
        }
    }
    private static void crashWriter(Path root)throws Exception {
        Pair pair=new Pair(root);List<Item> files=pair.send(100);
        pair.completionHook=()->{
            System.out.println("CRASH_READY");System.out.flush();
            try{new CountDownLatch(1).await();}catch(InterruptedException error){Thread.currentThread().interrupt();throw new IllegalStateException(error);}
        };
        Item first=files.get(0);pair.b.receiveFile(pair.back,first.packet,first.file,root.resolve("saved.bin").toFile(),new LanNode.Transfer(),null);
        throw new AssertionError("崩溃写入夹具不应正常返回");
    }
    private static void recovery(Path root)throws Exception {
        Files.createDirectories(root);String javaExecutable=Paths.get(System.getProperty("java.home"),"bin","java.exe").toString();
        Process child=new ProcessBuilder(javaExecutable,"-Dfile.encoding=UTF-8","-cp",System.getProperty("java.class.path"),"SmallFileTransfer",root.toString(),"crash-writer").redirectError(root.resolve("child-errors.log").toFile()).start();
        ExecutorService reader=Executors.newSingleThreadExecutor();
        try {
            Future<String> ready=reader.submit(()->new BufferedReader(new InputStreamReader(child.getInputStream(),StandardCharsets.UTF_8)).readLine());
            check("CRASH_READY".equals(ready.get(30,TimeUnit.SECONDS))&&child.isAlive(),"崩溃夹具未到确认日志边界");
            child.destroyForcibly();check(child.waitFor(10,TimeUnit.SECONDS),"崩溃进程没有退出");
        } finally {if(child.isAlive())child.destroyForcibly().waitFor(10,TimeUnit.SECONDS);reader.shutdownNow();}
        Path journal=root.resolve("a/transfer-offer-completions.log");check(Files.size(journal)>0,"崩溃前没有同步确认日志");
        String[] confirmation=Files.readAllLines(journal).get(0).split(":");
        Path snapshot=root.resolve("a/transfer-offers.dat");byte[] bytes=Files.readAllBytes(snapshot);
        try(DataInputStream input=new DataInputStream(new ByteArrayInputStream(bytes))) {
            input.readInt();int count=input.readInt();
            for(int index=0;index<count;index++) {
                long packet=input.readLong();int file=input.readInt();input.readUTF();input.readLong();input.readLong();int expiry=bytes.length-input.available();input.readLong();
                if(Long.toString(packet).equals(confirmation[0])&&Integer.toString(file).equals(confirmation[1]))java.nio.ByteBuffer.wrap(bytes).putLong(expiry,System.currentTimeMillis()-5000);
                for(int field=0;field<9;field++)input.readUTF();
            }
        }
        SecureIdentity.atomic(snapshot.toFile(),bytes);
        Files.writeString(journal,"999:0:partial",StandardOpenOption.APPEND);
        try(LanNode restored=node(root.resolve("a"),A_ID,false,QUIET)) {
            check(offers(restored)==100&&completed(restored)==1,"确认日志、续期或末尾半条恢复错误");
            restored.setPendingFileLimit(100);restored.checkOfferCapacity(1);boolean full=false;try{restored.checkOfferCapacity(2);}catch(IOException expected){full=true;}
            check(full,"崩溃恢复后完成项重占额度或待处理额度失效");
        }
        check(Arrays.equals(Files.readAllBytes(root.resolve("saved.bin")),new byte[]{3,5,7,11}),"崩溃恢复损坏单份正式文件");
        Files.writeString(journal,"broken-record\n");boolean corrupt=false;
        try(LanNode ignored=node(root.resolve("a"),A_ID,false,QUIET)){}catch(IOException expected){corrupt=true;}
        check(corrupt&&Files.readString(journal).equals("broken-record\n"),"完整损坏记录被静默忽略或清空");
    }
    private static void eviction(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            List<Item> files=pair.send(1105);Path received=Files.createDirectories(root.resolve("r"));
            for(int index=0;index<files.size();index++){Item item=files.get(index);pair.b.receiveFile(pair.back,item.packet,item.file,received.resolve(index+".bin").toFile(),new LanNode.Transfer(),null);}
            check(completed(pair.a)==1105,"1105件没有全部确认保存");
            pair.a.setPendingFileLimit(100);pair.a.checkOfferCapacity(100);check(offers(pair.a)==1000,"完成缓存未淘汰到1000项");
            pair.send(100);boolean full=false;try{pair.a.checkOfferCapacity(1);}catch(IOException expected){full=true;}
            try(var entries=Files.list(received)){check(full&&offers(pair.a)==1100&&entries.count()==1105,"完成缓存占额度或文件出现副本");}
        }
        try(LanNode restored=node(root.resolve("a"),A_ID,false,QUIET)) {
            check(offers(restored)==1100&&completed(restored)==1000,"淘汰后的完成/待处理状态未跨重启保留");
            restored.setPendingFileLimit(100);boolean full=false;try{restored.checkOfferCapacity(1);}catch(IOException expected){full=true;}check(full,"重启后待处理额度失效");
        }
    }
    private static void journalCleanup(Path root)throws Exception {
        Path journal=root.resolve("a/transfer-offer-completions.log");
        try(Pair pair=new Pair(root)) {
            pair.send(1);Files.writeString(journal,"unfinished");Files.setAttribute(journal,"dos:readonly",true);
            try {
                Item second=pair.send(1).get(0);check(offers(pair.a)==2,"已提交的新邀请未进入内存");
                check(pair.a.cancelOutgoing(pair.target.id(),second.packet,null,false),"日志清理失败误报撤销失败");
                check(offers(pair.a)==1,"撤销未同步内存");
            } finally {Files.setAttribute(journal,"dos:readonly",false);}
        }
        try(LanNode restored=node(root.resolve("a"),A_ID,false,QUIET)){check(offers(restored)==1,"重启授权与内存分叉");}
    }
    private static void journalFailure(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            List<Item> files=pair.send(2);Path journal=root.resolve("a/transfer-offer-completions.log");Files.createDirectory(journal);
            Path saved=root.resolve("saved.bin");Item first=files.get(0);
            try {
                pair.b.receiveFile(pair.back,first.packet,first.file,saved.toFile(),new LanNode.Transfer(),null);
                check(Arrays.equals(Files.readAllBytes(saved),new byte[]{3,5,7,11}),"远端回执失败丢失正式文件");
                check(idle(pair.b)==null,"日志失败仍发送NEXT并复用连接");check(completed(pair.a)==0,"日志失败却进入完成态");
            }finally{Files.delete(journal);}
            Item second=files.get(1);pair.b.receiveFile(pair.back,second.packet,second.file,root.resolve("second.bin").toFile(),new LanNode.Transfer(),null);
            waitFor(()->completed(pair.a)==2,"故障恢复后新文件或补确认未提交");
        }
    }
    private static void closeFailure(Path root)throws Exception {
        Path saved=root.resolve("a/transfer-offers.dat"),blocker=root.resolve("a/transfer-offers.dat.new"),journal=root.resolve("a/transfer-offer-completions.log");
        try(Pair pair=new Pair(root)) {
            Item first=pair.send(3).get(0);byte[] before;Object offerStore=field(pair.a,"offerStore");
            synchronized(field(pair.a,"gate")) {
                before=Files.readAllBytes(saved);
                Object offer=((Map<?,?>)field(pair.a,"offers")).get(first.packet+":"+first.file.id);
                Method store=offerStore.getClass().getDeclaredMethod("storeOfferCompletion",offer.getClass());store.setAccessible(true);store.invoke(offerStore,offer);
                Files.createDirectory(blocker);pair.a.close();
            }
            check(Arrays.equals(before,Files.readAllBytes(saved))&&Files.size(journal)>0,"失败的最终快照破坏原快照或日志");
            Files.delete(blocker);
            Method flush=offerStore.getClass().getDeclaredMethod("flushOfferCompletions");flush.setAccessible(true);flush.invoke(offerStore);
            check(Arrays.equals(before,Files.readAllBytes(saved))&&Files.size(journal)>0,"清空后迟到补刷覆盖原快照");
        }
        java.util.concurrent.atomic.AtomicInteger replayed=new java.util.concurrent.atomic.AtomicInteger();
        LanNode.Listener listener=new LanNode.Listener(){public void peersChanged(){}public void error(String text){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){}
            public void fileProgress(LanNode.Peer peer,long packet,long file,int percent,String state){if(percent==100&&"对方已校验保存".equals(state))replayed.incrementAndGet();}};
        try(LanNode restored=node(root.resolve("a"),A_ID,false,listener)) {
            check(offers(restored)==3&&completed(restored)==1,"重启未恢复原有全部邀请与完成态");
            restored.replayCompletedOutgoingStates();check(replayed.get()==1,"恢复完成态未通知历史同步入口");
        }
    }
    private static void cancelIsolation(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            List<Item> forward=pair.send(2);Item canceled=pair.send(1).get(0);
            LanNode.Message reverse=pair.b.sendMessage(pair.back,"",Arrays.asList(pair.source.toFile(),pair.source.toFile()));
            holdReverseSync(pair.a,B_ID);holdReverseSync(pair.b,A_ID);
            Item first=forward.get(0);pair.b.receiveFile(pair.back,first.packet,first.file,root.resolve("forward1.bin").toFile(),new LanNode.Transfer(),null);
            pair.a.receiveFile(pair.target,reverse.number,reverse.files.get(0),root.resolve("back1.bin").toFile(),new LanNode.Transfer(),null);
            Object forwardRaw=field(idle(pair.b),"raw"),backRaw=field(idle(pair.a),"raw");
            check(pair.a.cancelOutgoing(pair.target.id(),canceled.packet,null,false),"指定邀请未取消");
            Object releaseQueue=field(pair.a,"releaseQueue");
            Method release=releaseQueue.getClass().getDeclaredMethod("sendReleaseFiles",LanNode.Peer.class,String.class);release.setAccessible(true);release.invoke(releaseQueue,pair.target,"cancel:"+canceled.packet);
            Item second=forward.get(1);pair.b.receiveFile(pair.back,second.packet,second.file,root.resolve("forward2.bin").toFile(),new LanNode.Transfer(),null);
            check(forwardRaw==field(idle(pair.b),"raw"),"取消甲中断了无关乙连接");
            pair.a.receiveFile(pair.target,reverse.number,reverse.files.get(1),root.resolve("back2.bin").toFile(),new LanNode.Transfer(),null);
            check(backRaw==field(idle(pair.a),"raw"),"取消出站误关反向接收");
            check(Arrays.equals(Files.readAllBytes(root.resolve("forward2.bin")),Files.readAllBytes(pair.source))&&Arrays.equals(Files.readAllBytes(root.resolve("back2.bin")),Files.readAllBytes(pair.source)),"双向内容不符");
        }
    }
    private static void connectCancellation(Path root)throws Exception {
        for(boolean blockDial:new boolean[]{true,false})try(LanNode sender=node(root.resolve("a"+blockDial),A_ID,false,QUIET);LanNode target=node(root.resolve("b"+blockDial),B_ID,false,QUIET)) {
            LanNode.Peer peer=new LanNode.Peer(new InetSocketAddress("127.0.0.1",target.port()),"test","host","target","");peer.deviceId=B_ID;peer.fingerprint=target.security().fingerprint;
            sender.security().ensureTrusted(B_ID,peer.fingerprint,"target");
            Field connector=LanNode.class.getDeclaredField("peerConnector");connector.setAccessible(true);CountDownLatch entered=new CountDownLatch(1);
            Object hook=java.lang.reflect.Proxy.newProxyInstance(LanNode.class.getClassLoader(),new Class<?>[]{connector.getType()},(proxy,method,args)->{
                entered.countDown();Socket socket=(Socket)args[0];
                while(blockDial&&!socket.isClosed())Thread.sleep(1);
                throw new SocketException("测试拨号被取消");
            });connector.set(sender,hook);
            ExecutorService worker=Executors.newSingleThreadExecutor();LanNode.ConnectCancellation cancellation=new LanNode.ConnectCancellation();
            try {
                Future<?> request=worker.submit(()->{try{sender.connectPeer(peer,target.port(),cancellation);throw new AssertionError("取消后仍返回socket");}catch(IOException expected){}});
                check(entered.await(3,TimeUnit.SECONDS),"没有进入受控拨号");
                if(!blockDial)waitFor(()->((Set<?>)field(sender,"connections")).isEmpty(),"没有进入回连等待");
                long start=System.nanoTime();cancellation.close();request.get(500,TimeUnit.MILLISECONDS);
                check(System.nanoTime()-start<TimeUnit.MILLISECONDS.toNanos(500),"取消超过500ms");
                check(((Set<?>)field(sender,"connections")).isEmpty()&&((Map<?,?>)field(sender,"reverseRequests")).isEmpty(),"取消后连接额度或票据未归还");
            }finally{cancellation.close();worker.shutdownNow();}
        }
    }
    private static void staleReverse(Path root)throws Exception {
        try(Pair pair=new Pair(root)) {
            List<Item> files=pair.send(2);Item first=files.get(0),second=files.get(1);
            holdReverseSync(pair.a,B_ID);
            pair.b.receiveFile(pair.back,first.packet,first.file,root.resolve("first.bin").toFile(),new LanNode.Transfer(),null);
            Object channel=idle(pair.b);check(channel!=null,"未预热批量连接");
            ((ScheduledFuture<?>)field(channel,"idleTimeout")).cancel(false);
            ((ServerSocket)field(pair.a,"tcp")).close();
            synchronized(field(pair.a,"gate")){for(Object socket:((Map<?,?>)field(pair.a,"fileBatchPeers")).keySet())((Socket)socket).close();}
            synchronized(field(pair.a,"gate")){((Set<?>)field(pair.a,"activeSyncPeers")).remove(B_ID);}
            pair.b.receiveFile(pair.back,second.packet,second.file,root.resolve("reverse.bin").toFile(),new LanNode.Transfer(),null);
            check(Arrays.equals(Files.readAllBytes(root.resolve("reverse.bin")),Files.readAllBytes(pair.source)),"反向重试内容不符");
            check(idle(pair.b)==null,"反向P被误回收为批量连接");
        }
    }
}
