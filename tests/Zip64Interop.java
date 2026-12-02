import org.feiqlight.android.core.StoreZipWriter;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

/** 与 .NET 夹具互验真实稀疏 ZIP64；正文始终完整走生产 CRC 和标准解压器。 */
public final class Zip64Interop {
    private static void check(boolean value,String reason)throws IOException{if(!value)throw new IOException(reason);}
    private static final class ZeroStream extends InputStream {
        long left;
        ZeroStream(long size){left=size;}
        public int read(){if(left==0)return -1;left--;return 0;}
        public int read(byte[] bytes,int offset,int count){if(left==0)return -1;int read=(int)Math.min(left,count);Arrays.fill(bytes,offset,offset+read,(byte)0);left-=read;return read;}
    }
    private static final class SparseSink implements AutoCloseable {
        final FileChannel file;long written,body;
        SparseSink(Path path)throws IOException{
            file=FileChannel.open(path,StandardOpenOption.CREATE_NEW,StandardOpenOption.READ,StandardOpenOption.WRITE,StandardOpenOption.SPARSE);
            try {
                String checker=System.getProperty("feiq.sparseChecker");if(checker==null)throw new IOException("请指定 feiq.sparseChecker，在写大包前核验文件系统稀疏标记");
                Process verify=new ProcessBuilder(checker,"sparse",path.toString()).redirectErrorStream(true).start();byte[] message=verify.getInputStream().readAllBytes();
                check(verify.waitFor()==0,"文件系统稀疏核验失败："+new String(message,StandardCharsets.UTF_8));
            }catch(InterruptedException error){file.close();Thread.currentThread().interrupt();throw new IOException("稀疏核验已中断",error);}
            catch(IOException error){file.close();throw error;}
        }
        void write(byte[] bytes,int count)throws IOException {
            written+=count;
            if(body>0){check(count<=body,"正文超过声明长度");body-=count;file.position(file.position()+count);return;}
            ByteBuffer data=ByteBuffer.wrap(bytes,0,count);while(data.hasRemaining())file.write(data);
            if(count>=30&&u32(bytes,0)==0x04034b50){body=u32(bytes,22);if(body==StoreZipWriter.ZIP32_SENTINEL){int name=u16(bytes,26);check(u16(bytes,30+name)==1,"缺少 ZIP64 局部头扩展");body=i64(bytes,34+name);}}
        }
        @Override public void close()throws IOException{if(file.size()<written){file.position(written-1);file.write(ByteBuffer.wrap(new byte[1]));}file.force(true);file.close();}
    }
    private static int u16(byte[] bytes,int offset){return Short.toUnsignedInt(ByteBuffer.wrap(bytes,offset,2).order(ByteOrder.LITTLE_ENDIAN).getShort());}
    private static long u32(byte[] bytes,int offset){return Integer.toUnsignedLong(ByteBuffer.wrap(bytes,offset,4).order(ByteOrder.LITTLE_ENDIAN).getInt());}
    private static long i64(byte[] bytes,int offset){return ByteBuffer.wrap(bytes,offset,8).order(ByteOrder.LITTLE_ENDIAN).getLong();}
    private static byte[] readAt(RandomAccessFile file,long offset,int count)throws IOException{file.seek(offset);byte[] bytes=new byte[count];file.readFully(bytes);return bytes;}
    private static String hex(byte[] bytes){StringBuilder text=new StringBuilder();for(byte value:bytes)text.append(String.format(Locale.ROOT,"%02x",value&255));return text.toString();}
    private static String hash(InputStream input)throws Exception{MessageDigest sha=MessageDigest.getInstance("SHA-256");byte[] buffer=new byte[262144];int count;while((count=input.read(buffer))!=-1)sha.update(buffer,0,count);return hex(sha.digest());}
    private static void entry(ZipEntry entry,InputStream input,String[] expected)throws Exception {
        check(entry!=null&&entry.getMethod()==ZipEntry.STORED&&entry.getName().equals(expected[0])&&entry.getSize()==Long.parseLong(expected[1]),"ZIP64 条目名称或 64 位大小错误");
        MessageDigest sha=MessageDigest.getInstance("SHA-256");CRC32 crc=new CRC32();long read=0;byte[] buffer=new byte[262144];int count;
        while((count=input.read(buffer))!=-1){sha.update(buffer,0,count);crc.update(buffer,0,count);read+=count;}
        check(read==entry.getSize()&&crc.getValue()==entry.getCrc()&&hex(sha.digest()).equals(expected[2]),"ZIP64 CRC、SHA-256 或总读取字节错误");
    }
    private static void verify(Path path)throws Exception {
        List<String[]> expected=new ArrayList<>();for(String line:Files.readAllLines(Path.of(path+".tsv"),StandardCharsets.UTF_8))expected.add(line.split("\t"));
        try(ZipFile zip=new ZipFile(path.toFile())){check(zip.size()==expected.size(),"ZipFile 条目数错误");Enumeration<? extends ZipEntry> files=zip.entries();for(String[] values:expected){ZipEntry entry=files.nextElement();try(InputStream input=zip.getInputStream(entry)){entry(entry,input,values);}}}
        try(ZipInputStream input=new ZipInputStream(Files.newInputStream(path))){for(String[] values:expected)entry(input.getNextEntry(),input,values);check(input.getNextEntry()==null,"ZipInputStream 多出条目");}
        try(RandomAccessFile file=new RandomAccessFile(path.toFile(),"r")){
            byte[] end=readAt(file,file.length()-98,98);check(u32(end,0)==0x06064b50&&i64(end,4)==44&&u32(end,56)==0x07064b50&&u32(end,76)==0x06054b50,"ZIP64 EOCD/Locator 错误");long central=i64(end,48),size=i64(end,40);check(central+size==file.length()-98&&i64(end,64)==file.length()-98,"ZIP64 中央目录或定位器偏移错误");
        }
        System.out.println("PASS JDK ZipFile + ZipInputStream "+path.getFileName()+" bytes="+Files.size(path)+" entries="+expected.size()+" CRC32/SHA256");
    }
    private static void generate(Path directory)throws Exception {
        Files.createDirectories(directory);long gib=1L<<30;long[][] cases={{41*gib/10},{5*gib/2,5*gib/2},{5*gib/2,5*gib/2,1}};
        for(int scenario=0;scenario<cases.length;scenario++) {
            long[] sizes=cases[scenario];List<StoreZipWriter.Entry> entries=new ArrayList<>();
            for(int index=0;index<sizes.length;index++){long size=sizes[index];entries.add(new StoreZipWriter.Entry("零数据-"+index+".bin",size,1795853350000L,()->new ZeroStream(size),input->{}));}
            StoreZipWriter writer=new StoreZipWriter(entries);long start=System.nanoTime();System.out.println("BEGIN Android ZIP64 scenario="+scenario);writer.prepare(()->{});
            if(scenario==0)for(String reason:new String[]{"source","revoke","cancel"}){
                boolean[] invalid={false};ByteArrayOutputStream prefix=new ByteArrayOutputStream();boolean failed=false;
                try{writer.write((bytes,count)->{prefix.write(bytes,0,count);invalid[0]=true;},()->{if(invalid[0])throw new IOException(reason);});}catch(IOException expected){failed=true;}
                check(failed&&prefix.size()>30&&u32(prefix.toByteArray(),0)==0x04034b50,"ZIP64 中断未发生在写头之后");check(prefix.size()<98,"ZIP64 中断后补写结束记录");System.out.println("PASS Android ZIP64 interruption "+reason);
            }
            Path path=directory.resolve("android-zip64-"+scenario+".zip");try(SparseSink output=new SparseSink(path)){writer.write(output::write,()->{});check(output.written==writer.contentLength()&&output.body==0,"ZIP64 Content-Length 与实际写出字节不同");}
            List<String> manifest=new ArrayList<>();for(int index=0;index<sizes.length;index++)try(InputStream zeros=new ZeroStream(sizes[index])){manifest.add(writer.paths().get(index)+"\t"+sizes[index]+"\t"+hash(zeros));}Files.write(Path.of(path+".tsv"),manifest,StandardCharsets.UTF_8);verify(path);System.out.println("METRIC Android ZIP64 scenario="+scenario+" seconds="+TimeUnitSeconds(System.nanoTime()-start));
        }
    }
    private static String TimeUnitSeconds(long nanos){return String.format(Locale.ROOT,"%.1f",nanos/1000000000.0);}
    public static void main(String[] args)throws Exception {
        if(args[0].equals("generate"))generate(Path.of(args[1]));else if(args[0].equals("verify"))for(int index=1;index<args.length;index++)verify(Path.of(args[index]));else throw new IllegalArgumentException("未知 ZIP64 模式");
    }
}
