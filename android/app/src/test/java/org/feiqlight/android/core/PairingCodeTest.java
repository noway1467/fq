package org.feiqlight.android.core;

import org.junit.Test;
import org.feiqlight.android.TestPorts;
import java.io.*;
import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class PairingCodeTest {
    private static final LanNode.Listener QUIET=new LanNode.Listener(){public void peersChanged(){}public void error(String text){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){}};
    @Test public void strictPrivateUriAndFingerprintConflict()throws Exception {
        String valid="feiq://pair/v1?id="+"a".repeat(32)+"&fp="+"b".repeat(64)+"&ep=192.168.1.8:2425,10.0.0.2:3000";
        assertEquals(valid,PairingCode.parse(valid).toString());
        for(String invalid:new String[]{valid.replace("192.168.1.8","8.8.8.8"),valid.replace(":2425",":0"),valid+"&other=1",valid.replace("b".repeat(64),"bad"),valid.replace("192.168.1.8","127.0.0.1")}){
            try{PairingCode.parse(invalid);fail("非法连接串未拒绝");}catch(IOException expected){}
        }
    }
    @Test public void clipboardReceiverValidatesRawFramesAfterTrustedTls()throws Exception {
        try(LanNode a=new LanNode(TestPorts.chat(),true,"clip-a","test","甲","",QUIET);LanNode b=new LanNode(TestPorts.chat(),true,"clip-b","test","乙","",QUIET)){
            TlsFilePeer.enable(a);TlsFilePeer.enable(b);a.start();b.start();
            new PairingCode(b.deviceId,b.security().fingerprint,List.of(LanNode.endpoint("127.0.0.1:"+b.port()))).connect(a);
            b.allowClipboardPush=true;AtomicInteger writes=new AtomicInteger();b.clipboardReceiver=(peer,text,authorized)->{writes.incrementAndGet();return "OK";};
            for(byte[] invalid:new byte[][]{new byte[0],new byte[]{0},new byte[]{(byte)0xc0,(byte)0xaf},"a".repeat(4001).getBytes(java.nio.charset.StandardCharsets.UTF_8)}){
                java.net.Socket raw=a.secureConnect(LanNode.endpoint("127.0.0.1:"+b.port()));
                try(javax.net.ssl.SSLSocket tls=a.sessions.authenticatedClient(raw,b.security().fingerprint)){
                    a.sessions.authenticateSecureClient(tls,b.deviceId,b.security().fingerprint,"乙",false,true);
                    SecureIdentity.writeText(tls.getOutputStream(),"C\n"+a.port());SecureIdentity.writeFrame(tls.getOutputStream(),invalid);
                    // 这两个测试节点的 TLS Hello 都声明了 FQCLIPREASON，接收方返回协商后的具体原因。
                    assertEquals("INVALID", SecureIdentity.readText(tls.getInputStream(), 32));
                    assertEquals(0, writes.get());
                }finally{raw.close();a.releaseConnection(raw);}
            }
        }
    }
    @Test public void scannedTlsRequiresReceiverConsentAndPinnedCertificate()throws Exception {
        try(LanNode a=new LanNode(TestPorts.chat(),true,"scan-a","test","甲","",QUIET);
            LanNode b=new LanNode(TestPorts.chat(),true,"scan-b","test","乙","",QUIET)){
            TlsFilePeer.enable(a);TlsFilePeer.enable(b);AtomicInteger asked=new AtomicInteger();
            a.security().confirmation=(name,code)->{throw new AssertionError("扫码方弹出核对");};
            BlockingQueue<String> completed = new LinkedBlockingQueue<>();
            PairingCode.watchScannedPairing(a, () -> completed.add("扫码方"));
            Runnable stopFirst = PairingCode.watchScannedPairing(b, () -> completed.add("原窗口"));
            b.security().confirmation = (name, digits) -> {
                assertTrue(digits.startsWith("QR\n"));
                if (asked.incrementAndGet() == 1) return false;
                // 模拟核对期间重开二维码，旧窗口的异步清理也不能取消新窗口的通知。
                PairingCode.watchScannedPairing(b, () -> completed.add("新窗口"));
                stopFirst.run();
                return true;
            };
            a.start();b.start();
            PairingCode code=new PairingCode(b.deviceId,b.security().fingerprint,List.of(LanNode.endpoint("127.0.0.1:"+b.port())));
            assertThrows(SecureIdentity.TrustException.class, () -> code.connect(a));
            assertTrue(completed.isEmpty());
            assertFalse(b.security().isTrusted(a.deviceId, a.security().fingerprint));
            LanNode.Peer peer = code.connect(a);
            assertNotNull(peer);
            assertEquals(2, asked.get());
            assertEquals("原窗口", completed.poll(5, TimeUnit.SECONDS));
            assertTrue(a.security().isTrusted(b.deviceId, b.security().fingerprint));
            assertTrue(b.security().isTrusted(a.deviceId, a.security().fingerprint));
            a.verifyPeer(peer);
            assertTrue("普通身份核验触发了扫码通知", completed.isEmpty());
            assertNotNull(code.connect(a));
            assertEquals("新窗口", completed.poll(5, TimeUnit.SECONDS));
            assertEquals(2, asked.get());
            assertTrue(completed.isEmpty());
            String pin=b.security().fingerprint,changed=(pin.charAt(0)=='a'?"b":"a")+pin.substring(1);
            PairingCode forged=new PairingCode(b.deviceId,changed,code.endpoints);
            try{forged.connect(a);fail("扫码覆盖旧指纹");}catch(SecureIdentity.TrustException expected){}
            assertEquals(pin,a.security().trustedFingerprint(b.deviceId));a.security().forget(b.deviceId);
            try{forged.connect(a);fail("篡改指纹仍连接");}catch(IOException expected){}
            assertNull(a.security().trustedFingerprint(b.deviceId));
        }
    }
}
