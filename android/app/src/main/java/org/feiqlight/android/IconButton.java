package org.feiqlight.android;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

final class IconButton extends View {
    private final String kind; private final Paint p=new Paint(3); private final Path path=new Path();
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
        setContentDescription(description);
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
    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.save();
        canvas.translate(getWidth()/2f-host.dp(12),getHeight()/2f-host.dp(12));
        canvas.scale(host.dp(24)/24f,host.dp(24)/24f);
        path.reset();
        if (kind.equals("theme-auto")) {
            canvas.drawCircle(12, 12, 8.5f, p);
            p.setStyle(Paint.Style.FILL);
            canvas.drawArc(3.5f, 3.5f, 20.5f, 20.5f, -90, 180, true, p);
            p.setStyle(Paint.Style.STROKE);
        } else if (kind.equals("sun")) {
            canvas.drawCircle(12, 12, 4, p);
            for (int i = 0; i < 8; i++) {
                canvas.drawLine(12, 2.5f, 12, 5.1f, p);
                canvas.rotate(45, 12, 12);
            }
        } else if (kind.equals("moon")) {
            path.moveTo(10, 3);
            path.cubicTo(3, 5, 2, 14, 7, 18);
            path.cubicTo(12, 23, 20, 19, 21, 13);
            path.cubicTo(14, 16, 8, 10, 10, 3);
            path.close();
            canvas.drawPath(path, p);
        } else if(kind.equals("menu")) { for(int y=6;y<=18;y+=6) canvas.drawLine(3,y,21,y,p); }
        else if(kind.equals("more")) { for(int y=5;y<=19;y+=7) canvas.drawCircle(12,y,1,p); }
        else if(kind.equals("search")) { canvas.drawCircle(10,10,6,p);canvas.drawLine(14.5f,14.5f,21,21,p); }
        else if(kind.equals("close")) { canvas.drawLine(5,5,19,19,p); canvas.drawLine(19,5,5,19,p); }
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
    @Override public boolean performClick() { super.performClick(); return true; }
    @Override public CharSequence getAccessibilityClassName() { return android.widget.Button.class.getName(); }
}
