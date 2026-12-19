package org.feiqlight.android;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

/** 手动与自动共用一次在途请求；检查记录独立于设置页的保存快照。 */
final class UpdateChecks {
    private static final Map<Context, UpdateChecks> INSTANCES = new WeakHashMap<>();
    private static final long DAY = 24 * 60 * 60 * 1000L;
    private static final long RETRY = 15 * 60 * 1000L;
    private final SharedPreferences state;
    private final Callable<UpdateChecker> fetch;
    private final LongSupplier now;
    private CompletableFuture<UpdateChecker> pending;
    private int manualRevision;

    static synchronized UpdateChecks get(Context context) {
        Context application = context.getApplicationContext();
        UpdateChecks existing = INSTANCES.get(application);
        if (existing == null) {
            existing = new UpdateChecks(application.getSharedPreferences("update_state", Context.MODE_PRIVATE),
                    UpdateChecker::check, System::currentTimeMillis);
            INSTANCES.put(application, existing);
        }
        return existing;
    }

    UpdateChecks(SharedPreferences state, Callable<UpdateChecker> fetch, LongSupplier now) {
        this.state = state;
        this.fetch = fetch;
        this.now = now;
    }

    synchronized boolean due() {
        long time = now.getAsLong();
        return elapsed(time, state.getLong("success", 0), DAY)
                && elapsed(time, state.getLong("attempt", 0), RETRY);
    }

    private static boolean elapsed(long time, long previous, long interval) {
        return previous <= 0 || time < previous || time - previous >= interval;
    }

    synchronized int manualRevision() { return manualRevision; }

    synchronized CompletableFuture<UpdateChecker> check(boolean manual) {
        if (manual) manualRevision++;
        if (pending != null && !pending.isDone()) return pending;
        CompletableFuture<UpdateChecker> task = new CompletableFuture<>();
        pending = task;
        Thread thread = new Thread(() -> {
            try {
                UpdateChecker result = fetch.call();
                synchronized (this) {
                    long current = now.getAsLong();
                    SharedPreferences.Editor saved = state.edit()
                            .putLong("attempt", current)
                            .putLong("success", current)
                            .putString("version", result.version)
                            .putString("page", result.page)
                            .putString("notes", result.notes)
                            .putBoolean("last_failed", false)
                            .putString("last_error", "");
                    saved.apply();
                    task.complete(result);
                }
            } catch (Exception failure) {
                synchronized (this) {
                    String message = UpdateChecker.errorMessage(failure);
                    state.edit()
                            .putLong("attempt", now.getAsLong())
                            .putBoolean("last_failed", true)
                            .putString("last_error", message == null ? "检查失败" : message)
                            .apply();
                    task.completeExceptionally(failure);
                }
            }
        }, "check-update");
        thread.setDaemon(true);
        thread.start();
        return task;
    }

    synchronized String statusSummary() {
        long attempt = state.getLong("attempt", 0);
        long success = state.getLong("success", 0);
        if (attempt <= 0 && success <= 0) return "最近检查：尚未检查";
        String version = state.getString("version", "");
        boolean failed = state.getBoolean("last_failed", false);
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA);
        if (failed) {
            String timeText = fmt.format(new java.util.Date(attempt));
            String error = state.getString("last_error", "");
            if (error == null || error.isEmpty()) error = "检查失败";
            String line = "最近检查：" + timeText + " · 检查失败（" + error + "）";
            if (success > 0 && !version.isEmpty()) {
                boolean newer = false;
                try { newer = UpdateChecker.compare(version, BuildConfig.VERSION_NAME) > 0; }
                catch (RuntimeException ignored) {}
                line += "\n上次成功：" + fmt.format(new java.util.Date(success)) + " · "
                        + (newer ? "发现新版 " + version : "已是最新版 " + version);
            }
            return line;
        }
        long ticks = success > 0 ? success : attempt;
        String timeText = fmt.format(new java.util.Date(ticks));
        if (version.isEmpty()) return "最近检查：" + timeText + " · 检查完成";
        boolean newer = false;
        try { newer = UpdateChecker.compare(version, BuildConfig.VERSION_NAME) > 0; }
        catch (RuntimeException ignored) {}
        return "最近检查：" + timeText + " · "
                + (newer ? "发现新版 " + version : "当前已是最新版本 " + BuildConfig.VERSION_NAME);
    }

    synchronized UpdateChecker unseen() {
        String version = state.getString("version", "");
        if (version.isEmpty() || version.equals(state.getString("notified", ""))) return null;
        try {
            if (UpdateChecker.compare(version, BuildConfig.VERSION_NAME) <= 0) return null;
            String page = state.getString("page", "");
            if (!page.startsWith(UpdateChecker.REPOSITORY + "/releases/tag/")) return null;
            return new UpdateChecker(version, page, state.getString("notes", ""));
        } catch (NumberFormatException | ArrayIndexOutOfBoundsException invalid) {
            return null;
        }
    }

    synchronized void notified(UpdateChecker result) {
        state.edit().putString("notified", result.version).apply();
    }
}
