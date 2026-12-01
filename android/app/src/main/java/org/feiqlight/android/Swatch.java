package org.feiqlight.android;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.Layout;
import android.widget.TextView;

/**
 * 设置页色块：画在居中文字左侧，与 Windows Theme.DrawSwatch 同一画法。
 * 主题色为纯色圆点，预设为斜分圆点（左上取背景、右下取强调色），选中时叠加白色勾选。
 * 控件需把 reserve() 计入左内边距，色块与文字作为一组居中，文字过长时色块停在原内边距处。
 */
final class Swatch {
    private final Paint fill=new Paint(Paint.ANTI_ALIAS_FLAG), edge=new Paint(Paint.ANTI_ALIAS_FLAG),
            mark=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path tick=new Path();
    private final RectF oval=new RectF();
    private final float size, gap;
    private int accent=Color.GRAY, base, edgeColor;
    private boolean split;

    Swatch(float size,float gap) {
        this.size=size;
        this.gap=gap;
        edge.setStyle(Paint.Style.STROKE);
        mark.setStyle(Paint.Style.STROKE);
        mark.setColor(Color.WHITE);
        mark.setStrokeCap(Paint.Cap.ROUND);
        mark.setStrokeJoin(Paint.Join.ROUND);
    }

    int reserve() {return Math.round(size+gap);}

    Swatch accent(int color) {accent=color;split=false;return this;}

    Swatch split(int baseColor,int accentColor) {base=baseColor;accent=accentColor;split=true;return this;}

    Swatch edge(int color) {edgeColor=color;return this;}

    void draw(Canvas canvas,TextView view,boolean marked) {
        Layout layout=view.getLayout();
        if(layout==null||layout.getLineCount()==0)return;
        float lineLeft=Float.MAX_VALUE;
        for(int i=0;i<layout.getLineCount();i++)lineLeft=Math.min(lineLeft,layout.getLineLeft(i));
        float left=view.getCompoundPaddingLeft()+Math.max(0,lineLeft)-gap-size;
        float top=view.getCompoundPaddingTop(), bottom=view.getHeight()-view.getCompoundPaddingBottom();
        float r=size/2f, cx=left+r, cy=(top+bottom)/2f;
        oval.set(cx-r,cy-r,cx+r,cy+r);
        fill.setColor(split?base:accent);
        canvas.drawCircle(cx,cy,r,fill);
        // 斜分线从右上到左下经过圆心，右下半圆取强调色；不用 clipPath，避免硬件加速下锯齿。
        if(split){fill.setColor(accent);canvas.drawArc(oval,-45,180,true,fill);}
        float stroke=Math.max(1f,size/16f);
        edge.setStrokeWidth(stroke);
        edge.setColor(edgeColor);
        if(Color.alpha(edgeColor)>0)canvas.drawCircle(cx,cy,r-stroke/2f,edge);
        if(!marked)return;
        mark.setStrokeWidth(size*1.8f/16f);
        tick.reset();
        tick.moveTo(oval.left+size*.28f,oval.top+size*.52f);
        tick.lineTo(oval.left+size*.44f,oval.top+size*.68f);
        tick.lineTo(oval.left+size*.72f,oval.top+size*.36f);
        canvas.drawPath(tick,mark);
    }
}
