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
    private static final byte[] MAGIC="FQHIST01".getBytes(StandardCharsets.US_ASCII);
    private static final String FORMAT_KEY="FeiQ portable history format 1 / application-managed encryption";
    private HistoryCipher(){}
    private static byte[] keys(byte[] salt)throws GeneralSecurityException {
        byte[] master=MessageDigest.getInstance("SHA-512").digest(FORMAT_KEY.getBytes(StandardCharsets.UTF_8));
        Mac mac=Mac.getInstance("HmacSHA512");mac.init(new SecretKeySpec(master,"HmacSHA512"));return mac.doFinal(salt);
    }
    public static byte[] encode(byte[] plain)throws IOException {
        if(plain.length>MAX_PLAIN)throw new IOException("记录超过单份备份限制，请分联系人导出");
        try {
            ByteArrayOutputStream zipped=new ByteArrayOutputStream();try(GZIPOutputStream gzip=new GZIPOutputStream(zipped)){gzip.write(plain);}
            SecureRandom random=new SecureRandom();byte[] salt=new byte[16],iv=new byte[16];random.nextBytes(salt);random.nextBytes(iv);byte[] key=keys(salt);
            Cipher cipher=Cipher.getInstance("AES/CBC/PKCS5Padding");cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,0,32,"AES"),new IvParameterSpec(iv));
            byte[] encrypted=cipher.doFinal(zipped.toByteArray());if(encrypted.length+72>MAX_FILE)throw new IOException("备份超过 64 MiB，请分联系人导出");
            ByteArrayOutputStream output=new ByteArrayOutputStream();output.write(MAGIC);output.write(salt);output.write(iv);output.write(encrypted);
            Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,32,32,"HmacSHA256"));output.write(mac.doFinal(output.toByteArray()));return output.toByteArray();
        }catch(GeneralSecurityException error){throw new IOException("系统无法加密备份",error);}
    }
    public static byte[] decode(byte[] bytes)throws IOException {
        if(bytes.length<88||bytes.length>MAX_FILE||(bytes.length-72)%16!=0||!Arrays.equals(MAGIC,Arrays.copyOf(bytes,8)))throw new IOException("不是有效的飞Q聊天备份");
        try {
            byte[] key=keys(Arrays.copyOfRange(bytes,8,24));int body=bytes.length-32;
            Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,32,32,"HmacSHA256"));mac.update(bytes,0,body);
            if(!MessageDigest.isEqual(mac.doFinal(),Arrays.copyOfRange(bytes,body,bytes.length)))throw new IOException("备份校验失败：文件损坏或被修改，原记录未更改");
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
