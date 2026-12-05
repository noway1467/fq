package org.feiqlight.android;

import android.content.ComponentName;
import android.content.Context;
import android.os.Binder;
import android.os.Process;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 临时授权进程仅恢复当前用户的本应用辅助，不接受命令或组件参数。 */
public final class BackgroundAssistUserService extends IBackgroundAssistControl.Stub {
    interface SettingsAccess {
        String services() throws IOException, InterruptedException;
        void services(String value) throws IOException, InterruptedException;
        void enable() throws IOException, InterruptedException;
    }

    private final int ownerUid;
    private final int userId;
    private final ComponentName component;
    private volatile boolean canceled;
    private volatile java.lang.Process command;
    SettingsAccess settings = new SettingsAccess() {
        @Override public String services() throws IOException, InterruptedException {
            return execute("get", "enabled_accessibility_services", null);
        }
        @Override public void services(String value) throws IOException, InterruptedException {
            execute("put", "enabled_accessibility_services", value);
        }
        @Override public void enable() throws IOException, InterruptedException {
            execute("put", "accessibility_enabled", "1");
        }
    };

    public BackgroundAssistUserService(Context context) {
        ownerUid = context.getApplicationInfo().uid;
        userId = ownerUid / 100000;
        component = new ComponentName(context.getPackageName(), BackgroundAssistService.class.getName());
    }

    @Override public String restoreAssist() {
        requireOwner();
        if (canceled) return "后台辅助恢复已取消";
        try {
            if (Process.myUid() == 0) {
                android.system.Os.setgid(2000);
                android.system.Os.setuid(2000);
            }
            if (Process.myUid() != 2000) throw new SecurityException("辅助恢复进程必须使用 shell 身份");
            List<String> previous = names(settings.services());
            List<String> others = withoutOwn(previous);
            if (previous.size() != others.size()) {
                if (canceled) return "后台辅助恢复已取消";
                settings.services(String.join(":", others));
                // 系统必须看到两次独立变更，才能重绑已经登记但失联的辅助。
                Thread.sleep(1000);
            }
            if (canceled) return "后台辅助恢复已取消";
            // 重新读取，保留等待期间其它应用新增或撤销的辅助。
            List<String> current = withoutOwn(names(settings.services()));
            current.add(component.flattenToString());
            if (canceled) return "后台辅助恢复已取消";
            settings.enable();
            if (canceled) return "后台辅助恢复已取消";
            settings.services(String.join(":", current));
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "后台辅助恢复已取消";
        } catch (IOException | android.system.ErrnoException | RuntimeException failure) {
            Log.w("FeiQ", "授权辅助恢复失败", failure);
            return "后台辅助恢复失败，请检查 Shizuku 授权后重试";
        }
    }

    private static List<String> names(String value) {
        List<String> result = new ArrayList<>();
        if (value == null || value.isEmpty() || "null".equals(value)) return result;
        for (String name : value.split(":")) if (!name.isEmpty()) result.add(name);
        return result;
    }

    private List<String> withoutOwn(List<String> source) {
        List<String> result = new ArrayList<>();
        for (String name : source) {
            if (!component.equals(ComponentName.unflattenFromString(name))) result.add(name);
        }
        return result;
    }

    private String execute(String operation, String key, String value) throws IOException, InterruptedException {
        List<String> args = new ArrayList<>();
        args.add("settings");
        args.add("--user");
        args.add(Integer.toString(userId));
        args.add(operation);
        args.add("secure");
        args.add(key);
        if (value != null) args.add(value);
        java.lang.Process process = Runtime.getRuntime().exec(args.toArray(new String[0]));
        command = process;
        try {
            if (canceled) throw new IOException("辅助恢复已取消");
            if (!process.waitFor(3, TimeUnit.SECONDS)) throw new IOException("系统设置响应超时");
            if (process.exitValue() != 0) throw new IOException("系统设置操作未成功");
            try (InputStream input = process.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (output.size() + count > 32768) throw new IOException("系统辅助列表过大");
                    output.write(buffer, 0, count);
                }
                return output.toString(StandardCharsets.UTF_8.name()).trim();
            }
        } finally {
            command = null;
            process.destroy();
            process.getInputStream().close();
            process.getErrorStream().close();
            process.getOutputStream().close();
        }
    }

    private void requireOwner() {
        if (Binder.getCallingUid() != ownerUid) throw new SecurityException("仅允许所属飞Q进程恢复辅助");
    }

    @Override public void cancel() {
        requireOwner();
        canceled = true;
        java.lang.Process active = command;
        if (active != null) active.destroy();
    }

    @Override public void destroy() {
        int caller = Binder.getCallingUid();
        if (caller != ownerUid && caller != 0 && caller != 2000) throw new SecurityException("无权停止辅助恢复服务");
        canceled = true;
        java.lang.Process active = command;
        if (active != null) active.destroy();
        System.exit(0);
    }
}
