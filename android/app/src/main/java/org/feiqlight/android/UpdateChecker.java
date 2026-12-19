package org.feiqlight.android;

import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.regex.*;

final class UpdateChecker {
    static final class CheckFailure extends IOException {
        CheckFailure(String message) { super(message); }
        CheckFailure(String message, Throwable cause) { super(message, cause); }
    }
    static String errorMessage(Throwable failure) {
        if (failure instanceof SocketTimeoutException) return "检查更新超时，请稍后重试";
        if (failure instanceof UnknownHostException) return "无法连接更新服务器，请检查网络";
        if (failure instanceof CheckFailure) return failure.getMessage();
        return "无法检查更新，请检查网络后重试";
    }
    static final String REPOSITORY = "https://github.com/noway1467/fq";
    private static final int MAX_NOTES_LENGTH = 4000;
    private static final Pattern HEADING = Pattern.compile("^\\s*#{1,6}\\s+");
    private static final Pattern BULLET = Pattern.compile("^(\\s*)[-*+]\\s+");
    private static final Pattern LINK = Pattern.compile("\\[([^\\[\\]]+)\\]\\(https?://[^)\\s]+\\)");
    private static final Pattern BOLD = Pattern.compile("\\*\\*([^*\\n]+?)\\*\\*");
    private static final Pattern INLINE_CODE = Pattern.compile("`([^`\\n]+?)`");
    final String version, page, notes;

    UpdateChecker(String version, String page) {
        this(version, page, "");
    }

    UpdateChecker(String version, String page, String notes) {
        this.version = version;
        this.page = page;
        this.notes = normalizeNotes(notes);
    }

    static String normalizeNotes(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        String[] rawLines = normalized.split("\n", -1);
        java.util.List<String> lines = new java.util.ArrayList<>(rawLines.length);
        boolean previousBlank = true;
        for (String entry : rawLines) {
            int end = entry.length();
            while (end > 0 && Character.isWhitespace(entry.charAt(end - 1))) end--;
            String line = entry.substring(0, end);
            if (line.trim().isEmpty()) {
                if (!previousBlank) {
                    lines.add("");
                    previousBlank = true;
                }
                continue;
            }
            line = HEADING.matcher(line).replaceFirst("");
            line = BULLET.matcher(line).replaceFirst("$1• ");
            line = LINK.matcher(line).replaceAll("$1");
            line = BOLD.matcher(line).replaceAll("$1");
            line = INLINE_CODE.matcher(line).replaceAll("$1");
            lines.add(line);
            previousBlank = false;
        }
        while (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);
        String text = String.join("\n", lines);
        if (text.length() > MAX_NOTES_LENGTH) {
            int cut = MAX_NOTES_LENGTH - 1;
            if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) cut--;
            while (cut > 0 && Character.isWhitespace(text.charAt(cut - 1))) cut--;
            text = text.substring(0, cut) + "…";
        }
        return text;
    }

    static UpdateChecker parse(String content) throws IOException {
        try {
            JSONObject release = new JSONObject(content);
            if (release.has("draft") && !(release.get("draft") instanceof Boolean)
                    || release.has("prerelease") && !(release.get("prerelease") instanceof Boolean)) {
                throw new CheckFailure("更新信息无效，请稍后重试");
            }
            if (release.optBoolean("draft", false) || release.optBoolean("prerelease", false)) {
                throw new CheckFailure("更新信息无效，请稍后重试");
            }
            Matcher number = Pattern.compile("^v?(\\d+\\.\\d+\\.\\d+)(?:-[A-Za-z0-9.]+)?$")
                    .matcher(release.getString("tag_name"));
            String page = release.getString("html_url");
            if (!number.matches() || !page.startsWith(REPOSITORY + "/releases/tag/")) {
                throw new CheckFailure("更新信息无效，请稍后重试");
            }
            String version = number.group(1);
            compare(version, version);
            Object body = release.opt("body");
            String notes = body instanceof String ? normalizeNotes((String) body) : "";
            return new UpdateChecker(version, page, notes);
        } catch (org.json.JSONException | NumberFormatException error) {
            throw new CheckFailure("更新信息无效，请稍后重试", error);
        }
    }
    static int compare(String first,String second) {
        String[] left=first.split("\\."),right=second.split("\\.");
        for(int index=0;index<3;index++){int result=Integer.compare(Integer.parseInt(left[index]),Integer.parseInt(right[index]));if(result!=0)return result;}
        return 0;
    }
    static UpdateChecker check()throws IOException {
        HttpURLConnection connection=(HttpURLConnection)new URL("https://api.github.com/repos"+new URL(REPOSITORY).getPath()+"/releases/latest").openConnection();
        connection.setConnectTimeout(10000);connection.setReadTimeout(10000);connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("User-Agent","FeiQ-Update");connection.setRequestProperty("Accept","application/vnd.github+json");
        java.util.Timer timer=new java.util.Timer("update-deadline",true);
        timer.schedule(new java.util.TimerTask(){public void run(){connection.disconnect();}},15000);
        try {
            int status=connection.getResponseCode();
            if(status==404)throw new CheckFailure("暂时没有已发布的版本");
            if(status==403||status==429)throw new CheckFailure("检查更新过于频繁，请稍后重试");
            if(status!=200)throw new CheckFailure("无法检查更新，请稍后重试");
            try(InputStream input=connection.getInputStream();ByteArrayOutputStream data=new ByteArrayOutputStream()){
                byte[] buffer=new byte[8192];int count;
                while((count=input.read(buffer))!=-1){if(data.size()+count>1048576)throw new CheckFailure("更新信息过大，请稍后重试");data.write(buffer,0,count);}
                return parse(data.toString(StandardCharsets.UTF_8.name()));
            }
        }finally{timer.cancel();connection.disconnect();}
    }
}
