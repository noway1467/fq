package org.feiqlight.android;

import android.graphics.Bitmap;
import java.io.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** FQF1 像素编码与录屏授权分离；只在完整编码成功后提交下一帧基线。 */
final class PhoneFrameEncoder implements AutoCloseable {
    interface Compressor { byte[] encode(Bitmap bitmap) throws IOException; }
    private final Compressor compressor;
    private final Map<Long,Bitmap> tiles=new HashMap<>();
    private Bitmap complete;
    private int[] previousPixels,currentPixels;
    private int width,height,rotation;
    private long sequence,previousSequence=-1;
    private byte[] delta,fullJpeg;
    private boolean closed;

    PhoneFrameEncoder(){this(PhoneFrameEncoder::jpeg);}
    PhoneFrameEncoder(Compressor compressor){this.compressor=compressor;}
    private static byte[] jpeg(Bitmap bitmap)throws IOException {
        ByteArrayOutputStream output=new ByteArrayOutputStream();
        if(!bitmap.compress(Bitmap.CompressFormat.JPEG,72,output))throw new IOException("手机画面压缩失败");
        return output.toByteArray();
    }
    synchronized boolean ready(){return complete!=null&&!closed;}
    synchronized long sequence(){return sequence;}

    synchronized boolean update(Bitmap bitmap,int orientation,BooleanSupplier current)throws IOException {
        if(closed||!current.getAsBoolean())return false;
        int w=bitmap.getWidth(),h=bitmap.getHeight();
        if(w>1600||h>65535||(long)w*h>40000000)throw new IOException("手机画面尺寸超过远控协议上限");
        boolean full=complete==null||w!=width||h!=height||orientation!=rotation;
        if(currentPixels==null||currentPixels.length!=w*h){currentPixels=new int[w*h];previousPixels=new int[w*h];full=true;}
        bitmap.getPixels(currentPixels,0,w,0,0,w,h);
        List<int[]> changed=new ArrayList<>();long area=0;
        if(!full) {
            for(int y=0;y<h;y+=128)for(int x=0;x<w;x+=128) {
                int tw=Math.min(128,w-x),th=Math.min(128,h-y);boolean dirty=false;
                for(int row=y;row<y+th&&!dirty;row++)for(int index=row*w+x;index<row*w+x+tw;index++)
                    if(currentPixels[index]!=previousPixels[index]){dirty=true;break;}
                if(dirty){changed.add(new int[]{x,y,tw,th});area+=(long)tw*th;}
            }
            if(changed.isEmpty())return false;
            full=area*100>(long)w*h*55;
        }
        long next=sequence==0xffffffffL?1:sequence+1;
        byte[] completeJpeg=null,encoded;
        if(full) {
            completeJpeg=compressor.encode(bitmap);
            encoded=frame(next,w,h,1,Collections.singletonList(new int[]{0,0,w,h}),Collections.singletonList(completeJpeg));
        }else {
            List<byte[]> images=new ArrayList<>(changed.size());
            for(int[] bounds:changed) {
                if(!current.getAsBoolean())return false;
                long key=((long)bounds[2]<<32)|bounds[3];Bitmap tile=tiles.get(key);
                if(tile==null){tile=Bitmap.createBitmap(bounds[2],bounds[3],Bitmap.Config.ARGB_8888);tiles.put(key,tile);}
                tile.setPixels(currentPixels,bounds[1]*w+bounds[0],w,0,0,bounds[2],bounds[3]);
                images.add(compressor.encode(tile));
            }
            encoded=frame(next,w,h,2,changed,images);
        }
        if(!current.getAsBoolean())return false;
        if(complete==null||complete.getWidth()!=w||complete.getHeight()!=h) {
            if(complete!=null)complete.recycle();complete=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
            for(Bitmap tile:tiles.values())tile.recycle();tiles.clear();
        }
        complete.setPixels(currentPixels,0,w,0,0,w,h);
        int[] swap=previousPixels;previousPixels=currentPixels;currentPixels=swap;
        previousSequence=sequence;sequence=next;width=w;height=h;rotation=orientation;delta=encoded;fullJpeg=completeJpeg;
        return true;
    }

    synchronized byte[] capture()throws IOException {
        if(!ready())throw new IOException("手机画面尚未就绪");
        if(fullJpeg==null)fullJpeg=compressor.encode(complete);
        return fullJpeg;
    }
    synchronized byte[] frame(long since)throws IOException {
        if(!ready())throw new IOException("手机画面尚未就绪");
        if(since!=0&&since==sequence)return frame(sequence,width,height,0,Collections.emptyList(),Collections.emptyList());
        if(since==previousSequence&&delta[4]==2)return delta;
        return frame(sequence,width,height,1,Collections.singletonList(new int[]{0,0,width,height}),Collections.singletonList(capture()));
    }
    private static byte[] frame(long sequence,int width,int height,int kind,List<int[]> bounds,List<byte[]> images)throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();DataOutputStream output=new DataOutputStream(bytes);
        output.writeInt(0x46514631);output.writeByte(kind);output.write(new byte[3]);output.writeInt((int)sequence);
        output.writeShort(width);output.writeShort(height);output.writeShort(bounds.size());
        for(int index=0;index<bounds.size();index++) {
            int[] tile=bounds.get(index);byte[] jpeg=images.get(index);
            if(jpeg.length==0)throw new IOException("手机画面编码为空");
            output.writeShort(tile[0]);output.writeShort(tile[1]);output.writeShort(tile[2]);output.writeShort(tile[3]);output.writeInt(jpeg.length);output.write(jpeg);
        }
        return bytes.toByteArray();
    }
    synchronized void reset() {
        if(complete!=null)complete.recycle();complete=null;
        for(Bitmap tile:tiles.values())tile.recycle();tiles.clear();
        previousPixels=currentPixels=null;delta=fullJpeg=null;width=height=0;previousSequence=-1;
    }
    @Override public synchronized void close(){if(closed)return;closed=true;reset();}
}
