package org.feiqlight.android.core;

import org.junit.Test;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static org.junit.Assert.*;

public final class NetworkRecoveryTest {
    @Test public void pauseAndResumeOverLoopbackTlsKeepTheOriginalOfferAndBytes() throws Exception {
        Events sent = new Events(), received = new Events();
        try (LanNode sender = new LanNode(port(), true, "sender", "test", "发送", "", sent);
             LanNode receiver = new LanNode(port(), true, "receiver", "test", "接收", "", received)) {
            TlsFilePeer.enable(sender);
            TlsFilePeer.enable(receiver);
            sender.security().ensureTrusted(receiver.deviceId, receiver.security().fingerprint, "接收");
            receiver.security().ensureTrusted(sender.deviceId, sender.security().fingerprint, "发送");
            sender.start();
            receiver.start();
            LanNode.Peer target = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + receiver.port()),
                    "receiver", "test", "接收", "");
            target.deviceId = receiver.deviceId;
            target.fingerprint = receiver.security().fingerprint;
            byte[] payload = new byte[2 * 1024 * 1024];
            new Random(29).nextBytes(payload);
            File source = new File(sender.dataRoot, "暂停.bin");
            File saved = new File(receiver.dataRoot, "续传.bin");
            Files.write(source.toPath(), payload);
            LanNode.Message message = sender.sendMessage(target, "", Collections.singletonList(source));
            await(() -> !received.incoming.isEmpty() && !receiver.peers().isEmpty());
            LanNode.Peer peer = receiver.peers().get(0);
            Protocol.Attachment file = message.files.get(0);
            receiver.setDownloadLimitKiB(512);
            try (LanNode.Transfer transfer = new LanNode.Transfer()) {
                try {
                    receiver.receiveFile(peer, message.number, file, saved, transfer, percent -> {
                        if (percent > 0 && percent < 100) transfer.pause();
                    });
                    fail("暂停后不能提交文件");
                } catch (IOException stopped) {
                    assertTrue(stopped.toString(), transfer.isPaused());
                }
            }
            long offset = LanNode.partialLength(peer, message.number, file, saved);
            assertTrue(offset > 0 && offset < payload.length);
            receiver.notifyReceivePaused(peer, message.number, file.id);
            await(() -> sent.progress.contains("对方已暂停"));
            assertTrue(sender.canCancelOutgoingFile(target.id(), message.number, file.id));
            receiver.setDownloadLimitKiB(0);
            List<Integer> progress = new ArrayList<>();
            try (LanNode.Transfer transfer = new LanNode.Transfer()) {
                receiver.receiveFile(peer, message.number, file, saved, transfer, progress::add);
            }
            assertEquals((int) (offset * 100.0 / payload.length), progress.get(0).intValue());
            await(() -> sent.progress.contains("对方已校验保存"));
            assertArrayEquals(payload, Files.readAllBytes(saved.toPath()));
            assertArrayEquals(payload, Files.readAllBytes(source.toPath()));
        }
    }

    @Test public void pauseQueueIsBoundedTransientAndNeverReplacesReliableReleases() throws Exception {
        try (LanNode node = new LanNode(port(), true, "local", "test", "接收", "", new Events())) {
            TlsFilePeer.enable(node);
            LanNode.Peer peer = offer(node, 1).peer;
            peer.endpoint = null;
            node.releaseQueue.queueRelease(peer, "cancel:12:1");
            node.releaseQueue.queueRelease(peer, "reject:12:2");
            node.releaseQueue.queueRelease(peer, "stored:12:3:" + "a".repeat(64));
            for (int id = 0; id < 65; id++) node.notifyReceivePaused(peer, 13, id);
            assertEquals(67, node.pendingReleases.size());
            assertFalse(node.pendingReleases.values().stream().anyMatch(item -> "pause:13:0".equals(item.body)));
            LanReleaseQueue.PendingRelease pause = node.pendingReleases.values().stream()
                    .filter(item -> "pause:13:1".equals(item.body)).findFirst().orElseThrow();
            node.cancelPendingPause(peer, 13, 1);
            assertTrue(pause.done);
            assertEquals(66, node.pendingReleases.size());
            for (LanReleaseQueue.PendingRelease item : node.pendingReleases.values()) {
                item.createdAt -= TimeUnit.SECONDS.toNanos(61);
            }
            node.releaseQueue.retryReleases();
            assertEquals(3, node.pendingReleases.size());
            node.notifyReceivePaused(peer, 14, 0);
            synchronized (node.gate) { node.pool.cancelReverseRequests(); }
            assertEquals(3, node.pendingReleases.size());
            // 满队列且无 pause 时，pause 绝不顶掉可靠通知，cancel 仍能淘汰最旧 stored 进入队列。
            for (int id = 10; node.pendingReleases.size() < 1024; id++) {
                node.releaseQueue.queueRelease(peer, "stored:15:" + id + ":" + "b".repeat(64));
            }
            assertEquals(1024, node.pendingReleases.size());
            node.notifyReceivePaused(peer, 16, 0);
            assertFalse(node.pendingReleases.values().stream().anyMatch(LanReleaseQueue.PendingRelease::pause));
            node.releaseQueue.queueRelease(peer, "cancel:16:1");
            assertEquals(1024, node.pendingReleases.size());
            assertTrue(node.pendingReleases.values().stream().anyMatch(item -> "cancel:16:1".equals(item.body)));
            assertFalse(node.pendingReleases.values().stream()
                    .anyMatch(item -> ("stored:12:3:" + "a".repeat(64)).equals(item.body)));
        }
    }

    @Test public void pauseBelongsToOneStreamAndRecordDeletionCannotInterruptIt() throws Exception {
        Events events = new Events();
        try (LanNode node = new LanNode(port(), true, "local", "test", "发送", "", events);
             Socket old = new Socket(); Socket next = new Socket()) {
            TlsFilePeer.enable(node);
            LanNode.Offer offer = offer(node, 1);
            LanNode.Offer sibling = offer(node, 2);
            LanNode.Offer[] selected = new LanNode.Offer[1];
            long[] version = new long[1];
            Protocol.Packet pause = new Protocol.Packet();
            pause.deviceId = offer.deviceId;
            pause.fingerprint = offer.fingerprint;
            pause.body = "pause:42:1";
            assertTrue(node.fileTransfer.tryBeginOfferStream("42:1", item -> true, old, version, selected));
            long previous = version[0];
            assertTrue(node.hasActiveOutgoingFile(offer.peer.id(), 42, 1));
            assertFalse(node.hasActiveOutgoingFile(offer.peer.id(), 42, 2));
            assertFalse(node.commitIdleFileDeletion(offer.peer.id(), 42, 1, "已送达", true, () -> true));
            assertTrue(node.commitIdleFileDeletion(offer.peer.id(), 42, 2, "已送达", true, () -> true));
            assertFalse(node.offering(offer.peer.id(), 42, 2));
            assertTrue(sibling.file.isFile());
            assertEquals(Collections.singletonList("已取消发送"), events.progress);
            events.progress.clear();
            node.offerStore.handleRelease(pause);
            assertTrue(events.progress.isEmpty());
            assertFalse(old.isClosed());
            assertEquals(previous, offer.pausePendingForVersion);
            assertTrue(node.fileTransfer.tryBeginOfferStream("42:1", item -> true, next, version, selected));
            assertEquals(0, offer.pausePendingForVersion);
            node.fileTransfer.interruptedOfferStream(offer, old, previous);
            assertTrue(events.progress.isEmpty());
            node.offerStore.handleRelease(pause);
            node.fileTransfer.interruptedOfferStream(offer, next, version[0]);
            assertEquals(Collections.singletonList("对方已暂停"), events.progress);
            assertTrue(node.canCancelOutgoingFile(offer.peer.id(), 42, 1));
        }
    }

    @Test public void offlineRecordRemovalRevokesOnlyTheSelectedInvitation() throws Exception {
        Events events = new Events();
        File root;
        String peer;
        try (LanNode node = new LanNode(port(), true, "local", "test", "发送", "", events)) {
            TlsFilePeer.enable(node);
            root = node.dataRoot;
            peer = offer(node, 0).peer.id();
            offer(node, 1);
            offer(node, 2);
            node.offerStore.saveOffers();
        }
        LanNode.cancelStoredOffer(root, peer, 42, 0);
        File missing = new File(root, "file-2");
        java.nio.file.attribute.FileTime modified = Files.getLastModifiedTime(missing.toPath());
        Files.delete(missing.toPath());
        try (LanNode loaded = new LanNode(port(), true, "local", "test", "发送", "", events)) {
            loaded.configureSecurity(root, (name, code) -> true);
            assertFalse(loaded.offering(peer, 42, 2));
            assertTrue(loaded.commitIdleFileDeletion(peer, 42, 2, "已送达", true, () -> true));
        }
        Files.write(missing.toPath(), new byte[]{1, 2, 3});
        Files.setLastModifiedTime(missing.toPath(), modified);
        try (LanNode reopened = new LanNode(port(), true, "local", "test", "发送", "", events)) {
            reopened.configureSecurity(root, (name, code) -> true);
            assertFalse(reopened.offering(peer, 42, 0));
            assertTrue(reopened.offering(peer, 42, 1));
            assertFalse(reopened.offering(peer, 42, 2));
            assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(new File(root, "file-0").toPath()));
        }
    }

    @Test public void failedSnapshotRearmsAndClosingTimerKeepsCompletion() throws Exception {
        Events events = new Events();
        try (LanNode node = new LanNode(port(), true, "offers", "host", "发送", "", events)) {
            TlsFilePeer.enable(node);
            // 不启动发现维护线程。只允许单次定时器完成失败后的补写。
            Path blocked = Files.createDirectory(node.dataRoot.toPath().resolve("transfer-offers.dat.new"));
            node.offerStore.scheduleDeliverySnapshot();
            await(() -> events.errors.stream().anyMatch(text -> text.contains("文件完成快照保存失败")));
            Files.delete(blocked);
            await(() -> {
                synchronized (StoredOffers.writer) {
                    return !node.deliveryDirty && node.offerFlush == null;
                }
            });
            assertTrue(new File(node.dataRoot, "transfer-offers.dat").isFile());
            LanNode.Offer first = offer(node, 0);
            offer(node, 1);
            node.timer.shutdown();
            node.offerStore.storeOfferCompletion(first);
            assertEquals(Collections.singletonList("对方已校验保存"), events.progress);
            assertTrue(StoredOffers.readCompletions(node.dataRoot).containsKey("42:0"));
            node.offerStore.flushOfferCompletions();
            assertTrue(StoredOffers.readCompletions(node.dataRoot).isEmpty());
        }
    }

    private static LanNode.Offer offer(LanNode node, int id) throws Exception {
        LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + port()), "peer", "host", "接收", "");
        peer.deviceId = "2".repeat(32);
        peer.fingerprint = "b".repeat(64);
        node.security().ensureTrusted(peer.deviceId, peer.fingerprint, peer.name);
        File source = new File(node.dataRoot, "file-" + id);
        Files.write(source.toPath(), new byte[]{1, 2, 3});
        LanNode.Offer offer = new LanNode.Offer();
        offer.packet = 42;
        offer.id = id;
        offer.peer = peer;
        offer.deviceId = peer.deviceId;
        offer.fingerprint = peer.fingerprint;
        offer.sha256 = SecureIdentity.hashFile(source);
        offer.file = source;
        offer.storedOrigin = source.getCanonicalPath();
        offer.modified = source.lastModified();
        offer.size = source.length();
        offer.expires = System.nanoTime() + TimeUnit.DAYS.toNanos(1);
        offer.storedMessageState = "已送达";
        node.offers.put("42:" + id, offer);
        return offer;
    }

    @Test public void committedStopClosesActiveOfferEvenWhenSnapshotIsBlocked() throws Exception {
        Events events = new Events();
        File root;
        String peer;
        try (LanNode node = new LanNode(port(), true, "offers", "host", "发送", "", events);
             Socket active = new Socket()) {
            TlsFilePeer.enable(node);
            root = node.dataRoot;
            LanNode.Offer changed = offer(node, 0);
            LanNode.Offer other = offer(node, 1);
            other.state = "已发送（非保存确认）";
            LanNode.Offer stored = offer(node, 2);
            stored.stored = true;
            peer = changed.peer.id();
            other.activeSockets.add(active);
            node.offerStore.saveOffers();
            Path blocked = Files.createDirectory(root.toPath().resolve("transfer-offers.dat.new"));
            assertFalse(node.commitStoppedRetry(peer, 42, results -> null));
            assertFalse(active.isClosed());
            assertTrue(node.offering(peer, 42, 0));
            assertTrue(node.commitStoppedRetry(peer, 42, results -> {
                assertFalse(Thread.holdsLock(node.gate));
                assertEquals(Collections.singletonMap(2, "对方已校验保存"), results);
                return Collections.singleton(0);
            }));
            assertTrue(active.isClosed());
            assertFalse(node.canCancelOutgoing(peer, 42));
            assertTrue(node.offering(peer, 42, 2));
            assertFalse(node.offering(peer, 42, 1));
            assertEquals("原附件已改变", changed.state);
            assertEquals("已取消发送", other.state);
            assertTrue(events.progress.isEmpty());
            assertTrue(events.errors.stream().anyMatch(text -> text.contains("文件完成快照保存失败")));
            synchronized (node.gate) {
                assertTrue(node.pendingReleases.values().stream().anyMatch(item -> "cancel:42".equals(item.body)));
            }
            Files.delete(blocked);
            node.offerStore.flushOfferCompletions();
        }
        try (LanNode node = new LanNode(port(), true, "offers", "host", "发送", "", events)) {
            node.configureSecurity(root, (name, code) -> true);
            assertFalse(node.canCancelOutgoing(peer, 42));
            assertFalse(node.offering(peer, 42, 0));
            assertFalse(node.offering(peer, 42, 1));
            assertTrue(node.offering(peer, 42, 2));
        }
    }

    @Test public void releaseConfirmationKeepsReplacedCallbackAndIgnoresDuplicateAck() throws Exception {
        try (LanNode node = new LanNode(port(), true, "release", "host", "发送", "", new Events())) {
            LanReleaseQueue.PendingRelease item = new LanReleaseQueue.PendingRelease();
            item.key = "release";
            node.pendingReleases.put(item.key, item);
            Method confirm = LanReleaseQueue.class.getDeclaredMethod("confirm", LanReleaseQueue.PendingRelease.class);
            confirm.setAccessible(true);
            List<String> calls = new ArrayList<>();
            item.confirmed = () -> {
                assertFalse(Thread.holdsLock(node.gate));
                calls.add("first");
                synchronized (node.gate) { item.confirmed = () -> calls.add("replacement"); }
            };
            confirm.invoke(node.releaseQueue, item);
            assertSame(item, node.pendingReleases.get(item.key));
            confirm.invoke(node.releaseQueue, item);
            confirm.invoke(node.releaseQueue, item);
            assertTrue(node.pendingReleases.isEmpty());
            assertEquals(Arrays.asList("first", "replacement"), calls);
        }
    }

    @Test public void rejectedRouteExhaustsPendingTextAttempts() throws Exception {
        Events events = new Events();
        try (LanNode local = new LanNode(port(), false, "local", "host", "手机", "", events)) {
            SourceBoundRoute route = new SourceBoundRoute(true);
            local.setSocketBinding(route);
            local.heartbeatRetry = TimeUnit.MILLISECONDS.toNanos(200);
            TlsFilePeer.enable(local);
            local.start();
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.2:" + port()), "remote", "pc", "电脑", "");
            peer.deviceId = "2".repeat(32);
            peer.fingerprint = "a".repeat(64);
            LanNode.Message sent = local.sendMessage(peer, "旧地址", Collections.emptyList());
            LanNode.Pending pending;
            synchronized (local.gate) {
                pending = local.pending.get(sent.number);
            }
            assertTrue(local.hasPendingText(peer.id()));
            for (int attempt = 1; attempt <= 4; attempt++) {
                await(() -> !pending.sending.get());
                synchronized (local.gate) {
                    assertEquals("每轮路由拒绝应只计一次", attempt, pending.attempts);
                    assertFalse(pending.localDeferred);
                    pending.last = System.nanoTime() - TimeUnit.SECONDS.toNanos(3);
                }
                local.discovery.tick();
            }
            assertFalse(local.hasPendingText(peer.id()));
            assertEquals(SendRetry.RETRYABLE, SendRetry.of(pending.message));
            assertEquals(Collections.singletonList("未确认送达，请检查网络后重发"), events.updates);
            assertEquals(0, route.retryChecks.get());
            assertTrue(local.connections.isEmpty());
        }
    }

    @Test public void lateReleaseAckDoesNotRestoreOldAddress() throws Exception {
        try (LanNode local = new LanNode(port(), true, "local", "host", "手机", "", new Events());
             LanNode remote = new LanNode(port(), true, "remote", "host", "电脑", "", new Events())) {
            TlsFilePeer.enable(local);
            TlsFilePeer.enable(remote);
            local.security().ensureTrusted(remote.deviceId, remote.security().fingerprint, "电脑");
            remote.security().ensureTrusted(local.deviceId, local.security().fingerprint, "手机");
            local.start();
            remote.start();
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + remote.port()), "remote", "host", "电脑", "");
            peer.deviceId = remote.deviceId;
            peer.fingerprint = remote.security().fingerprint;
            int epoch = local.transportEpoch();
            // 在已收到 OK、尚未刷新联系人时切网，确定性地重现迟到回调。
            LanReleaseQueue.PendingRelease notice = new LanReleaseQueue.PendingRelease();
            notice.confirmed = () -> {
                try { local.discovery.switchNetwork(null); }
                catch (IOException error) { throw new UncheckedIOException(error); }
            };
            local.releaseQueue.deliverRelease(peer, "reject:814:0", notice);
            assertTrue(local.transportEpoch() > epoch);
            assertTrue("切网后旧 TLS 回执重新添加了联系人", local.peers().isEmpty());
            local.refresh();
            local.verifyPeer(peer);
            assertTrue(local.peers().get(0).online);
        }
    }

    @Test public void trustedCancellationArrivesBeforeRediscovery() throws Exception {
        List<String> canceled = new CopyOnWriteArrayList<>();
        LanNode.Listener listener = new LanNode.Listener() {
            public void peersChanged() { }
            public void message(LanNode.Peer peer, LanNode.Message message, boolean update) { }
            public void error(String text) { }
            public void offerFileCanceled(LanNode.Peer peer, long packet, int fileId) {
                canceled.add(peer.id() + ":" + packet + ":" + fileId);
            }
        };
        try (LanNode sender = new LanNode(port(), true, "sender", "test", "发送方", "", new Events());
             LanNode receiver = new LanNode(port(), true, "receiver", "test", "接收方", "", listener)) {
            TlsFilePeer.enable(sender);
            TlsFilePeer.enable(receiver);
            sender.security().ensureTrusted(receiver.deviceId, receiver.security().fingerprint, "接收方");
            receiver.security().ensureTrusted(sender.deviceId, sender.security().fingerprint, "发送方");
            sender.start();
            receiver.start();
            LanNode.Peer target = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + receiver.port()), "receiver", "test", "接收方", "");
            target.deviceId = receiver.deviceId;
            target.fingerprint = receiver.security().fingerprint;
            assertTrue(receiver.peers().isEmpty());
            sender.releaseQueue.deliverRelease(target, "cancel:814:0", null);
            assertEquals(Collections.singletonList("device:" + sender.deviceId + ":814:0"), canceled);
        }
    }

    @Test public void tlsDisconnectIsRetryableButCertificateMismatchRemainsBlocked()throws Exception {
        File root=Files.createTempDirectory("tls-retry-kind").toFile();
        SecureIdentity local=new SecureIdentity(new File(root,"local")),remote=new SecureIdentity(new File(root,"remote"));
        try(ServerSocket server=new ServerSocket(0,4,InetAddress.getLoopbackAddress())){
            CompletableFuture<Void> dropped=CompletableFuture.runAsync(()->{try(Socket socket=server.accept()){socket.getInputStream().read();}catch(IOException error){throw new UncheckedIOException(error);}});
            try(Socket socket=new Socket(InetAddress.getLoopbackAddress(),server.getLocalPort())){
                try{local.client(socket,remote.fingerprint);fail("握手断流应失败");}catch(IOException error){assertFalse("握手断流不能伪装为身份拒绝",error instanceof SecureIdentity.TrustException);}
            }dropped.get(8,TimeUnit.SECONDS);
            CompletableFuture<Void> refused=CompletableFuture.runAsync(()->{try(Socket socket=server.accept()){try{remote.server(socket,true).close();}catch(IOException expected){}}catch(IOException error){throw new UncheckedIOException(error);}});
            try(Socket socket=new Socket(InetAddress.getLoopbackAddress(),server.getLocalPort())){
                try{local.client(socket,"0".repeat(64));fail("错证书必须拒绝");}catch(SecureIdentity.TrustException expected){}
            }refused.get(8,TimeUnit.SECONDS);
        }
    }
    private static Object field(Object target,String name)throws Exception {
        Field f=target.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(target);
    }
    private static void switchTo(LanNode node,Object key)throws Exception {
        Method method=LanNode.class.getDeclaredMethod("switchNetwork",Object.class);method.setAccessible(true);method.invoke(node,key);
    }
    private static void await(BooleanSupplier condition)throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(!condition.getAsBoolean() && System.nanoTime()<until)Thread.sleep(10);
        assertTrue(condition.getAsBoolean());
    }
    private static int port()throws Exception {
        for(int attempt=0;attempt<32;attempt++) {
            try(ServerSocket tcp=new ServerSocket(0,1,InetAddress.getLoopbackAddress());DatagramSocket udp=new DatagramSocket(tcp.getLocalPort(),InetAddress.getLoopbackAddress())){return tcp.getLocalPort();}
            catch(BindException occupied){if(attempt==31)throw occupied;}
        }
        throw new AssertionError("没有可用于 TCP 和 UDP 的回环测试端口");
    }
    private static final class Events implements LanNode.Listener {
        final List<String> errors=new CopyOnWriteArrayList<>(),updates=new CopyOnWriteArrayList<>();
        final List<String> progress = new CopyOnWriteArrayList<>();
        public void fileProgress(LanNode.Peer peer, long packet, long file, int percent, String state) {
            progress.add(state);
        }
        final List<LanNode.Message> incoming=new CopyOnWriteArrayList<>();
        public void peersChanged() { }
        public void message(LanNode.Peer peer,LanNode.Message message,boolean update){if(update)updates.add(message.state);if(!message.outgoing)incoming.add(message);}
        public void error(String text){errors.add(text);}
    }
    private static final class SourceBoundRoute implements LanNode.SocketBinding {
        final InetAddress target=InetAddress.getByName("127.0.0.1"),source=InetAddress.getByName("::1");
        final boolean retry;
        final List<Socket> bound=new CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger retryChecks=new java.util.concurrent.atomic.AtomicInteger();
        Runnable beforeRetry=()->{};
        boolean failBinding;
        SourceBoundRoute(boolean retry)throws UnknownHostException{this.retry=retry;}
        public void bind(DatagramSocket socket){ }
        public void bind(Socket socket){fail("出站 TCP 必须提供目标地址");}
        public void bind(Socket socket,InetAddress destination)throws IOException {
            if(!allows(destination))throw new IOException("目标不在受控回环子网内");
            if(failBinding){bound.add(socket);throw new IOException("模拟VPN拒绝源地址绑定");}
            // 两个地址都是回环：IPv6 源绑定后连接 IPv4 会在 connect 阶段失败，隔离宿主网卡和 VPN。
            socket.bind(new InetSocketAddress(source,0));bound.add(socket);
        }
        public boolean allows(InetAddress destination){return destination.equals(target);}
        public boolean shouldRetryWithoutSourceBind(InetAddress destination){retryChecks.incrementAndGet();beforeRetry.run();return retry&&allows(destination);}
        public Collection<InetAddress> broadcasts(){return Collections.emptyList();}
        public void send(DatagramSocket socket,byte[] bytes,InetSocketAddress destination){assertEquals(target,destination.getAddress());}
    }
    private static void discoverTcp(LanNode node,InetSocketAddress endpoint)throws Exception {
        Method method=LanNode.class.getDeclaredMethod("probeTcp",InetSocketAddress.class);method.setAccessible(true);method.invoke(node,endpoint);
    }
    @Test public void newTcpPeerImmediatelySyncsAfterSourceBoundConnectRetryWithoutWaitingForTimer()throws Exception {
        Path directory=Files.createTempDirectory("source-sync-");Events localEvents=new Events(),remoteEvents=new Events();SourceBoundRoute route=new SourceBoundRoute(true);
        String localId="11111111111111111111111111111111",remoteId="22222222222222222222222222222222";
        try(LanNode local=new LanNode(port(),false,"local","phone","手机","",localEvents);
            LanNode remote=new LanNode(port(),true,"remote","pc","电脑","",remoteEvents)) {
            local.setSocketBinding(route);local.setDeviceId(localId);remote.setDeviceId(remoteId);
            local.configureSecurity(directory.resolve("local").toFile(),(name,code)->true);remote.configureSecurity(directory.resolve("remote").toFile(),(name,code)->true);
            assertTrue(local.security().ensureTrusted(remoteId,remote.security().fingerprint,"电脑"));assertTrue(remote.security().ensureTrusted(localId,local.security().fingerprint,"手机"));
            local.start();remote.start();((ScheduledExecutorService)field(local,"timer")).shutdownNow();
            // 手机入站关闭，电脑的消息只保留在待同步队列；没有定时器或 UDP 能替新联系人触发同步。
            ((DatagramSocket)field(local,"udp")).close();((ServerSocket)field(local,"tcp")).close();
            LanNode.Peer localPeer=new LanNode.Peer(new InetSocketAddress(route.target,local.port()),"local","phone","手机","");localPeer.deviceId=localId;localPeer.fingerprint=local.security().fingerprint;
            LanNode.Message queued=remote.sendMessage(localPeer,"新联系人立即同步",Collections.emptyList());
            assertTrue(local.peers().isEmpty());discoverTcp(local,new InetSocketAddress(route.target,remote.port()));
            await(()->localEvents.incoming.stream().anyMatch(message->message.number==queued.number&&message.text.equals("新联系人立即同步")));
            assertEquals(1,local.peers().size());assertEquals("电脑",local.peers().get(0).name);assertTrue(local.peers().get(0).online);
            assertTrue("FQD 与 S 同步没有分别执行连接回退",route.retryChecks.get()>=2);
            for(Socket first:route.bound)assertTrue("源绑定失败的 socket 未关闭",first.isClosed());
            Set<?> probes=(Set<?>)field(local,"probeSockets");await(probes::isEmpty);assertTrue(localEvents.errors.toString(),localEvents.errors.isEmpty());
        }
    }
    @Test public void sourceBoundRetryCompletesTlsVerificationSendingAndSecureFileReceive()throws Exception {
        Path directory=Files.createTempDirectory("source-tls-");Events localEvents=new Events(),remoteEvents=new Events();SourceBoundRoute route=new SourceBoundRoute(true);
        String localId="33333333333333333333333333333333",remoteId="44444444444444444444444444444444";
        byte[] payload=new byte[1024*1024+7];new Random(37).nextBytes(payload);File source=directory.resolve("中文-source.bin").toFile();Files.write(source.toPath(),payload);
        try(LanNode local=new LanNode(port(),false,"local","phone","手机","",localEvents);
            LanNode remote=new LanNode(port(),true,"remote","pc","电脑","",remoteEvents)) {
            local.setSocketBinding(route);local.setDeviceId(localId);remote.setDeviceId(remoteId);
            local.configureSecurity(directory.resolve("local").toFile(),(name,code)->true);remote.configureSecurity(directory.resolve("remote").toFile(),(name,code)->true);
            assertTrue(local.security().ensureTrusted(remoteId,remote.security().fingerprint,"电脑"));assertTrue(remote.security().ensureTrusted(localId,local.security().fingerprint,"手机"));
            local.heartbeatRetry=TimeUnit.MILLISECONDS.toNanos(200);local.start();remote.start();discoverTcp(local,new InetSocketAddress(route.target,remote.port()));
            await(()->local.peers().size()==1);
            assertEquals(1,local.peers().size());LanNode.Peer remotePeer=local.peers().get(0);local.verifyPeer(remotePeer);
            int before=route.retryChecks.get();LanNode.Message sent=local.sendMessage(remotePeer,"TCP 回退发送文件",Collections.singletonList(source));
            await(()->remoteEvents.incoming.stream().anyMatch(message->message.number==sent.number));assertTrue("安全发送未采用第二次无源地址连接",route.retryChecks.get()>before);
            await(()->!remote.peers().isEmpty());LanNode.Peer localPeer=remote.peers().get(0);
            LanNode.Message offered=remote.sendMessage(localPeer,"下载回退",Collections.singletonList(source));
            await(()->localEvents.incoming.stream().anyMatch(message->message.number==offered.number));
            File destination=directory.resolve("secure-received.bin").toFile();before=route.retryChecks.get();
            try(LanNode.Transfer transfer=new LanNode.Transfer()) {
                local.receiveFile(remotePeer,offered.number,offered.files.get(0),destination,transfer,null);
                assertTrue("安全文件接收未执行受限连接回退",route.retryChecks.get()>before);
                assertNull("完成的单项任务不能继续持有可复用连接的取消权",field(transfer,"socket"));
                List<?> channels=(List<?>)field(local,"idleFileConnections");assertEquals("新端直连应保留一条可复用连接",1,channels.size());Object channel=channels.get(0);
                Socket reusable=(Socket)field(channel,"raw");assertFalse("批量连接仍指向第一次源绑定 socket",route.bound.contains(reusable));
                assertFalse(reusable.isClosed());transfer.close();assertFalse("关闭已完成任务不能取消下一件的连接",reusable.isClosed());
            }
            assertArrayEquals(payload,Files.readAllBytes(destination.toPath()));assertEquals(offered.files.get(0).sha256,SecureIdentity.hashFile(destination));
            assertTrue(localEvents.errors.toString(),localEvents.errors.isEmpty());assertTrue(remoteEvents.errors.toString(),remoteEvents.errors.isEmpty());
        }
    }
    @Test public void secureReceiveRetriesOnceReattachesCancellationAndRejectsDisabledOrOutsideRetry()throws Exception {
        Path directory=Files.createTempDirectory("source-file-");byte[] payload={1,2,3,4,5};ExecutorService worker=Executors.newSingleThreadExecutor();
        try {
            for(boolean enabled:new boolean[]{true,false}) {
                SourceBoundRoute route=new SourceBoundRoute(enabled);
                try(ServerSocket server=new ServerSocket(0,1,route.target);LanNode local=new LanNode(port(),false,"local","phone","手机","",new Events());LanNode.Transfer transfer=new LanNode.Transfer()) {
                    local.setSocketBinding(route);TlsFilePeer source=new TlsFilePeer(server);source.authorize(local);LanNode.Peer peer=source.peer;local.heartbeatRetry=TimeUnit.MILLISECONDS.toNanos(200);
                    Protocol.Attachment file=new Protocol.Attachment(0,"file.bin",payload.length,1);file.sha256=SecureIdentity.hash(payload);File destination=directory.resolve("received-"+enabled+".bin").toFile();
                    if(enabled) {
                        Future<?> response=worker.submit(()->{try(Socket client=server.accept();Socket tls=source.open(client,file,true)){tls.getOutputStream().write(payload);assertEquals("STORED\n"+file.sha256,SecureIdentity.readText(tls.getInputStream(),128));SecureIdentity.writeText(tls.getOutputStream(),"DONE");}return null;});
                        local.receiveFile(peer,1,file,destination,transfer,null);response.get(3,TimeUnit.SECONDS);
                        assertArrayEquals(payload,Files.readAllBytes(destination.toPath()));Socket attached=(Socket)field(transfer,"socket");assertFalse(route.bound.contains(attached));assertTrue(attached.isClosed());
                    } else {
                        assertThrows(IOException.class,()->local.receiveFile(peer,1,file,destination,transfer,null));server.setSoTimeout(120);assertThrows(SocketTimeoutException.class,server::accept);assertFalse(destination.exists());
                    }
                    assertEquals(1,route.bound.size());assertEquals(1,route.retryChecks.get());assertTrue(route.bound.get(0).isClosed());assertTrue(((Set<?>)field(local,"connections")).isEmpty());
                    LanNode.Peer outside=new LanNode.Peer(new InetSocketAddress("192.168.99.42",server.getLocalPort()),"outside","host","子网外","");
                    outside.deviceId=peer.deviceId;outside.fingerprint=peer.fingerprint;
                    try(LanNode.Transfer denied=new LanNode.Transfer()) {assertThrows(IOException.class,()->local.receiveFile(outside,2,file,directory.resolve("outside-"+enabled+".bin").toFile(),denied,null));}
                    assertEquals("子网外目标不应进入 connect 或默认路由重试",1,route.retryChecks.get());assertEquals(1,route.bound.size());
                }
            }
        } finally {worker.shutdownNow();assertTrue(worker.awaitTermination(3,TimeUnit.SECONDS));}
    }
    @Test public void cancelledOrStoppedSourceBoundTransferNeverCreatesRetryConnection()throws Exception {
        Path directory=Files.createTempDirectory("source-cancel-");
        for(boolean stop:new boolean[]{false,true}) {
            SourceBoundRoute route=new SourceBoundRoute(true);
            try(ServerSocket server=new ServerSocket(0,1,route.target);LanNode local=new LanNode(port(),false,"local","phone","手机","",new Events());LanNode.Transfer transfer=new LanNode.Transfer()) {
                local.setSocketBinding(route);route.beforeRetry=stop?local::stopListening:transfer::close;
                TlsFilePeer source=new TlsFilePeer(server);source.authorize(local);LanNode.Peer peer=source.peer;local.heartbeatRetry=TimeUnit.MILLISECONDS.toNanos(200);Protocol.Attachment file=new Protocol.Attachment(0,"cancel.bin",3,1);file.sha256=SecureIdentity.hash(new byte[3]);
                assertThrows(IOException.class,()->local.receiveFile(peer,1,file,directory.resolve("cancel-"+stop+".bin").toFile(),transfer,null));
                server.setSoTimeout(120);assertThrows(SocketTimeoutException.class,server::accept);assertEquals(1,route.bound.size());assertTrue(route.bound.get(0).isClosed());assertTrue(((Set<?>)field(local,"connections")).isEmpty());
            }
        }
    }
    @Test public void legacyStoredIsQueuedWithoutWaitingForPeerEof()throws Exception {
        byte[] payload={1,4,9};Path directory=Files.createTempDirectory("fq-stored");CountDownLatch receiverFinished=new CountDownLatch(1);ExecutorService worker=Executors.newSingleThreadExecutor();
        try(ServerSocket server=new ServerSocket(0,2,InetAddress.getLoopbackAddress());LanNode local=new LanNode(port(),true,"local","host","本机","",new Events())) {
            TlsFilePeer source=new TlsFilePeer(server);source.authorize(local);Protocol.Attachment file=new Protocol.Attachment(0,"stored.bin",payload.length,1);file.sha256=SecureIdentity.hash(payload);
            Future<?> sent=worker.submit(()->{try(Socket client=server.accept();Socket tls=source.open(client,file)){
                tls.getOutputStream().write(payload);assertEquals("STORED\n"+file.sha256,SecureIdentity.readText(tls.getInputStream(),128));assertTrue(receiverFinished.await(4,TimeUnit.SECONDS));}return null;});
            File target=directory.resolve("stored.bin").toFile();local.receiveFile(source.peer,12,file,target,new LanNode.Transfer(),null);receiverFinished.countDown();sent.get(5,TimeUnit.SECONDS);
            assertArrayEquals(payload,Files.readAllBytes(target.toPath()));synchronized(field(local,"gate")){assertTrue(((Map<?,?>)field(local,"pendingReleases")).keySet().stream().anyMatch(key->key.toString().endsWith(":stored:12:0:"+file.sha256)));}
        }finally{receiverFinished.countDown();worker.shutdownNow();Files.deleteIfExists(directory.resolve("stored.bin"));Files.deleteIfExists(directory);}
    }
    private static void announce(DatagramSocket raw,int port)throws Exception {
        byte[] bytes=Protocol.encode(1,"peer","host",Protocol.ANSWER|Protocol.UTF8,"设备","组");
        raw.send(new DatagramPacket(bytes,bytes.length,InetAddress.getLoopbackAddress(),port));
    }
    @Test public void sourceBindFailureRetriesAndCleans()throws Exception {
        Path directory=Files.createTempDirectory("bind-fail-");byte[] bytes={1,2,3,4};ExecutorService worker=Executors.newSingleThreadExecutor();
        try {
            for(boolean retry:new boolean[]{false,true}) {
                SourceBoundRoute route=new SourceBoundRoute(retry);route.failBinding=true;
                try(ServerSocket server=new ServerSocket(0,1,route.target);LanNode local=new LanNode(port(),false,"local","phone","手机","",new Events());LanNode.Transfer transfer=new LanNode.Transfer()) {
                    local.setSocketBinding(route);TlsFilePeer source=new TlsFilePeer(server);source.authorize(local);LanNode.Peer peer=source.peer;local.heartbeatRetry=TimeUnit.MILLISECONDS.toNanos(200);Protocol.Attachment file=new Protocol.Attachment(0,"bind.bin",bytes.length,1);file.sha256=SecureIdentity.hash(bytes);File target=directory.resolve("received-"+retry+".bin").toFile();
                    if(retry) {
                        Future<?> serving=worker.submit(()->{try(Socket socket=server.accept();Socket tls=source.open(socket,file,true)){tls.getOutputStream().write(bytes);assertEquals("STORED\n"+file.sha256,SecureIdentity.readText(tls.getInputStream(),128));SecureIdentity.writeText(tls.getOutputStream(),"DONE");}return null;});
                        local.receiveFile(peer,1,file,target,transfer,null);serving.get(3,TimeUnit.SECONDS);assertArrayEquals(bytes,Files.readAllBytes(target.toPath()));Socket attached=(Socket)field(transfer,"socket");assertFalse("取消句柄仍指向绑定失败的socket",route.bound.contains(attached));assertTrue(attached.isClosed());
                    } else {IOException error=assertThrows(IOException.class,()->local.receiveFile(peer,1,file,target,transfer,null));assertTrue(error.getMessage().contains("源地址绑定"));server.setSoTimeout(120);assertThrows(SocketTimeoutException.class,server::accept);assertFalse(target.exists());}
                    assertEquals(1,route.retryChecks.get());assertEquals(1,route.bound.size());assertTrue(route.bound.get(0).isClosed());assertTrue(((Set<?>)field(local,"connections")).isEmpty());
                    LanNode.Peer outside=new LanNode.Peer(new InetSocketAddress("192.168.99.42",server.getLocalPort()),"outside","host","子网外","");outside.deviceId=peer.deviceId;outside.fingerprint=peer.fingerprint;IOException denied=assertThrows(IOException.class,()->local.receiveFile(outside,2,file,directory.resolve("denied-"+retry).toFile(),transfer,null));assertTrue(denied.getMessage().contains("子网"));assertEquals(1,route.retryChecks.get());assertEquals(1,route.bound.size());assertTrue(((Set<?>)field(local,"connections")).isEmpty());
                }
            }
            for(boolean stop:new boolean[]{false,true}) {
                SourceBoundRoute route=new SourceBoundRoute(true);route.failBinding=true;
                try(ServerSocket server=new ServerSocket(0,1,route.target);LanNode local=new LanNode(port(),false,"local","phone","手机","",new Events());LanNode.Transfer transfer=new LanNode.Transfer()) {
                    local.setSocketBinding(route);route.beforeRetry=stop?local::stopListening:transfer::close;TlsFilePeer source=new TlsFilePeer(server);source.authorize(local);local.heartbeatRetry=TimeUnit.MILLISECONDS.toNanos(200);
                    Protocol.Attachment file=new Protocol.Attachment(0,"cancel.bin",1,1);file.sha256=SecureIdentity.hash(new byte[1]);assertThrows(IOException.class,()->local.receiveFile(source.peer,1,file,directory.resolve("cancel-"+stop).toFile(),transfer,null));server.setSoTimeout(120);assertThrows(SocketTimeoutException.class,server::accept);assertEquals(1,route.bound.size());assertTrue(route.bound.get(0).isClosed());assertTrue(((Set<?>)field(local,"connections")).isEmpty());
                }
            }
        }finally{worker.shutdownNow();assertTrue(worker.awaitTermination(3,TimeUnit.SECONDS));}
    }
    @Test public void reverseWaitsAfterSourceBindFailure()throws Exception {
        Path directory=Files.createTempDirectory("bind-reverse-");SourceBoundRoute route=new SourceBoundRoute(false);route.failBinding=true;ExecutorService worker=Executors.newSingleThreadExecutor();
        String localId="55555555555555555555555555555555",remoteId="66666666666666666666666666666666";
        try(LanNode local=new LanNode(port(),false,"local","phone","手机","",new Events());LanNode remote=new LanNode(port(),true,"remote","pc","电脑","",new Events())) {
            local.setSocketBinding(route);local.setDeviceId(localId);remote.setDeviceId(remoteId);local.configureSecurity(directory.resolve("local").toFile(),(name,code)->true);remote.configureSecurity(directory.resolve("remote").toFile(),(name,code)->true);
            assertTrue(local.security().ensureTrusted(remoteId,remote.security().fingerprint,"电脑"));assertTrue(remote.security().ensureTrusted(localId,local.security().fingerprint,"手机"));local.start();remote.start();
            LanNode.Peer peer=new LanNode.Peer(new InetSocketAddress(route.target,remote.port()),"remote","pc","电脑","");peer.deviceId=remoteId;peer.fingerprint=remote.security().fingerprint;
            Future<?> verification=worker.submit(()->{local.verifyPeer(peer);return null;});Object gate=field(local,"gate");Map<?,?> requests=(Map<?,?>)field(local,"reverseRequests");
            await(()->{synchronized(gate){return !requests.isEmpty()&&!route.bound.isEmpty();}});assertFalse("绑定失败后直接结束，未等待认证回连",verification.isDone());String ticket;synchronized(gate){ticket=(String)requests.keySet().iterator().next();}
            Method reverse=LanNode.class.getDeclaredMethod("serveReverse",InetSocketAddress.class,int.class,String.class,String.class,String.class,int.class);reverse.setAccessible(true);
            reverse.invoke(remote,new InetSocketAddress(route.target,local.port()),remote.port(),ticket,localId,local.security().fingerprint,remote.transportEpoch());verification.get(5,TimeUnit.SECONDS);
            Set<?> connections=(Set<?>)field(local,"connections");await(connections::isEmpty);synchronized(gate){assertTrue(requests.isEmpty());}for(Socket failed:route.bound)assertTrue(failed.isClosed());
            LanNode.Peer outside=new LanNode.Peer(new InetSocketAddress("192.168.99.42",remote.port()),"outside","host","子网外","");outside.deviceId=remoteId;outside.fingerprint=remote.security().fingerprint;long before=System.nanoTime();IOException denied=assertThrows(IOException.class,()->local.connectPeer(outside,remote.port()));assertTrue(denied.getMessage().contains("子网"));assertTrue("子网外目标进入8秒回连等待",System.nanoTime()-before<TimeUnit.SECONDS.toNanos(2));synchronized(gate){assertTrue(connections.isEmpty());assertTrue(requests.isEmpty());}
        }finally{worker.shutdownNow();assertTrue(worker.awaitTermination(3,TimeUnit.SECONDS));}
    }
    @Test public void initialTcpAndUdpBindingFailuresRecoverWithoutRestartOrManualRefresh()throws Exception {
        for(boolean blockTcp:new boolean[]{true,false}) {
            int port=port();Events events=new Events();
            try(ServerSocket tcp=blockTcp?new ServerSocket(port,1,InetAddress.getLoopbackAddress()):null;
                DatagramSocket udp=blockTcp?null:new DatagramSocket(port,InetAddress.getLoopbackAddress());
                LanNode node=new LanNode(port,true,"startup","host","启动恢复","组",events);
                DatagramSocket remote=new DatagramSocket(0,InetAddress.getLoopbackAddress())) {
                node.start();assertFalse(node.networkAvailable());
                java.util.concurrent.atomic.AtomicReference<String> waiting=new java.util.concurrent.atomic.AtomicReference<>();
                // 自动重试会短暂经过断网状态；协议与重试文案必须来自同一份状态快照。
                await(()->{String state=node.networkStatus();if(state.contains("正在重试"))waiting.compareAndSet(null,state);return waiting.get()!=null;});
                assertTrue("端口错误应标明失败协议："+waiting.get(),waiting.get().contains(blockTcp?"TCP":"UDP"));
                if(tcp!=null)tcp.close();if(udp!=null)udp.close();
                await(node::networkAvailable);
                announce(remote,port);await(()->!node.peers().isEmpty());assertTrue(node.peers().get(0).online);
                assertTrue(events.errors.toString(),events.errors.isEmpty());
            }
        }
    }
    @Test public void closingWhileWaitingForPortCancelsAutomaticRecovery()throws Exception {
        int port=port();Events events=new Events();
        try(ServerSocket occupied=new ServerSocket(port,1,InetAddress.getLoopbackAddress());
            LanNode node=new LanNode(port,true,"cancel-start","host","启动取消","组",events)) {
            node.start();assertFalse(node.networkAvailable());node.close();occupied.close();node.networkChanged();node.refresh();
            assertTrue(((ScheduledExecutorService)field(node,"timer")).isShutdown());
            try(ServerSocket available=new ServerSocket(port,1,InetAddress.getLoopbackAddress());DatagramSocket udp=new DatagramSocket(port,InetAddress.getLoopbackAddress())) {
                assertFalse(node.networkAvailable());
            }
        }
    }
    @Test public void shutdownDuringUdpBindingReleasesPortsBeforeBackgroundCleanup()throws Exception {
        Events events=new Events();int port=port();ExecutorService worker=Executors.newSingleThreadExecutor();
        CountDownLatch binding=new CountDownLatch(1),release=new CountDownLatch(1);
        try(LanNode node=new LanNode(port,false,"closing-bind","host","关闭绑定","",events)) {
            node.setSocketBinding(new LanNode.SocketBinding() {
                public void bind(DatagramSocket socket)throws IOException {
                    binding.countDown();
                    try{if(!release.await(5,TimeUnit.SECONDS))throw new IOException("测试绑定未放行");}
                    catch(InterruptedException error){Thread.currentThread().interrupt();throw new IOException(error);}
                }
                public void bind(Socket socket){fail("测试不能连接真实网卡");}
                public boolean allows(InetAddress address){return address.isLoopbackAddress();}
                public Collection<InetAddress> broadcasts(){return Collections.emptyList();}
            });
            Future<?> startup=worker.submit(()->{node.start();return null;});assertTrue(binding.await(3,TimeUnit.SECONDS));
            DatagramSocket old=(DatagramSocket)field(node,"udp");node.stopListening();
            try(ServerSocket replacement=new ServerSocket(port,1,InetAddress.getLoopbackAddress());
                DatagramSocket udp=new DatagramSocket(port,InetAddress.getLoopbackAddress())) {
                assertEquals("释放端口不能等待旧网络 Binder 返回",1,release.getCount());assertTrue(old.isClosed());
                release.countDown();startup.get(3,TimeUnit.SECONDS);node.close();node.close();
                assertFalse(node.networkAvailable());assertFalse(replacement.isClosed());assertFalse(udp.isClosed());
                assertTrue(((ScheduledExecutorService)field(node,"timer")).isShutdown());
                assertTrue(((ExecutorService)field(node,"fileWorkers")).isShutdown());
                assertTrue(events.errors.toString(),events.errors.isEmpty());
            }
        } finally {release.countDown();worker.shutdownNow();}
    }
    @Test public void stopListeningClosesAcceptedConnectionsBeforeCleanup()throws Exception {
        int port=port();
        try(LanNode node=new LanNode(port,true,"stopping","host","断开测试","",new Events());Socket client=new Socket()) {
            node.start();client.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(),port));client.setSoTimeout(1000);
            client.getOutputStream().write(new byte[]{'F','Q','D','\n'});
            @SuppressWarnings("unchecked") Set<Socket> active=(Set<Socket>)field(node,"connections");Object gate=field(node,"gate");
            await(()->{synchronized(gate){return !active.isEmpty();}});
            node.stopListening();
            try {assertEquals("完整清理排队时旧 TCP 仍可读写",-1,client.getInputStream().read());}
            catch(SocketTimeoutException error){fail("停止监听后已有 TCP 没有关闭");}
            catch(SocketException closed){/* Windows 可用 RST 结束尚有未读数据的连接。 */}
            try(ServerSocket tcp=new ServerSocket(port,1,InetAddress.getLoopbackAddress());DatagramSocket udp=new DatagramSocket(port,InetAddress.getLoopbackAddress())) {
                node.close();assertFalse(tcp.isClosed());assertFalse(udp.isClosed());
            }
        }
    }
    @Test public void tcpDiscoveryCanRestartImmediatelyOnSamePort()throws Exception {
        int port=port();InetAddress loop=InetAddress.getLoopbackAddress();
        try(DatagramSocket remote=new DatagramSocket(0,loop)) {
            for(int i=0;i<3;i++)try(LanNode node=new LanNode(port,true,"restart","host","重开测试","",new Events())) {
                node.start();assertTrue(node.networkStatus(),node.networkAvailable());
                ((ScheduledExecutorService)field(node,"timer")).shutdownNow();
                try(Socket client=new Socket(loop,port)) {
                    client.setSoTimeout(2000);client.getOutputStream().write(new byte[]{'F','Q','D','\n'});
                    ByteArrayOutputStream wire=new ByteArrayOutputStream();
                    wire.write(Protocol.encode(1,"remote","host",Protocol.ENTRY|Protocol.UTF8,"远端",""));
                    wire.write(("FQPORT="+remote.getLocalPort()+"\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    SecureIdentity.writeFrame(client.getOutputStream(),wire.toByteArray());
                    assertEquals(Protocol.ANSWER,Protocol.parse(SecureIdentity.readFrame(client.getInputStream(),60000)).mode());
                    // 接收服务端先关闭的 FIN，Linux 上会留下占用监听地址的 TIME_WAIT。
                    assertEquals(-1,client.getInputStream().read());
                }
            }
        }
    }
    @Test public void routeReplacementNeverWaitsForOldReceiveMonitorAndRejectsOldOnlineEvidence()throws Exception {
        Events events=new Events();int port=port();ExecutorService worker=Executors.newSingleThreadExecutor();
        CountDownLatch locked=new CountDownLatch(1),release=new CountDownLatch(1);
        try(LanNode node=new LanNode(port,true,"local","host","local","组",events);DatagramSocket raw=new DatagramSocket(0,InetAddress.getLoopbackAddress())) {
            TlsFilePeer.enable(node);node.start();
            announce(raw,port);await(()->!node.peers().isEmpty());LanNode.Peer peer=node.peers().get(0);
            peer.deviceId="7".repeat(32);peer.fingerprint="c".repeat(64);
            node.sendMessage(peer,"尚未确认",Collections.emptyList());
            DatagramSocket old=(DatagramSocket)field(node,"udp");
            Future<?> holding=worker.submit(()->{synchronized(old){locked.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}}});
            assertTrue(locked.await(2,TimeUnit.SECONDS));
            long before=System.nanoTime();switchTo(node,new Object());
            assertTrue("重建被旧 socket 的接收锁阻塞",System.nanoTime()-before<TimeUnit.SECONDS.toNanos(1));
            assertTrue(old.isClosed());assertNotSame(old,field(node,"udp"));assertFalse(peer.online);
            assertEquals(Collections.singletonList("网络已切换，未确认送达"),events.updates);
            announce(raw,port);await(()->peer.online);assertSame(peer,node.peers().get(0));
            assertTrue(events.errors.toString(),events.errors.isEmpty());release.countDown();holding.get(2,TimeUnit.SECONDS);
        } finally {release.countDown();worker.shutdownNow();}
    }
    @Test public void networkEventsTriggerImmediateDiscoveryAndBoundedFastFollowups()throws Exception {
        Events events=new Events();int port=port();
        try(LanNode node=new LanNode(port,true,"local","host","local","组",events);DatagramSocket raw=new DatagramSocket(0,InetAddress.getLoopbackAddress())) {
            node.start();raw.setSoTimeout(2500);
            node.rememberEndpoints(Collections.singletonList(new InetSocketAddress(InetAddress.getLoopbackAddress(),raw.getLocalPort())));
            for(int i=0;i<100;i++)node.networkChanged();
            DatagramPacket packet=new DatagramPacket(new byte[2048],2048);raw.receive(packet);
            assertEquals(Protocol.ENTRY,Protocol.parse(Arrays.copyOf(packet.getData(),packet.getLength())).mode());
            // 模拟第一次发现丢包：不回应，仍应在下一秒补探测，不等待原来的 30 秒周期。
            raw.receive(packet);announce(raw,port);await(()->!node.peers().isEmpty());
            assertTrue(node.peers().get(0).online);assertTrue(events.errors.toString(),events.errors.isEmpty());
        }
    }
    @Test public void continuousRefreshCannotKeepSilentPeerOnline()throws Exception {
        Events events=new Events();int port=port();
        try(LanNode node=new LanNode(port,true,"local","host","local","组",events);DatagramSocket raw=new DatagramSocket(0,InetAddress.getLoopbackAddress())) {
            node.start();announce(raw,port);await(()->!node.peers().isEmpty());LanNode.Peer peer=node.peers().get(0);
            node.heartbeatRetry=TimeUnit.MILLISECONDS.toNanos(100);node.verifyMisses=2;
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while(peer.online && System.nanoTime()<until){node.refresh();Thread.sleep(20);}
            assertFalse("连续刷新一直重置心跳时钟",peer.online);
        }
    }
    @Test public void leavingNetworkCannotRevivePlaintextOffersAndKeepsSourceFile()throws Exception {
        Events events=new Events();int port=port();Path source=Files.createTempFile("network-offer-",".bin");Files.write(source,new byte[]{1,2,3});
        try(LanNode node=new LanNode(port,true,"local","host","local","组",events);DatagramSocket raw=new DatagramSocket(0,InetAddress.getLoopbackAddress());Socket fileClient=new Socket()) {
            node.start();((ScheduledExecutorService)field(node,"timer")).shutdownNow();announce(raw,port);await(()->!node.peers().isEmpty());
            LanNode.Peer peer=node.peers().get(0);assertThrows(IOException.class,()->node.sendMessage(peer,"附件",Collections.singletonList(source.toFile())));
            assertFalse(node.isOffered(source.toFile()));
            fileClient.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(),port));fileClient.setSoTimeout(3000);
            @SuppressWarnings("unchecked") Set<Socket> active=(Set<Socket>)field(node,"connections");Object gate=field(node,"gate");
            await(()->{synchronized(gate){return !active.isEmpty();}});
            switchTo(node,null);
            assertFalse(node.networkAvailable());assertFalse(peer.online);assertFalse(node.isOffered(source.toFile()));
            assertEquals("切网应终止旧文件连接",-1,fileClient.getInputStream().read());assertArrayEquals(new byte[]{1,2,3},Files.readAllBytes(source));
            node.refresh();assertTrue(node.networkAvailable());assertFalse("重连不能复活旧地址的文件授权",node.isOffered(source.toFile()));
        } finally {Files.deleteIfExists(source);}
    }
    @Test public void offlinePeerAutoRecoversWhenReachableWithoutManualRefresh()throws Exception {
        Events events=new Events();int port=port();
        try(LanNode node=new LanNode(port,true,"local","host","local","组",events);DatagramSocket raw=new DatagramSocket(0,InetAddress.getLoopbackAddress())) {
            node.start();await(node::networkAvailable);announce(raw,port);await(()->!node.peers().isEmpty());LanNode.Peer peer=node.peers().get(0);
            node.heartbeatIdle=TimeUnit.MILLISECONDS.toNanos(80);node.heartbeatRetry=TimeUnit.MILLISECONDS.toNanos(80);node.idleMisses=1;
            await(()->!peer.online);
            raw.setSoTimeout(40);byte[] buf=new byte[2048];
            while(true){try{raw.receive(new DatagramPacket(buf,buf.length));}catch(SocketTimeoutException ignored){break;}}
            raw.setSoTimeout(2500);boolean probed=false;long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while(System.nanoTime()<deadline){
                DatagramPacket pkt=new DatagramPacket(buf,buf.length);raw.receive(pkt);
                Protocol.Packet parsed=Protocol.parse(Arrays.copyOf(pkt.getData(),pkt.getLength()));
                if(parsed!=null&&parsed.mode()==Protocol.ENTRY){probed=true;break;}
            }
            assertTrue("离线联系人未在后台心跳周期内自动重探",probed);
            announce(raw,port);await(()->peer.online);
            assertTrue(events.errors.toString(),events.errors.isEmpty());
        }
    }
    @Test public void routePolicyGuardsRealUdpSendAndReceivesTcpDestination()throws Exception {
        Events events=new Events();Path directory=Files.createTempDirectory("route-policy-");
        java.util.concurrent.atomic.AtomicBoolean permitted=new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicReference<InetAddress> tcpTarget=new java.util.concurrent.atomic.AtomicReference<>();
        try(LanNode node=new LanNode(port(),false,"policy","host","路由检查","",events);
            DatagramSocket sender=new DatagramSocket(0,InetAddress.getLoopbackAddress());
            DatagramSocket remote=new DatagramSocket(0,InetAddress.getLoopbackAddress())) {
            node.setSocketBinding(new LanNode.SocketBinding() {
                public void bind(DatagramSocket socket){fail("测试不应扫描或绑定真实网卡");}
                public void bind(Socket socket){fail("TCP 绑定丢失目标地址");}
                public void bind(Socket socket,InetAddress destination)throws IOException {tcpTarget.set(destination);throw new IOException("策略拒绝连接");}
                public boolean allows(InetAddress address){return permitted.get();}
            });
            // 仅注入回环 socket，以执行正式发送路径，同时隔离宿主机网卡与局域网。
            Field udp=LanNode.class.getDeclaredField("udp");udp.setAccessible(true);udp.set(node,sender);
            InetSocketAddress endpoint=new InetSocketAddress(InetAddress.getLoopbackAddress(),remote.getLocalPort());
            node.probe(endpoint);remote.setSoTimeout(1000);
            DatagramPacket packet=new DatagramPacket(new byte[2048],2048);remote.receive(packet);
            assertEquals(Protocol.ENTRY,Protocol.parse(Arrays.copyOf(packet.getData(),packet.getLength())).mode());
            permitted.set(false);
            try {node.probe(endpoint);fail("策略拒绝后仍发送 UDP");}catch(IOException expected){assertTrue(expected.getMessage().contains("局域网"));}
            remote.setSoTimeout(120);
            try {remote.receive(packet);fail("被拒绝的发现包泄露到 socket");}catch(SocketTimeoutException expected){ }
            LanNode.Peer peer=new LanNode.Peer(endpoint,"remote","host","远端","");
            TlsFilePeer.enable(node);peer.deviceId="9".repeat(32);peer.fingerprint="c".repeat(64);
            Protocol.Attachment attachment=new Protocol.Attachment(0,"safe.bin",3,0);attachment.sha256=SecureIdentity.hash(new byte[3]);
            File destination=directory.resolve("received.bin").toFile();
            try(LanNode.Transfer transfer=new LanNode.Transfer()) {
                try {node.receiveFile(peer,1,attachment,destination,transfer,null);fail("拒绝的 TCP 请求仍连接");}
                catch(IOException expected){assertEquals("策略拒绝连接",expected.getMessage());}
            }
            assertEquals(endpoint.getAddress(),tcpTarget.get());
            assertFalse(destination.exists());assertFalse(LanNode.partialFile(peer,1,attachment,destination).exists());
        } finally {Files.deleteIfExists(directory);}
    }
    @Test public void tcpFallbackRecoversAndKeepsPeerOnlineWhenVpnDropsUdp()throws Exception {
        Events ea=new Events(), eb=new Events();
        int pa=port(), pb=port();
        try(LanNode a=new LanNode(pa,true,"alice","host-a","Alice","研发",ea);
            LanNode b=new LanNode(pb,true,"bob","host-b","Bob","测试",eb);
            DatagramSocket dropUdp=new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(),0)) {
                @Override public void send(DatagramPacket p) { /* 模拟 VPN 静默拦截或丢弃 UDP 报文 */ }
            }) {
            b.start();
            a.heartbeatIdle=TimeUnit.MILLISECONDS.toNanos(120);
            a.heartbeatRetry=TimeUnit.SECONDS.toNanos(1);
            a.idleMisses=1;
            a.verifyMisses=2;
            InetSocketAddress bEndpoint=new InetSocketAddress(InetAddress.getLoopbackAddress(),pb);
            LanNode.Peer saved=new LanNode.Peer(bEndpoint,"bob","host-b","历史Bob","测试");
            saved.online=false;
            a.rememberPeers(Collections.singletonList(saved));
            a.start();
            Field udpField=LanNode.class.getDeclaredField("udp");udpField.setAccessible(true);
            DatagramSocket realUdp=(DatagramSocket)udpField.get(a);
            udpField.set(a,dropUdp);
            if(realUdp!=null)realUdp.close();
            a.revalidate();
            await(()->saved.online);
            await(()->!b.peers().isEmpty()&&b.peers().get(0).online);
            Thread.sleep(1500);
            assertTrue("UDP 被拦截但 TCP 互通时不应被心跳误判离线",saved.online);
            assertEquals("Bob",saved.name);
            b.close();
            a.revalidate();
            await(()->!saved.online);
            assertTrue(ea.errors.toString(),ea.errors.isEmpty());
        }
    }

    @Test public void blockedBroadcastOnColdStartKeepsManualTcpDiscoveryUntilRouteLoss()throws Exception {
        InetAddress loop=InetAddress.getLoopbackAddress();
        java.util.concurrent.atomic.AtomicBoolean blockUdp=new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicBoolean hasLan=new java.util.concurrent.atomic.AtomicBoolean(true);
        LanNode.SocketBinding route=new LanNode.SocketBinding() {
            public Object networkKey(){return hasLan.get()?this:null;}
            public Collection<InetAddress> broadcasts(){return Collections.singletonList(loop);}
            public boolean allows(InetAddress destination){return hasLan.get()&&destination.equals(loop);}
            public void bind(DatagramSocket socket){fail("同一网段的广播失败不应重建监听");}
            public void bind(Socket socket)throws IOException{socket.bind(new InetSocketAddress(loop,0));}
            public void send(DatagramSocket socket,byte[] bytes,InetSocketAddress destination)throws IOException {
                assertEquals(loop,destination.getAddress());
                if(blockUdp.get())throw new SocketException("UDP unavailable");
            }
        };
        try(ServerSocket tcp=new ServerSocket(port(),4,loop);
            DatagramSocket udp=new DatagramSocket(tcp.getLocalPort(),loop);
            LanNode local=new LanNode(tcp.getLocalPort(),false,"local","phone","手机","",new Events());
            LanNode remote=new LanNode(port(),true,"remote","pc","电脑","",new Events())) {
            local.setSocketBinding(route);
            for(String name:Arrays.asList("tcp","udp","networkKey")) {
                Field slot=LanNode.class.getDeclaredField(name);slot.setAccessible(true);
                slot.set(local,name.equals("tcp")?tcp:name.equals("udp")?udp:route);
            }
            remote.start();local.start();
            assertTrue("没有历史联系人时，广播失败不应关闭可用的本机监听",local.networkAvailable());
            assertTrue(local.networkStatus().contains("广播"));assertTrue(local.peers().isEmpty());
            local.probe(new InetSocketAddress(loop,remote.port()));
            await(()->!local.peers().isEmpty()&&local.peers().get(0).online);
            assertEquals("电脑",local.peers().get(0).name);
            local.refresh();assertTrue(local.networkStatus().contains("广播"));assertFalse(udp.isClosed());
            blockUdp.set(false);local.refresh();assertEquals("",local.networkStatus());assertSame(udp,field(local,"udp"));
            hasLan.set(false);local.refresh();assertFalse(local.networkAvailable());assertTrue(udp.isClosed());
            assertFalse(local.peers().get(0).online);
        }
    }
}
