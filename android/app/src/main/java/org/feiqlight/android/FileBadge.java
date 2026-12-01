package org.feiqlight.android;

import android.content.Context;
import android.graphics.*;
import android.view.View;
import java.util.Locale;

/** 聊天文件卡片的格式图标：右上折角的文件页按格式着色并写白色扩展名，可叠加下载箭头或进度环；传输列表复用同一画法。
 *  几何按 44 单位网格换算，与 Windows Theme.DrawFilePage 一致。只按传入状态绘制，不读取文件，也不自行查询传输进度。 */
final class FileBadge extends View {
    static final int FILE=0,DOWNLOAD=1,SENDING=2,RECEIVING=3;
    private final Painter painter=new Painter();
    private final String extension;
    private int mode=-1,progress,color,ink;
    FileBadge(Context context,String name) {
        super(context);extension=extension(name);
    }
    /** 最后一个点之后的 1–4 个字母或数字，转成大写；没有扩展名、过长或含其他字符时返回空串，改画三条正文线。 */
    static String extension(String name) {
        int dot=name==null?-1:name.lastIndexOf('.');
        if(dot<0||dot==name.length()-1||name.length()-dot-1>4)return "";
        String value=name.substring(dot+1);
        for(int i=0;i<value.length();i++)if(!Character.isLetterOrDigit(value.charAt(i)))return "";
        return value.toUpperCase(Locale.ROOT);
    }
    /** 按扩展名返回 [页面底色, 文字色]：六类格式各取一个饱和色相，未归类为石板灰，白字；夜间略压暗。
     *  色值与 Windows Theme.FileKindColors 相同。 */
    static int[] kindColors(String name,boolean dark) {
        switch(extension(name)) {
            case "PNG":case "JPG":case "JPEG":case "GIF":case "WEBP":case "BMP":case "SVG":case "ICO":case "HEIC":case "AVIF":
                return new int[]{dark?0xffbe266a:0xffdb2777,Color.WHITE};
            case "MP4":case "MKV":case "WEBM":case "MOV":case "AVI":case "FLV":case "WMV":case "M4V":
                return new int[]{dark?0xff6e38ce:0xff7c3aed,Color.WHITE};
            case "MP3":case "WAV":case "FLAC":case "AAC":case "OGG":case "M4A":case "OPUS":
                return new int[]{dark?0xff117a73:0xff0f8b82,Color.WHITE};
            case "ZIP":case "RAR":case "7Z":case "TAR":case "GZ":case "BZ2":case "XZ":
                return new int[]{dark?0xffa44e0e:0xffb45309,Color.WHITE};
            case "PDF":case "DOC":case "DOCX":case "XLS":case "XLSX":case "PPT":case "PPTX":case "TXT":case "MD":case "CSV":case "JSON":case "XML":
                return new int[]{dark?0xff2458cd:0xff2563eb,Color.WHITE};
            case "APK":case "EXE":case "MSI":case "DMG":case "DEB":case "RPM":
                return new int[]{dark?0xff16723a:0xff15803d,Color.WHITE};
            default:
                return new int[]{dark?0xff546277:0xff64748b,Color.WHITE};
        }
    }
    /** 列表行使用的格式徽章 Drawable，可安全复用并随扩展名与明暗主题切换；传输中在页面上叠加进度环。 */
    static final class TileDrawable extends android.graphics.drawable.Drawable {
        private final Painter painter=new Painter();
        private final int px;
        private String ext="";
        private int fillColor,inkColor,progress=-1;
        private boolean dimmed;
        TileDrawable(int sizePx) { px=sizePx; }
        void bind(String fileName,boolean dark,boolean dimmed,int paleFill,int mutedInk) {
            bind(fileName,dark,dimmed,paleFill,mutedInk,-1);
        }
        void bind(String fileName,boolean dark,boolean dimmed,int paleFill,int mutedInk,int activeProgress) {
            String nextExt=extension(fileName);
            int[] colors=dimmed?new int[]{paleFill,mutedInk}:kindColors(fileName,dark);
            if(nextExt.equals(ext)&&colors[0]==fillColor&&colors[1]==inkColor&&activeProgress==progress&&dimmed==this.dimmed)return;
            ext=nextExt;fillColor=colors[0];inkColor=colors[1];progress=activeProgress;this.dimmed=dimmed;invalidateSelf();
        }
        @Override public int getIntrinsicWidth() { return px; }
        @Override public int getIntrinsicHeight() { return px; }
        @Override public void draw(Canvas canvas) {
            Rect b=getBounds();
            painter.draw(canvas,b.left,b.top,b.width(),b.height(),fillColor,inkColor,dimmed,progress,null,ext);
        }
        @Override public void setAlpha(int alpha) { if(painter.alpha!=alpha){painter.alpha=alpha;invalidateSelf();} }
        @Override public void setColorFilter(ColorFilter filter) { painter.setColorFilter(filter);invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
    /** 形态、进度或底色没有变化时不重绘，传输进度刷新不会带动整个气泡。 */
    void bind(int mode,int progress,int color,int ink) {
        if(mode==this.mode&&progress==this.progress&&color==this.color&&ink==this.ink)return;
        this.mode=mode;this.progress=progress;this.color=color;this.ink=ink;invalidate();
    }
    int getProgress() {return progress;}
    int mode() {return mode;}
    String extension() {return extension;}
    @Override protected void onDraw(Canvas canvas) {
        boolean moving=mode==SENDING||mode==RECEIVING;
        String glyph=mode==SENDING?"up":mode==RECEIVING?"close":mode==DOWNLOAD?"download":null;
        // 已结束的文件由调用方传入浅灰底与弱化文字色（非白字），此时补一圈细描边让浅色页面在气泡上可辨。
        painter.draw(canvas,0,0,getWidth(),getHeight(),color,ink,ink!=Color.WHITE,moving?progress:-1,glyph,extension);
    }
    /** 文件页画笔：聊天卡片与列表 Drawable 共用，几何以 44 单位网格从绘制区域换算。 */
    private static final class Painter {
        private final Paint fill=new Paint(Paint.ANTI_ALIAS_FLAG),line=new Paint(Paint.ANTI_ALIAS_FLAG),label=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path=new Path();
        private final RectF oval=new RectF();
        int alpha=255;
        Painter() {
            line.setStyle(Paint.Style.STROKE);line.setStrokeCap(Paint.Cap.ROUND);line.setStrokeJoin(Paint.Join.ROUND);
            label.setTypeface(Typeface.DEFAULT_BOLD);label.setTextAlign(Paint.Align.CENTER);
        }
        void setColorFilter(ColorFilter filter) { fill.setColorFilter(filter);line.setColorFilter(filter);label.setColorFilter(filter); }
        private void color(Paint paint,int color,int opacity) { paint.setColor(color);paint.setAlpha(Color.alpha(color)*opacity/255*alpha/255); }
        void draw(Canvas canvas,float left,float top,float width,float height,int fillColor,int ink,boolean plain,int progress,String glyph,String ext) {
            float size=Math.min(width,height);
            if(size<=0)return;
            float u=size/44f,cx=left+width/2f,y0=top+(height-size)/2f,cy=y0+25.5f*u;
            float l=cx-17*u,t=y0+u,r=cx+17*u,b=y0+43*u,radius=5*u,fold=11*u,inner=2.5f*u;
            path.reset();
            path.moveTo(l+radius,t);path.lineTo(r-fold,t);path.lineTo(r,t+fold);path.lineTo(r,b-radius);
            oval.set(r-2*radius,b-2*radius,r,b);path.arcTo(oval,0,90,false);
            path.lineTo(l+radius,b);oval.set(l,b-2*radius,l+2*radius,b);path.arcTo(oval,90,90,false);
            path.lineTo(l,t+radius);oval.set(l,t,l+2*radius,t+2*radius);path.arcTo(oval,180,90,false);
            path.close();
            color(fill,fillColor,255);canvas.drawPath(path,fill);
            if(plain){color(line,ink,56);line.setStrokeWidth(Math.max(1f,u));canvas.drawPath(path,line);}
            path.reset();
            path.moveTo(r-fold,t);path.lineTo(r-fold,t+fold-inner);
            oval.set(r-fold,t+fold-2*inner,r-fold+2*inner,t+fold);path.arcTo(oval,180,-90,false);
            path.lineTo(r,t+fold);path.close();
            color(fill,blend(ink,fillColor,plain?.22f:.30f),255);canvas.drawPath(path,fill);
            if(progress>=0) {
                float ring=13*u;line.setStrokeWidth(2.2f*u);
                color(line,ink,80);canvas.drawCircle(cx,cy,ring,line);
                color(line,ink,255);oval.set(cx-ring,cy-ring,cx+ring,cy+ring);
                canvas.drawArc(oval,-90,360f*Math.max(3,Math.min(100,progress))/100f,false,line);
            }
            if(glyph!=null) { glyph(canvas,cx,cy,(progress>=0?16:20)*u,glyph,ink);return; }
            if(!ext.isEmpty()) {
                // 基线按大写字母高度约 0.7em 对齐到内容中心；进度环内缩小字号避免压线。
                float em=(ext.length()>3?9.6f:11f)*u*(progress>=0?(ext.length()>3?.78f:.88f):1f);
                color(label,ink,255);label.setTextSize(em);
                canvas.drawText(ext,cx,cy+.35f*em,label);
            } else if(progress<0) {
                color(line,ink,plain?150:225);line.setStrokeWidth(2.2f*u);
                float x=cx-9*u;
                canvas.drawLine(x,y0+20*u,x+18*u,y0+20*u,line);
                canvas.drawLine(x,y0+26*u,x+18*u,y0+26*u,line);
                canvas.drawLine(x,y0+32*u,x+11*u,y0+32*u,line);
            }
        }
        // 24 单位网格、1.8 线宽，坐标取自 Windows Theme.Glyph 的 arrow-up / close / download。
        private void glyph(Canvas canvas,float cx,float cy,float box,String kind,int ink) {
            canvas.save();canvas.translate(cx-box/2f,cy-box/2f);canvas.scale(box/24f,box/24f);
            color(line,ink,255);line.setStrokeWidth(1.8f);path.reset();
            switch(kind) {
                case "up":path.moveTo(12,19);path.lineTo(12,5.5f);path.moveTo(6.5f,11);path.lineTo(12,5.5f);path.lineTo(17.5f,11);break;
                case "close":path.moveTo(6.5f,6.5f);path.lineTo(17.5f,17.5f);path.moveTo(17.5f,6.5f);path.lineTo(6.5f,17.5f);break;
                default:path.moveTo(12,4);path.lineTo(12,14.5f);path.moveTo(8,10.5f);path.lineTo(12,14.5f);path.lineTo(16,10.5f);path.moveTo(4,14.5f);path.lineTo(4,18.5f);path.lineTo(5.5f,20);path.lineTo(18.5f,20);path.lineTo(20,18.5f);path.lineTo(20,14.5f);
            }
            canvas.drawPath(path,line);canvas.restore();
        }
        private static int blend(int front,int back,float amount) {
            float keep=1f-amount;
            return Color.rgb((int)(Color.red(front)*amount+Color.red(back)*keep),(int)(Color.green(front)*amount+Color.green(back)*keep),(int)(Color.blue(front)*amount+Color.blue(back)*keep));
        }
    }
}
