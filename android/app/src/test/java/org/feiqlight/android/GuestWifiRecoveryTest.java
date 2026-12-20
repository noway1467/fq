package org.feiqlight.android;

import android.app.Dialog;
import android.content.*;
import android.net.*;
import java.io.File;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.feiqlight.android.core.LanNode;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;
import static org.feiqlight.android.GuestRecoveryTest.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w360dp-h750dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class GuestWifiRecoveryTest {
    @Test public void confirmationOnlyCoversAnUnknownWifiIdentityOnTheOriginalRoute() {
        String route = "/wlan0/[192.168.1.1]/192.168.1.9/24";
        LanNetwork.GuestNetwork known = new LanNetwork.GuestNetwork("wifi:3" + route, true, 101);
        assertFalse(known.canConfirm("wifi:4" + route));
        assertTrue(known.canConfirm("network:22" + route));
        assertFalse(known.canConfirm("network:22" + route.replace("[192.168.1.1]", "[192.168.1.2]")));
        assertFalse(known.canConfirm("network:22" + route.replace("/24", "/25")));
        assertFalse(known.canConfirm("network:22" + route.replace("wlan0", "eth0")));
        assertFalse(new LanNetwork.GuestNetwork("network:1" + route, false, 101).canConfirm("network:22" + route));
    }

    private static void setWifiSnapshot(ChatService service, int handle, String ip) throws Exception {
        ConnectivityManager manager = service.getSystemService(ConnectivityManager.class);
        Shadows.shadowOf(manager).clearAllNetworks();
        Network wifi = ShadowNetwork.newInstance(handle);
        NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
        Shadows.shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
        Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
        Shadows.shadowOf(manager).addNetwork(wifi, null);
        Shadows.shadowOf(manager).setNetworkCapabilities(wifi, caps);
        LinkProperties links = new LinkProperties();
        LinkProperties.class.getDeclaredMethod("setInterfaceName", String.class).invoke(links, "wlan0");
        var constructor = LinkAddress.class.getDeclaredConstructor(InetAddress.class, int.class);
        constructor.setAccessible(true);
        LinkProperties.class.getDeclaredMethod("addLinkAddress", LinkAddress.class)
                .invoke(links, constructor.newInstance(InetAddress.getByName(ip), 32));
        Shadows.shadowOf(manager).setLinkProperties(wifi, links);
        service.lanNetwork.changed();
    }

    private static void switchWifi(ChatService service, int handle, String ip) throws Exception {
        setWifiSnapshot(service, handle, ip);
        service.guestHost.suspendGuests();
        service.guestHost.sessions.restore();
        settleShares(service);
    }

    @Test public void retryAfterWifiHandleChangeRequiresCurrentNetworkConfirmation() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        app.getSharedPreferences("settings", 0).edit().clear().putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        service.lanNetwork = new LanNetwork(service.getSystemService(ConnectivityManager.class), Collections::emptyList);
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(app, ChatService.class), service.onBind(new Intent()));
        try (LanNode node = new LanNode(TestPorts.chat(), true, "guest-wifi", "host", "测试", "", quietListener());
             ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
            node.start();
            service.node = node;
            GuestSessions sessions = service.guestHost.sessions;
            switchWifi(service, 301, "127.0.0.1");
            service.startGuest(Collections.emptyList(), true, true, ok -> assertTrue(ok));
            settleShares(service);
            GuestTransfer first = sessions.active().get(0);
            String original = first.url("127.0.0.1");
            assertTrue(new JSONObject(httpGetGuest(first)).getBoolean("upload"));
            switchWifi(service, 302, "127.0.0.2");
            assertFalse(first.active());
            new GuestListUi(ac.get(), service).showSuspended();
            Dialog list = ShadowDialog.getLatestDialog();
            findButton(list, "重试恢复").performClick();
            settleShares(service);
            assertTrue(sessions.active().isEmpty());
            assertSame(list, ShadowDialog.getLatestDialog());
            assertTrue(hasText(list, "127.0.0.1"));

            switchWifi(service, 303, "127.0.0.1");
            assertTrue("相同地址无法证明是原 Wi-Fi", sessions.active().isEmpty());
            findButton(list, "重试恢复").performClick();
            settleShares(service);
            Dialog confirm = ShadowDialog.getLatestDialog();
            assertNotSame("切回原 Wi-Fi 后重试仍停在待恢复列表", list, confirm);
            screenshot(confirm, "wifi-confirm-light");
            findButton(confirm, "取消").performClick();
            assertTrue(sessions.active().isEmpty());
            findButton(list, "全部重试").performClick();
            settleShares(service);
            Dialog stale = ShadowDialog.getLatestDialog();
            switchWifi(service, 304, "127.0.0.1");
            findButton(stale, "恢复分享").performClick();
            settleShares(service);
            assertTrue("旧确认不能跨连接开放", sessions.active().isEmpty());
            findButton(list, "全部重试").performClick();
            settleShares(service);
            findButton(ShadowDialog.getLatestDialog(), "恢复分享").performClick();
            service.guestCleanup.submit(() -> { }).get(5, TimeUnit.SECONDS);
            service.guestTasks.submit(() -> { }).get(5, TimeUnit.SECONDS);
            setWifiSnapshot(service, 305, "127.0.0.1");
            settleShares(service);
            assertTrue("节点切网回调晚到时，已确认的旧连接也不能重新开放", sessions.active().isEmpty());
            assertTrue(hasText(list, "网络已变化"));
            findButton(list, "全部重试").performClick();
            settleShares(service);
            findButton(ShadowDialog.getLatestDialog(), "恢复分享").performClick();
            settleShares(service);
            assertTrue(sessions.suspended().isEmpty());
            assertEquals(1, sessions.active().size());
            GuestTransfer restored = sessions.active().get(0);
            assertTrue(original.equals(restored.url("127.0.0.1")));
            assertEquals(first.until, restored.until);
            assertTrue(new JSONObject(httpGetGuest(restored)).getBoolean("upload"));

            checkBatchOrigins(service, list);
            list.dismiss();
            service.node = null;
        } finally {
            sc.destroy();
            assertTrue(service.guestCleanup.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static void checkBatchOrigins(ChatService service, Dialog list) throws Exception {
        GuestSessions sessions = service.guestHost.sessions;
        sessions.suspend();
        settleShares(service);
        String firstId = GuestLink.index(service).getAll().keySet().iterator().next();
        File firstRecord = new File(service.getNoBackupFilesDir(), "guest-" + firstId + ".json");
        JSONObject saved = new JSONObject(new String(Files.readAllBytes(firstRecord.toPath()), StandardCharsets.UTF_8));
        String savedNetwork = saved.getString("network");
        String addressKey = savedNetwork.substring(savedNetwork.indexOf('/'));
        saved.put("network", "wifi:7" + addressKey);
        Files.write(firstRecord.toPath(), saved.toString().getBytes(StandardCharsets.UTF_8));
        String otherId = UUID.randomUUID().toString();
        File otherRecord = new File(service.getNoBackupFilesDir(), "guest-" + otherId + ".json");
        saved.put("network", "wifi:8" + addressKey).put("port", TestPorts.chat()).put("token", "e".repeat(64));
        Files.write(otherRecord.toPath(), saved.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(GuestLink.index(service).edit().putStringSet(otherId, Collections.emptySet()).commit());
        sessions.restore();
        settleShares(service);
        findButton(list, "全部重试").performClick();
        settleShares(service);
        assertTrue("混合已知 Wi-Fi 应提示逐条确认", hasText(list, "请逐条重试"));
        screenshot(list, "wifi-mixed-light");
        assertTrue(sessions.active().isEmpty());
        sessions.retry(null, approval ->
                assertFalse("恢复入口也必须拒绝混合配置确认", sessions.confirmWifi(approval)));
        settleShares(service);

        saved.put("network", "wifi:7" + addressKey);
        Files.write(otherRecord.toPath(), saved.toString().getBytes(StandardCharsets.UTF_8));
        findButton(list, "全部重试").performClick();
        settleShares(service);
        Dialog sameWifi = ShadowDialog.getLatestDialog();
        assertTrue(hasText(sameWifi, "2 条分享"));
        findButton(sameWifi, "恢复分享").performClick();
        settleShares(service);
        assertEquals("同一已知 Wi-Fi 的批量确认仍可恢复", 2, sessions.active().size());
        sessions.suspend();
        sessions.restore();
        settleShares(service);
        assertTrue("人工确认不能变成后续自动恢复授权", sessions.active().isEmpty());
        sessions.endSuspended(firstId);
        sessions.endSuspended(otherId);
    }
}
