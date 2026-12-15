package org.feiqlight.android.core;

/** 出站投递的持久编号，不进入网络报文。旧版含混的身份错误只能在已固定证书的恢复入口使用。 */
public enum SendRetry {
    STOPPED(0), RETRYABLE(1), AWAITING_ACK(2), LEGACY_IDENTITY(3), MANUAL(4);
    public final int code;
    SendRetry(int code) { this.code = code; }

    public static SendRetry legacy(String label) {
        if (label == null) return STOPPED;
        switch (label) {
            case LanNode.Message.STOPPED_TEXT: case "设备身份核对未通过，未确认送达":
            case "设备信任已撤销，未确认送达": case "未确认送达": return MANUAL;
            case "等待确认": return AWAITING_ACK;
            case "身份核对未通过，未确认送达": return LEGACY_IDENTITY;
            case LanNode.Message.WAITING_TEXT: case "网络已切换，未确认送达": case "上次退出，未确认送达":
            case "已退出，未确认送达": case "已断开，未确认送达": case "未确认送达，请检查网络后重发": case "发送失败": return RETRYABLE;
            default: return STOPPED;
        }
    }

    public static SendRetry persisted(int code, String label) {
        if (code == -1) return legacy(label);
        if (code == STOPPED.code && legacy(label) == MANUAL) return MANUAL;
        for (SendRetry value : values()) if (value.code == code) return value;
        return STOPPED;
    }

    public static SendRetry of(LanNode.Message message) {
        return message.retry != null && java.util.Objects.equals(message.retryLabel, message.state)
                ? message.retry : legacy(message.state);
    }
    public void set(LanNode.Message message, String label) {
        message.state = label;
        message.retryLabel = label;
        message.retry = this;
    }
}
