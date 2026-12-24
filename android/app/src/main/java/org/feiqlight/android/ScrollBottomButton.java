package org.feiqlight.android;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/** 聊天页向上滚动后右下角浮出的回到底部按钮，与 Windows 圆形向下箭头及未读气泡角标保持一致。 */
final class ScrollBottomButton extends View {
    private final MainActivity host;
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgeTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrowPath = new Path();
    private final RectF badgeRect = new RectF();
    private int unseenCount;

    ScrollBottomButton(MainActivity host) {
        super(host);
        this.host = host;
        float density = host.getResources().getDisplayMetrics().density;
        float scaledDensity = host.getResources().getDisplayMetrics().scaledDensity;
        shadowPaint.setColor(Color.BLACK);
        rimPaint.setStyle(Paint.Style.STROKE);
        rimPaint.setStrokeWidth(Math.max(1f, density * 0.75f));
        arrowPaint.setStyle(Paint.Style.STROKE);
        arrowPaint.setStrokeWidth(1.9f * density);
        arrowPaint.setStrokeCap(Paint.Cap.ROUND);
        arrowPaint.setStrokeJoin(Paint.Join.ROUND);
        badgeTextPaint.setColor(Color.WHITE);
        badgeTextPaint.setTextAlign(Paint.Align.CENTER);
        badgeTextPaint.setTypeface(Typeface.DEFAULT_BOLD);
        badgeTextPaint.setTextSize(11f * scaledDensity);
        refreshTheme();
        setClickable(true);
        setFocusable(true);
        setContentDescription(I18n.t("回到聊天底部"));
        setVisibility(View.INVISIBLE);
    }

    void refreshTheme() {
        fillPaint.setColor(host.SURFACE);
        rimPaint.setColor(host.LINE);
        pressPaint.setColor((host.accentSoftColor() & 0x00ffffff) | 0x60000000);
        arrowPaint.setColor(host.MUTED);
        badgePaint.setColor(host.BLUE);
        invalidate();
    }

    void setUnseenCount(int count) {
        int next = Math.max(0, count);
        if (next == unseenCount) return;
        unseenCount = next;
        setContentDescription(unseenCount > 0
                ? I18n.tf("回到聊天底部，{0} 条新消息", unseenCount) : I18n.t("回到聊天底部"));
        invalidate();
    }

    int unseenCount() {
        return unseenCount;
    }

    @Override protected void drawableStateChanged() {
        super.drawableStateChanged();
        invalidate();
    }

    @Override public boolean performClick() {
        super.performClick();
        return true;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float density = host.getResources().getDisplayMetrics().density;
        float diameter = host.dp(44);
        float radius = diameter / 2f;
        float cx = getWidth() / 2f;
        float cy = getHeight() - host.dp(3) - radius;
        boolean dark = host.isDarkTheme();

        shadowPaint.setAlpha(dark ? 36 : 18);
        canvas.drawCircle(cx, cy + density * 1.6f, radius + density * 0.9f, shadowPaint);
        shadowPaint.setAlpha(dark ? 72 : 36);
        canvas.drawCircle(cx, cy + density * 0.9f, radius, shadowPaint);

        canvas.drawCircle(cx, cy, radius, fillPaint);
        if (isPressed()) canvas.drawCircle(cx, cy, radius, pressPaint);
        canvas.drawCircle(cx, cy, radius - rimPaint.getStrokeWidth() / 2f, rimPaint);

        // 与 Windows Theme.Glyph("arrow-down") 同比例向下折线。
        float inner = diameter * 0.48f;
        float left = cx - inner / 2f;
        float top = cy - inner / 2f;
        float scale = inner / 24f;
        arrowPath.reset();
        arrowPath.moveTo(left + 6.5f * scale, top + 10f * scale);
        arrowPath.lineTo(left + 12f * scale, top + 15.5f * scale);
        arrowPath.lineTo(left + 17.5f * scale, top + 10f * scale);
        canvas.drawPath(arrowPath, arrowPaint);

        if (unseenCount > 0) {
            String label = unseenCount > 99 ? "99+" : String.valueOf(unseenCount);
            float pillHeight = host.dp(20);
            float textWidth = badgeTextPaint.measureText(label);
            float pillWidth = Math.min(getWidth(), Math.max(pillHeight, textWidth + host.dp(10)));
            float badgeTop = Math.max(0f, cy - radius - host.dp(8));
            badgeRect.set(cx - pillWidth / 2f, badgeTop, cx + pillWidth / 2f, badgeTop + pillHeight);
            canvas.drawRoundRect(badgeRect, pillHeight / 2f, pillHeight / 2f, badgePaint);
            Paint.FontMetrics metrics = badgeTextPaint.getFontMetrics();
            float baseline = badgeRect.centerY() - (metrics.ascent + metrics.descent) / 2f;
            canvas.drawText(label, badgeRect.centerX(), baseline, badgeTextPaint);
        }
    }
}
