package org.feiqlight.android;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;

final class MenuIcon extends android.graphics.drawable.Drawable {
    private final String label; private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final MainActivity host;
    private final int sizeDp;
    MenuIcon(MainActivity host,String label,int color) {
        this(host, label, color, 22);
    }
    MenuIcon(MainActivity host, String label, int color, int sizeDp) {
        this.host=host;
        this.label = iconFor(label);
        this.sizeDp = sizeDp;
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.7f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }
    static String iconFor(String label) {
        if (label.startsWith("管理失败项") || label.equals("查看待重试失败项")) return "alert";
        if (label.startsWith("拒绝") || label.equals("停止重试")) return "close";
        return switch (label) {
            case "继续全部接收", "继续接收", "接收文件", "继续当前列表中的接收", "接收", "重新接收" -> "play";
            case "暂停全部接收", "暂停排队", "暂停并保留断点", "暂停当前列表中的接收", "暂停" -> "pause";
            case "取消未完成任务", "取消当前列表中的未完成任务", "取消排队发送任务", "取消接收并清理断点",
                    "取消此文件", "取消发送", "取消剩余", "取消" -> "close";
            case "打开文件", "打开" -> "open";
            case "打开方式" -> "apps";
            case "查看所在会话" -> "chat";
            default -> label;
        };
    }

