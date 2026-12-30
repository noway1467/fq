package org.feiqlight.android;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.View;

final class IconButton extends View {
    private String kind;
    private final Paint p = new Paint(3);
    private final Path path = new Path();
    private final MainActivity host;
    IconButton(MainActivity host,String kind,String description,int color) {
        super(host);
        this.host=host;
        this.kind=kind;
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.8f);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        setContentDescription(I18n.t(description));
        setFocusable(true);
        setClickable(true);
        android.util.TypedValue value=new android.util.TypedValue();
        host.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless,value,true);
        setBackgroundResource(value.resourceId);
    }
    void setColor(int color) {
        p.setColor(color);
        invalidate();
    }

    void setIcon(String kind, int color) {
        this.kind = kind;
        setColor(color);
    }

    void updateThemeMode(boolean selected) {
        setSelected(selected);
        boolean dark = host.isDarkTheme();
        p.setColor(host.INK);
        if (kind.equals("sun")) {
            p.setColor(host.MUTED);
            p.setShader(dark ? null : new LinearGradient(12, 0, 12, 24,
                    0xffffd966, 0xffff973b, Shader.TileMode.CLAMP));
        } else if (kind.equals("moon")) {
            p.setShader(new LinearGradient(7, 1, 16, 23, dark ? 0xffe1ffff : 0xff737cbd,
                    dark ? 0xff9486ff : 0xff22284f, Shader.TileMode.CLAMP));
        }
        GradientDrawable face = host.shape(Color.TRANSPARENT, 17);
        if (selected) {
            face.setColor(dark ? 0xff364b86 : 0xffdceeff);
        } else {
            int hover = MainActivity.blendColor(host.INK, host.SURFACE, dark ? .08f : .05f);
            face.setColor(new ColorStateList(new int[][]{
                    {android.R.attr.state_hovered}, {android.R.attr.state_focused}, {}
            }, new int[]{hover, hover, Color.TRANSPARENT}));
        }
        ColorStateList ripple = ColorStateList.valueOf(dark ? 0x24ffffff : 0x1c2968ac);
        setBackground(new InsetDrawable(new RippleDrawable(ripple, face, host.shape(Color.WHITE, 17)),
                host.dp(4), host.dp(7), host.dp(4), host.dp(7)));
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.save();
        canvas.translate(getWidth()/2f-host.dp(12),getHeight()/2f-host.dp(12));
        canvas.scale(host.dp(24)/24f,host.dp(24)/24f);
        path.reset();
        if (kind.equals("theme-auto")) {
            p.setStrokeWidth(2);
            canvas.drawCircle(12, 12, 9.5f, p);
            p.setStyle(Paint.Style.FILL);
            canvas.drawArc(2.5f, 2.5f, 21.5f, 21.5f, -90, 180, true, p);
            p.setStyle(Paint.Style.STROKE);
        } else if (kind.equals("sun")) {
            p.setStyle(Paint.Style.FILL);
            canvas.drawCircle(12, 12, 5.5f, p);
            p.setStyle(Paint.Style.STROKE);
            for (int i = 0; i < 8; i++) {
                double angle = i * Math.PI / 4;
                float x = (float) Math.cos(angle);
                float y = (float) Math.sin(angle);
                canvas.drawLine(12 + x * 8, 12 + y * 8, 12 + x * 10.5f, 12 + y * 10.5f, p);
            }
        } else if (kind.equals("moon")) {
            p.setStyle(Paint.Style.FILL);
            path.moveTo(9.3f, 2);
            path.cubicTo(-1.3f, 5, 0, 20.7f, 11, 22);
            path.cubicTo(16.4f, 22.5f, 20.8f, 19, 22.1f, 15);
            path.cubicTo(22.5f, 14, 22, 13.5f, 21, 14);
            path.cubicTo(13.5f, 16.5f, 7, 10, 10, 3.2f);
            path.cubicTo(10.4f, 2.2f, 10.1f, 1.8f, 9.3f, 2);
            path.close();
            canvas.drawPath(path, p);
        } else if(kind.equals("menu")) { for(int y=6;y<=18;y+=6) canvas.drawLine(3,y,21,y,p); }
        else if(kind.equals("more")) { for(int y=5;y<=19;y+=7) canvas.drawCircle(12,y,1,p); }
        else if(kind.equals("search")) { canvas.drawCircle(10,10,6,p);canvas.drawLine(14.5f,14.5f,21,21,p); }
        else if(kind.equals("close")) { canvas.drawLine(5,5,19,19,p); canvas.drawLine(19,5,5,19,p); }
        else if (kind.equals("refresh")) {
            canvas.drawArc(4.5f, 4.5f, 19.5f, 19.5f, 35f, 285f, false, p);
            path.moveTo(19.6f, 4.4f);
            path.lineTo(19.4f, 8.9f);
            path.lineTo(15.0f, 8.6f);
            canvas.drawPath(path, p);
        }
        else if (kind.equals("pause") || kind.equals("play") || kind.equals("open")) {
            drawTransferIcon(canvas, path, p, kind);
        } else if (kind.equals("trash")) {
            canvas.drawLine(4, 6, 20, 6, p);
            path.moveTo(9, 6);
            path.lineTo(9, 3.5f);
            path.lineTo(15, 3.5f);
            path.lineTo(15, 6);
            path.moveTo(6, 6);
            path.lineTo(7, 20);
            path.lineTo(17, 20);
            path.lineTo(18, 6);
            canvas.drawPath(path, p);
            canvas.drawLine(10, 10, 10, 16, p);
            canvas.drawLine(14, 10, 14, 16, p);
        }
        else if(kind.equals("add")) { canvas.drawLine(12,3,12,21,p); canvas.drawLine(3,12,21,12,p); }
        else if(kind.equals("image")) {
            canvas.drawRoundRect(3,4,21,20,2,2,p);canvas.drawCircle(8,9,1.5f,p);
            path.moveTo(4,18);path.lineTo(11,11);path.lineTo(15,15);path.lineTo(18,12);path.lineTo(21,15);canvas.drawPath(path,p);
        }
        else if(kind.equals("folder")) {
            path.moveTo(3,7);path.lineTo(3,20);path.lineTo(21,20);path.lineTo(21,7);path.lineTo(11,7);path.lineTo(9,4);path.lineTo(3,4);path.close();canvas.drawPath(path,p);
        }
        else if(kind.equals("history")) {
            canvas.drawArc(3.8f,3.8f,20.2f,20.2f,215,300,false,p);
            path.moveTo(3.2f,4.2f);path.lineTo(4.6f,8.7f);path.lineTo(9,7.4f);
            path.moveTo(12,7.5f);path.lineTo(12,12);path.lineTo(15,13.8f);canvas.drawPath(path,p);
        }
        else if(kind.equals("link")) {
            canvas.rotate(-45,12,12);
            canvas.drawRoundRect(2.5f,8.8f,13,15.2f,3.2f,3.2f,p);
            canvas.drawRoundRect(11,8.8f,21.5f,15.2f,3.2f,3.2f,p);
        }
        else if (kind.equals("previousPage") || kind.equals("nextPage")) {
            if (kind.equals("nextPage")) canvas.rotate(180, 12, 12);
            path.moveTo(15, 6);
            path.lineTo(9, 12);
            path.lineTo(15, 18);
            canvas.drawPath(path, p);
        }
        else if(kind.equals("back")) {
            path.moveTo(12,4);
            path.lineTo(4,12);
            path.lineTo(12,20);
            canvas.drawPath(path,p);
            canvas.drawLine(4,12,21,12,p);
        }
        else if(kind.equals("transfer")) {
            canvas.drawLine(4,7,20,7,p);path.moveTo(16,3);path.lineTo(20,7);path.lineTo(16,11);
            canvas.drawLine(20,17,4,17,p);
            path.moveTo(8,13);
            path.lineTo(4,17);
            path.lineTo(8,21);
            canvas.drawPath(path,p);
        }
        else if(kind.equals("send")) {
            path.moveTo(3,3);
            path.lineTo(22,12);
            path.lineTo(3,21);
            path.lineTo(6,12);
            path.close();
            canvas.drawPath(path,p);
            canvas.drawLine(6,12,21,12,p);
        }
        else if(kind.equals("smile")) {
            canvas.drawCircle(12,12,9,p);
            canvas.drawPoint(9,9,p);
            canvas.drawPoint(15,9,p);
            canvas.drawArc(7,9,17,17,15,150,false,p);
        }
        else if(kind.equals("code")) {
            path.moveTo(7,6);
            path.lineTo(2,12);
            path.lineTo(7,18);
            path.moveTo(17,6);
            path.lineTo(22,12);
            path.lineTo(17,18);
            canvas.drawPath(path,p);
            canvas.drawLine(14,4,10,20,p);
        }
        else {
            path.moveTo(17,8);
            path.lineTo(8,17);
            path.cubicTo(4,21,0,16,4,12);
            path.lineTo(13,3);
            path.cubicTo(19,-3,27,5,21,11);
            path.lineTo(11,21);
            canvas.drawPath(path,p);
        }
        canvas.restore();
    }
    static void drawTransferIcon(Canvas canvas, Path path, Paint p, String kind) {
        if (kind.equals("pause")) {
            p.setStyle(Paint.Style.FILL);
            canvas.drawRoundRect(5.5f, 4.5f, 10, 19.5f, 1.5f, 1.5f, p);
            canvas.drawRoundRect(14, 4.5f, 18.5f, 19.5f, 1.5f, 1.5f, p);
            p.setStyle(Paint.Style.STROKE);
        } else if (kind.equals("play")) {
            path.moveTo(7, 5);
            path.lineTo(18, 12);
            path.lineTo(7, 19);
            path.close();
            p.setStyle(Paint.Style.FILL_AND_STROKE);
            canvas.drawPath(path, p);
            p.setStyle(Paint.Style.STROKE);
        } else {
            path.moveTo(11, 5);
            path.lineTo(5, 5);
            path.quadTo(3, 5, 3, 7);
            path.lineTo(3, 19);
            path.quadTo(3, 21, 5, 21);
            path.lineTo(17, 21);
            path.quadTo(19, 21, 19, 19);
            path.lineTo(19, 13);
            path.moveTo(14, 3);
            path.lineTo(21, 3);
            path.lineTo(21, 10);
            path.moveTo(21, 3);
            path.lineTo(10, 14);
            canvas.drawPath(path, p);
        }
    }

    @Override public boolean performClick() { super.performClick(); return true; }
    @Override public CharSequence getAccessibilityClassName() { return android.widget.Button.class.getName(); }
}
