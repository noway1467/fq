package org.feiqlight.android;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.AbsListView;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import java.util.Collections;
import java.util.function.Consumer;

/** 右侧可拖动快速滚动条，支持 ScrollView（聊天）与 AbsListView（传输任务/聊天记录/媒体列表）。 */
final class FastScrollRail extends View {
    private static final long IDLE_HIDE_MS = 1500L;
    private static final long FADE_DURATION_MS = 260L;
    private static final int RAIL_WIDTH_DP = 24;
    private static final int THUMB_IDLE_WIDTH_DP = 6;
    private static final int THUMB_DRAG_WIDTH_DP = 9;
    private static final int THUMB_RIGHT_MARGIN_DP = 3;
    private static final int THUMB_MIN_HEIGHT_DP = 44;
    private static final int TRACK_INSET_DP = 6;
    private static final int TOUCH_SLOP_Y_DP = 16;

    interface Target {
        boolean scrollable();
        float fraction();
        float extentRatio();
        void scrollToFraction(float fraction);
    }

    private final MainActivity host;
    private final Target target;
    private final Consumer<Boolean> onDragChanged;
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF thumbRect = new RectF();
    private final Rect exclusionRect = new Rect();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private float thumbTop;
    private float thumbHeight;
    private float thumbAlpha;
    private boolean scrollable;
    private boolean dragging;
    private float dragGrabOffset;
    private long fadeStartMs;
    private boolean fading;
    private boolean exclusionActive;
    private final Runnable startFade = this::beginFade;
    private final Runnable fadeStep = this::stepFade;

