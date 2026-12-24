package org.feiqlight.android;

import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.ScrollView;
import java.util.LinkedHashSet;
import java.util.List;
import org.feiqlight.android.core.LanNode;

final class ChatScroll extends ScrollView {
    private boolean touching;
    private boolean railDragging;
    private boolean moved;
    private float downX;
    private float downY;
    private final int touchSlop;
    private long movedAt = -1000;
    private final MainActivity host;
    private final Runnable settled;
    private final LinkedHashSet<MediaPreview.Thumbnail> visiblePreviews = new LinkedHashSet<>();
    private long positioningVersion = -1;
    private FastScrollRail scrollRail;

    ChatScroll(MainActivity host) {
        super(host);
        this.host = host;
        touchSlop = ViewConfiguration.get(host).getScaledTouchSlop();
        setFocusable(true);
        setFocusableInTouchMode(true);
        setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        settled = this::settle;
    }

    private void settle() {
        if (host.scroll != this || touching || railDragging || android.os.SystemClock.uptimeMillis() - movedAt < 100) return;
        if (!host.visible
                || host.historyDialog != null && host.historyDialog.isShowing()
                || host.tasksDialog != null && host.tasksDialog.isShowing()) {
            return;
        }
        if (host.deferredChatRows != null) {
            List<LanNode.Message> rows = host.deferredChatRows;
            host.deferredChatRows = null;
            host.renderMessages(rows);
        }
        host.transfersChanged();
    }

    boolean moving() { return touching || railDragging || android.os.SystemClock.uptimeMillis() - movedAt < 100; }

    void setScrollRail(FastScrollRail rail) { scrollRail = rail; }

    void setRailDragging(boolean dragging) {
        railDragging = dragging;
        if (!dragging) {
            host.chatUpdates.removeCallbacks(settled);
            host.chatUpdates.postDelayed(settled, 120);
        }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            touching = true;
            moved = false;
            downX = event.getX();
            downY = event.getY();
        } else if (action == MotionEvent.ACTION_MOVE && !moved) {
            if (Math.hypot(event.getX() - downX, event.getY() - downY) > touchSlop) moved = true;
        }
        boolean handled = super.dispatchTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            touching = false;
            host.chatUpdates.removeCallbacks(settled);
            host.chatUpdates.postDelayed(settled, 120);
            if (action == MotionEvent.ACTION_UP
                    && !moved
                    && host.selectionMode == null
                    && host.messageActionPopup == null) {
                host.hideKeyboard();
            }
        }
        return handled;
    }

    @Override protected void onScrollChanged(int x, int y, int oldX, int oldY) {
        super.onScrollChanged(x, y, oldX, oldY);
        movedAt = android.os.SystemClock.uptimeMillis();
        host.chatUpdates.removeCallbacks(settled);
        host.chatUpdates.postDelayed(settled, 120);
        host.messageListUi.updateScrollToBottom();
        loadVisiblePreviews();
        if (scrollRail != null) scrollRail.notifyScroll();
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        host.messageListUi.updateScrollToBottom();
        loadVisiblePreviews();
        if (scrollRail != null) scrollRail.syncGeometry(false);
    }

    void awaitPosition(long version) { positioningVersion = version; }

    void positionApplied() {
        positioningVersion = -1;
        loadVisiblePreviews();
    }

    private void loadVisiblePreviews() {
        if (positioningVersion == host.scrollPositionVersion || host.scroll != this
                || host.messages == null || getHeight() <= 0 || !isAttachedToWindow()) return;
        int top = getScrollY() - host.messages.getTop();
        collectPreviews(host.messages, top, top + getHeight());
        host.media.showInChat(visiblePreviews);
        visiblePreviews.clear();
    }

    private void collectPreviews(ViewGroup group, int top, int bottom) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getTop() >= bottom || child.getBottom() <= top || child.getVisibility() != VISIBLE) continue;
            if (child instanceof MediaPreview.Thumbnail) {
                visiblePreviews.add((MediaPreview.Thumbnail) child);
            } else if (child instanceof ViewGroup) {
                collectPreviews((ViewGroup) child, top - child.getTop(), bottom - child.getTop());
            }
        }
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        host.messageListUi.updateScrollToBottom();
        if (scrollRail != null) scrollRail.syncGeometry(false);
    }
}
