package org.feiqlight.android;

import android.graphics.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class) @Config(sdk=35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class PhoneFrameEncoderTest {
    private static Bitmap white(int width,int height){Bitmap bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);bitmap.eraseColor(Color.WHITE);return bitmap;}
    private static void fill(Bitmap bitmap,int x,int y,int width,int height,int color){Paint paint=new Paint();paint.setColor(color);new Canvas(bitmap).drawRect(x,y,x+width,y+height,paint);}
    private static long sequence(byte[] frame){return Integer.toUnsignedLong(ByteBuffer.wrap(frame).getInt(8));}
    private static Object field(Object target,String name)throws Exception{java.lang.reflect.Field value=target.getClass().getDeclaredField(name);value.setAccessible(true);return value.get(target);}
    private static byte[] jpeg(Bitmap bitmap)throws IOException{ByteArrayOutputStream bytes=new ByteArrayOutputStream();if(!bitmap.compress(Bitmap.CompressFormat.JPEG,72,bytes))throw new IOException("fixture compression failed");return bytes.toByteArray();}
    private static Bitmap apply(byte[] frame,Bitmap previous)throws Exception {
        DataInputStream input=new DataInputStream(new ByteArrayInputStream(frame));assertEquals(0x46514631,input.readInt());int kind=input.readUnsignedByte();assertEquals(0,input.readUnsignedByte());assertEquals(0,input.readUnsignedShort());assertTrue(input.readInt()!=0);
        int width=input.readUnsignedShort(),height=input.readUnsignedShort(),count=input.readUnsignedShort();
        Bitmap result=kind==1?Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888):previous.copy(Bitmap.Config.ARGB_8888,true);
        Canvas canvas=new Canvas(result);
        for(int index=0;index<count;index++) {
            int x=input.readUnsignedShort(),y=input.readUnsignedShort(),w=input.readUnsignedShort(),h=input.readUnsignedShort(),length=input.readInt();byte[] bytes=input.readNBytes(length);assertEquals(length,bytes.length);
            Bitmap tile=BitmapFactory.decodeByteArray(bytes,0,bytes.length);assertNotNull(tile);assertEquals(w,tile.getWidth());assertEquals(h,tile.getHeight());canvas.drawBitmap(tile,x,y,null);tile.recycle();
        }
        assertEquals(0,input.available());return result;
    }
    @Test public void firstIdleLocalTilesAndLegacyJpegShareTheCurrentImage()throws Exception {
        Bitmap bitmap=white(400,300),composed=null;
        try(PhoneFrameEncoder encoder=new PhoneFrameEncoder()) {
            assertTrue(encoder.update(bitmap,0,()->true));byte[] first=encoder.frame(0);assertEquals(1,first[4]);assertEquals(1,sequence(first));composed=apply(first,null);
            Object pixels=field(encoder,"currentPixels");assertFalse(encoder.update(bitmap,0,()->true));assertSame(pixels,field(encoder,"currentPixels"));byte[] idle=encoder.frame(1);assertEquals(18,idle.length);assertEquals(0,idle[4]);assertEquals(1,sequence(idle));
            fill(bitmap,128,128,128,128,Color.BLACK);assertTrue(encoder.update(bitmap,0,()->true));byte[] changed=encoder.frame(1);assertEquals(2,changed[4]);ByteBuffer wire=ByteBuffer.wrap(changed);assertEquals(1,wire.getShort(16));assertEquals(128,wire.getShort(18));assertEquals(128,wire.getShort(20));assertEquals(128,wire.getShort(22));assertEquals(128,wire.getShort(24));
            Bitmap next=apply(changed,composed);composed.recycle();composed=next;int[] expected=new int[400*300],actual=new int[expected.length];bitmap.getPixels(expected,0,400,0,0,400,300);composed.getPixels(actual,0,400,0,0,400,300);assertArrayEquals("白底黑块应逐像素复原",expected,actual);
            long latest=encoder.sequence();byte[] legacy=encoder.capture();Bitmap full=BitmapFactory.decodeByteArray(legacy,0,legacy.length);assertEquals(400,full.getWidth());assertEquals(Color.BLACK,full.getPixel(144,144));full.recycle();assertEquals(latest,encoder.sequence());assertEquals(1,encoder.frame(0)[4]);assertEquals(1,encoder.frame(999)[4]);assertEquals(latest,encoder.sequence());
            byte[] latestFull=encoder.frame(0);
            Bitmap tile=((Map<?,Bitmap>)field(encoder,"tiles")).values().iterator().next();fill(bitmap,128,128,128,128,Color.WHITE);assertTrue(encoder.update(bitmap,0,()->true));assertSame(tile,((Map<?,Bitmap>)field(encoder,"tiles")).values().iterator().next());
            File directory=new File(System.getProperty("feiq.previewDir"));assertTrue(directory.isDirectory()||directory.mkdirs());
            try(OutputStream output=new FileOutputStream(new File(directory,"phone-delta-composed.png"))){assertTrue(composed.compress(Bitmap.CompressFormat.PNG,100,output));}
            java.nio.file.Files.write(new File(directory,"phone-frame-full.fqf").toPath(),first);java.nio.file.Files.write(new File(directory,"phone-frame-tile.fqf").toPath(),changed);
            java.nio.file.Files.write(new File(directory,"phone-frame-latest-full.fqf").toPath(),latestFull);
        }finally{bitmap.recycle();if(composed!=null)composed.recycle();}
    }
    @Test public void fiftyFivePercentIsDeltaAndOnlyLargerChangesFallback()throws Exception {
        for(int changed:new int[]{11,12}) {
            Bitmap bitmap=white(1280,256);
            try(PhoneFrameEncoder encoder=new PhoneFrameEncoder()) {
                encoder.update(bitmap,0,()->true);long prior=encoder.sequence();
                for(int index=0;index<changed;index++)fill(bitmap,(index%10)*128,(index/10)*128,128,128,Color.BLACK);
                encoder.update(bitmap,0,()->true);byte[] frame=encoder.frame(prior);assertEquals(changed==11?2:1,frame[4]);assertEquals(changed==11?11:1,ByteBuffer.wrap(frame).getShort(16));
            }finally{bitmap.recycle();}
        }
    }
    @Test public void edgeTilesRotationResizeAndResetAlwaysKeepValidBaselines()throws Exception {
        Bitmap bitmap=white(255,255),portrait=white(200,300),landscape=white(300,200);
        try(PhoneFrameEncoder encoder=new PhoneFrameEncoder()) {
            encoder.update(bitmap,0,()->true);long prior=encoder.sequence();fill(bitmap,128,128,127,127,Color.BLACK);encoder.update(bitmap,0,()->true);
            byte[] edge=encoder.frame(prior);assertEquals(2,edge[4]);ByteBuffer wire=ByteBuffer.wrap(edge);assertEquals(128,wire.getShort(18));assertEquals(128,wire.getShort(20));assertEquals(127,wire.getShort(22));assertEquals(127,wire.getShort(24));
            prior=encoder.sequence();encoder.update(bitmap,2,()->true);assertEquals(1,encoder.frame(prior)[4]);assertEquals(prior+1,encoder.sequence());
            prior=encoder.sequence();encoder.update(portrait,0,()->true);assertEquals(1,encoder.frame(prior)[4]);File directory=new File(System.getProperty("feiq.previewDir"));assertTrue(directory.isDirectory()||directory.mkdirs());java.nio.file.Files.write(new File(directory,"phone-frame-portrait.fqf").toPath(),encoder.frame(0));
            prior=encoder.sequence();encoder.update(landscape,1,()->true);byte[] rotated=encoder.frame(prior);assertEquals(1,rotated[4]);assertEquals(300,ByteBuffer.wrap(rotated).getShort(12));assertEquals(200,ByteBuffer.wrap(rotated).getShort(14));java.nio.file.Files.write(new File(directory,"phone-frame-landscape.fqf").toPath(),rotated);
            prior=encoder.sequence();encoder.reset();assertFalse(encoder.ready());encoder.update(landscape,1,()->true);assertEquals(prior+1,encoder.sequence());assertEquals(1,encoder.frame(prior)[4]);
        }finally{bitmap.recycle();portrait.recycle();landscape.recycle();}
    }
    @Test public void failedCodecAndInvalidatedCaptureDoNotCommitPixelsOrSequence()throws Exception {
        AtomicBoolean fail=new AtomicBoolean(),invalidate=new AtomicBoolean(),current=new AtomicBoolean(true);Bitmap bitmap=white(400,300);
        try(PhoneFrameEncoder encoder=new PhoneFrameEncoder(value->{if(fail.get())throw new IOException("受控编解码失败");byte[] bytes=jpeg(value);if(invalidate.get())current.set(false);return bytes;})) {
            encoder.update(bitmap,0,current::get);long prior=encoder.sequence();byte[] saved=encoder.capture();fill(bitmap,0,0,128,128,Color.BLACK);fail.set(true);
            try{encoder.update(bitmap,0,current::get);fail("编码失败后仍成功");}catch(IOException expected){assertTrue(expected.getMessage().contains("失败"));}
            assertEquals(prior,encoder.sequence());assertArrayEquals(saved,encoder.capture());fail.set(false);invalidate.set(true);assertFalse(encoder.update(bitmap,0,current::get));assertEquals(prior,encoder.sequence());assertArrayEquals(saved,encoder.capture());
            invalidate.set(false);current.set(true);assertTrue(encoder.update(bitmap,0,current::get));assertEquals(prior+1,encoder.sequence());assertEquals(2,encoder.frame(prior)[4]);
        }finally{bitmap.recycle();}
    }
    @Test public void sequenceWrapBoundsAndCloseRecycleOwnedBitmaps()throws Exception {
        Bitmap bitmap=white(400,300),tooWide=white(1601,2);PhoneFrameEncoder encoder=new PhoneFrameEncoder();
        try {
            encoder.update(bitmap,0,()->true);java.lang.reflect.Field sequence=PhoneFrameEncoder.class.getDeclaredField("sequence");sequence.setAccessible(true);sequence.setLong(encoder,0xffffffffL);
            fill(bitmap,0,0,128,128,Color.BLACK);encoder.update(bitmap,0,()->true);assertEquals(1,encoder.sequence());assertEquals(2,encoder.frame(0xffffffffL)[4]);
            try{encoder.update(tooWide,0,()->true);fail("超宽画面未拒绝");}catch(IOException expected){assertEquals(1,encoder.sequence());}
            Bitmap complete=(Bitmap)field(encoder,"complete");List<Bitmap> tiles=new ArrayList<>(((Map<?,Bitmap>)field(encoder,"tiles")).values());encoder.close();assertFalse(encoder.ready());assertTrue(complete.isRecycled());for(Bitmap tile:tiles)assertTrue(tile.isRecycled());
            try{encoder.frame(0);fail("关闭后仍返回旧帧");}catch(IOException expected){assertNotNull(expected.getMessage());}
        }finally{encoder.close();bitmap.recycle();tooWide.recycle();}
    }
}