    @Override public int getIntrinsicWidth() { return host.dp(sizeDp); }
    @Override public int getIntrinsicHeight() { return host.dp(sizeDp); }
    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    @Override public void draw(Canvas c) {
        c.save();
        Rect b=getBounds();
        c.translate(b.left,b.top);
        c.scale(b.width()/24f,b.height()/24f);
        Path p=new Path();
        if (label.equals("play") || label.equals("pause") || label.equals("open")) {
            IconButton.drawTransferIcon(c, p, paint, label);
        } else if (label.equals("alert")) {
            c.drawCircle(12, 12, 9, paint);
            c.drawLine(12, 7, 12, 13, paint);
            c.drawPoint(12, 17, paint);
        } else if (label.equals("apps")) {
            for (int x : new int[]{3, 14}) {
                for (int y : new int[]{3, 14}) c.drawRoundRect(x, y, x + 7, y + 7, 1.5f, 1.5f, paint);
            }
        } else if (label.equals("chat")) {
            p.moveTo(6, 4);
            p.lineTo(18, 4);
            p.quadTo(21, 4, 21, 7);
            p.lineTo(21, 15);
            p.quadTo(21, 18, 18, 18);
            p.lineTo(11, 18);
            p.lineTo(5, 21);
            p.lineTo(5, 18);
            p.quadTo(3, 17, 3, 15);
            p.lineTo(3, 7);
            p.quadTo(3, 4, 6, 4);
            c.drawPath(p, paint);
        } else if (label.equals("chevron-down")) {
            p.moveTo(6, 9);
            p.lineTo(12, 15);
            p.lineTo(18, 9);
            c.drawPath(p, paint);
        }
        else if(label.equals("搜索")) {
            c.drawCircle(10.5f,10.5f,6.5f,paint);
            c.drawLine(15.5f,15.5f,20.5f,20.5f,paint);
        }
        else if (label.equals("transfer") || label.contains("传输任务")) {
            c.drawLine(4,7,20,7,paint);
            p.moveTo(16,3);
            p.lineTo(20,7);
            p.lineTo(16,11);
            c.drawLine(20,17,4,17,paint);
            p.moveTo(8,13);
            p.lineTo(4,17);
            p.lineTo(8,21);
            c.drawPath(p,paint);
        }
        else if(label.contains("临时浏览器")) {
            c.rotate(-45,12,12);
            c.drawRoundRect(2.5f,8.8f,13,15.2f,3.2f,3.2f,paint);
            c.drawRoundRect(11,8.8f,21.5f,15.2f,3.2f,3.2f,paint);
        }
        else if(label.contains("剪贴板")) {
            c.drawRoundRect(5,5,19,21.5f,2,2,paint);
            c.drawRoundRect(9,2.8f,15,7,1.2f,1.2f,paint);
            c.drawLine(9,12,15,12,paint);
            c.drawLine(9,16,15,16,paint);
        }
        else if(label.startsWith("复制")) {
            c.drawRoundRect(8,8,20,21,2,2,paint);
            p.moveTo(5,16);
            p.lineTo(3,16);
            p.lineTo(3,3);
            p.lineTo(15,3);
            p.lineTo(15,5);
            c.drawPath(p,paint);
        }
        else if(label.contains("转发")||label.contains("分享")) {
            p.moveTo(3,4);
            p.lineTo(21,12);
            p.lineTo(3,20);
            p.lineTo(6,12);
            p.close();
            c.drawPath(p,paint);
            c.drawLine(6,12,21,12,paint);
        }
        else if(label.contains("引用")) {
            for(float x:new float[]{4,13}){c.drawRect(x,5,x+6,11,paint);p.moveTo(x+6,11);p.cubicTo(x+6,16,x+3,18,x,18);c.drawPath(p,paint);p.reset();}
        }
        else if(label.contains("多选")||label.contains("选择多条")) {
            c.drawCircle(12,12,9,paint);p.moveTo(7,12);p.lineTo(10.5f,15.5f);p.lineTo(17,8.5f);c.drawPath(p,paint);
        }
        else if (label.equals("filter")) {
            p.moveTo(3, 4);
            p.lineTo(21, 4);
            p.lineTo(14, 13);
            p.lineTo(14, 18);
            p.lineTo(10, 21);
            p.lineTo(10, 13);
            p.close();
            c.drawPath(p, paint);
        }
        else if (label.equals("cache")) {
            p.moveTo(12, 3);
            p.lineTo(21, 8);
            p.lineTo(12, 13);
            p.lineTo(3, 8);
            p.close();
            p.moveTo(3, 12.5f);
            p.lineTo(12, 17.5f);
            p.lineTo(21, 12.5f);
            p.moveTo(3, 17);
            p.lineTo(12, 22);
            p.lineTo(21, 17);
            c.drawPath(p, paint);
        }
        else if (label.equals("trash") || label.startsWith("删除")) {
            c.drawLine(4,6.5f,20,6.5f,paint);p.moveTo(9,6.5f);p.lineTo(9,3.5f);p.lineTo(15,3.5f);p.lineTo(15,6.5f);
            p.moveTo(6,6.5f);p.lineTo(7,21);p.lineTo(17,21);p.lineTo(18,6.5f);c.drawPath(p,paint);
            c.drawLine(10,10,10,17,paint);c.drawLine(14,10,14,17,paint);
        }
        else if(label.contains("目录")||label.contains("位置")||label.contains("共享")||label.contains("文件夹")) {
            p.moveTo(3,6);
            p.lineTo(9,6);
            p.lineTo(11,9);
            p.lineTo(21,9);
            p.lineTo(21,20);
            p.lineTo(3,20);
            p.close();
            c.drawPath(p,paint);
        }
        else if(label.contains("Windows")){
            c.drawRoundRect(3,4,21,17,2,2,paint);
            c.drawLine(12,17,12,21,paint);
            c.drawLine(8,21,16,21,paint);
        }
        else if (label.equals("refresh") || label.contains("刷新") || label.contains("重试")
                || label.equals("重新发送") || label.equals("继续剩余")) {
            c.drawArc(4.5f, 4.5f, 19.5f, 19.5f, 35f, 285f, false, paint);
            p.moveTo(19.6f, 4.4f);
            p.lineTo(19.4f, 8.9f);
            p.lineTo(15.0f, 8.6f);
            c.drawPath(p, paint);
        }
        else if(label.contains("备注")){
            p.moveTo(4,17);
            p.lineTo(16,5);
            p.lineTo(20,9);
            p.lineTo(8,21);
            p.lineTo(3,22);
            p.close();
            c.drawPath(p,paint);
        }
        else if(label.contains("置顶")){
            p.moveTo(9,3.5f);
            p.lineTo(15,3.5f);
            p.lineTo(14.2f,9.6f);
            p.lineTo(17.5f,13.6f);
            p.lineTo(6.5f,13.6f);
            p.lineTo(9.8f,9.6f);
            p.close();
            c.drawPath(p,paint);
            c.drawLine(12,13.6f,12,20.5f,paint);
        }
        else if (label.equals("联系人")) {
            c.drawCircle(12, 7.5f, 4, paint);
            p.moveTo(4, 20);
            p.cubicTo(4, 12, 20, 12, 20, 20);
            c.drawPath(p, paint);
        }
        else if (label.equals("主题模式")) {
            p.moveTo(12, 21);
            p.cubicTo(7, 21, 3, 17, 3, 12);
            p.cubicTo(3, 7, 7, 3, 12, 3);
            p.cubicTo(17, 3, 21, 6.5f, 21, 11);
            p.cubicTo(21, 15, 18, 15, 15.5f, 15);
            p.cubicTo(12, 15, 17, 21, 12, 21);
            c.drawPath(p, paint);
            paint.setStyle(Paint.Style.FILL);
            c.drawCircle(7.4f, 12, 1.2f, paint);
            c.drawCircle(10, 8, 1.2f, paint);
            c.drawCircle(15, 8, 1.2f, paint);
            paint.setStyle(Paint.Style.STROKE);
        }
        else if(label.contains("设置")) {
            c.drawCircle(12,12,7,paint);
            c.drawCircle(12,12,3,paint);
            for(int i=0;i<8;i++){
                double a=i*Math.PI/4;
                c.drawLine(12+(float)Math.cos(a)*8,12+(float)Math.sin(a)*8,12+(float)Math.cos(a)*10,
                        12+(float)Math.sin(a)*10,paint);
            }
        }
        else if(label.contains("添加")) { c.drawLine(12,4,12,20,paint);c.drawLine(4,12,20,12,paint); }
        else if(label.contains("连接")||label.equals("断开")) {
            c.drawArc(4,4,20,20,-50,280,false,paint);
            c.drawLine(12,2,12,12,paint);
        }
        else if (label.equals("close")) {
            c.drawLine(5,5,19,19,paint);
            c.drawLine(5,19,19,5,paint);
        }
        else if (label.equals("info") || label.equals("关于")) {
            c.drawCircle(12,12,9,paint);
            c.drawLine(12,11,12,17,paint);
            c.drawPoint(12,7,paint);
        }
        else { c.drawRoundRect(5,3,19,21,2,2,paint);c.drawLine(9,11,15,11,paint);c.drawLine(9,16,15,16,paint); }
        c.restore();
    }
}