    private FastScrollRail(MainActivity host, Target target, Consumer<Boolean> onDragChanged) {
        super(host);
        this.host = host;
        this.target = target;
        this.onDragChanged = onDragChanged;
        setTag("fast-scroll-rail");
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    static FastScrollRail attachScroll(
            MainActivity host, FrameLayout container, ScrollView scroll, Consumer<Boolean> onDragChanged) {
        scroll.setVerticalScrollBarEnabled(false);
        Target target = new Target() {
            @Override public boolean scrollable() {
                return maxScroll() > 0;
            }

            @Override public float fraction() {
                int max = maxScroll();
                if (max <= 0) return 0f;
                return clamp01(scroll.getScrollY() / (float) max);
            }

            @Override public float extentRatio() {
                int content = contentHeight();
                int extent = viewportHeight();
                if (content <= 0 || extent <= 0) return 1f;
                return clamp01(extent / (float) content);
            }

            @Override public void scrollToFraction(float fraction) {
                int max = maxScroll();
                if (max <= 0) return;
                scroll.scrollTo(0, Math.round(clamp01(fraction) * max));
            }

            private int viewportHeight() {
                return Math.max(0, scroll.getHeight() - scroll.getPaddingTop() - scroll.getPaddingBottom());
            }

            private int contentHeight() {
                return scroll.getChildCount() == 0 ? 0 : scroll.getChildAt(0).getHeight();
            }

            private int maxScroll() {
                return Math.max(0, contentHeight() - viewportHeight());
            }
        };
        FastScrollRail rail = new FastScrollRail(host, target, onDragChanged);
        addOverlay(host, container, rail);
        if (scroll instanceof ChatScroll) ((ChatScroll) scroll).setScrollRail(rail);
        return rail;
    }

    static FastScrollRail attachList(
            MainActivity host,
            FrameLayout container,
            AbsListView list,
            AbsListView.OnScrollListener delegate,
            Consumer<Boolean> onDragChanged) {
        list.setVerticalScrollBarEnabled(false);
        Target target = new Target() {
            @Override public boolean scrollable() {
                return maxRowOffset() > 0.02f;
            }

            @Override public float fraction() {
                float max = maxRowOffset();
                if (max <= 0.02f) return 0f;
                return clamp01(currentRowOffset() / max);
            }

            @Override public float extentRatio() {
                int count = list.getCount();
                if (count <= 0) return 1f;
                return clamp01(visibleRows() / (float) count);
            }

            @Override public void scrollToFraction(float fraction) {
                int count = list.getCount();
                if (count <= 0) return;
                float f = clamp01(fraction);
                float max = maxRowOffset();
                if (max <= 0.02f) return;
                float pos = f * max;
                int index = Math.max(0, Math.min(count - 1, (int) Math.floor(pos)));
                if (list instanceof ListView) {
                    ListView lv = (ListView) list;
                    if (f >= 0.999f) {
                        int height = estimateRowHeight();
                        int viewport = Math.max(0, list.getHeight() - list.getPaddingTop() - list.getPaddingBottom());
                        lv.setSelectionFromTop(count - 1, Math.min(0, viewport - height));
                    } else {
                        int offset = -Math.round((pos - index) * estimateRowHeight());
                        lv.setSelectionFromTop(index, offset);
                    }
                } else {
                    list.setSelection(f >= 0.999f ? count - 1 : index);
                }
            }

            private int estimateRowHeight() {
                View first = list.getChildCount() > 0 ? list.getChildAt(0) : null;
                if (first != null && first.getHeight() > 0) return first.getHeight();
                int visible = Math.max(1, list.getChildCount());
                int viewport = Math.max(1, list.getHeight() - list.getPaddingTop() - list.getPaddingBottom());
                return Math.max(1, viewport / visible);
            }

            private float visibleRows() {
                int count = list.getCount();
                int childCount = list.getChildCount();
                if (count <= 0 || childCount <= 0) return count;
                View first = list.getChildAt(0);
                View last = list.getChildAt(childCount - 1);
                int topBound = list.getPaddingTop();
                int bottomBound = list.getHeight() - list.getPaddingBottom();
                float topClip = first.getHeight() > 0
                        ? clamp01(Math.max(0, topBound - first.getTop()) / (float) first.getHeight()) : 0f;
                float bottomClip = last.getHeight() > 0
                        ? clamp01(Math.max(0, last.getBottom() - bottomBound) / (float) last.getHeight()) : 0f;
                return Math.min(count, Math.max(0.5f, childCount - topClip - bottomClip));
            }

            private float maxRowOffset() {
                int count = list.getCount();
                int childCount = list.getChildCount();
                if (count <= 0 || childCount <= 0) return 0f;
                if (childCount >= count) {
                    View first = list.getChildAt(0);
                    View last = list.getChildAt(childCount - 1);
                    if (first.getTop() >= list.getPaddingTop()
                            && last.getBottom() <= list.getHeight() - list.getPaddingBottom()) {
                        return 0f;
                    }
                }
                return Math.max(0f, count - visibleRows());
            }

            private float currentRowOffset() {
                int firstPos = list.getFirstVisiblePosition();
                View first = list.getChildCount() > 0 ? list.getChildAt(0) : null;
                float partial = 0f;
                if (first != null && first.getHeight() > 0) {
                    partial = clamp01(Math.max(0, list.getPaddingTop() - first.getTop()) / (float) first.getHeight());
                }
                return firstPos + partial;
            }
        };
        FastScrollRail rail = new FastScrollRail(host, target, onDragChanged);
        addOverlay(host, container, rail);
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            private int lastFirst = -1;
            private int lastTop = Integer.MIN_VALUE;

            @Override public void onScrollStateChanged(AbsListView view, int scrollState) {
                if (delegate != null) delegate.onScrollStateChanged(view, scrollState);
                if (scrollState != SCROLL_STATE_IDLE) rail.notifyScroll();
                else rail.syncGeometry(false);
            }

            @Override public void onScroll(AbsListView view, int first, int visible, int total) {
                if (delegate != null) delegate.onScroll(view, first, visible, total);
                int top = view.getChildCount() > 0 ? view.getChildAt(0).getTop() : 0;
                boolean moved = lastFirst >= 0 && (first != lastFirst || top != lastTop);
                lastFirst = first;
                lastTop = top;
                if (moved || rail.dragging) rail.notifyScroll();
                else rail.syncGeometry(false);
            }
        });
        list.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> rail.syncGeometry(false));
        return rail;
    }

    private static void addOverlay(MainActivity host, FrameLayout container, FastScrollRail rail) {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                host.dp(RAIL_WIDTH_DP), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END);
        container.addView(rail, params);
    }

    void notifyScroll() {
        syncGeometry(true);
    }

    void syncGeometry(boolean reveal) {
        boolean canScroll = getHeight() > 0 && target.scrollable();
        scrollable = canScroll;
        if (!canScroll) {
            if (dragging) finishDrag();
            cancelFade();
            if (thumbAlpha != 0f) {
                thumbAlpha = 0f;
                updateGestureExclusion();
                invalidate();
            }
            return;
        }
        updateThumbBounds();
        if (reveal || dragging) {
            cancelFade();
            thumbAlpha = 1f;
            if (!dragging) handler.postDelayed(startFade, IDLE_HIDE_MS);
        }
        updateGestureExclusion();
        invalidate();
    }

    boolean isDragging() {
        return dragging;
    }

    boolean isThumbVisible() {
        return scrollable && thumbAlpha > 0.05f;
    }

    float thumbTopPx() {
        return thumbTop;
    }

    float thumbHeightPx() {
        return thumbHeight;
    }

    private void updateThumbBounds() {
        int inset = host.dp(TRACK_INSET_DP);
        float trackHeight = Math.max(1f, getHeight() - inset * 2f);
        float minThumb = Math.min(trackHeight, host.dp(THUMB_MIN_HEIGHT_DP));
        thumbHeight = Math.max(minThumb, trackHeight * clamp01(target.extentRatio()));
        float travel = Math.max(0f, trackHeight - thumbHeight);
        thumbTop = inset + travel * clamp01(target.fraction());
    }

    private void beginFade() {
        if (dragging || !scrollable) return;
        fading = true;
        fadeStartMs = SystemClock.uptimeMillis();
        handler.removeCallbacks(fadeStep);
        handler.post(fadeStep);
    }

    private void stepFade() {
        if (!fading || dragging) return;
        long elapsed = SystemClock.uptimeMillis() - fadeStartMs;
        float progress = clamp01(elapsed / (float) FADE_DURATION_MS);
        thumbAlpha = 1f - progress;
        updateGestureExclusion();
        invalidate();
        if (progress < 1f) {
            handler.postDelayed(fadeStep, 16L);
        } else {
            fading = false;
            thumbAlpha = 0f;
            updateGestureExclusion();
        }
    }

    private void cancelFade() {
        fading = false;
        handler.removeCallbacks(startFade);
        handler.removeCallbacks(fadeStep);
    }

    private void finishDrag() {
        if (!dragging) return;
        dragging = false;
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        if (onDragChanged != null) onDragChanged.accept(false);
        if (scrollable) {
            handler.removeCallbacks(startFade);
            handler.postDelayed(startFade, IDLE_HIDE_MS);
        }
        updateGestureExclusion();
        invalidate();
    }

    private void updateGestureExclusion() {
        if (Build.VERSION.SDK_INT < 29 || getWidth() <= 0 || getHeight() <= 0) return;
        if (!isThumbVisible()) {
            if (exclusionActive) {
                exclusionActive = false;
                setSystemGestureExclusionRects(Collections.emptyList());
            }
            return;
        }
        int pad = host.dp(12);
        int maxBand = host.dp(196);
        int top = Math.max(0, Math.round(thumbTop) - pad);
        int bottom = Math.min(getHeight(), Math.round(thumbTop + thumbHeight) + pad);
        if (bottom - top > maxBand) {
            int center = (top + bottom) / 2;
            top = Math.max(0, center - maxBand / 2);
            bottom = Math.min(getHeight(), top + maxBand);
        }
        exclusionRect.set(0, top, getWidth(), bottom);
        exclusionActive = true;
        setSystemGestureExclusionRects(Collections.singletonList(exclusionRect));
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (!isThumbVisible()) return false;
            updateThumbBounds();
            float slop = host.dp(TOUCH_SLOP_Y_DP);
            float y = event.getY();
            if (y < thumbTop - slop || y > thumbTop + thumbHeight + slop) return false;
            dragging = true;
            dragGrabOffset = Math.max(0f, Math.min(thumbHeight, y - thumbTop));
            cancelFade();
            thumbAlpha = 1f;
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            if (onDragChanged != null) onDragChanged.accept(true);
            updateGestureExclusion();
            invalidate();
            return true;
        }
        if (!dragging) return false;
        if (action == MotionEvent.ACTION_MOVE) {
            int inset = host.dp(TRACK_INSET_DP);
            float trackHeight = Math.max(1f, getHeight() - inset * 2f);
            float travel = Math.max(1f, trackHeight - thumbHeight);
            float nextTop = Math.max(inset, Math.min(inset + travel, event.getY() - dragGrabOffset));
            float fraction = clamp01((nextTop - inset) / travel);
            target.scrollToFraction(fraction);
            thumbTop = nextTop;
            updateGestureExclusion();
            invalidate();
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            finishDrag();
            return true;
        }
        return true;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!scrollable || thumbAlpha <= 0.01f || getWidth() <= 0 || getHeight() <= 0) return;
        float barWidth = host.dp(dragging ? THUMB_DRAG_WIDTH_DP : THUMB_IDLE_WIDTH_DP);
        float right = getWidth() - host.dp(THUMB_RIGHT_MARGIN_DP);
        float left = Math.max(0f, right - barWidth);
        thumbRect.set(left, thumbTop, right, thumbTop + thumbHeight);
        int baseColor = dragging ? host.BLUE : host.INK;
        int baseAlpha = dragging ? 225 : (host.isDarkTheme() ? 115 : 96);
        int alpha = Math.max(0, Math.min(255, Math.round(baseAlpha * thumbAlpha)));
        thumbPaint.setColor(Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor)));
        float radius = barWidth / 2f;
        canvas.drawRoundRect(thumbRect, radius, radius, thumbPaint);
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        syncGeometry(false);
    }

    @Override protected void onDetachedFromWindow() {
        cancelFade();
        if (dragging) {
            dragging = false;
            if (onDragChanged != null) onDragChanged.accept(false);
        }
        super.onDetachedFromWindow();
    }

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }
}
