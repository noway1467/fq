package org.feiqlight.android.core;

import org.feiqlight.android.core.StoredOffers.StoredOfferState;
import java.io.*;
import java.net.*;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLSocket;
import org.feiqlight.android.core.LanNode.*;

/** 可靠文件控制通知的投递、退避与同步补发。 */
final class LanReleaseQueue {
    static final class PendingRelease {
        String key, deviceId, fingerprint, body;
        Peer peerHint;
        Runnable confirmed;
        long createdAt, lastAttempt;
        int attempts;
        boolean done;
        final AtomicBoolean sending = new AtomicBoolean();
        final AtomicBoolean transmitting = new AtomicBoolean();

        boolean pause() { return body != null && body.startsWith("pause:"); }

        boolean expired() {
            return key != null && System.nanoTime() - createdAt >= TimeUnit.SECONDS.toNanos(pause() ? 60 : 600);
        }
    }

    private final LanNode node;

    LanReleaseQueue(LanNode node) { this.node=node; }

    void sendReleaseFiles(Peer peer,String body) throws IOException {
        deliverRelease(peer,body,null);
    }

    void removeReleases(java.util.function.Predicate<PendingRelease> remove) {
        synchronized(node.gate) {
            Iterator<PendingRelease> values=node.pendingReleases.values().iterator();
            while(values.hasNext()) {PendingRelease item=values.next();if(remove.test(item)){item.done=true;values.remove();}}
        }
    }

    Peer releaseTarget(PendingRelease item,boolean allowHint) {
        Peer target=null;
        for(Peer peer:node.peers.values())if(peer.online&&item.deviceId.equals(peer.deviceId)&&item.fingerprint.equals(peer.fingerprint)){target=peer;break;}
        if(target==null&&allowHint)target=item.peerHint;
        if(target==null||!node.routeAllowed(target.endpoint.getAddress()))return null;
        Peer snapshot=new Peer(target.endpoint,target.login,target.host,target.name,target.group);
        snapshot.deviceId=item.deviceId;snapshot.fingerprint=item.fingerprint;return snapshot;
    }

    void queueRelease(Peer peer,String body) {
        queueRelease(peer, body, null);
    }

    void cancelPendingPause(String deviceId, String fingerprint, long packet, int fileId) {
        String key = deviceId + ":" + fingerprint + ":pause:" + packet + ":" + fileId;
        synchronized (node.gate) {
            PendingRelease removed = node.pendingReleases.remove(key);
            if (removed != null) removed.done = true;
        }
    }

    void cancelBatchPauses(String deviceId, String fingerprint, long packet) {
        String prefix = deviceId + ":" + fingerprint + ":pause:" + packet + ":";
        removeReleases(item -> item.key.startsWith(prefix));
    }

    private boolean makeRoom(String body) {
        boolean pause = body.startsWith("pause:");
        Collection<PendingRelease> queued = node.pendingReleases.values();
        if (queued.size() < 1024 && (!pause || queued.stream().filter(PendingRelease::pause).count() < 64)) {
            return true;
        }
        PendingRelease oldest = queued.stream().filter(PendingRelease::pause).findFirst().orElse(null);
        if (oldest == null) {
            if (pause) return false;
            oldest = queued.stream().filter(item -> item.body != null && item.body.startsWith("stored:"))
                    .findFirst().orElse(null);
            if (oldest == null && body.startsWith("stored:")) return false;
            if (oldest == null) oldest = queued.iterator().next();
        }
        node.pendingReleases.remove(oldest.key);
        oldest.done = true;
        return true;
    }

    void queueRelease(Peer peer, String body, Runnable confirmed) {
        PendingRelease item;
        Peer target;
        int epoch;
        synchronized(node.gate) {
            if(node.closed||node.security==null||!node.security.isTrusted(peer.deviceId,peer.fingerprint))return;
            removeReleases(PendingRelease::expired);
            String key=peer.deviceId+":"+peer.fingerprint+":"+body;
            PendingRelease pending = node.pendingReleases.get(key);
            if (pending != null) {
                if (confirmed != null) pending.confirmed = confirmed;
                return;
            }
            if (!makeRoom(body)) return;
            item=new PendingRelease();item.key=key;item.deviceId=peer.deviceId;item.fingerprint=peer.fingerprint;item.body=body;item.createdAt=System.nanoTime();
            if(peer.endpoint!=null)item.peerHint=new Peer(peer.endpoint,peer.login,peer.host,peer.name,peer.group);
            item.confirmed = confirmed;
            node.pendingReleases.put(key, item);
            target = releaseTarget(item, true);
            epoch = node.transportEpoch;
        }
        if (target != null) attemptRelease(item, target, epoch);
        else if(Character.isDigit(body.charAt(0))||body.startsWith("reject:"))node.listener.error("已本地拒收，待网络恢复后自动同步给对方");
        try {
            node.timer.schedule(() -> {
                synchronized (node.gate) {
                    if (!item.done) node.sessions.scheduleSync(releaseTarget(item, false));
                }
            }, 300, TimeUnit.MILLISECONDS);
        }
        catch(RejectedExecutionException ignored){ }
    }

