package org.feiqlight.android;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

final class ToolsPairings {
    private final SharedPreferences preferences;
    ToolsPairings(Context context){preferences=context.getSharedPreferences("tools_pairings",Context.MODE_PRIVATE);}
    private static String hash(String token){
        try{return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private static long until(String value){try{return Long.parseLong(value.substring(value.lastIndexOf('|')+1));}catch(NumberFormatException e){return 0;}}
    boolean contains(String token,String scope){
        if(token.length()!=64)return false;
        String value=preferences.getString(hash(token),"");
        return value.startsWith(scope+"|")&&value.substring(0,value.lastIndexOf('|')).equals(scope)&&until(value)>System.currentTimeMillis();
    }
    boolean alwaysAllows(String token,String scope){return contains(token,scope)&&preferences.getBoolean("allow:"+hash(token),false);}
    void allowAlways(String token)throws IOException{if(!preferences.edit().putBoolean("allow:"+hash(token),true).commit())throw new IOException("无法保存设备授权");}
    String remember(String token,String scope)throws IOException{
        if(contains(token,scope))return token;
        token=SharedFiles.random(32);SharedPreferences.Editor editor=preferences.edit();
        List<Map.Entry<String,?>> entries=new ArrayList<>(preferences.getAll().entrySet());entries.removeIf(e->e.getKey().startsWith("allow:"));
        entries.sort(Comparator.comparingLong(e->until(String.valueOf(e.getValue()))));
        for(int i=0;i<entries.size();i++)if(i<entries.size()-31||until(String.valueOf(entries.get(i).getValue()))<=System.currentTimeMillis()){editor.remove(entries.get(i).getKey());editor.remove("allow:"+entries.get(i).getKey());}
        if(!editor.putString(hash(token),scope+"|"+(System.currentTimeMillis()+7776000000L)).commit())throw new IOException("无法保存配对记录");
        return token;
    }
    void clear()throws IOException{if(!preferences.edit().clear().commit())throw new IOException("无法清除配对记录");}
    void clearScope(boolean phoneRemote)throws IOException{
        SharedPreferences.Editor editor=preferences.edit();
        for(Map.Entry<String,?> entry:preferences.getAll().entrySet())if(entry.getValue() instanceof String){
            String value=(String)entry.getValue();
            if(phoneRemote?value.startsWith("phone-remote|"):value.startsWith("share:")){
                editor.remove(entry.getKey());editor.remove("allow:"+entry.getKey());
            }
        }
        if(!editor.commit())throw new IOException("无法清除配对记录");
    }
    void changeShareScope(String previous, String next) throws IOException {
        if (previous.equals(next)) return;
        SharedPreferences.Editor editor = preferences.edit();
        Map<String, String> originals = new HashMap<>();
        for (Map.Entry<String, ?> entry : preferences.getAll().entrySet()) {
            if (!(entry.getValue() instanceof String)) continue;
            String value = (String) entry.getValue();
            int end = value.lastIndexOf('|');
            if (end < 0) continue;
            String scope = value.substring(0, end);
            if (scope.equals(previous) || scope.startsWith(previous + "|tls=")) {
                originals.put(entry.getKey(), value);
                editor.putString(entry.getKey(), next + value.substring(previous.length()));
            }
        }
        if (originals.isEmpty() || editor.commit()) return;
        SharedPreferences.Editor rollback = preferences.edit();
        for (Map.Entry<String, String> entry : originals.entrySet()) {
            String changed = next + entry.getValue().substring(previous.length());
            if (changed.equals(preferences.getString(entry.getKey(), null))) {
                rollback.putString(entry.getKey(), entry.getValue());
            }
        }
        if (!rollback.commit()) throw new IOException("共享配对更新失败，请检查存储空间后重新配对");
        throw new IOException("共享配对更新失败，已保留原目录");
    }
    void forgetFingerprint(String fingerprint)throws IOException{
        SharedPreferences.Editor editor=preferences.edit();String suffix="|tls="+fingerprint;
        for(Map.Entry<String,?> entry:preferences.getAll().entrySet())if(entry.getValue() instanceof String){String value=(String)entry.getValue();int end=value.lastIndexOf('|');if(end>=0&&value.substring(0,end).endsWith(suffix)){editor.remove(entry.getKey());editor.remove("allow:"+entry.getKey());}}
        if(!editor.commit())throw new IOException("无法清除设备配对记录");
    }
}
