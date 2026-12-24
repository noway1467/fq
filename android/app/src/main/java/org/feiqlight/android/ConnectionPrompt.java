package org.feiqlight.android;

import android.app.Dialog;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

final class ConnectionPrompt {
    private ConnectionPrompt() {}

    static Dialog pairing(MainActivity host, String name, String code, boolean scanned, Runnable accept) {
        String detail = scanned ? "请确认是你刚扫码的设备。" : "请核对两台设备上的配对码，一致后再继续。";
        return show(host, scanned ? "扫码配对请求" : "核对设备安全身份", name, code,
                detail + "信任后可在联系人菜单撤销。", null, scanned ? "允许连接" : "信任并继续", accept);
    }

    static void clipboard(MainActivity host, String name, Switch screenshots, Runnable accept) {
        show(host, "开启剪贴板同步", name, null, "开启后，双方可同步剪贴板中的文字和图片。",
                screenshots, "确认信任", accept);
    }

    private static Dialog show(MainActivity host, String title, String device, String code, String detail,
            Switch option, String action, Runnable accept) {
        LinearLayout panel = host.column();
        String name = device == null || device.trim().isEmpty() ? I18n.t("未命名设备") : device;
        TextView identity = host.text(name, 16, host.INK);
        identity.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        identity.setContentDescription(I18n.t("对方设备，") + name);
        identity.setCompoundDrawablesWithIntrinsicBounds(new MenuIcon(host, "联系人", host.BLUE), null, null, null);
        identity.setCompoundDrawablePadding(host.dp(10));
        identity.setGravity(Gravity.CENTER_VERTICAL);
        panel.addView(identity, host.settingsUi.settingSpacing(0, 14));
        if (code != null) {
            LinearLayout card = host.column();
            card.setBackground(host.shape(host.PALE, 14));
            card.setPadding(host.dp(10), host.dp(12), host.dp(10), host.dp(12));
            TextView caption = host.text(I18n.t("配对码"), 13, host.MUTED);
            caption.setGravity(Gravity.CENTER);
            card.addView(caption, new LinearLayout.LayoutParams(-1, -2));
            TextView value = host.text(code, 22, MainActivity.blendColor(host.BLUE, host.INK, .62f));
            value.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            value.setGravity(Gravity.CENTER);
            value.setTextDirection(TextView.TEXT_DIRECTION_LTR);
            value.setMaxLines(1);
            value.setAutoSizeTextTypeUniformWithConfiguration(12, 23, 1, TypedValue.COMPLEX_UNIT_DIP);
            card.addView(value, new LinearLayout.LayoutParams(-1, host.dp(38)));
            panel.addView(card, host.settingsUi.settingSpacing(0, 12));
        }
        TextView explanation = host.text(I18n.t(detail), 14, MainActivity.blendColor(host.INK, host.MUTED, .8f));
        explanation.setLineSpacing(host.dp(4), 1f);
        panel.addView(explanation, host.settingsUi.settingSpacing(0, 16));
        if (option != null) {
            option.setBackground(host.shape(host.PALE, 12));
            option.setPadding(host.dp(12), host.dp(6), host.dp(12), host.dp(6));
            panel.addView(option, host.settingsUi.settingSpacing(0, 16));
        }
        Button cancel = host.button(I18n.t("取消"), false);
        Button allow = host.button(I18n.t(action), true);
        allow.setTag("sheet-primary");
        panel.addView(host.settingsUi.settingActions(cancel, allow));
        Dialog dialog = host.sheet(title, panel, null, null);
        cancel.setOnClickListener(v -> dialog.dismiss());
        allow.setOnClickListener(v -> {
            if (!dialog.isShowing()) return;
            try {
                accept.run();
            } finally {
                dialog.dismiss();
            }
        });
        return dialog;
    }
}