    void retryReleases() {
        synchronized(node.gate) {
            removeReleases(item -> item.expired() || !node.security.isTrusted(item.deviceId, item.fingerprint));
            for(PendingRelease item:new ArrayList<>(node.pendingReleases.values())) {
                if (item.done || item.sending.get() || item.attempts >= (item.pause() ? 2 : 5)
                        || item.attempts > 0 && System.nanoTime() - item.lastAttempt <
                    TimeUnit.SECONDS.toNanos(LanNode.RELEASE_RETRY_SECONDS[item.attempts-1]))continue;
                Peer target = releaseTarget(item, false);
                if (target != null) attemptRelease(item, target, node.transportEpoch);
            }
        }
    }

    void attemptRelease(PendingRelease item, Peer peer, int epoch) {
        synchronized (node.gate) {
            if (node.closed || epoch != node.transportEpoch || item.done || !item.sending.compareAndSet(false, true)) return;
            item.attempts++;
            item.lastAttempt = System.nanoTime();
        }
        try {node.controlWorkers.execute(()->{
            try { deliverRelease(peer, item.body, item, epoch); }
            catch(IOException|RuntimeException failure){if(item.attempts==1&&(Character.isDigit(item.body.charAt(0))||item.body.startsWith("reject:")))node.listener.error("已本地拒收，待网络恢复后自动同步给对方");}
            finally {item.sending.set(false);}
        });}catch(RejectedExecutionException ignored){item.sending.set(false);}
    }

    void deliverRelease(Peer peer,String body,PendingRelease item)throws IOException {
        deliverRelease(peer, body, item, node.transportEpoch());
    }

    private void deliverRelease(Peer peer, String body, PendingRelease item, int epoch) throws IOException {
        node.sessions.requireSecurePeer(peer);
        synchronized (node.gate) {
            if (node.closed || epoch != node.transportEpoch || !node.security.isTrusted(peer.deviceId, peer.fingerprint)
                    || item != null && (item.done || item.expired())) return;
        }
        Socket raw=null;boolean claimed=false;
        java.util.concurrent.atomic.AtomicReference<ScheduledFuture<?>> deadline=new java.util.concurrent.atomic.AtomicReference<>();
        try {
            // 拨号与握手不占投递权；S 通道无需等直连失败，整个直连尝试限 3 秒。
            raw=node.secureConnect(peer.endpoint,s->{
                node.connectionFingerprints.put(s,peer.fingerprint);
                ScheduledFuture<?> previous=deadline.getAndSet(node.timer.schedule(()->LanNode.closeSocket(s),3,TimeUnit.SECONDS));
                if(previous!=null)previous.cancel(false);
            });
            try(SSLSocket tls=node.sessions.authenticatedClient(raw,peer.fingerprint)) {
                Protocol.Packet remote=node.sessions.authenticateSecureClient(tls,peer.deviceId,peer.fingerprint,peer.name);
                synchronized(node.gate) {
                    if (node.closed || epoch != node.transportEpoch
                            || !node.security.isTrusted(peer.deviceId, peer.fingerprint)
                            || item != null && (item.done || item.expired()
                                    || !item.transmitting.compareAndSet(false, true))) return;
                    claimed=item!=null;
                }
                SecureIdentity.writeText(tls.getOutputStream(),"M\n"+node.port);SecureIdentity.writeFrame(tls.getOutputStream(),node.encode(Protocol.RELEASE,body,null));
                if(!"OK".equals(SecureIdentity.readText(tls.getInputStream(),16)))throw new IOException("文件通知未送达");
                if (item != null) confirm(item);
                node.discovery.upsertPeer(remote, peer.endpoint, true, epoch);
            }
        } finally {
            ScheduledFuture<?> scheduled=deadline.get();if(scheduled!=null)scheduled.cancel(false);
            if(claimed)item.transmitting.set(false);
            if(raw!=null){LanNode.closeSocket(raw);node.releaseConnection(raw);}
        }
    }

    private void confirm(PendingRelease item) {
        Runnable confirmed;
        synchronized (node.gate) {
            if (item.done) return;
            confirmed = item.confirmed;
        }
        // 回调可能写盘或重新入队，失败或被替换时保留下一次确认机会。
        if (confirmed != null) confirmed.run();
        removeReleases(value -> value == item && value.confirmed == confirmed);
    }

    void syncReleases(SSLSocket socket,String deviceId,String fingerprint)throws IOException {
        List<PendingRelease> due=new ArrayList<>();
        synchronized(node.gate) {
            removeReleases(PendingRelease::expired);
            for(PendingRelease item:node.pendingReleases.values())if(deviceId.equals(item.deviceId)&&fingerprint.equals(item.fingerprint))due.add(item);
        }
        for(PendingRelease item:due) {
            synchronized (node.gate) {
                if (item.done || item.expired() || !node.security.isTrusted(deviceId, fingerprint)
                        || !item.transmitting.compareAndSet(false, true)) continue;
            }
            try {
                SecureIdentity.writeText(socket.getOutputStream(),"M");SecureIdentity.writeFrame(socket.getOutputStream(),node.encode(Protocol.RELEASE,item.body,null));
                if(!"OK".equals(SecureIdentity.readText(socket.getInputStream(),16)))throw new IOException("文件通知同步未确认");
                confirm(item);
            } finally {item.transmitting.set(false);}
        }
    }
}
