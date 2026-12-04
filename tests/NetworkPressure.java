import org.feiqlight.android.core.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

public final class NetworkPressure {
    private static Path root;
    private static void mark(String name)throws IOException{Files.writeString(root.resolve(name),"OK");}
    private static void waitFor(BooleanSupplier condition,String reason)throws Exception{
        long until=System.nanoTime()+TimeUnit.MINUTES.toNanos(2);
        while(!condition.getAsBoolean()){if(Files.exists(root.resolve("failed"))||System.nanoTime()>until)throw new AssertionError(reason);Thread.sleep(5);}
    }
    private static void barrier(String phase)throws Exception{mark("a-"+phase);waitFor(()->Files.exists(root.resolve("w-"+phase)),"Windows未到达 "+phase);}
    public static void main(String[] args)throws Exception{
        root=Paths.get(args[2]);try{run(Integer.parseInt(args[0]),Integer.parseInt(args[1]));}catch(Throwable error){error.printStackTrace();mark("failed");System.exit(1);}
    }
    private static void run(int port,int windows)throws Exception{
        Path sources=Files.createDirectories(root.resolve("as")),received=Files.createDirectories(root.resolve("ar"));List<File> files=new ArrayList<>();
        for(int i=0;i<1000;i++){byte[] bytes=new byte[8192];new Random(i).nextBytes(bytes);files.add(Files.write(sources.resolve("Android-"+i+".bin"),bytes).toFile());}
        ExecutorService workers=Executors.newFixedThreadPool(6);List<Future<?>> jobs=new CopyOnWriteArrayList<>();List<String> errors=new CopyOnWriteArrayList<>();
        Set<Long> acknowledgements=ConcurrentHashMap.newKeySet();Set<String> receipts=ConcurrentHashMap.newKeySet();AtomicInteger saved=new AtomicInteger(),blocked=new AtomicInteger(),texts=new AtomicInteger();CountDownLatch longRelease=new CountDownLatch(1);
        AtomicReference<LanNode> current=new AtomicReference<>();
        LanNode.Listener listener=new LanNode.Listener(){
            public void peersChanged(){}
            public void error(String text){errors.add(text);System.err.println("NOTICE "+text);}
            public void message(LanNode.Peer peer,LanNode.Message message,boolean update){
                if(message.outgoing){if("已送达".equals(message.state))acknowledgements.add(message.number);return;}
                if(message.files.isEmpty()){texts.incrementAndGet();return;}
                for(Protocol.Attachment file:message.files)jobs.add(workers.submit(()->{
                    try(LanNode.Transfer transfer=new LanNode.Transfer()){
                        AtomicBoolean held=new AtomicBoolean();LanNode.Progress progress=percent->{if(message.text.equals("long")&&held.compareAndSet(false,true)){blocked.incrementAndGet();try{if(!longRelease.await(45,TimeUnit.SECONDS))throw new AssertionError("长流未释放");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new RuntimeException(e);}}};
                        File path=received.resolve(message.number+"-"+file.id+".bin").toFile();current.get().receiveFile(peer,message.number,file,path,transfer,progress);
                        if(path.length()!=file.size||!SecureIdentity.hashFile(path).equals(file.sha256))throw new AssertionError("Android落盘校验不一致");saved.incrementAndGet();
                    }catch(IOException error){throw new UncheckedIOException(error);}
                }));
            }
            public void fileProgress(LanNode.Peer peer,long packet,long file,int percent,String state,double rate){if(state.equals("对方已校验保存"))receipts.add(packet+":"+file);}
        };
        try(LanNode node=new LanNode(port,true,"pressure-android","JVM-Android-Core","压力Android","",listener)){
            current.set(node);node.setConcurrentReceiveLimit(6);node.setDeviceId("0123456789abcdef0123456789abcdef");node.configureSecurity(root.resolve("ak").toFile(),(name,code)->true);node.start();
            waitFor(()->Files.exists(root.resolve("w-ready")),"Windows未启动");node.probe(LanNode.endpoint("127.0.0.1:"+windows));waitFor(()->!node.peers().isEmpty(),"未发现Windows");LanNode.Peer peer=node.peers().get(0);node.verifyPeer(peer);barrier("paired");
            List<LanNode.Message> sent=new ArrayList<>();long started=System.nanoTime();for(int i=0;i<1000;i+=20)sent.add(node.sendMessage(peer,"bulk",files.subList(i,i+20)));
            waitFor(()->sent.stream().allMatch(message->acknowledgements.contains(message.number)),"50条邀请ACK不完整");waitFor(()->jobs.size()==1000&&jobs.stream().allMatch(Future::isDone),"1000文件未全部接收");for(Future<?> job:jobs)job.get();
            waitFor(()->receipts.size()==1000,"Android缺少STORED");barrier("bulk");System.out.println("PASS Android bidirectional bulk: ACK=50, received="+saved+", STORED=1000, concurrency=6, ms="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
            File large=Files.write(sources.resolve("long.bin"),new byte[8*1024*1024]).toFile();node.sendMessage(peer,"long",Collections.nCopies(6,large));waitFor(()->blocked.get()==6,"Android未建立六路长流");barrier("active");long held=System.nanoTime();List<Long> latency=new ArrayList<>();
            for(int i=0;i<20;i++){long begin=System.nanoTime();LanNode.Message message=node.sendMessage(peer,"control-"+i,Collections.emptyList());waitFor(()->acknowledgements.contains(message.number),"长流期间文字未送达");latency.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-begin));}
            waitFor(()->texts.get()==20,"Android未收到20条文字");long max=Collections.max(latency);if(max>=500)throw new AssertionError("长流期间ACK超过500ms："+max);
            while(System.nanoTime()-held<TimeUnit.SECONDS.toNanos(20))Thread.sleep(50);longRelease.countDown();waitFor(()->jobs.size()==1006&&jobs.stream().allMatch(Future::isDone),"长流接收未完成");for(Future<?> job:jobs)job.get();waitFor(()->receipts.size()==1006,"长流STORED不完整");barrier("done");
            if(!errors.isEmpty())throw new AssertionError("压力期间出现网络错误："+errors);System.out.println("PASS Android six streams held 20s: text ACK=20, max_ms="+max+", files=1006, no errors");
        }finally{longRelease.countDown();workers.shutdownNow();}
    }
}
