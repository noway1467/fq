package org.feiqlight.android;

import android.content.Context;
import android.graphics.*;
import android.view.View;
import java.util.Locale;

/** 聊天文件卡片的圆角方形图标，与传输列表使用相同格式配色：扩展名、下载箭头、进度环。
 *  只按传入状态绘制，不读取文件，也不自行查询传输进度。 */
final class FileBadge extends View {
    static final int FILE=0,DOWNLOAD=1,SENDING=2,RECEIVING=3;
    private final Paint fill=new Paint(Paint.ANTI_ALIAS_FLAG),line=new Paint(Paint.ANTI_ALIAS_FLAG),label=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path=new Path();
    private final String extension;
    private int mode=-1,progress,color,ink;
    FileBadge(Context context,String name) {
        super(context);extension=extension(name);
        line.setStyle(Paint.Style.STROKE);line.setStrokeCap(Paint.Cap.ROUND);line.setStrokeJoin(Paint.Join.ROUND);
        label.setTypeface(Typeface.DEFAULT_BOLD);label.setTextAlign(Paint.Align.CENTER);
    }
    /** 最后一个点之后的 1–4 个字母或数字，转成大写；没有扩展名、过长或含其他字符时返回空串，改画通用文件图标。 */
    static String extension(String name) {
        int dot=name==null?-1:name.lastIndexOf('.');
        if(dot<0||dot==name.length()-1||name.length()-dot-1>4)return "";
        String value=name.substring(dot+1);
        for(int i=0;i<value.length();i++)if(!Character.isLetterOrDigit(value.charAt(i)))return "";
        return value.toUpperCase(Locale.ROOT);
    }
    /** 按扩展名返回格式配色 [浅/深底色, 浅/深前景色]，与 Windows Theme.DrawFileBadge 及网页端保持一致。 */
    static int[] kindColors(String name,boolean dark,int fallbackFill,int fallbackInk) {
        String ext=extension(name);
        switch(ext) {
            case "PNG":case "JPG":case "JPEG":case "GIF":case "WEBP":case "BMP":case "SVG":case "ICO":case "HEIC":case "AVIF":
                return dark?new int[]{0xff3d1a2c,0xfff9a8d4}:new int[]{0xfffce7f3,0xffbe185d};
            case "MP4":case "MKV":case "WEBM":case "MOV":case "AVI":case "FLV":case "WMV":case "M4V":
                return dark?new int[]{0xff2b2145,0xffc4b5fd}:new int[]{0xffede9fe,0xff6d28d9};
            case "MP3":case "WAV":case "FLAC":case "AAC":case "OGG":case "M4A":case "OPUS":
                return dark?new int[]{0xff123529,0xff6ee7b7}:new int[]{0xffd1fae5,0xff047857};
            case "ZIP":case "RAR":case "7Z":case "TAR":case "GZ":case "BZ2":case "XZ":
                return dark?new int[]{0xff3c2211,0xfffdba74}:new int[]{0xffffedd5,0xffc2410c};
            case "PDF":case "DOC":case "DOCX":case "XLS":case "XLSX":case "PPT":case "PPTX":case "TXT":case "MD":case "CSV":case "JSON":case "XML":
                return dark?new int[]{0xff153144,0xff7dd3fc}:new int[]{0xffe0f2fe,0xff0369a1};
            case "APK":case "EXE":case "MSI":case "DMG":case "DEB":case "RPM":
                return dark?new int[]{0xff163322,0xff86efac}:new int[]{0xffdcfce7,0xff15803d};
            default:
                return new int[]{fallbackFill,fallbackInk};
        }
    }
    /** 列表行使用的圆角方形格式徽章 Drawable，可安全复用并随扩展名与明暗主题切换。 */
    static final class TileDrawable extends android.graphics.drawable.Drawable {
        private final Paint fill=new Paint(Paint.ANTI_ALIAS_FLAG),stroke=new Paint(Paint.ANTI_ALIAS_FLAG),text=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path=new Path();
        private final RectF rect=new RectF();
        private final int px;
        private String ext="";
        private int fillColor,inkColor,progress=-1;
        TileDrawable(int sizePx) {
            px=sizePx;
            stroke.setStyle(Paint.Style.STROKE);stroke.setStrokeCap(Paint.Cap.ROUND);stroke.setStrokeJoin(Paint.Join.ROUND);
            text.setTypeface(Typeface.DEFAULT_BOLD);text.setTextAlign(Paint.Align.CENTER);
        }
        void bind(String fileName,boolean dark,boolean dimmed,int paleFill,int mutedInk,int fallbackFill,int fallbackInk) {
            bind(fileName,dark,dimmed,paleFill,mutedInk,fallbackFill,fallbackInk,-1);
        }
        void bind(String fileName,boolean dark,boolean dimmed,int paleFill,int mutedInk,int fallbackFill,int fallbackInk,int activeProgress) {
            String nextExt=extension(fileName);
            int[] colors=dimmed?new int[]{paleFill,mutedInk}:kindColors(fileName,dark,fallbackFill,fallbackInk);
            if(nextExt.equals(ext)&&colors[0]==fillColor&&colors[1]==inkColor&&activeProgress==progress)return;
            ext=nextExt;fillColor=colors[0];inkColor=colors[1];progress=activeProgress;invalidateSelf();
        }
        @Override public int getIntrinsicWidth() { return px; }
        @Override public int getIntrinsicHeight() { return px; }
        @Override public void draw(Canvas canvas) {
            Rect b=getBounds();
            float w=b.width(),h=b.height(),size=Math.min(w,h);
            if(size<=0)return;
            rect.set(b.left,b.top,b.right,b.bottom);
            float unit=size/44f;
            rect.inset(unit/2f,unit/2f);
            float radius=size*0.24f;
            fill.setColor(fillColor);
            canvas.drawRoundRect(rect,radius,radius,fill);
            stroke.setColor(inkColor);stroke.setAlpha(64);stroke.setStrokeWidth(unit);
            canvas.drawRoundRect(rect,radius,radius,stroke);
            if(progress>=0)drawProgress(canvas,stroke,rect.centerX(),rect.centerY(),size,unit,progress);
            stroke.setAlpha(255);
            if(!ext.isEmpty()) {
                text.setColor(inkColor);
                text.setTextSize(size*(ext.length()>3?0.235f:0.275f));
                Paint.FontMetrics fm=text.getFontMetrics();
                canvas.drawText(ext,rect.centerX(),rect.centerY()-(fm.ascent+fm.descent)/2f,text);
            } else {
                canvas.save();
                float box=size*0.54f;
                canvas.translate(rect.centerX()-box/2f,rect.centerY()-box/2f);
                canvas.scale(box/24f,box/24f);
                stroke.setColor(inkColor);stroke.setStrokeWidth(1.9f);
                path.reset();
                path.moveTo(13.5f,3);path.lineTo(7,3);path.lineTo(5.5f,4.5f);path.lineTo(5.5f,19.5f);path.lineTo(7,21);path.lineTo(17,21);path.lineTo(18.5f,19.5f);path.lineTo(18.5f,8);path.lineTo(13.5f,3);path.lineTo(13.5f,8);path.lineTo(18.5f,8);
                canvas.drawPath(path,stroke);
                canvas.restore();
            }
        }
        @Override public void setAlpha(int alpha) { fill.setAlpha(alpha);stroke.setAlpha(alpha);text.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { fill.setColorFilter(filter);stroke.setColorFilter(filter);text.setColorFilter(filter); }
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
    private static void drawProgress(Canvas canvas,Paint line,float cx,float cy,float size,float unit,int percent) {
        float radius=size/2f-5*unit;line.setStrokeWidth(2.2f*unit);
        line.setAlpha(72);canvas.drawCircle(cx,cy,radius,line);
        line.setAlpha(255);canvas.drawArc(cx-radius,cy-radius,cx+radius,cy+radius,-90,360f*Math.max(2,Math.min(100,percent))/100f,false,line);
    }
    @Override protected void onDraw(Canvas canvas) {
        float size=Math.min(getWidth(),getHeight()),cx=getWidth()/2f,cy=getHeight()/2f,unit=size/44f;
        if(size<=0)return;
        float inset=unit/2f;
        fill.setColor(color);
        canvas.drawRoundRect(cx-size/2f+inset,cy-size/2f+inset,cx+size/2f-inset,cy+size/2f-inset,10*unit,10*unit,fill);
        line.setColor(ink);line.setAlpha(64);line.setStrokeWidth(unit);
        canvas.drawRoundRect(cx-size/2f+inset,cy-size/2f+inset,cx+size/2f-inset,cy+size/2f-inset,10*unit,10*unit,line);
        line.setAlpha(255);label.setColor(ink);
        if(mode==SENDING||mode==RECEIVING) {
            drawProgress(canvas,line,cx,cy,size,unit,progress);
            glyph(canvas,cx,cy,16*unit,mode==SENDING?"up":"close");
        } else if(mode==DOWNLOAD)glyph(canvas,cx,cy,22*unit,"download");
        else if(!extension.isEmpty()) {
            label.setTextSize((extension.length()>3?10f:11.5f)*unit);Paint.FontMetrics metrics=label.getFontMetrics();
            canvas.drawText(extension,cx,cy-(metrics.ascent+metrics.descent)/2f,label);
        } else glyph(canvas,cx,cy,20*unit,"file");
    }
    // 24 单位网格、1.8 线宽，坐标取自 Windows Theme.Glyph 的 arrow-up / close / download / file。
    private void glyph(Canvas canvas,float cx,float cy,float box,String kind) {
        canvas.save();canvas.translate(cx-box/2f,cy-box/2f);canvas.scale(box/24f,box/24f);line.setAlpha(255);line.setStrokeWidth(1.8f);path.reset();
        switch(kind) {
            case "up":path.moveTo(12,19);path.lineTo(12,5.5f);path.moveTo(6.5f,11);path.lineTo(12,5.5f);path.lineTo(17.5f,11);break;
            case "close":path.moveTo(6.5f,6.5f);path.lineTo(17.5f,17.5f);path.moveTo(17.5f,6.5f);path.lineTo(6.5f,17.5f);break;
            case "download":path.moveTo(12,4);path.lineTo(12,14.5f);path.moveTo(8,10.5f);path.lineTo(12,14.5f);path.lineTo(16,10.5f);path.moveTo(4,14.5f);path.lineTo(4,18.5f);path.lineTo(5.5f,20);path.lineTo(18.5f,20);path.lineTo(20,18.5f);path.lineTo(20,14.5f);break;
            default:path.moveTo(13.5f,3);path.lineTo(7,3);path.lineTo(5.5f,4.5f);path.lineTo(5.5f,19.5f);path.lineTo(7,21);path.lineTo(17,21);path.lineTo(18.5f,19.5f);path.lineTo(18.5f,8);path.lineTo(13.5f,3);path.lineTo(13.5f,8);path.lineTo(18.5f,8);
        }
        canvas.drawPath(path,line);canvas.restore();
    }
}
