package org.feiqlight.android.core;

import java.nio.ByteBuffer;
import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.*;

public final class QrCodecTest {
    private static String pairing(int endpoints) {
        String text="feiq://pair/v1?id="+"a".repeat(32)+"&fp="+"b".repeat(64)+"&ep=";
        for(int i=1;i<=endpoints;i++) text+=(i==1?"":",")+"192.168."+i+".123:2425";
        return text;
    }
    @Test public void oneToFourEndpointsAndUnicodeRoundTripWithQuietZone() {
        for(String text:new String[]{pairing(1),pairing(2),pairing(3),pairing(4),"飞Q English 😀","x".repeat(1024)}) {
            boolean[][] modules=QrEncoder.encode(text); int size=modules.length,scale=5,width=size*scale;
            byte[] gray=new byte[width*width];
            for(int y=0;y<width;y++) for(int x=0;x<width;x++) gray[y*width+x]=(byte)(modules[y/scale][x/scale]?0:255);
            for(int y=0;y<size;y++) for(int x=0;x<size;x++)
                if(x<4||y<4||x>=size-4||y>=size-4) assertFalse(modules[y][x]);
            assertEquals(text,QrDecoder.decode(gray,width,width));
        }
    }
    @Test public void cameraPlanePreservesBufferPositionAndHonorsRowAndPixelStride() {
        boolean[][] modules=QrEncoder.encode(pairing(4)); int width=modules.length*4,height=width;
        int pixelStride=2,rowStride=width*pixelStride+13,origin=7;
        int length=(height-1)*rowStride+(width-1)*pixelStride+1;
        ByteBuffer buffer=ByteBuffer.allocate(origin+length); buffer.position(origin);
        for(int y=0;y<height;y++) for(int x=0;x<width;x++) buffer.put(origin+y*rowStride+x*pixelStride,(byte)(modules[y/4][x/4]?0:255));
        byte[] gray=QrDecoder.copyLuminance(buffer,width,height,rowStride,pixelStride);
        assertEquals(origin,buffer.position()); assertEquals(pairing(4),QrDecoder.decode(gray,width,height));
        for(int turn=0;turn<4;turn++) {
            byte[] rotated=new byte[gray.length];
            for(int y=0;y<height;y++) for(int x=0;x<width;x++) rotated[x*width+width-1-y]=gray[y*width+x];
            gray=rotated; assertEquals(pairing(4),QrDecoder.decode(gray,width,height));
        }
        for(int i=0;i<gray.length;i++) gray[i]=(byte)(255-(gray[i]&255));
        assertEquals(pairing(4),QrDecoder.decode(gray,width,height));
    }
    @Test public void invalidTextMalformedPlaneAndBlankImageFailSafely() {
        for(String text:new String[]{"","x".repeat(1025),"汉".repeat(342),"\ud800"})
            assertThrows(IllegalArgumentException.class,()->QrEncoder.encode(text));
        assertThrows(IllegalArgumentException.class,()->QrDecoder.copyLuminance(ByteBuffer.allocate(10),10,10,10,1));
        assertThrows(IllegalArgumentException.class,()->QrDecoder.copyLuminance(ByteBuffer.allocate(10),1,1,Integer.MAX_VALUE,0));
        assertThrows(IllegalArgumentException.class,()->QrDecoder.decode(new byte[1],Integer.MAX_VALUE,2));
        byte[] blank=new byte[100*100]; Arrays.fill(blank,(byte)255); assertNull(QrDecoder.decode(blank,100,100));
        byte[] noise=new byte[300*300]; new java.util.Random(71).nextBytes(noise); assertNull(QrDecoder.decode(noise,300,300));
    }
}
