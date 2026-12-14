package org.feiqlight.android;

import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAccessibilityNodeInfo;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public final class Recheck128Test extends UiTestSupport {
    @org.junit.Test public void remoteTextRejectsInvalidTypesAndNormalizesOnlyCarriageReturns() throws Exception {
        org.json.JSONObject data = new org.json.JSONObject();
        for (Object value : new Object[]{org.json.JSONObject.NULL, 42, false, "x\0", "\u000b", "\ud800"}) {
            data.put("text", value);
            try {
                RemoteInputService.validatedText(data);
                org.junit.Assert.fail("非法输入被接受");
            } catch (org.feiqlight.android.core.ToolsHttp.Failure expected) { org.junit.Assert.assertEquals(400, expected.code); }
        }
        org.junit.Assert.assertEquals("a\nb\n\t😀", RemoteInputService.validatedText(data.put("text", "a\r\nb\r\t😀")));
    }
    @Implements(android.content.ContentResolver.class)
    public static class CountingResolver extends org.robolectric.shadows.ShadowContentResolver {
        static int queries, requests;
        static android.net.Uri denied;
        @Implementation protected java.util.List<android.content.UriPermission> getPersistedUriPermissions() {
            queries++;
            return super.getPersistedUriPermissions();
        }
        @Implementation protected void takePersistableUriPermission(android.net.Uri uri, int flags) {
            requests++;
            if (uri.equals(denied)) throw new SecurityException("来源仅提供临时授权");
            super.takePersistableUriPermission(uri, flags);
        }
    }

    private android.net.Uri document(int index) {
        return android.net.Uri.parse("content://recheck128/document/" + index);
    }

    private void batchGrants(int count) throws Exception {
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        DocumentGrants grants = DocumentGrants.get(context);
        android.content.SharedPreferences journal = context.getSharedPreferences("guest_uri_grants", 0);
        try (DocumentGrants.Lease lease = grants.borrow(java.util.Arrays.asList(document(0), document(1), document(2)))) {
            java.util.List<android.net.Uri> files = new java.util.ArrayList<>();
            for (int index = 0; index < count; index++) files.add(document(index));
            java.util.concurrent.atomic.AtomicInteger commits = new java.util.concurrent.atomic.AtomicInteger();
            android.content.SharedPreferences.OnSharedPreferenceChangeListener changed = (prefs, key) -> {
                if ("owned".equals(key)) commits.incrementAndGet();
            };
            journal.registerOnSharedPreferenceChangeListener(changed);
            CountingResolver.queries = CountingResolver.requests = 0;
            long started = System.nanoTime();
            grants.tryTakeForSend(files);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertEquals(1, CountingResolver.queries);
            assertEquals(93, CountingResolver.requests);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(1, commits.get());
            journal.unregisterOnSharedPreferenceChangeListener(changed);
            assertEquals(96, context.getContentResolver().getPersistedUriPermissions().size());
            assertTrue(journal.getStringSet("owned", java.util.Collections.emptySet()).isEmpty());
            System.out.println("METRIC batch_uris=" + count + " elapsed_ms=" + elapsed + " permission_queries=1 commits=1");
        }
        assertEquals("访客关闭不能释放已转交聊天的授权", 96,
                context.getContentResolver().getPersistedUriPermissions().size());
    }

    @Test @Config(shadows = CountingResolver.class)
    public void batch150QueriesPermissionsAndCommitsOnlyOnce() throws Exception { batchGrants(150); }

    @Test @Config(shadows = CountingResolver.class)
    public void batch1000QueriesPermissionsAndCommitsOnlyOnce() throws Exception { batchGrants(1000); }

    @Test @Config(shadows = CountingResolver.class)
    public void batchPermissionDenialDuplicatesAndTreeCoverageKeepQuota() throws Exception {
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        android.net.Uri tree = android.provider.DocumentsContract.buildTreeDocumentUri("recheck128", "folder");
        context.getContentResolver().takePersistableUriPermission(tree,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        DocumentGrants grants = DocumentGrants.get(context);
        java.util.List<android.net.Uri> files = new java.util.ArrayList<>();
        for (int index = 0; index < 200; index++)
            files.add(android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, "child" + index));
        CountingResolver.denied = document(-1);
        files.add(CountingResolver.denied);
        for (int index = 0; index < 150; index++) {
            files.add(document(index));
            files.add(document(index));
        }
        CountingResolver.queries = CountingResolver.requests = 0;
        try {
            grants.tryTakeForSend(files);
            assertEquals(1, CountingResolver.queries);
            assertEquals(96, CountingResolver.requests);
            var permissions = context.getContentResolver().getPersistedUriPermissions();
            assertEquals(96, permissions.size());
            assertTrue(permissions.stream().anyMatch(item -> item.getUri().equals(tree)));
            assertTrue(permissions.stream().anyMatch(item -> item.getUri().equals(document(94))));
            assertFalse(permissions.stream().anyMatch(item -> item.getUri().equals(document(95))));
            assertFalse(permissions.stream().anyMatch(item -> item.getUri().equals(CountingResolver.denied)));
            CountingResolver.queries = 0;
            grants.tryTakeForSend(java.util.Collections.emptyList());
            assertEquals(0, CountingResolver.queries);
        } finally {
            CountingResolver.denied = null;
        }
    }

    @Implements(android.app.Activity.class)
    public static class SettingsActivityShadow extends org.robolectric.shadows.ShadowActivity {
        static String allowedAction;
        static boolean securityFailure;
        static final java.util.List<String> attempted = new java.util.ArrayList<>();
        @Implementation protected void startActivity(android.content.Intent intent) {
            attempted.add(intent.getAction());
            if (intent.getAction().equals(allowedAction)) return;
            if (securityFailure) throw new SecurityException("测试设备拒绝设置入口");
            throw new android.content.ActivityNotFoundException("测试设备缺少设置入口");
        }
        @Implementation protected void startActivityForResult(android.content.Intent intent, int request) {
            throw new SecurityException("系统拒绝打开文档选择器");
        }
    }

    @Test @Config(shadows = SettingsActivityShadow.class)
    public void deniedFilePickerAndInstallSettingsKeepActivityUsable() throws Exception {
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings", 0).edit().putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> service = Robolectric.buildService(ChatService.class).create();
        Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new android.content.ComponentName(service.get(), ChatService.class), service.get().onBind(new android.content.Intent()));
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            SettingsActivityShadow.securityFailure = true;
            activity.fileActionsUi.chooseFolder();
            assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("选择器"));
            activity.fileActionsUi.openFile(android.net.Uri.parse("content://test/item"), "样例.apk", false);
            clickDialogButton("前往系统设置");
            assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("安装授权"));
            assertFalse(activity.isFinishing());
        } finally {
            SettingsActivityShadow.securityFailure = false;
            service.destroy();
        }
    }

    @Test @Config(shadows = SettingsActivityShadow.class)
    public void systemSettingsFallbacksKeepBothEntryPointsSafe() throws Exception {
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings", 0).edit().putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new android.content.ComponentName(sc.get(), ChatService.class), sc.get().onBind(new android.content.Intent()));
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            for (boolean security : new boolean[]{false, true}) {
                SettingsActivityShadow.securityFailure = security;
                SettingsActivityShadow.allowedAction = android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS;
                SettingsActivityShadow.attempted.clear();
                activity.settingsUi.openBatterySettings();
                assertEquals(java.util.Arrays.asList(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS), SettingsActivityShadow.attempted);
                SettingsActivityShadow.allowedAction = null;
                activity.backgroundSettingsUi.show();
                clickDialogButton("电池与后台权限");
                assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("无法打开电池设置"));
                clickDialogButton("开启后台辅助");
                assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("无法打开无障碍设置"));
                assertEquals(Boolean.FALSE, field(activity.backgroundSettingsUi, "awaitingAssist"));
                org.robolectric.shadows.ShadowDialog.getLatestDialog().dismiss();
            }
            SettingsActivityShadow.allowedAction = android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS;
            SettingsActivityShadow.attempted.clear();
            activity.backgroundSettingsUi.show();
            clickDialogButton("开启后台辅助");
            assertEquals(java.util.Arrays.asList("android.settings.ACCESSIBILITY_DETAILS_SETTINGS",
                    android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS), SettingsActivityShadow.attempted);
            assertEquals(Boolean.TRUE, field(activity.backgroundSettingsUi, "awaitingAssist"));
            org.robolectric.shadows.ShadowDialog.getLatestDialog().dismiss();
        } finally {
            SettingsActivityShadow.allowedAction = null;
            SettingsActivityShadow.attempted.clear();
            sc.destroy();
        }
    }

    @Test public void hiddenOnlineContactsStayOutOfForwardAndSystemShare() throws Exception {
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings", 0).edit().putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new android.content.ComponentName(service, ChatService.class), service.onBind(new android.content.Intent()));
        org.feiqlight.android.core.LanNode.Listener listener = new org.feiqlight.android.core.LanNode.Listener() {
            public void peersChanged() { }
            public void error(String text) { }
            public void message(org.feiqlight.android.core.LanNode.Peer peer,
                    org.feiqlight.android.core.LanNode.Message message, boolean update) { }
        };
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup();
                var node = new org.feiqlight.android.core.LanNode(TestPorts.chat(), true,
                        "recheck128", "host", "测试", "", listener)) {
            settle(service);
            node.start();
            service.node = node;
            service.conversations.clear();
            for (int index = 0; index < 3; index++) {
                ChatStore.Conversation c = new ChatStore.Conversation();
                c.peer = new org.feiqlight.android.core.LanNode.Peer(
                        org.feiqlight.android.core.LanNode.endpoint("127.0.0.1:32425"),
                        "peer" + index, "host", index == 0 ? "可见 English" : index == 1 ? "已隐藏" : "离线", "");
                c.peer.online = index != 2;
                c.hidden = index == 1;
                service.conversations.add(c);
            }
            assertEquals(2, service.conversations().size());
            MainActivity activity = controller.get();
            var message = new org.feiqlight.android.core.LanNode.Message();
            message.text = "合成转发内容";
            activity.messageActionsUi.forward(message, service.conversations.get(0).peer);
            android.app.Dialog forward = org.robolectric.shadows.ShadowDialog.getLatestDialog();
            var choices = descendants(forward.getWindow().getDecorView()).stream()
                    .filter(view -> view.getContentDescription() != null
                            && view.getContentDescription().toString().startsWith("转发给 ")).toList();
            assertEquals(1, choices.size());
            assertEquals("转发给 可见 English", choices.get(0).getContentDescription().toString());
            forward.dismiss();
            activity.setIntent(new android.content.Intent(android.content.Intent.ACTION_SEND)
                    .setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, "测试分享"));
            activity.shareHandled = false;
            activity.navigationMenusUi.acceptSystemShare();
            android.app.Dialog share = activity.systemSharePicker;
            assertNotNull(share);
            var labels = descendants(share.getWindow().getDecorView()).stream()
                    .filter(view -> view instanceof android.widget.TextView)
                    .map(view -> ((android.widget.TextView)view).getText().toString()).toList();
            assertTrue(labels.toString(), labels.contains("可见 English"));
            assertFalse(labels.contains("已隐藏"));
            assertFalse(labels.contains("离线"));
            share.dismiss();
            var removed = NavigationMenusUi.class.getDeclaredMethod("hiddenConversations");
            removed.setAccessible(true);
            removed.invoke(activity.navigationMenusUi);
            var restore = org.robolectric.shadows.ShadowDialog.getLatestDialog();
            var row = descendants(restore.getWindow().getDecorView()).stream()
                    .filter(view -> "恢复联系人 已隐藏，127.0.0.1".equals(view.getContentDescription()))
                    .findFirst().orElseThrow();
            assertTrue(descendants(row).stream().anyMatch(view -> view.getBackground() instanceof AvatarDrawable));
            assertTrue(descendants(row).stream().anyMatch(view -> view instanceof android.widget.TextView
                    && "127.0.0.1:32425".contentEquals(((android.widget.TextView) view).getText())));
            assertTrue(row.performClick());
            assertFalse(restore.isShowing());
        } finally {
            service.node = null;
            sc.destroy();
        }
    }

    @Implements(ChatService.class)
    public static class PairServiceShadow extends org.robolectric.shadows.ShadowService {
        static String code;
        @Implementation protected boolean online() { return true; }
        @Implementation protected void pairCode(String value) { code = value; }
    }

    @Test @Config(shadows = PairServiceShadow.class)
    public void paddedConnectionCodeUsesPairingBranch() throws Exception {
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings", 0).edit().putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new android.content.ComponentName(sc.get(), ChatService.class), sc.get().onBind(new android.content.Intent()));
        String code = "feiq://pair/v1?id=" + "1".repeat(32) + "&fp=" + "a".repeat(64) + "&ep=192.168.1.20:2425";
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            settle(sc.get());
            activity.navigationMenusUi.addPeer();
            android.app.Dialog dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog();
            android.widget.EditText input = (android.widget.EditText)descendants(dialog.getWindow().getDecorView())
                    .stream().filter(view -> view instanceof android.widget.EditText).findFirst().orElseThrow();
            input.setText("  " + code + " \n");
            clickDialogButton("添加");
            assertEquals(code, PairServiceShadow.code);
            assertFalse(dialog.isShowing());
            assertEquals(code, org.feiqlight.android.core.PairingCode.parse(PairServiceShadow.code).toString());
        } finally {
            PairServiceShadow.code = null;
            sc.destroy();
        }
    }
    @Implements(AccessibilityNodeInfo.class)
    public static class InputNodeShadow extends ShadowAccessibilityNodeInfo {
        static AccessibilityNodeInfo input;
        static Runnable refreshAction;
        @Implementation protected AccessibilityNodeInfo findFocus(int focus) { return input; }
        @Implementation protected boolean refresh() {
            if (refreshAction != null) refreshAction.run();
            return super.refresh();
        }
    }

    private void sendText(String text) throws Exception {
        CompletableFuture<Void> result = CompletableFuture.runAsync(() -> {
            try {
                RemoteInputService.execute(new JSONObject().put("type", "text").put("text", text),
                        720, 1280, () -> true);
            } catch (Exception error) {
                throw new java.util.concurrent.CompletionException(error);
            }
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!result.isDone() && System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(10);
        }
        result.get(2, TimeUnit.SECONDS);
    }

    @Test @Config(shadows = InputNodeShadow.class)
    public void remoteHintThenAppendAndSelectionKeepOnlyRealText() throws Exception {
        ServiceController<RemoteInputService> controller = Robolectric.buildService(RemoteInputService.class).create();
        RemoteInputService service = controller.get();
        AccessibilityNodeInfo root = AccessibilityNodeInfo.obtain();
        AccessibilityNodeInfo input = AccessibilityNodeInfo.obtain();
        root.setPackageName("org.example.notes");
        input.setEditable(true);
        input.setFocused(true);
        input.setShowingHintText(true);
        input.setText("请输入消息 Search");
        input.setTextSelection(2, 8);
        InputNodeShadow.input = input;
        Shadows.shadowOf(input).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                input.setText(args.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE));
                input.setShowingHintText(false);
            } else if (action == AccessibilityNodeInfo.ACTION_SET_SELECTION) {
                input.setTextSelection(args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT),
                        args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT));
            }
            return true;
        });
        Shadows.shadowOf(service).setRootInActiveWindow(root);
        service.onServiceConnected();
        try {
            sendText("hello");
            assertEquals("hello", input.getText().toString());
            assertEquals(5, input.getTextSelectionStart());
            sendText(" world");
            assertEquals("hello world", input.getText().toString());
            input.setTextSelection(6, 11);
            sendText("中文😀");
            assertEquals("hello 中文😀", input.getText().toString());
            assertEquals(10, input.getTextSelectionStart());
        } finally {
            controller.destroy();
            InputNodeShadow.input = null;
            input.recycle();
            root.recycle();
        }
    }

    @Test @Config(shadows = InputNodeShadow.class)
    public void remoteCachedTextRefreshesAndObsoleteFocusNeverWrites() throws Exception {
        ServiceController<RemoteInputService> controller = Robolectric.buildService(RemoteInputService.class).create();
        RemoteInputService service = controller.get();
        AccessibilityNodeInfo root = AccessibilityNodeInfo.obtain();
        AccessibilityNodeInfo input = AccessibilityNodeInfo.obtain();
        root.setPackageName("org.example.notes");
        input.setEditable(true);
        input.setFocused(true);
        InputNodeShadow.input = input;
        String[] actual = {""};
        int[] selection = {0, 0};
        java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
        InputNodeShadow.refreshAction = () -> {
            input.setShowingHintText(actual[0].isEmpty());
            input.setText(actual[0].isEmpty() ? "输入提示" : actual[0]);
            input.setTextSelection(selection[0], selection[1]);
        };
        InputNodeShadow.refreshAction.run();
        Shadows.shadowOf(input).setRefreshReturnValue(true);
        Shadows.shadowOf(input).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                actual[0] = args.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString();
                writes.incrementAndGet();
            } else if (action == AccessibilityNodeInfo.ACTION_SET_SELECTION) {
                selection[0] = args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT);
                selection[1] = args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT);
            }
            return true;
        });
        Shadows.shadowOf(service).setRootInActiveWindow(root);
        service.onServiceConnected();
        try {
            sendText("hello");
            assertEquals("hello", actual[0]);
            sendText(" world");
            assertEquals("hello world", actual[0]);
            selection[0] = 6;
            selection[1] = 11;
            sendText("中文😀");
            assertEquals("hello 中文😀", actual[0]);
            Shadows.shadowOf(input).setRefreshReturnValue(false);
            assertThrows(Exception.class, () -> sendText("不可写入"));
            assertEquals(3, writes.get());
        } finally {
            controller.destroy();
            InputNodeShadow.input = null;
            InputNodeShadow.refreshAction = null;
            input.recycle();
            root.recycle();
        }
    }
}
