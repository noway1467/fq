package org.feiqlight.android;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.*;

/** 有界后台解码；不读取网络地址、不自动播放，视图销毁后不回写。 */
final class MediaPreview {
    private final Activity activity;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), runnable -> {
                Thread thread = new Thread(runnable, "media-preview");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy()) {
        @Override protected void beforeExecute(Thread thread, Runnable task) {
            // 取走任务就有了队列空位，全屏看图等共用线程的任务也能唤醒聊天预览。
            main.post(MediaPreview.this::dispatchPending);
        }
    };
    private static final int CHAT_PREVIEW_LIMIT = 24;
    private final LinkedHashSet<Thumbnail> recent = new LinkedHashSet<>();
    private final LinkedHashSet<Thumbnail> pending = new LinkedHashSet<>();
    private boolean closed;
    MediaPreview(Activity activity) { this.activity=activity; }
    boolean submitTaskPreview(Runnable request) {
        if (closed || worker.getQueue().remainingCapacity() <= 1) return false;
        worker.execute(request);
        return true;
    }

    boolean cancelTaskPreview(Runnable request) {
        return worker.remove(request);
    }
    static boolean supported(String name) { String mime=ReceivedStorage.mime(name); return mime.startsWith("image/")||mime.startsWith("video/"); }
    static boolean video(String name) { return ReceivedStorage.mime(name).startsWith("video/"); }
    static Bitmap image(Context context,Uri uri,int edge) throws IOException {
        BitmapFactory.Options o=new BitmapFactory.Options(); o.inJustDecodeBounds=true;
        try(InputStream in=context.getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(in,null,o); }
        if(o.outWidth<=0||o.outHeight<=0||(long)o.outWidth*o.outHeight>100000000) throw new IOException("图片尺寸过大或格式不支持");
        o.inJustDecodeBounds=false; o.inSampleSize=1; while(Math.max(o.outWidth,o.outHeight)/o.inSampleSize>edge) o.inSampleSize*=2;
        int orientation="image/jpeg".equals(o.outMimeType)?orientation(context,uri):1;
        try(InputStream in=context.getContentResolver().openInputStream(uri)) { Bitmap bitmap=BitmapFactory.decodeStream(in,null,o); if(bitmap==null) throw new IOException("无法解码图片"); return upright(bitmap,orientation); }
    }

    @SuppressWarnings("deprecation")
    static Bitmap image(Context context, Uri uri, int width, int height) throws IOException {
        int[] target = previewSize(width, height);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(input, null, options);
        }
        if (options.outWidth <= 0 || options.outHeight <= 0
                || (long) options.outWidth * options.outHeight > 100000000) {
            throw new IOException("图片尺寸过大或格式不支持");
        }
        int rotation = "image/jpeg".equals(options.outMimeType) ? orientation(context, uri) : 1;
        int rawWidth = rotation >= 5 && rotation <= 8 ? target[1] : target[0];
        int rawHeight = rotation >= 5 && rotation <= 8 ? target[0] : target[1];
        Rect region = centerCrop(options.outWidth, options.outHeight, rawWidth, rawHeight);
        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        while (region.width() / (options.inSampleSize * 2) >= rawWidth
                && region.height() / (options.inSampleSize * 2) >= rawHeight) {
            options.inSampleSize *= 2;
        }
        Bitmap bitmap;
        BitmapRegionDecoder decoder = null;
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            decoder = BitmapRegionDecoder.newInstance(input, false);
            if (decoder == null) throw new IOException("图片格式不支持区域解码");
            bitmap = decoder.decodeRegion(region, options);
            if (bitmap == null) throw new IOException("无法解码图片");
        } catch (IOException unsupportedRegion) {
            // GIF 等格式没有区域解码；回退仍限制整图采样后的像素，避免长图耗尽内存。
            while ((long) (options.outWidth / options.inSampleSize)
                    * (options.outHeight / options.inSampleSize) > 4194304
                    || Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 8192) {
                options.inSampleSize *= 2;
            }
            try (InputStream input = context.getContentResolver().openInputStream(uri)) {
                bitmap = BitmapFactory.decodeStream(input, null, options);
            }
            if (bitmap == null) throw new IOException("无法解码图片", unsupportedRegion);
        } finally {
            if (decoder != null) decoder.recycle();
        }
        return fitThumbnail(upright(bitmap, rotation), target[0], target[1]);
    }

    private static int[] previewSize(int width, int height) {
        double scale = Math.min(1, 1536.0 / Math.max(width, height));
        scale = Math.min(scale, Math.sqrt(1048576.0 / width / height));
        return new int[]{Math.max(1, (int) (width * scale)), Math.max(1, (int) (height * scale))};
    }

    private static Rect centerCrop(int width, int height, int targetWidth, int targetHeight) {
        double ratio = (double) targetWidth / targetHeight;
        int croppedWidth = width;
        int croppedHeight = height;
        if ((double) width / height > ratio) croppedWidth = Math.max(1, (int) Math.round(height * ratio));
        else croppedHeight = Math.max(1, (int) Math.round(width / ratio));
        int left = (width - croppedWidth) / 2;
        int top = (height - croppedHeight) / 2;
        return new Rect(left, top, left + croppedWidth, top + croppedHeight);
    }

    private static Bitmap fitThumbnail(Bitmap bitmap, int width, int height) {
        Rect region = centerCrop(bitmap.getWidth(), bitmap.getHeight(), width, height);
        if (region.width() != bitmap.getWidth() || region.height() != bitmap.getHeight()) {
            Bitmap cropped = Bitmap.createBitmap(bitmap, region.left, region.top, region.width(), region.height());
            if (cropped != bitmap) bitmap.recycle();
            bitmap = cropped;
        }
        double scale = Math.min(1, Math.min((double) width / bitmap.getWidth(), (double) height / bitmap.getHeight()));
        if (scale >= 1) return bitmap;
        Bitmap result = Bitmap.createScaledBitmap(bitmap,
                Math.max(1, (int) (bitmap.getWidth() * scale)),
                Math.max(1, (int) (bitmap.getHeight() * scale)), true);
        if (result != bitmap) bitmap.recycle();
        return result;
    }

    static Bitmap videoThumbnail(MediaMetadataRetriever retriever, int width, int height) {
        int[] target = previewSize(width, height);
        Bitmap bitmap;
        if (Build.VERSION.SDK_INT >= 27) {
            String rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            int sourceWidth = rawWidth == null ? 0 : Integer.parseInt(rawWidth);
            int sourceHeight = rawHeight == null ? 0 : Integer.parseInt(rawHeight);
            String rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if ("90".equals(rotation) || "270".equals(rotation)) {
                int previousWidth = sourceWidth;
                sourceWidth = sourceHeight;
                sourceHeight = previousWidth;
            }
            int requestWidth = target[0] * 2;
            int requestHeight = target[1] * 2;
            if (sourceWidth > 0 && sourceHeight > 0) {
                double scale = Math.min(1, Math.max((double) target[0] / sourceWidth,
                        (double) target[1] / sourceHeight));
                scale = Math.min(scale, 4096.0 / Math.max(sourceWidth, sourceHeight));
                scale = Math.min(scale, Math.sqrt(4194304.0 / sourceWidth / sourceHeight));
                requestWidth = Math.max(1, (int) Math.ceil(sourceWidth * scale));
                requestHeight = Math.max(1, (int) Math.ceil(sourceHeight * scale));
            }
            bitmap = retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    requestWidth, requestHeight);
        } else {
            String rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            if (rawWidth == null || rawHeight == null
                    || (long) Integer.parseInt(rawWidth) * Integer.parseInt(rawHeight) > 8294400) return null;
            bitmap = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
        }
        return bitmap == null ? null : fitThumbnail(bitmap, target[0], target[1]);
    }
    /** 只读文件头，得到按 EXIF 方向校正后的宽高，供后台快照预先确定预览框比例；不可读或不是图片返回 null。 */
    static int[] bounds(Context context,Uri uri) {
        BitmapFactory.Options o=new BitmapFactory.Options(); o.inJustDecodeBounds=true;
        try(InputStream in=context.getContentResolver().openInputStream(uri)) { if(in==null) return null; BitmapFactory.decodeStream(in,null,o); }
        catch(IOException|RuntimeException e) { return null; }
        if(o.outWidth<=0||o.outHeight<=0||(long)o.outWidth*o.outHeight>100000000) return null;
        int orientation="image/jpeg".equals(o.outMimeType)?orientation(context,uri):1;
        return orientation>=5&&orientation<=8?new int[]{o.outHeight,o.outWidth}:new int[]{o.outWidth,o.outHeight};
    }
    /** 只对 JPEG 读取 EXIF；相机照片的旋转和镜像同时用于尺寸与解码，避免预览框和实际图像方向不一致。 */
    private static int orientation(Context context,Uri uri) {
        try(InputStream in=context.getContentResolver().openInputStream(uri)) {
            if(in==null) return 1;
            return new android.media.ExifInterface(in).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,1);
        } catch(IOException|RuntimeException|OutOfMemoryError|StackOverflowError e) { return 1; }
    }
    static Bitmap upright(Bitmap bitmap,int orientation) {
        Matrix matrix=new Matrix();
        switch(orientation) {
            case 2:matrix.setScale(-1,1);break;
            case 3:matrix.setRotate(180);break;
            case 4:matrix.setScale(1,-1);break;
            case 5:matrix.setRotate(90);matrix.postScale(-1,1);break;
            case 6:matrix.setRotate(90);break;
            case 7:matrix.setRotate(270);matrix.postScale(-1,1);break;
            case 8:matrix.setRotate(270);break;
            default:return bitmap;
        }
        Bitmap turned=Bitmap.createBitmap(bitmap,0,0,bitmap.getWidth(),bitmap.getHeight(),matrix,true);
        if(turned!=bitmap) bitmap.recycle();
        return turned;
    }
    /** 预览框外观：像素尺寸、四角圆角（左上、右上、右下、左下）、占位底色、占位文字色与发丝描边色。 */
    static final class Look {
        final int width,height,fill,ink,edge; final float[] corners;
        Look(int width,int height,float[] corners,int fill,int ink,int edge) { this.width=width;this.height=height;this.corners=corners;this.fill=fill;this.ink=ink;this.edge=edge; }
    }
    /** 圆角铺满裁切的预览图。用 BitmapShader 画圆角路径，软件画布与硬件画布都有抗锯齿边缘；
     *  视频叠加播放标记与时长，传输中叠加居中进度环。 */
    static class Picture extends ImageView {
        private final Paint image=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG),fill=new Paint(Paint.ANTI_ALIAS_FLAG),rim=new Paint(Paint.ANTI_ALIAS_FLAG),scrim=new Paint(Paint.ANTI_ALIAS_FLAG),mark=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path shape=new Path(),glyph=new Path();
        private final Matrix matrix=new Matrix();
        private final float[] radii=new float[8];
        private Bitmap bitmap; private String play; private int progress=-1;
        private int badgeBand;
        void reserveBadges(int band){badgeBand=band;}
        Picture(Context context,Look look) {
            super(context);
            for(int i=0;i<4;i++) radii[i*2]=radii[i*2+1]=look.corners[i];
            fill.setColor(look.fill); scrim.setColor(0x73000000); mark.setColor(Color.WHITE); mark.setStrokeCap(Paint.Cap.ROUND);
            rim.setStyle(Paint.Style.STROKE); rim.setStrokeWidth(Math.max(1,getResources().getDisplayMetrics().density)); rim.setColor(look.edge);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        @Override public void setImageBitmap(Bitmap value) {
            bitmap=value; image.setShader(value==null?null:new BitmapShader(value,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP));
            super.setImageBitmap(value); fit(); invalidate();
        }
        /** 视频预览就绪后显示居中播放标记；时长为空串时只画标记。 */
        void play(String length) { play=length; invalidate(); }
        /** 0–100 显示居中进度环，负数隐藏。 */
        void progress(int percent) { if(progress!=percent) { progress=percent; invalidate(); } }
        int progress() { return progress; }
        @Override protected void onSizeChanged(int w,int h,int oldw,int oldh) { super.onSizeChanged(w,h,oldw,oldh); shape.reset(); shape.addRoundRect(0,0,w,h,radii,Path.Direction.CW); fit(); }
        private void fit() {
            if(bitmap==null||getWidth()==0||getHeight()==0) return;
            float scale=Math.max((float)getWidth()/bitmap.getWidth(),(float)getHeight()/bitmap.getHeight());
            matrix.setScale(scale,scale); matrix.postTranslate((getWidth()-bitmap.getWidth()*scale)/2f,(getHeight()-bitmap.getHeight()*scale)/2f); image.getShader().setLocalMatrix(matrix);
        }
        @Override protected void onDraw(Canvas canvas) {
            canvas.drawPath(shape,fill);
            boolean ready=bitmap!=null&&!bitmap.isRecycled();
            if(ready) canvas.drawPath(shape,image);
            // 半像素在外、半像素在内的发丝描边：浅色图片不会和浅色气泡糊成一片。
            canvas.drawPath(shape,rim);
            float unit=getResources().getDisplayMetrics().density,cx=getWidth()/2f,cy=getHeight()/2f,radius=Math.min(22*unit,Math.min(getWidth(),getHeight())/2f-4*unit);
            if(badgeBand>0)radius=Math.min(radius,cy-badgeBand-2*unit);
            if(radius<=0) return;
            if(progress>=0) {
                canvas.drawCircle(cx,cy,radius,scrim);
                float ring=radius-6*unit; mark.setStyle(Paint.Style.STROKE); mark.setStrokeWidth(2.4f*unit);
                mark.setAlpha(80); canvas.drawCircle(cx,cy,ring,mark);
                mark.setAlpha(255); canvas.drawArc(cx-ring,cy-ring,cx+ring,cy+ring,-90,360f*Math.max(2,Math.min(100,progress))/100f,false,mark);
            } else if(play!=null&&ready) {
                canvas.drawCircle(cx,cy,radius,scrim);
                float half=radius*.4f; glyph.reset(); glyph.moveTo(cx-half*.75f,cy-half); glyph.lineTo(cx+half,cy); glyph.lineTo(cx-half*.75f,cy+half); glyph.close();
                mark.setStyle(Paint.Style.FILL); mark.setAlpha(255); canvas.drawPath(glyph,mark);
            }
            if(play!=null&&!play.isEmpty()&&ready) {
                mark.setStyle(Paint.Style.FILL); mark.setAlpha(255); mark.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,11,getResources().getDisplayMetrics()));
                if(badgeBand>0){float available=Math.max(1,getWidth()*2f/5-22*unit),measured=mark.measureText(play);if(measured>available)mark.setTextSize(mark.getTextSize()*available/measured);}
                Paint.FontMetrics metrics=mark.getFontMetrics(); float height=metrics.descent-metrics.ascent+4*unit,width=mark.measureText(play)+14*unit,left=6*unit,bottom=getHeight()-6*unit;
                canvas.drawRoundRect(left,bottom-height,left+width,bottom,height/2f,height/2f,scrim);
                canvas.drawText(play,left+7*unit,bottom-height/2f-(metrics.ascent+metrics.descent)/2f,mark);
            }
        }
    }
    View thumbnail(Uri uri,String name,int width,Runnable actions) { return thumbnail(uri,name,width,()->open(uri,name),actions); }
    View thumbnail(Uri uri,String name,int width,Runnable openFile,Runnable actions) { return thumbnail(uri,name,new Look(width,width*2/3,new float[4],0xffe9edf1,0xff17212b,0),openFile,actions); }
    FrameLayout thumbnail(Uri uri, String name, Look look, Runnable openFile, Runnable actions) {
        Thumbnail frame = new Thumbnail(uri, name, look, openFile, actions);
        frame.load();
        return frame;
    }

    Thumbnail chatThumbnail(Uri uri, String name, Look look, Runnable openFile, Runnable actions) {
        return new Thumbnail(uri, name, look, openFile, actions);
    }

    // 先确定整屏范围，淘汰时保护所有可见项。离屏任务还在排队时直接撤下，避免阻塞当前页。
    void showInChat(Set<Thumbnail> visible) {
        if (closed) return;
        pending.clear();
        recent.removeAll(visible);
        recent.removeIf(Thumbnail::cancelQueued);
        int spare = Math.max(0, CHAT_PREVIEW_LIMIT - visible.size());
        while (recent.size() > spare) recent.iterator().next().discard();
        recent.addAll(visible);
        for (Thumbnail frame : visible) {
            if (frame.firstVisible != null) {
                Runnable bind = frame.firstVisible;
                frame.firstVisible = null;
                bind.run();
            }
            if (frame.request == null) pending.add(frame);
        }
        dispatchPending();
    }

    private void dispatchPending() {
        // 只保留本屏待加载的视图，给用户主动打开大图留一个队列位置。
        while (!pending.isEmpty() && worker.getQueue().remainingCapacity() > 1) {
            Thumbnail frame = pending.iterator().next();
            pending.remove(frame);
            if (frame.isAttachedToWindow()) frame.load();
        }
    }

    void clearChat() {
        while (!recent.isEmpty()) recent.iterator().next().discard();
    }

    // 聊天气泡先占好尺寸。滚动到可见区域后才解码，离屏淘汰只释放图片，不改变行高。
    final class Thumbnail extends FrameLayout {
        private final Uri uri;
        private final String name;
        private final Look look;
        private final Picture picture;
        private TextView status;
        private Runnable request;
        private Runnable firstVisible;

        private Thumbnail(Uri uri, String name, Look look, Runnable openFile, Runnable actions) {
            super(activity);
            this.uri = uri;
            this.name = name;
            this.look = look;
            picture = new Picture(activity, look);
            addView(picture, new LayoutParams(-1, -1));
            setContentDescription(I18n.tf("{0}，媒体预览", name));
            setLayoutParams(new LinearLayout.LayoutParams(look.width, look.height));
            setOnClickListener(v -> openFile.run());
            setOnLongClickListener(v -> {
                actions.run();
                return true;
            });
        }

        void reserveBadges(int band) { picture.reserveBadges(band); }

        void onFirstVisible(Runnable bind) { firstVisible = bind; }

        void setPictureTag(Object tag) { picture.setTag(tag); }

        void setProgress(int percent) { picture.progress(percent); }

        private boolean cancelQueued() {
            if (request == null) return true;
            if (picture.bitmap != null || !worker.remove(request)) return false;
            request = null;
            return true;
        }

        private void load() {
            if (closed || request != null) return;
            if (status == null) {
                int pad = Math.round(8 * getResources().getDisplayMetrics().density);
                status = new TextView(activity);
                status.setTextSize(12);
                status.setTextColor(look.ink);
                status.setGravity(Gravity.CENTER);
                status.setPadding(pad, pad, pad, pad);
                // 始终位于图片上方、可交互的进度与时间标签下方。
                addView(status, 1, new LayoutParams(-1, -1));
            }
            request = new Runnable() {
                @Override public void run() { decode(this); }
            };
            try {
                worker.execute(request);
                status.setText(I18n.t("正在生成预览…"));
            } catch (RejectedExecutionException busy) {
                request = null;
                status.setText(I18n.t("预览队列繁忙 · 点击查看"));
            }
        }

        private void decode(Runnable owner) {
            Bitmap result = null;
            String caption = "", length = null;
            try {
                if (video(name)) {
                    MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                    try {
                        retriever.setDataSource(activity, uri);
                        String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                        long seconds = duration == null ? 0 : Long.parseLong(duration) / 1000;
                        result = videoThumbnail(retriever, look.width, look.height);
                        length = duration == null ? "" : String.format(java.util.Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
                    } finally {
                        retriever.release();
                    }
                } else result = image(activity, uri, look.width, look.height);
                if (result == null) caption = I18n.t("预览不可用 · 点击尝试打开");
            } catch (Exception | OutOfMemoryError e) {
                caption = I18n.t("预览不可用 · 长按文件操作");
            }
            Bitmap bitmap = result;
            String text = caption, time = length;
            main.post(() -> {
                if (closed || request != owner || !isAttachedToWindow()) {
                    if (request == owner) request = null;
                    if (bitmap != null) bitmap.recycle();
                    return;
                }
                picture.setImageBitmap(bitmap);
                status.setText(text);
                if (bitmap != null && time != null) picture.play(time);
            });
        }

        private void discard() {
            pending.remove(this);
            recent.remove(this);
            if (request != null) worker.remove(request);
            request = null;
            picture.setImageBitmap(null);
            if (status != null) status.setText(I18n.t("正在生成预览…"));
        }

        @Override protected void onDetachedFromWindow() {
            // 列表重排会在同一轮移除再挂回原行，只有真正离开的视图才释放预览。
            if (!closed && recent.contains(this)) {
                main.post(() -> {
                    if (!isAttachedToWindow() && recent.contains(this)) discard();
                });
            }
            super.onDetachedFromWindow();
        }
    }
    void open(Uri uri,String name) {
        if(video(name)) {
            LinearLayout layout=new LinearLayout(activity); Dialog dialog=fullscreenViewer("关闭视频",layout);
            VideoView video=new VideoView(activity);layout.addView(video,new LinearLayout.LayoutParams(-1,0,1));
            MediaController controls=new MediaController(activity);controls.setAnchorView(video);video.setMediaController(controls);
            video.setOnErrorListener((player,what,extra)->{Toast.makeText(activity,"格式不支持或文件已失效，请使用文件菜单打开",Toast.LENGTH_LONG).show();dialog.dismiss();return true;});
            dialog.setOnDismissListener(d->video.stopPlayback());dialog.show();SystemBars.apply(dialog.getWindow(),Color.BLACK,true);video.setVideoURI(uri);video.setOnPreparedListener(player->{video.start();controls.show();});return;
        }
        LinearLayout layout=new LinearLayout(activity); Dialog dialog=fullscreenViewer("关闭图片 · 双指缩放 / 拖动",layout);
        ZoomImage image=new ZoomImage(activity);layout.addView(image,new LinearLayout.LayoutParams(-1,0,1));dialog.show();SystemBars.apply(dialog.getWindow(),Color.BLACK,true);
        try {worker.execute(()->{Bitmap bitmap=null;try{bitmap=image(activity,uri,2048);}catch(Exception|OutOfMemoryError ignored){} Bitmap result=bitmap;main.post(()->{if(closed||!dialog.isShowing()){if(result!=null)result.recycle();return;}if(result==null){Toast.makeText(activity,"图片无法预览",Toast.LENGTH_LONG).show();dialog.dismiss();}else{image.setImageBitmap(result);dialog.setOnDismissListener(d->{image.setImageDrawable(null);result.recycle();});}});});}catch(RejectedExecutionException e){dialog.dismiss();Toast.makeText(activity,"预览繁忙，请稍后重试",Toast.LENGTH_SHORT).show();}
    }
    private Dialog fullscreenViewer(String closeLabel,LinearLayout layout) {
        Dialog dialog=new Dialog(activity,android.R.style.Theme_Material_NoActionBar_Fullscreen);
        layout.setOrientation(LinearLayout.VERTICAL);layout.setBackgroundColor(Color.BLACK);
        if(Build.VERSION.SDK_INT>=30){layout.setOnApplyWindowInsetsListener((v,insets)->{Insets b=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());v.setPadding(b.left,b.top,b.right,b.bottom);return insets;});}else layout.setFitsSystemWindows(true);
        Button close=new Button(activity);close.setText(closeLabel);close.setAllCaps(false);close.setTextColor(0xffe9eef3);close.setBackgroundColor(0xff22303d);layout.addView(close);
        dialog.setContentView(layout);close.setOnClickListener(v->dialog.dismiss());SystemBars.apply(dialog.getWindow(),Color.BLACK,true);return dialog;
    }
    void close() {
        closed = true;
        clearChat();
        worker.shutdownNow();
    }
    static void releaseThumbnail(View view) {
        if (!(view instanceof Thumbnail)) return;
        Thumbnail frame = (Thumbnail) view;
        Bitmap bitmap = frame.picture.bitmap;
        frame.discard();
        if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
    }
    static final class ZoomImage extends ImageView {
        private float zoom=1,base=1,x,y,lastX,lastY,lastSpan;
        private int pointers;
        private boolean moved;
        private final Matrix transform=new Matrix();
        ZoomImage(Context c) { super(c); setScaleType(ScaleType.MATRIX); setBackgroundColor(Color.BLACK); }
        @Override public void setImageBitmap(Bitmap bitmap) { super.setImageBitmap(bitmap); fit(); }
        @Override protected void onSizeChanged(int w,int h,int oldw,int oldh) { super.onSizeChanged(w,h,oldw,oldh); if(w!=oldw||h!=oldh) fit(); }
        private void fit() {
            if(getDrawable()==null||getWidth()==0||getHeight()==0) return;
            int w=getDrawable().getIntrinsicWidth(),h=getDrawable().getIntrinsicHeight(); if(w<=0||h<=0) return;
            base=Math.min((float)getWidth()/w,(float)getHeight()/h); zoom=1; pointers=0;
            x=(getWidth()-w*base)/2; y=(getHeight()-h*base)/2; apply();
        }
        private void apply() {
            if(getDrawable()==null) return;
            float w=getDrawable().getIntrinsicWidth()*base*zoom,h=getDrawable().getIntrinsicHeight()*base*zoom;
            x=w<=getWidth()?(getWidth()-w)/2:Math.max(getWidth()-w,Math.min(0,x));
            y=h<=getHeight()?(getHeight()-h)/2:Math.max(getHeight()-h,Math.min(0,y));
            transform.setScale(base*zoom,base*zoom); transform.postTranslate(x,y); setImageMatrix(transform);
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            int action=e.getActionMasked();
            if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL) {
                pointers=0; lastSpan=0;
                if(getParent()!=null) getParent().requestDisallowInterceptTouchEvent(false);
                if(action==MotionEvent.ACTION_UP&&!moved) performClick(); return true;
            }
            if(action==MotionEvent.ACTION_DOWN) { moved=false; if(getParent()!=null) getParent().requestDisallowInterceptTouchEvent(true); }
            int skip=action==MotionEvent.ACTION_POINTER_UP?e.getActionIndex():-1;
            int count=e.getPointerCount()-(skip>=0?1:0); if(count==0) return true;
            float focusX=0,focusY=0,span=0;
            for(int i=0;i<e.getPointerCount();i++) if(i!=skip) { focusX+=e.getX(i); focusY+=e.getY(i); }
            focusX/=count; focusY/=count;
            for(int i=0;i<e.getPointerCount();i++) if(i!=skip) { float dx=e.getX(i)-focusX,dy=e.getY(i)-focusY; span+=dx*dx+dy*dy; }
            span=(float)Math.sqrt(span/count);
            // 始终在不变的 View 坐标系中变换图片。增减手指只重设基线，绝不使用上一组手指的坐标。
            if(action==MotionEvent.ACTION_MOVE&&pointers==count) {
                float next=count>=2&&lastSpan>0?Math.max(1,Math.min(5,zoom*span/lastSpan)):zoom;
                float factor=next/zoom;
                x=focusX+(x-lastX)*factor; y=focusY+(y-lastY)*factor; zoom=next; apply();
                if(Math.abs(focusX-lastX)+Math.abs(focusY-lastY)>1||Math.abs(factor-1)>0.001f) moved=true;
            }
            pointers=count; lastX=focusX; lastY=focusY; lastSpan=span; return true;
        }
        @Override public boolean performClick() { super.performClick(); return true; }
    }
}
