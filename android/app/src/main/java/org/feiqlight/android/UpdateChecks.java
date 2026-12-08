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
    private boolean manualRequested;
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
        if (pending != null && !pending.isDone()) {
            manualRequested |= manual;
            return pending;
        }
        manualRequested = manual;
        CompletableFuture<UpdateChecker> task = new CompletableFuture<>();
        pending = task;
        Thread thread = new Thread(() -> {
            try {
                UpdateChecker result = fetch.call();
                synchronized (this) {
                    SharedPreferences.Editor saved = state.edit()
                            .putLong("attempt", now.getAsLong()).putLong("success", now.getAsLong())
                            .putString("version", result.version).putString("page", result.page);
                    if (manualRequested) saved.putString("notified", result.version);
                    saved.apply();
                    task.complete(result);
                }
            } catch (Exception failure) {
                synchronized (this) {
                    state.edit().putLong("attempt", now.getAsLong()).apply();
                    task.completeExceptionally(failure);
                }
            }
        }, "check-update");
        thread.setDaemon(true);
        thread.start();
        return task;
    }

    synchronized UpdateChecker unseen() {
        String version = state.getString("version", "");
        if (version.isEmpty() || version.equals(state.getString("notified", ""))) return null;
        try {
            if (UpdateChecker.compare(version, BuildConfig.VERSION_NAME) <= 0) return null;
            String page = state.getString("page", "");
            if (!page.startsWith(UpdateChecker.REPOSITORY + "/releases/tag/")) return null;
            return new UpdateChecker(version, page);
        } catch (NumberFormatException | ArrayIndexOutOfBoundsException invalid) {
            return null;
        }
    }

    synchronized void notified(UpdateChecker result) {
        state.edit().putString("notified", result.version).apply();
    }
}
