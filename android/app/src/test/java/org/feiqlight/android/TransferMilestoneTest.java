package org.feiqlight.android;

import android.content.SharedPreferences;
import android.os.Looper;
import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.ServiceController;
import java.io.*;
import java.net.*;
import android.net.Uri;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
public final class TransferMilestoneTest {
    private static final LanNode.Listener QUIET=new LanNode.Listener(){public void peersChanged(){}public void error(String value){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){}};
    private static void set(Object object,String key,Object value)throws Exception {Field field=object.getClass().getDeclaredField(key);field.setAccessible(true);field.set(object,value);}
    private static byte[] savedBytes(ChatService service,File file)throws IOException {
        Uri uri=service.storage.saved(file);
        try(InputStream input=uri==null?new FileInputStream(file):service.getContentResolver().openInputStream(uri)){assertNotNull(input);return input.readAllBytes();}
    }
    private static void waitFor(ChatService service,BooleanSupplier condition)throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while(!condition.getAsBoolean()&&System.nanoTime()<until){service.io.submit(()->{}).get(5,TimeUnit.SECONDS);Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20));Thread.sleep(10);}
        assertTrue("等待目标接收状态超时",condition.getAsBoolean());
    }
    private static LanNode.Source source(File file,AtomicBoolean slow) {
        return source(file,slow,null);
    }
    private static LanNode.Source source(File file,AtomicBoolean slow,java.util.function.LongConsumer opened) {
        return new LanNode.Source() {
            public String key(){return file.getAbsolutePath();}public String name(){return "report.pdf";}public long size(){return file.length();}public long modified(){return file.lastModified();}
            public InputStream open(long offset)throws IOException {
                if(opened!=null)opened.accept(offset);
                FileInputStream input=new FileInputStream(file);input.skipNBytes(offset);
                return new FilterInputStream(input){@Override public int read(byte[] bytes,int start,int count)throws IOException {
                    if(slow.get())try{Thread.sleep(8);}catch(InterruptedException error){Thread.currentThread().interrupt();throw new InterruptedIOException("测试来源已取消");}
                    return super.read(bytes,start,Math.min(count,4096));
                }};
            }
        };
    }
    @Test public void concurrencySettingDefaultsRangeAndOtherSavesPreserveValue() {
        SharedPreferences prefs=RuntimeEnvironment.getApplication().getSharedPreferences("settings",0);
        assertEquals(3,ChatService.concurrentReceiveLimit(prefs));
        for(int count:new int[]{1,5,6}){assertTrue(prefs.edit().putInt("concurrent_receive_limit",count).commit());assertEquals(count,ChatService.concurrentReceiveLimit(prefs));prefs.edit().putBoolean("auto_receive",false).commit();assertEquals(count,ChatService.concurrentReceiveLimit(prefs));}
        for(int invalid:new int[]{0,7,-1}){prefs.edit().putInt("concurrent_receive_limit",invalid).commit();assertEquals(3,ChatService.concurrentReceiveLimit(prefs));}
    }
    @Test public void connectionAndServiceInterruptionKeepRealPartials()throws Exception {
        for(String mode:new String[]{"network","network-early","network-queued","stream-failure","disconnect","destroy"}) {
            ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();boolean destroyed=false;
            service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO,false).putBoolean(ReceivedStorage.AUTO_RETRY,false).commit();
            if(mode.equals("network-queued"))service.getSharedPreferences("settings",0).edit().putInt("concurrent_receive_limit",1).commit();
            LanNode.Listener incoming=new LanNode.Listener(){public void peersChanged(){}public void error(String value){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){service.incoming(peer,message,update);}};
            try(LanNode sender=new LanNode(TestPorts.chat(),true,"interrupt-sender-"+mode,"test","发送方","",QUIET);LanNode receiver=new LanNode(TestPorts.chat(),true,"interrupt-receiver-"+mode,"test","接收方","",incoming)) {
                service.io.submit(()->{}).get();service.node=receiver;TlsFilePeer.enable(sender);TlsFilePeer.enable(receiver);sender.start();receiver.start();sender.probe(LanNode.endpoint("127.0.0.1:"+receiver.port()));
                waitFor(service,()->sender.peers().size()==1&&receiver.peers().size()==1);LanNode.Peer peer=receiver.peers().get(0);
                File data=new File(service.getFilesDir(),"lifecycle-"+mode+".bin");byte[] content=new byte[1024*1024];new Random(29).nextBytes(content);Files.write(data.toPath(),content);
                AtomicBoolean slow=new AtomicBoolean(false);java.util.concurrent.atomic.AtomicLong resumedAt=new java.util.concurrent.atomic.AtomicLong();
                AtomicBoolean failed=new AtomicBoolean();
                LanNode.Source base=source(data,slow,offset->{if(offset>0)resumedAt.set(offset);});
                LanNode.Source sending=!mode.equals("stream-failure")?base:new LanNode.Source(){
                    public String key(){return base.key();}public String name(){return base.name();}public long size(){return base.size();}public long modified(){return base.modified();}
                    public InputStream open(long offset)throws IOException{return new FilterInputStream(base.open(offset)){
                        long read;
                        @Override public int read(byte[] bytes,int start,int count)throws IOException{
                            if(slow.get()&&read>=65536&&failed.compareAndSet(false,true))throw new IOException("模拟传输中断，设备仍在线");
                            int result=super.read(bytes,start,count);if(result>0)read+=result;return result;
                        }
                    };}
                };
                LanNode.Message message=sender.sendSources(sender.peers().get(0),mode.equals("network-queued")?Arrays.asList(sending,sending):Collections.singletonList(sending));
                waitFor(service,()->service.store.findMessage(peer.id(),message.number,false)!=null);slow.set(true);Protocol.Attachment attachment=message.files.get(0);
                File destination=service.receivedFile(peer,message.number,attachment),part=LanNode.partialFile(peer,message.number,attachment,destination);
                if(mode.equals("stream-failure"))service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO_RETRY,true).commit();
                service.receive(peer,message.number,attachment);waitFor(service,()->part.length()>0&&part.length()<content.length);
                if(mode.equals("stream-failure")){
                    waitFor(service,()->service.storage.exists(destination)&&!service.busy());assertTrue("未注入真实断流",failed.get());assertArrayEquals(content,savedBytes(service,destination));assertTrue("断流后没有自动从真实断点恢复",resumedAt.get()>0);continue;
                }
                if(mode.equals("network-early")||mode.equals("network-queued")){
                    if (mode.equals("network-queued")) {
                        service.receive(peer, message.number, message.files.get(1));
                        File queued = service.receivedFile(peer, message.number, message.files.get(1));
                        assertEquals(ReceiveScheduler.Admission.CHECKING, service.waiting.get(queued.getName()).admission);
                    }
                    service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO_RETRY,true).commit();slow.set(false);
                    Field field=ChatService.class.getDeclaredField("receives");field.setAccessible(true);((ReceiveScheduler)field.get(service)).networkReset();service.scheduleAutoRetry();
                    waitFor(service,()->service.storage.exists(destination)&&!service.busy());assertArrayEquals(content,savedBytes(service,destination));assertTrue("抢先恢复时没有继续断点",resumedAt.get()>0);
                    if (mode.equals("network-queued")) {
                        File queued = service.receivedFile(peer, message.number, message.files.get(1));
                        waitFor(service, () -> service.storage.exists(queued) && !service.busy());
                        assertArrayEquals("手动排队项未随恢复接收", content, savedBytes(service, queued));
                    }
                    continue;
                }
                if(mode.equals("network")){Field field=ChatService.class.getDeclaredField("receives");field.setAccessible(true);((ReceiveScheduler)field.get(service)).networkReset();}
                else if(mode.equals("disconnect"))service.disconnect();else {controller.destroy();destroyed=true;}
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                while(!service.activeReceives.isEmpty()&&System.nanoTime()<until){Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30));Thread.sleep(10);}
                assertTrue("接收线程未退出："+mode,service.activeReceives.isEmpty());assertTrue("生命周期清除了真实断点："+mode,part.length()>0);
                if(mode.equals("network")){
                    waitFor(service,()->service.progress(peer.id(),message.number,attachment.id,false)!=null&&service.progress(peer.id(),message.number,attachment.id,false).state.equals("连接已断开"));
                    slow.set(false);service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO_RETRY,true).commit();service.receiveSettingsChanged();
                    waitFor(service,()->service.storage.exists(destination)&&!service.busy());assertArrayEquals(content,savedBytes(service,destination));assertFalse(part.exists());assertTrue("恢复未使用实际断点",resumedAt.get()>0);
                }
            }finally{if(!destroyed)controller.destroy();}
        }
    }
    @Test public void failureAfterOnlineScanRetriesTextAndFileWithoutAnotherPresenceEvent()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO_RETRY,true).putBoolean(ReceivedStorage.AUTO,false).commit();
        LanNode.Listener updates=new LanNode.Listener(){public void peersChanged(){}public void error(String text){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){service.incoming(peer,message,update);}};
        try(LanNode sender=new LanNode(TestPorts.chat(),true,"late-sender","test","发送方","",updates);LanNode receiver=new LanNode(TestPorts.chat(),true,"late-receiver","test","接收方","",QUIET)){
            service.io.submit(()->{}).get();service.node=sender;TlsFilePeer.enable(sender);TlsFilePeer.enable(receiver);sender.start();receiver.start();sender.probe(LanNode.endpoint("127.0.0.1:"+receiver.port()));
            waitFor(service,()->sender.peers().size()==1&&receiver.peers().size()==1);LanNode.Peer peer=sender.peers().get(0);
            File data=new File(service.getFilesDir(),"late-file.bin");Files.write(data.toPath(),new byte[]{1,3,5,7});
            service.io.submit(()->{
                service.publish();
                try{
                    Field attempts=ChatService.class.getDeclaredField("autoRetriedSends");attempts.setAccessible(true);
                    @SuppressWarnings("unchecked") Map<String,Object> tried=(Map<String,Object>)attempts.get(service);
                    Class<?> type=Class.forName("org.feiqlight.android.ChatService$AutoRetryAttempt");java.lang.reflect.Constructor<?> create=type.getDeclaredConstructor(String.class);create.setAccessible(true);
                    Field count=type.getDeclaredField("count");count.setAccessible(true);
                    for(int index=0;index<64;index++){
                        LanNode.Message old=new LanNode.Message();old.number=9000+index;old.time=index;old.outgoing=true;old.text="无法恢复的旧附件";old.state="发送失败";service.store.message(peer,old,false,false);
                        Object attempt=create.newInstance("0:1");count.setInt(attempt,4);tried.put(peer.id()+"/"+old.number,attempt);
                    }
                }catch(ReflectiveOperationException error){throw new AssertionError(error);}
            }).get();
            for(boolean withFile:new boolean[]{false,true}){
                LanNode.Message message=sender.sendMessage(peer,"恢复后迟到失败",withFile?Collections.singletonList(data):Collections.emptyList());
                service.incoming(peer,message,false);
                waitFor(service,()->{LanNode.Message saved=service.store.findMessage(peer.id(),message.number,true);return saved!=null&&"已送达".equals(saved.state);});
                service.scheduleAutoRetry();service.io.submit(()->{}).get();
                LanNode.Message failed=message.copy();failed.state="未确认送达，请检查网络后重发";service.incoming(peer,failed,true);
                waitFor(service,()->service.store.findMessage(peer.id(),message.number,true).state.contains("未确认"));
                waitFor(service,()->"已送达".equals(service.store.findMessage(peer.id(),message.number,true).state));
                assertEquals("按原消息号重发没有完成",0,sender.pendingMessageCount());
            }
            assertEquals("已耗尽尝试的旧消息不应堵住或混入本轮发送",64,service.store.unconfirmedOutgoingMessages(peer.id(),100).size());
        }finally{controller.destroy();}
    }
    @Test public void startupWithAlreadyOnlinePeerRestoresLegacyTextAndFileFailuresWithoutSwitchingSettings()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        SharedPreferences prefs=service.getSharedPreferences("settings",0);
        prefs.edit().putBoolean(ReceivedStorage.AUTO_RETRY,false).putBoolean(ReceivedStorage.AUTO,false).putBoolean("auto_connect",false).putString("device_id","1234567890abcdef1234567890abcdef").commit();
        int port=TestPorts.chat();
        try(LanNode old=new LanNode(port,true,"upgrade-old","test","升级发送方","",QUIET);
            LanNode remote=new LanNode(TestPorts.chat(),true,"upgrade-peer","test","已在线接收方","",QUIET)) {
            service.io.submit(()->{}).get();old.setDeviceId(prefs.getString("device_id",null));
            old.configureSecurity(new File(service.getFilesDir(),"security"),AppIdentity.get(service),(name,code)->true);TlsFilePeer.enable(remote);
            old.start();remote.start();old.probe(LanNode.endpoint("127.0.0.1:"+remote.port()));waitFor(service,()->old.peers().size()==1&&remote.peers().size()==1);
            LanNode.Peer peer=old.peers().get(0);old.verifyPeer(peer);service.node=old;
            File source=new File(service.getFilesDir(),"upgrade-original.bin");Files.write(source.toPath(),new byte[]{3,1,4,1,5,9});
            List<LanNode.Message> legacy=new ArrayList<>();
            for(boolean withFile:new boolean[]{false,true}) {
                LanNode.Message sent=old.sendMessage(peer,"0.9.8 遗留失败",withFile?Collections.singletonList(source):Collections.emptyList());
                waitFor(service,()->old.pendingMessageCount()==0);LanNode.Message failed=sent.copy();failed.state="身份核对未通过，未确认送达";
                service.io.submit(()->service.store.message(peer,failed,false,false)).get();legacy.add(failed);
            }
            LanNode.Message blocked=legacy.get(0).copy();blocked.number++;blocked.number+=1000;blocked.state="设备身份核对未通过，未确认送达";
            service.io.submit(()->{service.store.message(peer,blocked,false,false);service.publish();}).get();
            service.node=null;old.close();prefs.edit().putBoolean(ReceivedStorage.AUTO_RETRY,true).commit();
            service.networkFactory=manager->new LanNetwork(manager,Collections::emptyList);
            service.connectionFactory=(settings,listener)->new LanNode(port,true,"upgrade-old","test","升级发送方","",listener);
            service.onStartCommand(new android.content.Intent(),0,1);
            waitFor(service,()->service.node!=null&&service.online());service.node.probe(peer.endpoint);
            waitFor(service,()->legacy.stream().allMatch(message->{LanNode.Message saved=service.store.findMessage(peer.id(),message.number,true);return saved!=null&&"已送达".equals(saved.state);}));
            assertTrue(prefs.getBoolean(ReceivedStorage.AUTO_RETRY,false));assertFalse(prefs.getBoolean(ReceivedStorage.AUTO,true));
            assertEquals("设备身份核对未通过，未确认送达",service.store.findMessage(peer.id(),blocked.number,true).state);
            assertEquals(0,service.node.pendingMessageCount());
            assertEquals("恢复重复追加了聊天记录",3,android.database.DatabaseUtils.longForQuery(service.store.getReadableDatabase(),"SELECT count(*) FROM messages WHERE outgoing=1",null));
        } finally {controller.destroy();}
    }
    @Test public void receiveIdentityFailureIsPersistedAndNotAutomaticallyRetried()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO,false).putBoolean(ReceivedStorage.AUTO_RETRY,false).commit();
        LanNode.Listener incoming=new LanNode.Listener(){public void peersChanged(){}public void error(String text){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){service.incoming(peer,message,update);}};
        try(LanNode receiver=new LanNode(TestPorts.chat(),true,"identity-receiver","test","接收方","",incoming);
            LanNode sender=new LanNode(TestPorts.chat(),true,"identity-sender","test","发送方","",QUIET);
            LanNode other=new LanNode(TestPorts.chat(),true,"identity-other","test","其他设备","",QUIET)) {
            service.io.submit(()->{}).get();service.node=receiver;TlsFilePeer.enable(receiver);TlsFilePeer.enable(sender);TlsFilePeer.enable(other);receiver.start();sender.start();other.start();receiver.probe(LanNode.endpoint("127.0.0.1:"+sender.port()));
            waitFor(service,()->receiver.peers().size()==1&&sender.peers().size()==1);LanNode.Peer peer=receiver.peers().get(0);receiver.verifyPeer(peer);
            File source=new File(service.getFilesDir(),"identity-original.bin");Files.write(source.toPath(),new byte[]{1,3,5,7});LanNode.Message invite=sender.sendMessage(sender.peers().get(0),"",Collections.singletonList(source));
            waitFor(service,()->service.store.findMessage(peer.id(),invite.number,false)!=null);sender.close();peer.endpoint=LanNode.endpoint("127.0.0.1:"+other.port());peer.online=true;
            String key=ChatService.fileKey(peer.id(),invite.number,invite.files.get(0).id,false);service.fileProgress(peer.id(),invite.number,invite.files.get(0).id,false,0,"接收失败 · 点击续传",null);
            service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO_RETRY,true).commit();service.scheduleAutoRetry();
            waitFor(service,()->service.store.transfer(key)!=null&&"设备身份核对未通过".equals(service.store.transfer(key).state));
            assertFalse(ReceivedStorage.autoRetryReceiveState("设备身份核对未通过",true));service.scheduleAutoRetry();service.io.submit(()->{}).get();
            assertEquals("设备身份核对未通过",service.store.transfer(key).state);
        } finally {controller.destroy();}
    }
    @Test public void disablingRetryDropsOnlyAutomaticWaitingAndKeepsManualReceives()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO,false).putBoolean(ReceivedStorage.AUTO_RETRY,true).putInt("concurrent_receive_limit",1).commit();
        LanNode.Listener incoming=new LanNode.Listener(){public void peersChanged(){}public void error(String text){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){service.incoming(peer,message,update);}};
        try(LanNode sender=new LanNode(TestPorts.chat(),true,"retry-switch-sender","test","发送方","",QUIET);LanNode receiver=new LanNode(TestPorts.chat(),true,"retry-switch-receiver","test","接收方","",incoming)){
            service.io.submit(()->{}).get();service.node=receiver;TlsFilePeer.enable(sender);TlsFilePeer.enable(receiver);sender.start();receiver.start();sender.probe(LanNode.endpoint("127.0.0.1:"+receiver.port()));
            waitFor(service,()->sender.peers().size()==1&&receiver.peers().size()==1);LanNode.Peer peer=receiver.peers().get(0);
            File data=new File(service.getFilesDir(),"retry-switch.bin");byte[] content=new byte[1024*1024];new Random(31).nextBytes(content);Files.write(data.toPath(),content);AtomicBoolean slow=new AtomicBoolean(false);
            LanNode.Source source=source(data,slow);LanNode.Message message=sender.sendSources(sender.peers().get(0),Arrays.asList(source,source,source));waitFor(service,()->service.store.findMessage(peer.id(),message.number,false)!=null);slow.set(true);
            service.receive(peer,message.number,message.files.get(0));waitFor(service,()->!service.activeReceives.isEmpty());service.receive(peer,message.number,message.files.get(2));
            Field field=ChatService.class.getDeclaredField("receives");field.setAccessible(true);((ReceiveScheduler)field.get(service)).receive(peer,message.number,message.files.get(1),true);
            service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO_RETRY,false).commit();service.receiveSettingsChanged();slow.set(false);
            File automatic=service.receivedFile(peer,message.number,message.files.get(1)),manual=service.receivedFile(peer,message.number,message.files.get(2));
            waitFor(service,()->!service.busy()&&service.storage.exists(manual));assertArrayEquals(content,savedBytes(service,manual));assertFalse(service.storage.exists(automatic));assertEquals("连接已断开",service.progress(peer.id(),message.number,1,false).state);
            service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO_RETRY,true).commit();service.receiveSettingsChanged();waitFor(service,()->!service.busy()&&service.storage.exists(automatic));assertArrayEquals(content,savedBytes(service,automatic));
        }finally{controller.destroy();}
    }
    @Test public void realTlsDynamicReceivesPauseAndCancelOnlySelectedFiles()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO,false).putInt("concurrent_receive_limit",1).commit();
        LanNode.Listener incoming=new LanNode.Listener(){public void peersChanged(){}public void error(String text){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){service.incoming(peer,message,update);}};
        try(LanNode sender=new LanNode(TestPorts.chat(),true,"m1-sender","test","发送方","",QUIET);LanNode receiver=new LanNode(TestPorts.chat(),true,"m1-receiver","test","接收方","",incoming)) {
            service.io.submit(()->{}).get();set(service,"node",receiver);TlsFilePeer.enable(sender);TlsFilePeer.enable(receiver);sender.start();receiver.start();sender.probe(LanNode.endpoint("127.0.0.1:"+receiver.port()));
            waitFor(service,()->sender.peers().size()==1&&receiver.peers().size()==1);LanNode.Peer peer=receiver.peers().get(0);
            File data=new File(service.getFilesDir(),"m1-source.bin");byte[] content=new byte[1024*1024];new Random(17).nextBytes(content);Files.write(data.toPath(),content);
            AtomicBoolean slow=new AtomicBoolean(false);List<LanNode.Source> sources=new ArrayList<>();for(int index=0;index<6;index++)sources.add(source(data,slow));
            LanNode.Message message=sender.sendSources(sender.peers().get(0),sources);waitFor(service,()->service.store.findMessage(peer.id(),message.number,false)!=null);slow.set(true);
            for(Protocol.Attachment file:message.files)service.receive(peer,message.number,file);
            assertEquals(1,service.activeReceives.size());
            service.getSharedPreferences("settings",0).edit().putInt("concurrent_receive_limit",4).commit();service.receiveSettingsChanged();assertEquals(4,service.activeReceives.size());
            service.getSharedPreferences("settings",0).edit().putInt("concurrent_receive_limit",2).commit();service.receiveSettingsChanged();assertEquals("调小不应强杀在途任务",4,service.activeReceives.size());
            int canceledId=service.activeReceives.values().stream().mapToInt(request->request.file.id).filter(id->id!=0).min().orElseThrow();
            File first=service.receivedFile(peer,message.number,message.files.get(0)),second=service.receivedFile(peer,message.number,message.files.get(canceledId));
            File firstPart=LanNode.partialFile(peer,message.number,message.files.get(0),first),secondPart=LanNode.partialFile(peer,message.number,message.files.get(canceledId),second);
            waitFor(service,()->firstPart.length()>0&&secondPart.length()>0);
            service.pauseFile(peer.id(),message.number,0);service.cancelFile(peer.id(),message.number,canceledId);
            waitFor(service,()->service.activeReceives.size()<=2&&!secondPart.exists());assertTrue("暂停必须保留真实断点",firstPart.length()>0);
            waitFor(service,()->!service.busy());
            for(int index=1;index<6;index++) {
                if(index==canceledId)continue;
                File saved=service.receivedFile(peer,message.number,message.files.get(index));assertArrayEquals(content,savedBytes(service,saved));
                assertEquals("已保存",service.progress(peer.id(),message.number,index,false).state);
            }
            assertEquals("已暂停",service.progress(peer.id(),message.number,0,false).state);assertEquals("已取消 · 点击重试",service.progress(peer.id(),message.number,canceledId,false).state);
            assertFalse(service.storage.exists(first));assertFalse(service.storage.exists(second));
            assertEquals(0,service.activeReceives.size());
        }finally{controller.destroy();}
    }
    @Test public void manualTakeoverSurvivesRetrySwitchAndOfflineAutomaticHeadDoesNotBlock()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO,false).putBoolean(ReceivedStorage.AUTO_RETRY,true).putInt("concurrent_receive_limit",1).commit();
        LanNode.Listener incoming=new LanNode.Listener(){public void peersChanged(){}public void error(String text){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){service.incoming(peer,message,update);}};
        try(LanNode sender=new LanNode(TestPorts.chat(),true,"takeover-sender","test","发送方","",QUIET);LanNode receiver=new LanNode(TestPorts.chat(),true,"takeover-receiver","test","接收方","",incoming)){
            service.io.submit(()->{}).get();service.node=receiver;TlsFilePeer.enable(sender);TlsFilePeer.enable(receiver);sender.start();receiver.start();sender.probe(LanNode.endpoint("127.0.0.1:"+receiver.port()));
            waitFor(service,()->sender.peers().size()==1&&receiver.peers().size()==1);LanNode.Peer peer=receiver.peers().get(0);
            File data=new File(service.getFilesDir(),"takeover.bin");byte[] content=new byte[1024*1024];new Random(37).nextBytes(content);Files.write(data.toPath(),content);AtomicBoolean slow=new AtomicBoolean(false);LanNode.Source source=source(data,slow);
            LanNode.Message message=sender.sendSources(sender.peers().get(0),Arrays.asList(source,source));waitFor(service,()->service.store.findMessage(peer.id(),message.number,false)!=null);slow.set(true);
            service.receive(peer,message.number,message.files.get(0));waitFor(service,()->!service.activeReceives.isEmpty());
            Field field=ChatService.class.getDeclaredField("receives");field.setAccessible(true);ReceiveScheduler scheduler=(ReceiveScheduler)field.get(service);scheduler.receive(peer,message.number,message.files.get(1),true);service.receive(peer,message.number,message.files.get(1));
            service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO_RETRY,false).commit();service.receiveSettingsChanged();slow.set(false);
            File manual=service.receivedFile(peer,message.number,message.files.get(1));waitFor(service,()->!service.busy()&&service.storage.exists(manual));assertArrayEquals(content,savedBytes(service,manual));
            service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO_RETRY,true).commit();
            LanNode.Message next=sender.sendSources(sender.peers().get(0),Collections.singletonList(source));waitFor(service,()->service.store.findMessage(peer.id(),next.number,false)!=null);
            Field waitingField=ChatService.class.getDeclaredField("waiting");waitingField.setAccessible(true);@SuppressWarnings("unchecked") LinkedHashMap<String,ChatService.ReceiveRequest> waiting=(LinkedHashMap<String,ChatService.ReceiveRequest>)waitingField.get(service);
            LanNode.Peer offline=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32659"),"offline","test","离线","测试");offline.deviceId="e".repeat(32);offline.online=false;
            ChatService.ReceiveRequest blocked=new ChatService.ReceiveRequest(offline,1,next.files.get(0));blocked.autoRetry=true;waiting.clear();waiting.put("offline",blocked);
            File manualNext = service.receivedFile(peer, next.number, next.files.get(0));
            ChatService.ReceiveRequest ready = new ChatService.ReceiveRequest(peer, next.number, next.files.get(0));
            ready.admission = ReceiveScheduler.Admission.READY;
            waiting.put(manualNext.getName(), ready);
            service.fileProgress(peer.id(), next.number, 0, false, 0, "排队中", null);
            scheduler.drain();
            assertTrue(service.activeReceives.containsKey(ChatService.fileKey(peer.id(), next.number, 0, false)));
            scheduler.enqueue(peer, next);
            waitFor(service, () -> !service.busy() && service.storage.exists(manualNext));
            assertEquals(Collections.singleton("offline"), waiting.keySet());
            assertArrayEquals(content, savedBytes(service, manualNext));
            LanNode.Message returning = sender.sendSources(sender.peers().get(0), Collections.singletonList(source));
            File target = service.receivedFile(peer, returning.number, returning.files.get(0));
            waitFor(service, () -> service.waiting.containsKey(target.getName()));
            peer.online = false;
            service.io.submit(service::publish).get(5, TimeUnit.SECONDS);
            ChatService.ReceiveRequest retry = service.waiting.get(target.getName());
            retry.autoRetry = true;
            retry.admission = ReceiveScheduler.Admission.READY;
            scheduler.drain();
            assertFalse(service.busy());
            peer.online = true;
            service.io.submit(service::publish).get(5, TimeUnit.SECONDS);
            waitFor(service, () -> !service.busy() && service.storage.exists(target));
            assertArrayEquals(content, savedBytes(service, target));
            assertEquals(Collections.singleton("offline"), waiting.keySet());
        }finally{controller.destroy();}
    }
    @Test public void rejectAndDeleteOneActiveAttachmentKeepSiblingAndPersist()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO,false).putInt("concurrent_receive_limit",2).commit();
        LanNode.Listener incoming=new LanNode.Listener(){public void peersChanged(){}public void error(String text){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){service.incoming(peer,message,update);}};
        try(LanNode sender=new LanNode(TestPorts.chat(),true,"reject-sender","test","发送方","",QUIET);LanNode receiver=new LanNode(TestPorts.chat(),true,"reject-receiver","test","接收方","",incoming)) {
            service.io.submit(()->{}).get();service.node=receiver;TlsFilePeer.enable(sender);TlsFilePeer.enable(receiver);sender.start();receiver.start();sender.probe(LanNode.endpoint("127.0.0.1:"+receiver.port()));
            waitFor(service,()->sender.peers().size()==1&&receiver.peers().size()==1);LanNode.Peer peer=receiver.peers().get(0);
            File data=new File(service.getFilesDir(),"reject-source.bin");byte[] content=new byte[512*1024];new Random(91).nextBytes(content);Files.write(data.toPath(),content);AtomicBoolean slow=new AtomicBoolean(false);
            LanNode.Message message=sender.sendSources(sender.peers().get(0),Arrays.asList(source(data,slow),source(data,slow),source(data,slow)));
            waitFor(service,()->service.store.findMessage(peer.id(),message.number,false)!=null);slow.set(true);
            File first=service.receivedFile(peer,message.number,message.files.get(0)),part=LanNode.partialFile(peer,message.number,message.files.get(0),first);
            service.receive(peer,message.number,message.files.get(0));service.receive(peer,message.number,message.files.get(1));waitFor(service,()->part.length()>0);
            service.reject(peer,message.number,0);waitFor(service,()->!part.exists()&&service.progress(peer.id(),message.number,0,false)!=null&&"已拒绝".equals(service.progress(peer.id(),message.number,0,false).state));
            assertEquals(3,service.store.findMessage(peer.id(),message.number,false).files.size());
            File kept=service.receivedFile(peer,message.number,message.files.get(1));waitFor(service,()->service.storage.exists(kept)&&!service.busy());assertArrayEquals(content,savedBytes(service,kept));
            LanNode.Message local=service.store.findMessage(peer.id(),message.number,false);service.deleteAttachmentRecord(peer,local,0);waitFor(service,()->service.store.findMessage(peer.id(),message.number,false).files.size()==2);
            service.deleteAttachmentRecord(peer,local,1);waitFor(service,()->service.store.findMessage(peer.id(),message.number,false).files.size()==1);assertTrue(service.storage.exists(kept));
            try(ChatStore reopened=new ChatStore(service)){assertEquals(2,reopened.findMessage(peer.id(),message.number,false).files.get(0).id);}
            slow.set(false);service.receive(peer,message.number,message.files.get(2));File last=service.receivedFile(peer,message.number,message.files.get(2));waitFor(service,()->service.storage.exists(last)&&!service.busy());assertArrayEquals(content,savedBytes(service,last));
        }finally{controller.destroy();}
    }
    @Test public void earlySingleCancelKeepsSiblingInvitationAndHistory()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        try {
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:31234"),"early","test","发送方","");
            LanNode.Message message=new LanNode.Message();message.number=900;message.text="两件文件";message.state="已收到";
            for(int index=0;index<2;index++){Protocol.Attachment file=new Protocol.Attachment(index,"file-"+index+".txt",4,1);file.sha256=SecureIdentity.hash(new byte[4]);message.files.add(file);}
            service.io.submit(() -> service.store.getWritableDatabase().execSQL(
                    "CREATE TRIGGER deny_cancel BEFORE INSERT ON incoming_cancellations " +
                    "BEGIN SELECT RAISE(ABORT,'测试取消记录写入失败'); END")).get();
            assertThrows(IllegalStateException.class, () -> service.receives.offerCanceled(peer, 900, 0));
            assertFalse("取消键提交失败却已对接收线程可见", service.incomingOfferCanceled(peer.id(), 900, 0));
            try (ChatStore reopened = new ChatStore(service)) {
                assertTrue(reopened.incomingCancellations().isEmpty());
            }
            service.io.submit(() -> service.store.getWritableDatabase().execSQL("DROP TRIGGER deny_cancel")).get();
            service.receives.offerCanceled(peer, 900, 0);
            service.receives.offerCanceled(peer, 900, 0);
            try (ChatStore reopened = new ChatStore(service)) {
                assertEquals(Collections.singletonList(peer.id() + ":900:0"), reopened.incomingCancellations());
            }
            service.incoming(peer,message,false);
            waitFor(service,()->service.store.findMessage(peer.id(),900,false)!=null&&service.progress(peer.id(),900,0,false)!=null);
            LanNode.Message saved=service.store.findMessage(peer.id(),900,false);assertEquals(2,saved.files.size());assertEquals("已收到",saved.state);
            assertEquals("对方已取消发送",service.progress(peer.id(),900,0,false).state);assertFalse(service.incomingOfferCanceled(peer.id(),900,1));
            List<String> errors = new ArrayList<>();
            service.observe(new ChatService.Observer() {
                public void changed() { }
                public void error(String text) { errors.add(text); }
            });
            service.reject(peer, 900, 1);
            waitFor(service, () -> service.progress(peer.id(), 900, 1, false) != null
                    && "已拒绝".equals(service.progress(peer.id(), 900, 1, false).state));
            service.receives.offerCanceled(peer, 900, 1);
            waitFor(service, () -> !service.receives.rejecting(peer.id(), 900, 1));
            assertEquals(errors.toString(), 1, errors.size());
            assertTrue(errors.toString(), errors.get(0).contains("已本地拒收"));
            try (ChatStore reopened = new ChatStore(service)) {
                assertEquals("已拒绝", reopened.transfer(ChatService.fileKey(peer.id(), 900, 1, false)).state);
            }
            String savedKey = ChatService.fileKey(peer.id(), 900, 1, false);
            service.fileProgress.remove(savedKey);
            service.deleteAttachmentRecord(peer, saved, 1);
            waitFor(service, () -> service.store.findMessage(peer.id(), 900, false).files.size() == 1);
            assertEquals("删除已结束附件触发了重复提示：" + errors, 1, errors.size());
            service.store.getWritableDatabase().delete("transfer_states", "task=?",
                    new String[]{ChatService.fileKey(peer.id(), 900, 0, false)});
            List<Boolean> deleted = new ArrayList<>();
            service.deleteMessages(peer.id(), Collections.singletonList(saved), deleted::add);
            waitFor(service, () -> !deleted.isEmpty());
            assertEquals(Collections.singletonList(true), deleted);
            LanNode.Message older = new LanNode.Message();
            older.number = 901;
            older.text = "";
            older.state = "已收到";
            older.files.add(message.files.get(0));
            service.store.message(peer, older, false, true);
            service.store.transfer(ChatService.fileKey(peer.id(), 901, 0, false), peer.id(), 901, 100, "已保存");
            File kept = service.receivedFile(peer, 901, older.files.get(0));
            Files.createDirectories(kept.toPath().getParent());
            Files.write(kept.toPath(), new byte[]{1, 2});
            assertNull(service.progress(peer.id(), 901, 0, false));
            service.deleteAttachmentRecord(peer, older, 0);
            waitFor(service, () -> service.store.findMessage(peer.id(), 901, false) == null);
            assertArrayEquals(new byte[]{1, 2}, Files.readAllBytes(kept.toPath()));
            assertEquals("旧的已保存附件重复发起拒收：" + errors, 1, errors.size());
            LanNode.Message refused = message.copy();
            refused.number = 902;
            service.store.message(peer, refused, false, true);
            for (Protocol.Attachment file : refused.files)
                service.store.transfer(ChatService.fileKey(peer.id(), 902, file.id, false), peer.id(), 902, 0, "已拒绝");
            service.receives.offerCanceled(peer, 902);
            LanNode.Message unchanged = service.store.findMessage(peer.id(), 902, false);
            assertEquals("已拒绝", unchanged.state);
            assertEquals(refused.files.size(), unchanged.files.size());
            assertEquals(refused.text, unchanged.text);
            assertFalse(service.busy());
        }finally{controller.destroy();}
    }
    @Test public void persistedSingleCancellationSurvivesCacheEvictionAndManualOrAutomaticRetry()throws Exception {
        for(boolean automatic:new boolean[]{false,true}) {
            ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
            service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO,false).putBoolean(ReceivedStorage.AUTO_RETRY,false).commit();
            LanNode.Listener outgoing=new LanNode.Listener(){
                public void peersChanged(){}public void error(String value){}
                public void message(LanNode.Peer peer,LanNode.Message message,boolean update){service.incoming(peer,message,update);}
                public void fileProgress(LanNode.Peer peer,long packet,long file,int percent,String state,double speed){service.main.post(()->service.fileProgress(peer.id(),packet,file,true,percent,state,speed,null));}
            };
            try(LanNode sender=new LanNode(TestPorts.chat(),true,"retry-sender","test","发送方","",outgoing);LanNode receiver=new LanNode(TestPorts.chat(),true,"retry-receiver","test","接收方","",QUIET)) {
                service.io.submit(()->{}).get();set(service,"node",sender);TlsFilePeer.enable(sender);TlsFilePeer.enable(receiver);sender.start();receiver.start();sender.probe(LanNode.endpoint("127.0.0.1:"+receiver.port()));
                waitFor(service,()->sender.peers().size()==1&&receiver.peers().size()==1);LanNode.Peer peer=sender.peers().get(0);sender.verifyPeer(peer);
                File first=new File(service.getFilesDir(),"canceled-"+automatic+".txt"),second=new File(service.getFilesDir(),"remaining-"+automatic+".txt");
                Files.write(first.toPath(),"取消内容".getBytes(java.nio.charset.StandardCharsets.UTF_8));Files.write(second.toPath(),"保留内容".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                LanNode.Message message=sender.sendMessage(peer,"保留正文",Arrays.asList(first,second));
                waitFor(service,()->service.store.findMessage(peer.id(),message.number,true)!=null&&"已送达".equals(service.store.findMessage(peer.id(),message.number,true).state)&&sender.pendingMessageCount()==0);
                assertTrue(sender.cancelOutgoingFile(peer.id(),message.number,0,null,true));
                String key=ChatService.fileKey(peer.id(),message.number,0,true);
                waitFor(service,()->service.store.transfer(key)!=null&&"已取消发送".equals(service.store.transfer(key).state));
                Field owner=LanNode.class.getDeclaredField("offerStore");owner.setAccessible(true);Object offers=owner.get(sender);
                Field canceled=offers.getClass().getDeclaredField("canceledOffers");canceled.setAccessible(true);
                ((Map<?,?>)canceled.get(offers)).clear();
                Files.delete(first.toPath());
                LanNode.Message record=service.io.submit(()->{LanNode.Message saved=service.store.findMessage(peer.id(),message.number,true);saved.state="发送失败";service.store.message(peer,saved,true,false);return saved;}).get();
                assertTrue("历史消息尚未附带取消缓存",record.canceledFileIds.isEmpty());
                java.util.concurrent.atomic.AtomicReference<Boolean> result=new java.util.concurrent.atomic.AtomicReference<>();
                if(automatic){service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO_RETRY,true).commit();service.receiveSettingsChanged();}
                else service.retryMessage(peer,record,result::set);
                waitFor(service,()->"已送达".equals(service.store.findMessage(peer.id(),message.number,true).state)&&sender.pendingMessageCount()==0&&(automatic||Boolean.TRUE.equals(result.get())));
                assertFalse("持久化取消被重试重新授权",sender.canCancelOutgoingFile(peer.id(),message.number,0));
                assertTrue("未取消文件没有恢复",sender.canCancelOutgoingFile(peer.id(),message.number,1));
                assertEquals("已取消发送",service.store.transfer(key).state);
                assertEquals(1,service.store.history(peer.id()).stream().filter(row->row.outgoing&&row.number==message.number).count());
                File saved=new File(service.getFilesDir(),"confirmed-"+automatic+".txt");
                receiver.receiveFile(receiver.peers().get(0),message.number,message.files.get(1),saved,new LanNode.Transfer(),null);
                waitFor(service,()->!sender.canCancelOutgoingFile(peer.id(),message.number,1));
                sender.restoreOutgoingStates(Collections.singletonMap(ChatService.fileKey(peer.id(),message.number,1,true),"已取消发送"));
                assertTrue("旧取消状态覆盖了已确认保存的授权",sender.offering(peer.id(),message.number,1));
            }finally{controller.destroy();}
        }
    }
    @Test public void disablingAutomaticReceiveKeepsWaitingButManualAndReenableStillWork()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO,false).putInt("concurrent_receive_limit",1).commit();
        Field waitingField=ChatService.class.getDeclaredField("waiting");waitingField.setAccessible(true);Map<?,?> waitingRequests=(Map<?,?>)waitingField.get(service);
        LanNode.Listener incoming=new LanNode.Listener(){public void peersChanged(){}public void error(String value){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){service.incoming(peer,message,update);}};
        try(LanNode sender=new LanNode(TestPorts.chat(),true,"auto-sender","test","发送方","",QUIET);LanNode receiver=new LanNode(TestPorts.chat(),true,"auto-receiver","test","接收方","",incoming)) {
            service.io.submit(()->{}).get();set(service,"node",receiver);TlsFilePeer.enable(sender);TlsFilePeer.enable(receiver);sender.start();receiver.start();sender.probe(LanNode.endpoint("127.0.0.1:"+receiver.port()));
            waitFor(service,()->sender.peers().size()==1&&receiver.peers().size()==1);LanNode.Peer peer=receiver.peers().get(0);
            File data=new File(service.getFilesDir(),"auto-source.bin");byte[] content=new byte[1024*1024];new Random(29).nextBytes(content);Files.write(data.toPath(),content);
            AtomicBoolean slow=new AtomicBoolean(false);LanNode.Message message=sender.sendSources(sender.peers().get(0),Arrays.asList(source(data,slow),source(data,slow),source(data,slow)));
            waitFor(service,()->waitingRequests.size()==3);slow.set(true);
            service.getSharedPreferences("settings", 0).edit().putBoolean(ReceivedStorage.AUTO, true)
                    .putBoolean(ReceivedStorage.AUTO_RETRY, true).commit();
            service.receiveSettingsChanged();
            File first=service.receivedFile(peer,message.number,message.files.get(0)),waiting=service.receivedFile(peer,message.number,message.files.get(1)),manual=service.receivedFile(peer,message.number,message.files.get(2));
            waitFor(service,()->service.activeReceives.size()==1&&LanNode.partialFile(peer,message.number,message.files.get(0),first).length()>0);
            service.io.submit(() -> {}).get(5, TimeUnit.SECONDS);
            service.archive.submit(() -> {}).get(5, TimeUnit.SECONDS);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(ReceiveScheduler.Admission.AUTOMATIC, service.waiting.get(waiting.getName()).admission);
            service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO,false).commit();service.receiveSettingsChanged();
            assertEquals("关闭开关不应中断在途任务",1,service.activeReceives.size());service.receive(peer,message.number,message.files.get(2));slow.set(false);
            waitFor(service,()->!service.busy()&&service.storage.exists(first)&&service.storage.exists(manual));
            assertFalse("关闭自动接收后启动了原等待项",service.storage.exists(waiting));assertEquals(1,waitingRequests.size());
            service.receives.networkReset();
            assertTrue(service.waiting.isEmpty());
            service.io.submit(() -> {}).get(5, TimeUnit.SECONDS);
            try (ChatStore reopened = new ChatStore(service)) {
                assertTrue(reopened.taskIndex.retry(peer.id(), false).isEmpty());
                assertEquals(1, reopened.taskIndex.retry(peer.id(), true).size());
            }
            service.getSharedPreferences("settings",0).edit().putBoolean(ReceivedStorage.AUTO,true).commit();service.receiveSettingsChanged();
            waitFor(service,()->!service.busy()&&service.storage.exists(waiting));
            for(File file:new File[]{first,waiting,manual})assertArrayEquals(content,savedBytes(service,file));
            assertTrue(waitingRequests.isEmpty());
        }finally{controller.destroy();}
    }
    @Test public void queuedPreparationsStayInMemoryAndCancelDuringIdentityWait()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        try(LanNode node=new LanNode(TestPorts.chat(),true,"prepare","test","本机","",QUIET);ServerSocket quiet=new ServerSocket(0,4,InetAddress.getLoopbackAddress())) {
            service.io.submit(()->{}).get();set(service,"node",node);TlsFilePeer.enable(node);node.start();
            LanNode.Peer peer=new LanNode.Peer(new InetSocketAddress(InetAddress.getLoopbackAddress(),quiet.getLocalPort()),"offline","test","准备目标","");peer.deviceId="a".repeat(32);peer.fingerprint="b".repeat(64);node.security().ensureTrusted(peer.deviceId,peer.fingerprint,peer.name);
            peer.online = true;
            node.rememberPeers(Collections.singletonList(peer));
            FileFeaturesTest.Docs docs = FileFeaturesTest.provider(service);
            for (int index = 0; index < 3; index++) {
                String id = docs.createDocument("root", "text/plain", "队列-" + index + ".txt");
                Uri uri = android.provider.DocumentsContract.buildDocumentUri("feiq.documents", id);
                DocumentGrants.get(service).takePermanent(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                service.sendFiles(peer, Collections.singletonList(uri));
            }
            assertEquals(3,service.preparing(peer.id()).size());assertTrue("准备阶段写入了历史",service.store.history(peer.id()).isEmpty());assertTrue("准备阶段产生了任务",service.store.fileTasks().isEmpty());
            quiet.setSoTimeout(5000);try(Socket accepted=quiet.accept()) {
                List<SendPreparationQueue.Preparation> preparing=service.preparing(peer.id());assertNotNull(preparing.get(0).task);assertNull(preparing.get(1).task);
                service.cancelPreparation(preparing.get(1).id);assertEquals(2,service.preparing(peer.id()).size());
                long started=System.nanoTime();service.cancelPreparation(preparing.get(0).id);service.cancelPreparation(preparing.get(2).id);
                waitFor(service,()->!service.busy()&&service.preparing(peer.id()).isEmpty());assertTrue("取消身份等待超过两秒",System.nanoTime()-started<TimeUnit.SECONDS.toNanos(2));
            }
            assertTrue(service.store.history(peer.id()).isEmpty());assertTrue(service.store.fileTasks().isEmpty());
        }finally{controller.destroy();}
    }
}
