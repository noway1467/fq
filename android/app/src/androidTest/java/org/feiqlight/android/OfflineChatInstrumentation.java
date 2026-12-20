package org.feiqlight.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ClipDescription;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputContentInfo;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import org.feiqlight.android.core.LanNode;

/** 在隔离 APK 中走真实输入框、列表、聊天服务和 TLS 套接字。网络代次由夹具控制。 */
public final class OfflineChatInstrumentation extends Instrumentation {
    private MainActivity activity;
    private String draftStage;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        draftStage = arguments == null ? null : arguments.getString("draftStage");
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            if (draftStage != null) {
                result.putString("result", new SendPreparationDeviceScenario(this).run(draftStage));
                finish(Activity.RESULT_OK, result);
                return;
            }
            runScenario();
            result.putString("result", "PASS 离线图文、明暗重绘、切网恢复及 PNG 字节；单附件取消持久化，同批另一项可下载");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            result.putString("failure", android.util.Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private <T> T ui(Callable<T> action) throws Exception {
        FutureTask<T> result = new FutureTask<>(action);
        runOnMainSync(result);
        return result.get();
    }

    private void await(String step, Callable<Boolean> done) throws Exception {
        long end = SystemClock.elapsedRealtime() + 20000;
        do {
            if (ui(done)) return;
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < end);
        throw new AssertionError(step + ui(() -> "，页面=" + activity.selected + "，可见=" + activity.visible
                + "，准备批次=" + activity.service.preparing(activity.selected).size()
                + "，状态=" + activity.service.transferStatus()));
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private void runScenario() throws Exception {
        Context context = getTargetContext();
        if (!context.getPackageName().equals("org.feiqlight.android.offlinecheck")) {
            throw new IllegalStateException("设备回归需要 offlinecheck 隔离包");
        }
        context.getSharedPreferences("settings", 0).edit().putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false).putBoolean("follow_system_theme", false)
                .putBoolean("dark_mode", false).putBoolean(ReceivedStorage.AUTO, false)
                .putBoolean(ReceivedStorage.AUTO_RETRY, true).commit();
        activity = (MainActivity) startActivitySync(new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        await("等待聊天服务", () -> activity.service != null);
        ChatService service = activity.service;
        int port = freePort();
        ui(() -> {
            service.connectionFactory = (prefs, listener) -> new LanNode(port, true, "sender", "test", "本机", "", listener);
            context.startForegroundService(new Intent(context, ChatService.class));
            return null;
        });
        await("回环节点未启动", () -> service.online());
        LanNode local = service.node;
        List<LanNode.Message> inbox = new CopyOnWriteArrayList<>();
        try (LanNode other = new LanNode(freePort(), true, "receiver", "test", "离线联系人 X", "", new LanNode.Listener() {
            public void peersChanged() { }
            public void error(String value) { }
            public void message(LanNode.Peer peer, LanNode.Message message, boolean update) {
                if (!update && !message.outgoing) inbox.add(message);
            }
        })) {
            String id = UUID.randomUUID().toString().replace("-", "");
            other.setDeviceId(id);
            other.configureSecurity(new File(context.getFilesDir(), "test-peer"), (name, code) -> true);
            String localId = context.getSharedPreferences("settings", 0).getString("device_id", "");
            if (!other.security().ensureTrusted(localId, local.security().fingerprint, "发送方")) throw new AssertionError("接收端配对失败");
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + port), "receiver", "test", "离线联系人 X", "");
            peer.deviceId = id;
            peer.fingerprint = other.security().fingerprint;
            service.securityConfirmation = (name, code) -> true;
            if (!local.security().ensureTrusted(id, peer.fingerprint, peer.name)) throw new AssertionError("发送端配对失败");
            service.io.submit(() -> { service.store.peer(peer); service.publish(); }).get();
            await("联系人未显示", () -> activity.conversation(peer.id()) != null);
            File photo = new File(service.directory("received"), new String(new char[64]).replace('\0', 'a'));
            Bitmap sample = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            sample.eraseColor(0xff3366aa);
            try (FileOutputStream out = new FileOutputStream(photo)) { sample.compress(Bitmap.CompressFormat.PNG, 100, out); }
            sample.recycle();
            byte[] original = Files.readAllBytes(photo.toPath());
            Uri uri = ReceivedFileProvider.uri(context, photo, "截图.png");
            ui(() -> {
                activity.open(peer.id());
                activity.editor.setText("离线图文测试 English");
                activity.sendButton.performClick();
                InputContentInfo image = new InputContentInfo(uri, new ClipDescription("截图", new String[]{"image/png"}), null);
                return activity.editor.onCreateInputConnection(new EditorInfo()).commitContent(image, 0, null);
            });
            await("图片未进入离线等待", () -> activity.messages.findViewWithTag("preparation-cancel") != null
                    && !service.busy() && service.preparing(peer.id()).stream().anyMatch(item -> item.waiting));
            Files.delete(photo.toPath());
            for (int i = 0; i < 2; i++) {
                final boolean dark = i == 1;
                ui(() -> { activity.toolbar.getChildAt(0).performClick(); return null; });
                await("返回主界面失败", () -> activity.list != null && activity.list.getCount() > 0);
                ui(() -> {
                    for (int j = 0; j < activity.adapter.items.size(); j++) {
                        if (activity.adapter.items.get(j).peer.id().equals(peer.id())) {
                            return activity.list.performItemClick(null, j, activity.adapter.getItemId(j));
                        }
                    }
                    throw new AssertionError("列表中缺少已选联系人");
                });
                await("重入后缺少卡片", () -> activity.messages != null && activity.messages.findViewWithTag("preparation-cancel") != null);
                ui(() -> {
                    context.getSharedPreferences("settings", 0).edit().putBoolean("dark_mode", dark).commit();
                    activity.rerenderPreservingState();
                    return null;
                });
                await("主题重绘丢失卡片", () -> activity.messages.findViewWithTag("preparation-cancel") != null);
                ui(() -> {
                    View view = activity.getWindow().getDecorView();
                    Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
                    view.draw(new Canvas(bitmap));
                    try (FileOutputStream out = context.openFileOutput("offline-" + dark + ".png", 0)) {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
                    } finally { bitmap.recycle(); }
                    return null;
                });
            }
            Field field = LanNode.class.getDeclaredField("discovery");
            field.setAccessible(true);
            Object discovery = field.get(local);
            Method change = discovery.getClass().getDeclaredMethod("switchNetwork", Object.class);
            change.setAccessible(true);
            // 仅注入旧网断开，重新绑端口经过正式刷新入口，等待 Android 释放旧 UDP 描述符。
            change.invoke(discovery, new Object[]{null});
            local.networkChanged();
            await("网络重建后未恢复可用状态", local::networkAvailable);
            other.start();
            local.probe(LanNode.endpoint("127.0.0.1:" + other.port()));
            await("切网后未完成两条消息", () -> inbox.size() == 2 && service.preparing(peer.id()).isEmpty());
            LanNode.Message picture = inbox.stream().filter(m -> m.files.size() == 1).findFirst().orElseThrow(AssertionError::new);
            if (inbox.stream().noneMatch(m -> m.text.equals("离线图文测试 English"))) throw new AssertionError("缺少原文本");
            File saved = new File(context.getFilesDir(), "verified-" + id + ".png");
            LanNode.Peer recipient = other.peers().stream().filter(item -> localId.equals(item.deviceId))
                    .findFirst().orElseThrow(AssertionError::new);
            other.receiveFile(recipient, picture.number, picture.files.get(0), saved, new LanNode.Transfer(), null);
            if (!Arrays.equals(original, Files.readAllBytes(saved.toPath()))) throw new AssertionError("PNG 字节不一致");

            File sibling = new File(context.getFilesDir(), "source-" + id + ".txt");
            byte[] expected = "单项取消后保留的文件".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Files.write(sibling.toPath(), expected);
            LanNode.Message offer = other.sendMessage(recipient, "保留两件附件的配文", Arrays.asList(saved, sibling));
            await("接收邀请未确认", () -> other.pendingMessageCount() == 0);
            if (!other.cancelOutgoingFile(recipient.id(), offer.number, 0, null, true)) throw new AssertionError("无法取消第一项");
            await("单项取消未显示", () -> {
                ChatService.FileProgress progress = service.progress(peer.id(), offer.number, 0, false);
                return progress != null && "对方已取消发送".equals(progress.state);
            });
            try (ChatStore reader = new ChatStore(context)) {
                LanNode.Message received = reader.findMessage(peer.id(), offer.number, false);
                if (received == null || received.files.size() != 2 || !offer.text.equals(received.text)
                        || !reader.incomingCancellations().contains(peer.id() + ":" + offer.number + ":0")
                        || service.incomingOfferCanceled(peer.id(), offer.number, 1)) throw new AssertionError("取消影响配文或同批附件");
            }
            File copy = new File(context.getFilesDir(), "received-" + id + ".txt");
            LanNode.Peer currentSource = local.peers().stream().filter(item -> id.equals(item.deviceId))
                    .findFirst().orElseThrow(AssertionError::new);
            local.receiveFile(currentSource, offer.number, offer.files.get(1), copy, new LanNode.Transfer(), null);
            if (!Arrays.equals(expected, Files.readAllBytes(copy.toPath()))) throw new AssertionError("同批保留文件字节不一致");
        } finally {
            ui(() -> { service.disconnect(); activity.finish(); return null; });
        }
    }
}
