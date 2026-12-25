package org.feiqlight.android.core;

public final class TransferStage {
    public static final String AWAITING_SAVE="已发送，等待校验保存", REPLAY_SENDING="重新发送中", REPLAY_AWAITING_SAVE="重新发送完毕，等待校验保存", REPLAY_INTERRUPTED="重新发送中断，保留上次结果";
    private TransferStage() {}
    public static boolean replay(String state) { return REPLAY_SENDING.equals(state)||REPLAY_AWAITING_SAVE.equals(state); }
    public static boolean movingBytes(String state) { return "发送中".equals(state)||REPLAY_SENDING.equals(state)||state!=null&&state.startsWith("接收中"); }
    public static boolean finishing(String state) {
        if (state == null) return false;
        return AWAITING_SAVE.equals(state) || REPLAY_AWAITING_SAVE.equals(state)
                || state.startsWith("正在校验") || state.startsWith("正在核验") || state.startsWith("保存中");
    }
    static boolean connecting(String state) {
        return "连接中".equals(state) || state != null && state.startsWith("连接中 · ");
    }
    public static boolean active(String state) {
        return movingBytes(state) || finishing(state) || "排队中".equals(state) || connecting(state);
    }
    public static boolean showsPercent(String state,int percent) { return percent>0||active(state)||"等待对方接收".equals(state)||state!=null&&state.startsWith("待接收")||"已暂停".equals(state); }
}
