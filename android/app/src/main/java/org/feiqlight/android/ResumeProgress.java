package org.feiqlight.android;

import java.util.HashMap;
import java.util.Map;
import org.feiqlight.android.core.IncomingBatchState;
import org.feiqlight.android.core.ReceiveRetry;

/** 主线程只保留本次操作的逐件结果，避免跨页汇总依赖会被淘汰的进度缓存。 */
final class ResumeProgress {
    private enum Outcome { PENDING, SAVED, FAILED, STOPPED }
    private final Map<String, Outcome> items = new HashMap<>();
    private int saved, failed, stopped;

    void clear() {
        items.clear();
        saved = 0;
        failed = 0;
        stopped = 0;
    }

    void add(String key, boolean accepted) {
        items.putIfAbsent(key, Outcome.PENDING);
        if (!accepted) update(key, null);
    }

    void update(String key, ChatService.FileProgress value) {
        Outcome before = items.get(key);
        if (before == null) return;
        Outcome after;
        if (value == null) after = Outcome.FAILED;
        else if (IncomingBatchState.SAVED.equals(value.state)) after = Outcome.SAVED;
        else if (value.retryPolicy == ReceiveRetry.ACTIVE) after = Outcome.PENDING;
        else if (value.retryPolicy == ReceiveRetry.INTERRUPTED || ReceivedStorage.UNAVAILABLE.equals(value.state)
                || "设备身份核对未通过".equals(value.state)) after = Outcome.FAILED;
        else after = Outcome.STOPPED;
        if (after == before) return;
        if (before == Outcome.SAVED) saved--;
        if (before == Outcome.FAILED) failed--;
        if (before == Outcome.STOPPED) stopped--;
        items.put(key, after);
        if (after == Outcome.SAVED) saved++;
        if (after == Outcome.FAILED) failed++;
        if (after == Outcome.STOPPED) stopped++;
    }

    String summary() {
        if (items.size() < 2) return "";
        return I18n.tf("本次接收 {0} / {1}", saved, items.size())
                + (failed > 0 ? " · " + I18n.tf("失败 {0}", failed) : "")
                + (stopped > 0 ? " · " + I18n.tf("已停止 {0}", stopped) : "");
    }
}
