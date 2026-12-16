package org.feiqlight.android;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.UnderlineSpan;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.*;
import android.widget.EditText;
import org.feiqlight.android.core.LanNode;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.*;
import org.robolectric.shadows.ShadowInputMethodManager;
import java.lang.reflect.Field;
import java.util.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w393dp-h800dp-xhdpi",shadows=KeyboardInputTest.PermissionShadow.class)
public final class KeyboardInputTest {
    @Implements(InputContentInfo.class)
    public static class PermissionShadow {
        static int requests,releases;
        static boolean denied;
        @Implementation protected void requestPermission() { requests++;if(denied)throw new SecurityException("denied"); }
        @Implementation protected void releasePermission() { releases++; }
    }
    @Before public void reset() {PermissionShadow.requests=PermissionShadow.releases=0;PermissionShadow.denied=false;}
    private static InputContentInfo image(String scheme,String mime) {return new InputContentInfo(Uri.parse(scheme+"://keyboard/image"),new ClipDescription("贴纸",new String[]{mime}),null);}
    @Test public void ordinaryEmojiAndLengthBoundaryRemainText() {
        ChatInput input=new ChatInput(RuntimeEnvironment.getApplication(),(uri,mime,release)->false);EditorInfo info=new EditorInfo();InputConnection connection=input.onCreateInputConnection(info);
        assertNotNull(connection);assertArrayEquals(new String[]{"image/png","image/jpeg","image/gif","image/webp"},info.contentMimeTypes);
        String text="中文𠮷 👨‍👩‍👧‍👦 👩🏽‍💻 🇨🇳 1️⃣ (๑•̀ㅂ•́)و✧\ne\u0301";assertTrue(connection.commitText(text,1));assertEquals(text,input.getText().toString());
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(18000)});input.setText("a".repeat(17999));input.setSelection(17999);connection.commitText("😀",1);assertEquals(17999,input.length());
    }
    @Test public void allAdvertisedImageTypesHoldPermissionUntilCopyCompletes() {
        for(String mime:new String[]{"image/png","image/jpeg","image/gif","image/webp"}) {
            List<Runnable> completion=new ArrayList<>();ChatInput input=new ChatInput(RuntimeEnvironment.getApplication(),(uri,type,release)->{assertEquals(mime,type);completion.add(release);return true;});
            assertTrue(input.onCreateInputConnection(new EditorInfo()).commitContent(image("content",mime),InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,null));
            assertEquals(PermissionShadow.requests-1,PermissionShadow.releases);assertEquals(1,completion.size());completion.get(0).run();completion.get(0).run();assertEquals(PermissionShadow.requests,PermissionShadow.releases);
        }
    }
    @Test public void composingChineseSurvivesTextReadsAndCommitsWithoutResettingInput() {
        ChatInput input=new ChatInput(RuntimeEnvironment.getApplication(),(uri,mime,release)->false);
        InputConnection connection=input.onCreateInputConnection(new EditorInfo());
        assertTrue(connection.setComposingText("zhong",1));assertEquals("zhong",input.getText().toString());
        assertTrue(connection.setComposingText("zhongwen",1));assertEquals("zhongwen",input.getText().toString());
        assertTrue(connection.commitText("中文",1));assertEquals("中文",input.getText().toString());assertEquals(2,input.getSelectionStart());
    }
    @Test public void systemImagePasteUsesSameReceiverAndPreservesDraft() {
        android.content.Context context = RuntimeEnvironment.getApplication();
        Uri source = Uri.parse("content://test/screenshot");
        List<Uri> images = new ArrayList<>();
        ChatInput input = new ChatInput(context, (uri, mime, release) -> {
            assertEquals("image/png", mime);
            return images.add(uri);
        });
        input.setText("仍在编辑");
        context.getSystemService(android.content.ClipboardManager.class).setPrimaryClip(new android.content.ClipData(
                "截图", new String[] {"image/png"}, new android.content.ClipData.Item(source)));
        assertTrue(input.onTextContextMenuItem(android.R.id.paste));
        assertEquals(Collections.singletonList(source), images);
        assertEquals("仍在编辑", input.getText().toString());
    }

    @Test public void chatPasteMenuRoutesImagesOnceAndKeepsTextPlain() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class)) {
            MainActivity activity = controller.get();
            ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
            Uri source = Uri.parse("content://test/screenshot");
            clipboard.setPrimaryClip(new ClipData("截图", new String[]{"image/png"}, new ClipData.Item(source)));
            List<Uri> images = new ArrayList<>();
            ChatInput input = new ChatInput(activity, (uri, mime, release) -> {
                assertEquals("image/png", mime);
                images.add(uri);
                return images.size() == 1;
            });
            activity.editor = input;
            activity.fileActionsUi.configureInput(input);
            input.setText("原草稿");
            input.setSelection(3);
            var insert = new UiTestSupport.SelectionMode(input, input.getCustomInsertionActionModeCallback());
            assertTrue(insert.callback.onActionItemClicked(insert, insert.menu.findItem(android.R.id.paste)));
            assertEquals(List.of(source), images);
            assertEquals("原草稿", input.getText().toString());

            // 第二次模拟文件任务忙，菜单必须消费事件，系统不能回退成文本粘贴。
            input.setSelection(1, 3);
            var selection = new UiTestSupport.SelectionMode(input, input.getCustomSelectionActionModeCallback());
            assertTrue(selection.callback.onActionItemClicked(selection, selection.menu.findItem(android.R.id.paste)));
            assertEquals(List.of(source, source), images);
            assertEquals("原草稿", input.getText().toString());
            SpannableString text = new SpannableString("English");
            text.setSpan(new UnderlineSpan(), 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            clipboard.setPrimaryClip(ClipData.newPlainText("文字", text));
            var replace = new UiTestSupport.SelectionMode(input, input.getCustomSelectionActionModeCallback());
            assertTrue(replace.callback.onActionItemClicked(replace, replace.menu.findItem(android.R.id.paste)));
            assertEquals("原English", input.getText().toString());
            assertEquals(0, input.getText().getSpans(0, input.length(), UnderlineSpan.class).length);
            assertEquals(2, images.size());
        }
    }

    @Test public void unsupportedSchemeMimeAndBusyReceiverDoNotLeakPermission() {
        ChatInput input=new ChatInput(RuntimeEnvironment.getApplication(),(uri,mime,release)->false);InputConnection connection=input.onCreateInputConnection(new EditorInfo());
        assertFalse(connection.commitContent(image("content","application/pdf"),1,null));
        // Android 在构造 InputContentInfo 时即拒绝 file://，不能伪造为合法框架对象。
        try {image("file","image/png");fail();} catch(java.security.InvalidParameterException expected) { }
        assertEquals(0,PermissionShadow.requests);
        assertFalse(connection.commitContent(image("content","image/png"),1,null));assertEquals(1,PermissionShadow.requests);assertEquals(1,PermissionShadow.releases);
        PermissionShadow.denied=true;assertFalse(connection.commitContent(image("content","image/png"),1,null));assertEquals(2,PermissionShadow.requests);assertEquals(2,PermissionShadow.releases);
    }

    @Test public void composerGrowsLiveUpToSevenLinesAndChatTapHidesKeyboard() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .clear().putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(service, ChatService.class), service.onBind(new Intent()));
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"), "input-peer", "host", "输入测试", "");
            LanNode.Message msg = new LanNode.Message();
            msg.number = 1;
            msg.time = 1;
            msg.text = "你好";
            msg.state = "已收到";
            service.io.submit(() -> { service.store.message(peer, msg, false, false); service.publish(); }).get();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            activity.open(peer.id());
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            View root = activity.root;
            EditText editor = activity.editor;
            assertNotNull(editor);
            int width = 786;
            int height = 1200;
            Runnable layoutPass = () -> {
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                root.layout(0, 0, width, height);
            };
            // 先按空输入框完成首次排版，再直接连续输入多行，确保不会锁死在 1 行高度。
            layoutPass.run();
            int h1 = editor.getHeight();
            editor.setText("第1行\n第2行");
            layoutPass.run();
            int h2 = editor.getHeight();
            assertTrue("直接输入到第2行应实时增高: h1=" + h1 + " h2=" + h2, h2 > h1);

            editor.setText("1\n2\n3\n4\n5\n6\n7");
            layoutPass.run();
            int h7 = editor.getHeight();
            assertTrue("应能展开到7行且明显高于4行以内旧上限: h2=" + h2 + " h7=" + h7, h7 > h2 * 2);

            editor.setText("1\n2\n3\n4\n5\n6\n7\n8\n9");
            layoutPass.run();
            int h9 = editor.getHeight();
            assertTrue("超过7行后高度应收敛在7行上限: h7=" + h7 + " h9=" + h9, Math.abs(h9 - h7) <= 4);

            // 验证轻点聊天区收起软键盘，滑动聊天区不误收。
            editor.requestFocus();
            assertTrue(editor.hasFocus());
            InputMethodManager realImm = context.getSystemService(InputMethodManager.class);
            ShadowInputMethodManager imm = Shadows.shadowOf(realImm);
            realImm.showSoftInput(editor, 0);
            assertTrue(imm.isSoftInputVisible());
            long now = SystemClock.uptimeMillis();
            MotionEvent dragDown = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 200f, 300f, 0);
            MotionEvent dragMove = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_MOVE, 200f, 180f, 0);
            MotionEvent dragUp = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_UP, 200f, 180f, 0);
            activity.scroll.dispatchTouchEvent(dragDown);
            activity.scroll.dispatchTouchEvent(dragMove);
            activity.scroll.dispatchTouchEvent(dragUp);
            dragDown.recycle(); dragMove.recycle(); dragUp.recycle();
            assertTrue("滑动聊天记录不应误收起键盘", editor.hasFocus() && imm.isSoftInputVisible());

            MotionEvent tapDown = MotionEvent.obtain(now + 100, now + 100, MotionEvent.ACTION_DOWN, 200f, 300f, 0);
            MotionEvent tapUp = MotionEvent.obtain(now + 100, now + 120, MotionEvent.ACTION_UP, 202f, 301f, 0);
            activity.scroll.dispatchTouchEvent(tapDown);
            activity.scroll.dispatchTouchEvent(tapUp);
            tapDown.recycle(); tapUp.recycle();
            assertFalse("点击聊天区域后输入框应失焦", editor.hasFocus());
            assertFalse("点击聊天区域后软键盘应收起", imm.isSoftInputVisible());
        } finally {
            sc.destroy();
        }
    }
}
