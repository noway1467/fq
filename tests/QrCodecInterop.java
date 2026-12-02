import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import javax.imageio.ImageIO;
import org.feiqlight.android.core.QrEncoder;
import org.feiqlight.android.core.QrDecoder;

public final class QrCodecInterop {
    public static void main(String[] args) throws Exception {
        File directory=new File(args[0]); int count=0;
        for (File file:directory.listFiles((dir,name)->name.startsWith("windows-")&&name.endsWith(".png"))) {
            String text=Files.readString(new File(directory,file.getName().replace(".png",".txt")).toPath(),StandardCharsets.UTF_8);
            BufferedImage image=ImageIO.read(file); byte[] gray=new byte[image.getWidth()*image.getHeight()];
            for (int y=0;y<image.getHeight();y++) for (int x=0;x<image.getWidth();x++) {
                int pixel=image.getRGB(x,y); gray[y*image.getWidth()+x]=(byte)((((pixel>>16)&255)+2*((pixel>>8)&255)+(pixel&255))/4);
            }
            if (!text.equals(QrDecoder.decode(gray,image.getWidth(),image.getHeight()))) throw new AssertionError("Windows → Java "+file);
            boolean[][] modules=QrEncoder.encode(text); int scale=5,size=modules.length*scale;
            BufferedImage encoded=new BufferedImage(size,size,BufferedImage.TYPE_INT_RGB);
            for (int y=0;y<size;y++) for (int x=0;x<size;x++) encoded.setRGB(x,y,modules[y/scale][x/scale]?0xff000000:0xffffffff);
            String name=file.getName().replace("windows-","java-"); ImageIO.write(encoded,"png",new File(directory,name));
            Files.writeString(new File(directory,name.replace(".png",".txt")).toPath(),text,StandardCharsets.UTF_8); count++;
        }
        if(count!=7) throw new AssertionError("缺少互操作夹具："+count);
        System.out.println("PASS Windows → Java "+count+" 张真实 PNG；已生成 Java 反向夹具");
    }
}
