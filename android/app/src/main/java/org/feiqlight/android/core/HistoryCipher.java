package org.feiqlight.android.core;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.zip.*;
import javax.crypto.*;
import javax.crypto.spec.*;

/** 通用格式密钥由飞Q管理；持有备份的人可以用飞Q导入，不是用户独占密钥。 */
public final class HistoryCipher {
    public static final int MAX_FILE=64*1024*1024,MAX_PLAIN=128*1024*1024;
    public static final long MAX_STREAM_FILE=512L*1024*1024,MAX_STREAM_PLAIN=2L*1024*1024*1024;
    private static final byte[] MAGIC="FQHIST01".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PROTECTED = "FQHIST02".getBytes(StandardCharsets.US_ASCII);
    public static final String PASSWORD_HINT = "口令需为 8～128 位，不能全为空白。遗忘后无法恢复。";
    public static final String INVALID_BACKUP = "口令错误或备份损坏，原记录未更改";
    private static final String FORMAT_KEY="FeiQ portable history format 1 / application-managed encryption";
    private HistoryCipher(){}
    public static boolean protectedHeader(byte[] header) {
        return Arrays.equals(PROTECTED, Arrays.copyOf(header, 8));
    }
    public static boolean validPassword(String password) {
        if (password == null || password.length() < 8 || password.length() > 128) return false;
        return password.chars().anyMatch(c -> !Character.isSpaceChar(c) && (c < 9 || c > 13) && c != 0x85);
    }
    private static byte[] keys(byte[] salt, String password) throws GeneralSecurityException, IOException {
        if (password == null) return keys(salt);
        if (!validPassword(password)) throw new IOException(PASSWORD_HINT);
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, 220000, 512);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512").generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }
    private static byte[] keys(byte[] salt)throws GeneralSecurityException {
        byte[] master=MessageDigest.getInstance("SHA-512").digest(FORMAT_KEY.getBytes(StandardCharsets.UTF_8));
        Mac mac=Mac.getInstance("HmacSHA512");mac.init(new SecretKeySpec(master,"HmacSHA512"));return mac.doFinal(salt);
    }
    public interface PlainWriter {void write(OutputStream output)throws IOException;}
    public static void encodeStream(OutputStream output,PlainWriter writer)throws IOException {
        try {
            byte[] salt=new byte[16],iv=new byte[16];SecureRandom random=new SecureRandom();random.nextBytes(salt);random.nextBytes(iv);byte[] key=keys(salt);
            Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,32,32,"HmacSHA256"));
            OutputStream authenticated=new FilterOutputStream(output){
                long written;
                public void write(int value)throws IOException{write(new byte[]{(byte)value},0,1);}
                public void write(byte[] bytes,int offset,int count)throws IOException{written+=count;if(written>MAX_STREAM_FILE-32)throw new IOException("历史副本超过 512 MiB");out.write(bytes,offset,count);mac.update(bytes,offset,count);}
                public void close()throws IOException{flush();}
            };
            authenticated.write(MAGIC);authenticated.write(salt);authenticated.write(iv);
            Cipher cipher=Cipher.getInstance("AES/CBC/PKCS5Padding");cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,0,32,"AES"),new IvParameterSpec(iv));
            try(OutputStream gzip=new GZIPOutputStream(new CipherOutputStream(authenticated,cipher),65536)) {
                writer.write(new FilterOutputStream(gzip){
                    long count;
                    public void write(int value)throws IOException{write(new byte[]{(byte)value},0,1);}
                    public void write(byte[] bytes,int offset,int length)throws IOException{count+=length;if(count>MAX_STREAM_PLAIN)throw new IOException("历史副本正文超过 2 GiB");out.write(bytes,offset,length);}
                    public void close()throws IOException{flush();}
                });
            }
            output.write(mac.doFinal());output.flush();
        }catch(GeneralSecurityException error){throw new IOException("系统无法加密备份",error);}
    }
    public static InputStream decodeStream(InputStream input)throws IOException {
        if(input==null)throw new IOException("无法打开备份文件");
        try {
            byte[] header=new byte[40];new DataInputStream(input).readFully(header);
            if(!Arrays.equals(MAGIC,Arrays.copyOf(header,8)))throw new IOException("不是有效的飞Q聊天备份");
            byte[] key=keys(Arrays.copyOfRange(header,8,24));Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,32,32,"HmacSHA256"));mac.update(header);
            InputStream authenticated=new InputStream(){
                final byte[] block=new byte[65536+32];int offset,count;boolean ended;long total=72;
                {new DataInputStream(input).readFully(block,0,32);count=32;}
                public int read()throws IOException{byte[] one=new byte[1];return read(one,0,1)<0?-1:one[0]&255;}
                public int read(byte[] bytes,int start,int length)throws IOException {
                    if(length==0)return 0;
                    if(offset>=count-32){
                        if(ended)return -1;
                        System.arraycopy(block,count-32,block,0,32);offset=0;count=32;
                        int received=input.read(block,32,65536);
                        if(received<0){ended=true;if(!MessageDigest.isEqual(mac.doFinal(),Arrays.copyOf(block,32)))throw new IOException("备份校验失败：文件损坏或被修改");return -1;}
                        count+=received;total+=received;if(total>MAX_STREAM_FILE)throw new IOException("备份文件超过 512 MiB");
                    }
                    int take=Math.min(length,count-32-offset);System.arraycopy(block,offset,bytes,start,take);mac.update(block,offset,take);offset+=take;return take;
                }
                public void close()throws IOException{input.close();}
            };
            Cipher cipher=Cipher.getInstance("AES/CBC/PKCS5Padding");cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key,0,32,"AES"),new IvParameterSpec(header,24,16));
            CipherInputStream decrypted=new CipherInputStream(authenticated,cipher);
            GZIPInputStream gzip=new GZIPInputStream(decrypted,65536);
            return new FilterInputStream(gzip){
                long count;boolean verified;
                public int read()throws IOException{byte[] one=new byte[1];return read(one,0,1)<0?-1:one[0]&255;}
                public int read(byte[] bytes,int offset,int length)throws IOException{
                    int read=in.read(bytes,offset,length);if(read>0){count+=read;if(count>MAX_STREAM_PLAIN)throw new IOException("备份解压大小超过 2 GiB");}
                    if(read<0&&!verified){byte[] tail=new byte[8192];while(decrypted.read(tail)>=0){}verified=true;}return read;
                }
            };
        }catch(GeneralSecurityException error){throw new IOException("备份解密失败，原记录未更改",error);}
    }
    public static byte[] encode(byte[] plain)throws IOException {
        return encode(plain, null);
    }
    public static byte[] encode(byte[] plain, String password) throws IOException {
        if(plain.length>MAX_PLAIN)throw new IOException("记录超过单份备份限制，请分联系人导出");
        try {
            ByteArrayOutputStream zipped=new ByteArrayOutputStream();try(GZIPOutputStream gzip=new GZIPOutputStream(zipped)){gzip.write(plain);}
            SecureRandom random = new SecureRandom();
            byte[] salt = new byte[16], iv = new byte[16];
            random.nextBytes(salt);
            random.nextBytes(iv);
            byte[] key = keys(salt, password);
            Cipher cipher=Cipher.getInstance("AES/CBC/PKCS5Padding");cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,0,32,"AES"),new IvParameterSpec(iv));
            byte[] encrypted=cipher.doFinal(zipped.toByteArray());if(encrypted.length+72>MAX_FILE)throw new IOException("备份超过 64 MiB，请分联系人导出");
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            output.write(password == null ? MAGIC : PROTECTED);
            output.write(salt);
            output.write(iv);
            output.write(encrypted);
            Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,32,32,"HmacSHA256"));output.write(mac.doFinal(output.toByteArray()));return output.toByteArray();
        }catch(GeneralSecurityException error){throw new IOException("系统无法加密备份",error);}
    }
    public static byte[] decode(byte[] bytes)throws IOException {
        return decode(bytes, null);
    }
    public static byte[] decode(byte[] bytes, String password) throws IOException {
        boolean locked = protectedHeader(bytes);
        if (bytes.length < 88 || bytes.length > MAX_FILE || (bytes.length - 72) % 16 != 0
                || (!locked && !Arrays.equals(MAGIC, Arrays.copyOf(bytes, 8)))) {
            throw new IOException("不是有效的飞Q聊天备份");
        }
        if (locked != (password != null)) throw new IOException(INVALID_BACKUP);
        try {
            byte[] key = keys(Arrays.copyOfRange(bytes, 8, 24), password);
            int body = bytes.length - 32;
            Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,32,32,"HmacSHA256"));mac.update(bytes,0,body);
            if (!MessageDigest.isEqual(mac.doFinal(), Arrays.copyOfRange(bytes, body, bytes.length))) {
                throw new IOException(locked ? INVALID_BACKUP : "备份校验失败：文件损坏或被修改，原记录未更改");
            }
            Cipher cipher=Cipher.getInstance("AES/CBC/PKCS5Padding");cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key,0,32,"AES"),new IvParameterSpec(bytes,24,16));
            byte[] zipped=cipher.doFinal(bytes,40,body-40);
            try(GZIPInputStream input=new GZIPInputStream(new ByteArrayInputStream(zipped));ByteArrayOutputStream output=new ByteArrayOutputStream()) {
                byte[] block=new byte[65536];int read;while((read=input.read(block))>=0){if(output.size()+(long)read>MAX_PLAIN)throw new IOException("备份解压大小超过 128 MiB");output.write(block,0,read);}return output.toByteArray();
            }
        }catch(GeneralSecurityException error){throw new IOException("备份解密失败，原记录未更改",error);}
    }
    public static byte[] read(InputStream input)throws IOException {
        if(input==null)throw new IOException("无法打开备份文件");
        ByteArrayOutputStream output=new ByteArrayOutputStream();byte[] block=new byte[65536];int count;
        while((count=input.read(block))>=0){if(output.size()+(long)count>MAX_FILE)throw new IOException("备份文件超过 64 MiB");output.write(block,0,count);}return output.toByteArray();
    }
}
