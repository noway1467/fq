package org.feiqlight.android;

import android.content.ComponentName;
import android.content.Intent;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w393dp-h852dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class FastScrollRailTest {
    private static void layout(View view, int width, int height) {
        view.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
    }

    private static MotionEvent touch(int action, float x, float y) {
        long now = SystemClock.uptimeMillis();
        return MotionEvent.obtain(now, now, action, x, y, 0);
    }

    @Test
    public void chatScrollRailDragsAcrossRangeAndIgnoresTouchesOutsideThumb() {
        RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0).edit()
                .putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false)
                .commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(service, ChatService.class), service.onBind(new Intent()));
        try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = ac.get();
            FrameLayout container = new FrameLayout(activity);
            ChatScroll scroll = new ChatScroll(activity);
            LinearLayout content = activity.column();
            for (int i = 0; i < 40; i++) {
                TextView row = activity.text("Message line " + i, 16, activity.INK);
                row.setMinHeight(activity.dp(60));
                content.addView(row, new LinearLayout.LayoutParams(-1, activity.dp(60)));
            }
            scroll.addView(content, new ViewGroup.LayoutParams(-1, -2));
            container.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
            List<Boolean> dragEvents = new ArrayList<>();
            FastScrollRail rail = FastScrollRail.attachScroll(activity, container, scroll, dragging -> {
                scroll.setRailDragging(dragging);
                dragEvents.add(dragging);
            });
            layout(container, 786, 800);

            assertFalse("初始未滚动时滑块应保持隐藏不抢触摸", rail.isThumbVisible());
            assertFalse("隐藏时触摸应透传", rail.onTouchEvent(touch(MotionEvent.ACTION_DOWN, 20f, 40f)));

            scroll.scrollTo(0, 120);
            assertTrue("滚动后滑块应显示", rail.isThumbVisible());
            assertFalse("远离滑块区域的触摸应透传",
                    rail.onTouchEvent(touch(MotionEvent.ACTION_DOWN, 20f, 760f)));

            float startY = rail.thumbTopPx() + rail.thumbHeightPx() / 2f;
            assertTrue("按住滑块应接管拖动", rail.onTouchEvent(touch(MotionEvent.ACTION_DOWN, 20f, startY)));
            assertTrue(rail.isDragging());
            assertTrue("拖动轨道时 ChatScroll.moving() 应为 true", scroll.moving());

            assertTrue(rail.onTouchEvent(touch(MotionEvent.ACTION_MOVE, 20f, 750f)));
            int maxScroll = content.getHeight() - scroll.getHeight();
            assertTrue("拖到底部应滚动接近最大偏移", scroll.getScrollY() > maxScroll * 0.8f);

            assertTrue(rail.onTouchEvent(touch(MotionEvent.ACTION_MOVE, 20f, 10f)));
            assertTrue("拖回顶部应回到顶部附近", scroll.getScrollY() < maxScroll * 0.15f);

            assertTrue(rail.onTouchEvent(touch(MotionEvent.ACTION_UP, 20f, 10f)));
            assertFalse(rail.isDragging());
            assertEquals(List.of(true, false), dragEvents);
            shadowOf(Looper.getMainLooper()).idle();
        } finally {
            sc.destroy();
        }
    }

    @Test
    public void listViewRailHidesWhenContentFitsAndDragsLongList() {
        RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0).edit()
                .putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false)
                .commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(service, ChatService.class), service.onBind(new Intent()));
        try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = ac.get();
            FrameLayout container = new FrameLayout(activity);
            ListView list = new ListView(activity);
            final int[] count = {3};
            BaseAdapter adapter = new BaseAdapter() {
                @Override public int getCount() { return count[0]; }
                @Override public Object getItem(int pos) { return pos; }
                @Override public long getItemId(int pos) { return pos; }
                @Override public View getView(int pos, View recycled, ViewGroup parent) {
                    TextView tv = recycled instanceof TextView ? (TextView) recycled : activity.text("", 15, activity.INK);
                    tv.setText("Item " + pos);
                    tv.setMinimumHeight(activity.dp(50));
                    tv.setLayoutParams(new ListView.LayoutParams(-1, activity.dp(50)));
                    return tv;
                }
            };
            list.setAdapter(adapter);
            container.addView(list, new FrameLayout.LayoutParams(-1, -1));
            List<Boolean> dragEvents = new ArrayList<>();
            FastScrollRail rail = FastScrollRail.attachList(activity, container, list, null, dragEvents::add);
            layout(container, 786, 800);
            rail.notifyScroll();
            assertFalse("内容未超出一屏时不应显示滚动条", rail.isThumbVisible());

            count[0] = 60;
            adapter.notifyDataSetChanged();
            layout(container, 786, 800);
            rail.notifyScroll();
            assertTrue("长列表滚动后应显示滑块", rail.isThumbVisible());

            float startY = rail.thumbTopPx() + rail.thumbHeightPx() / 2f;
            assertTrue(rail.onTouchEvent(touch(MotionEvent.ACTION_DOWN, 20f, startY)));
            assertTrue(rail.onTouchEvent(touch(MotionEvent.ACTION_MOVE, 20f, 750f)));
            layout(container, 786, 800);
            assertTrue("拖到 ListView 底部应跳转至靠后位置，当前=" + list.getFirstVisiblePosition(),
                    list.getFirstVisiblePosition() >= 30);
            assertTrue(rail.onTouchEvent(touch(MotionEvent.ACTION_UP, 20f, 750f)));
            assertEquals(List.of(true, false), dragEvents);
        } finally {
            sc.destroy();
        }
    }
}
