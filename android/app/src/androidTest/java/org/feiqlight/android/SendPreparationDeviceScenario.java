package org.feiqlight.android;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.DatabaseUtils;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import org.feiqlight.android.core.LanNode;

/** 分 prepare / restore 两次启动，宿主在两次之间真实结束隔离应用进程。 */
final class SendPreparationDeviceScenario {
    private final Instrumentation runner;
    private final Context context;
    private MainActivity activity;
    private ChatService service;
    private String draftPeer;

    private long draftCount() {
        return DatabaseUtils.queryNumEntries(service.store.getReadableDatabase(), "preparation_drafts",
                "peer=?", new String[]{draftPeer});
    }

    SendPreparationDeviceScenario(Instrumentation runner) {
        this.runner = runner;
        context = runner.getTargetContext();
    }

    private <T> T ui(Callable<T> action) throws Exception {
        FutureTask<T> value = new FutureTask<>(action);
        runner.runOnMainSync(value);
        return value.get();
    }

    private void await(String step, Callable<Boolean> done) throws Exception {
        long end = SystemClock.elapsedRealtime() + 20000;
        do {
            if (ui(done)) return;
            SystemClock.sleep(40);
        } while (SystemClock.elapsedRealtime() < end);
        throw new AssertionError(step + "：" + ui(() -> service == null ? "无服务" : service.transferStatus()));
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static int port() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private File source(int index) throws Exception {
        return new File(service.directory("received"), String.join("", Collections.nCopies(64, "abc".substring(index, index + 1))));
    }

    private Uri sourceUri(int index) throws Exception {
        return ReceivedFileProvider.uri(context, source(index), new String[]{"中文 English.txt", "图片.png", "失效来源.bin"}[index]);
    }

    private void screenshot(String name) throws Exception {
        screenshot(name, activity.getWindow().getDecorView());
    }

    private void screenshot(String name, View decor) throws Exception {
        ui(() -> {
            check(decor.getWidth() > 0 && decor.getHeight() > 0, "截图视图尚未布局");
            Bitmap bitmap = Bitmap.createBitmap(decor.getWidth(), decor.getHeight(), Bitmap.Config.ARGB_8888);
            decor.draw(new Canvas(bitmap));
            try (FileOutputStream out = context.openFileOutput(name, 0)) {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out), "截图失败");
            } finally {
                bitmap.recycle();
            }
            return null;
        });
    }

    private static List<TextView> labels(View view) {
        List<TextView> result = new ArrayList<>();
        if (view instanceof TextView) result.add((TextView) view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) result.addAll(labels(group.getChildAt(i)));
        }
        return result;
    }

    String run(String stage) throws Exception {
        check(context.getPackageName().equals("org.feiqlight.android.offlinecheck"), "必须使用隔离包");
        check(stage.equals("prepare") || stage.equals("restore") || stage.equals("settled"), "未知设备阶段");
        SharedPreferences prefs = context.getSharedPreferences("preparation_fixture", 0);
        context.getSharedPreferences("settings", 0).edit().putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false).putBoolean("follow_system_theme", false)
                .putBoolean(ReceivedStorage.AUTO, false).putBoolean(ReceivedStorage.AUTO_RETRY, true).commit();
        activity = (MainActivity) runner.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        await("等待服务", () -> activity.service != null);
        service = activity.service;
        service.io.submit(() -> {}).get();
        String id = prefs.getString("peer", null);
        if (stage.equals("prepare")) {
            id = UUID.randomUUID().toString().replace("-", "");
            check(prefs.edit().putString("peer", id).commit(), "设备夹具身份未保存");
        }
        check(id != null, "请先运行 prepare");
        draftPeer = "device:" + id;
        if (stage.equals("settled")) {
            await("等待冷读", () -> service.preparing(draftPeer).isEmpty());
            check(draftCount() == 0,
                    "完成或丢弃后仍有草稿");
            return "PASS 第三次进程启动：已提交和已丢弃草稿未复活";
        }
        int localPort = port();
        ui(() -> {
            service.connectionFactory = (settings, listener) ->
                    new LanNode(localPort, true, "sender", "test", "草稿发送端", "", listener);
            context.startForegroundService(new Intent(context, ChatService.class));
            return null;
        });
        await("回环节点启动", service::online);
        LanNode local = service.node;
        List<LanNode.Message> inbox = new CopyOnWriteArrayList<>();
        List<String> errors = new CopyOnWriteArrayList<>();
        ui(() -> {
            service.observers.add(new ChatService.Observer() {
                public void changed() { }
                public void error(String value) { errors.add(value); }
            });
            return null;
        });
        try (LanNode remote = new LanNode(port(), true, "receiver", "test", "准备草稿接收端", "", new LanNode.Listener() {
            public void peersChanged() { }
            public void error(String value) { }
            public void message(LanNode.Peer peer, LanNode.Message message, boolean update) {
                if (!update && !message.outgoing) inbox.add(message);
            }
        })) {
            remote.setDeviceId(id);
            remote.configureSecurity(new File(context.getFilesDir(), "draft-test-peer"), (name, code) -> true);
            String localId = context.getSharedPreferences("settings", 0).getString("device_id", "");
            check(remote.security().ensureTrusted(localId, local.security().fingerprint, "本机"), "远端配对失败");
            LanNode.Peer target = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + remote.port()),
                    "receiver", "test", "准备草稿接收端", "");
            target.deviceId = id;
            target.fingerprint = remote.security().fingerprint;
            service.securityConfirmation = (name, code) -> true;
            check(local.security().ensureTrusted(id, target.fingerprint, target.name), "本机配对失败");
            service.io.submit(() -> { service.store.peer(target); service.publish(); }).get();
            await("联系人冷读", () -> activity.conversation(target.id()) != null);
            ui(() -> { activity.open(target.id()); return null; });
            if (stage.equals("prepare")) {
                check(service.preparing(target.id()).isEmpty(), "prepare 不能覆盖已有夹具草稿");
                Files.write(source(0).toPath(), "重启后原件字节 English 😀".getBytes(StandardCharsets.UTF_8));
                Bitmap image = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
                image.eraseColor(0xff44aa66);
                try (FileOutputStream out = new FileOutputStream(source(1))) {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, out), "来源图片创建失败");
                } finally { image.recycle(); }
                Files.write(source(2).toPath(), new byte[]{7, 8, 9});
                List<Uri> mixed = Arrays.asList(sourceUri(0), sourceUri(1));
                Uri extra = sourceUri(0), expired = sourceUri(2);
                ui(() -> {
                    service.sendFiles(target, mixed);
                    service.sendFile(target, extra);
                    service.sendFile(target, expired);
                    activity.editor.setText("保留新的输入草稿 English");
                    return null;
                });
                await("三批进入离线队列", () -> service.preparing(target.id()).size() == 3 && !service.busy());
                check(draftCount() == 3,
                        "三批草稿没有全部落盘");
                check(service.store.history(target.id()).isEmpty(), "未提交文件进入正式聊天记录");
                check(errors.isEmpty(), "准备错误：" + errors);
                Files.delete(source(2).toPath());
                screenshot("draft-before-restart.png");
                return "PASS 混合 TXT/PNG 连续三批离线准备已落盘，正式历史为零；等待宿主结束进程";
            }
            await("冷启动草稿恢复", () -> service.preparing(target.id()).size() == 3);
            List<SendPreparationQueue.Preparation> drafts = new ArrayList<>(service.preparing(target.id()));
            check(drafts.stream().allMatch(item -> item.phase == SendPreparationQueue.Phase.DRAFT), "冷启动恢复成运行队列");
            remote.start();
            local.probe(LanNode.endpoint("127.0.0.1:" + remote.port()));
            await("原设备上线", () -> local.peers().stream().anyMatch(peer -> peer.online && target.deviceId.equals(peer.deviceId)));
            ui(() -> { service.receiveSettingsChanged(); return null; });
            check(inbox.isEmpty() && service.queuedTransfers() == 0, "上线或开关触发了静默发送");
            for (boolean dark : new boolean[]{false, true}) {
                ui(() -> {
                    context.getSharedPreferences("settings", 0).edit().putBoolean("dark_mode", dark).commit();
                    activity.rerenderPreservingState();
                    return null;
                });
                await("草稿操作卡片", () -> activity.messages.findViewWithTag("preparation-warning") != null);
                await("图片预览", () -> {
                    View row = activity.preparationRows.get(drafts.get(0).id);
                    android.widget.ImageView image = row.findViewWithTag("preparation-image");
                    return image != null && image.getDrawable() != null;
                });
                runner.waitForIdleSync();
                screenshot("draft-restarted-" + dark + ".png");
                SendPreparationCardsUi card = ui(() ->
                        (SendPreparationCardsUi) activity.preparationRows.get(drafts.get(0).id));
                ui(() -> { card.findViewWithTag("preparation-warning").performClick(); return null; });
                await("叹号菜单显示", () -> card.menu != null && card.menu.isShowing()
                        && card.menu.getWindow().getDecorView().getWidth() > 0);
                ui(() -> {
                    View menu = card.menu.getWindow().getDecorView();
                    Button retry = menu.findViewWithTag("preparation-resume");
                    Button delete = menu.findViewWithTag("preparation-delete");
                    check(retry != null && retry.getText().toString().equals("重新发送")
                            && delete != null && delete.getText().toString().equals("删除草稿"), "叹号菜单动作不正确");
                    check(labels(menu).stream().anyMatch(label -> label.getText().toString().contains(target.name)
                            && label.getText().toString().contains("2 个文件")), "菜单未明确联系人和整批数量");
                    check(inbox.isEmpty() && service.queuedTransfers() == 0 && draftCount() == 3,
                            "点击叹号时误发或删除草稿");
                    return null;
                });
                runner.waitForIdleSync();
                screenshot("draft-menu-" + dark + ".png", ui(() -> card.menu.getWindow().getDecorView()));
                ui(() -> {
                    card.menu.getWindow().getDecorView().findViewWithTag("preparation-delete").performClick();
                    return null;
                });
                await("删除确认显示", () -> card.menu.isShowing()
                        && card.menu.getWindow().getDecorView().findViewWithTag("sheet-primary") != null
                        && card.menu.getWindow().getDecorView().getWidth() > 0);
                ui(() -> {
                    View confirm = card.menu.getWindow().getDecorView();
                    Button delete = confirm.findViewWithTag("sheet-primary");
                    check(delete.getText().toString().equals("删除草稿"), "删除确认主动作不正确");
                    check(labels(confirm).stream().anyMatch(label -> label.getText().toString().equals("2 个文件")),
                            "删除确认没有保留数量");
                    check(labels(confirm).stream().noneMatch(label -> label.getText().toString().contains(target.name)
                            || label.getText().toString().contains("原文件保留")), "删除确认包含多余信息");
                    return null;
                });
                runner.waitForIdleSync();
                screenshot("draft-delete-confirm-" + dark + ".png", ui(() -> card.menu.getWindow().getDecorView()));
                ui(() -> {
                    labels(card.menu.getWindow().getDecorView()).stream()
                            .filter(label -> label instanceof Button && label.getText().toString().equals("取消"))
                            .findFirst().orElseThrow(AssertionError::new).performClick();
                    check(!card.menu.isShowing() && inbox.isEmpty() && service.queuedTransfers() == 0
                            && draftCount() == 3, "返回删除确认后误发或丢失草稿");
                    return null;
                });
            }
            ui(() -> {
                SendPreparationCardsUi card = (SendPreparationCardsUi) activity.preparationRows.get(drafts.get(0).id);
                card.findViewWithTag("preparation-warning").performClick();
                Button retry = card.menu.getWindow().getDecorView().findViewWithTag("preparation-resume");
                check(retry.getText().toString().equals("重新发送"), "草稿重发菜单不正确");
                retry.performClick();
                retry.performClick();
                return null;
            });
            await("手动重发混合文件", () -> inbox.size() == 1 && !service.busy());
            LanNode.Message sent = inbox.get(0);
            check(sent.files.size() == 2, "混合批次缺少文件");
            LanNode.Peer sender = remote.peers().stream().filter(peer -> localId.equals(peer.deviceId))
                    .findFirst().orElseThrow(AssertionError::new);
            for (int i = 0; i < 2; i++) {
                File received = new File(context.getFilesDir(), "draft-verified-" + id + "-" + i);
                remote.receiveFile(sender, sent.number, sent.files.get(i), received, new LanNode.Transfer(), null);
                check(Arrays.equals(Files.readAllBytes(source(i).toPath()), Files.readAllBytes(received.toPath())),
                        "重发后的原件字节不一致");
            }
            ui(() -> { service.preparations.retry(drafts.get(2)); return null; });
            await("来源失效保留草稿", () -> !errors.isEmpty() && service.preparing(target.id()).stream()
                    .filter(item -> item.id.equals(drafts.get(2).id))
                    .anyMatch(item -> item.phase == SendPreparationQueue.Phase.DRAFT));
            check(draftCount() == 2,
                    "失效来源草稿消失");
            await("失败原因保留在草稿", () -> {
                View card = activity.preparationRows.get(drafts.get(2).id);
                if (card == null || card.findViewWithTag("preparation-warning") == null) return false;
                android.widget.TextView state = card.findViewWithTag("preparation-status");
                return state.getText().toString().contains("未发送")
                        && state.getText().toString().contains("原文件不可用，请重新选择");
            });
            runner.waitForIdleSync();
            screenshot("draft-source-unavailable.png");
            ui(() -> {
                for (SendPreparationQueue.Preparation item : new ArrayList<>(service.preparing(target.id()))) {
                    SendPreparationCardsUi card = (SendPreparationCardsUi) activity.preparationRows.get(item.id);
                    card.findViewWithTag("preparation-warning").performClick();
                    card.menu.getWindow().getDecorView().findViewWithTag("preparation-delete").performClick();
                    card.menu.getWindow().getDecorView().findViewWithTag("sheet-primary").performClick();
                }
                return null;
            });
            check(draftCount() == 0, "丢弃未落盘");
            ui(() -> {
                activity.editor.setText("恢复后普通文字正常");
                activity.sendButton.performClick();
                return null;
            });
            await("恢复后发送普通文字", () -> inbox.size() == 2);
            check(inbox.stream().filter(message -> !message.files.isEmpty()).count() == 1, "双击重发出现重复附件");
            check(source(0).isFile() && source(1).isFile(), "原件被丢弃操作删除");
            return "PASS 真实进程重启、明暗草稿卡片、上线不偷发、双击仅一条邀请、TXT/PNG 原字节、失效来源保留、丢弃及普通文字";
        } finally {
            ui(() -> { service.disconnect(); activity.finish(); return null; });
        }
    }
}
