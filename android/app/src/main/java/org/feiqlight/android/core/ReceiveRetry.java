package org.feiqlight.android.core;

/** 持久化编号与 Windows 对齐。运行中的任务只在从历史恢复时转为中断项。 */
public enum ReceiveRetry {
    STOPPED(0), INVITATION(1), INTERRUPTED(2), ACTIVE(3);

    public final int code;
    public static final int MAX_ATTEMPTS = 4;
    public static int delayMillis(int attempt) {
        if (attempt == 1) return 2000;
        if (attempt == 2) return 5000;
        return 15000;
    }
    ReceiveRetry(int code) { this.code = code; }

    public boolean eligible(boolean automatic) { return this == INTERRUPTED || automatic && this == INVITATION; }

    public static ReceiveRetry persisted(int code, String legacy) {
        switch (code) {
            case -1: return legacy(legacy);
            case 1: return INVITATION;
            case 2: return INTERRUPTED;
            case 3: return ACTIVE;
            default: return STOPPED;
        }
    }

    public static ReceiveRetry legacy(String state) {
        if (state == null) return STOPPED;
        if (state.startsWith("待接收") || state.equals("等待接收")) return INVITATION;
        if (state.startsWith("已恢复") || state.startsWith("接收失败") || state.equals("连接已断开")
                || state.equals("上次退出，未完成") || state.equals("上次退出 · 点击续传")) return INTERRUPTED;
        if (TransferStage.active(state) || state.startsWith("正在校验") || state.startsWith("正在核验")) return ACTIVE;
        return STOPPED;
    }
}
