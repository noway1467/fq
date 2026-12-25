package org.feiqlight.android;

import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.TransferRate;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.feiqlight.android.core.Protocol;

/** 负责全屏设置页（通用/外观/文件/诊断）、头像选择器、Shizuku 后台剪贴板面板与设置控件构建。 */
final class SettingsUi {
    private final MainActivity a;
    final HistoryCleanupUi cleanupUi;

    SettingsUi(MainActivity activity) {
        this.a = activity;
        cleanupUi = new HistoryCleanupUi(activity);
    }

    boolean openSystemSettings(String unavailableMessage, Intent... choices) {
        if (openSystemSettings(a, choices)) return true;
        a.error(unavailableMessage);
        return false;
    }

    static boolean openSystemSettings(android.app.Activity owner, Intent... choices) {
        for (Intent intent : choices) {
            try {
                owner.startActivity(intent);
                return true;
            } catch (ActivityNotFoundException | SecurityException unavailable) {
                // 厂商详情页可能缺失或限制普通应用；依次尝试公开设置入口。
            }
        }
        return false;
    }

    void openBatterySettings() {
        openSystemSettings("无法打开电池设置，请在系统设置中管理飞Q后台权限",
                new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + a.getPackageName())));
    }

    void showShizukuClipboard() { a.clipboardSettingsUi.show(); }

    void settings() {
        settings(0);
    }

    void settings(int initialPage) {
        SharedPreferences prefs = a.getSharedPreferences("settings", MainActivity.MODE_PRIVATE);
        LinearLayout box = a.column();
        settingHeading(box, "个人资料");
        String normalizedAvatar = Protocol.normalizeAvatar(prefs.getString("avatar", "default"));
        final String[] avatarValue = {normalizedAvatar == null ? "default" : normalizedAvatar};
        String self = "device:" + prefs.getString("device_id", "");

        LinearLayout avatarRow = a.row();
        TextView portrait = a.text("", 18, a.INK);
        portrait.setContentDescription(I18n.t("个人头像"));
        a.bindAvatar(portrait, self, I18n.t("个人头像"), false, avatarValue[0]);
        avatarRow.addView(portrait, new LinearLayout.LayoutParams(a.dp(64), a.dp(64)));
        Button changeAvatar = a.viewsUi.styleCardAction(a.button(I18n.t("更换头像"), false), null);
        LinearLayout.LayoutParams avatarButton = a.weight();
        avatarButton.leftMargin = a.dp(12);
        avatarRow.addView(changeAvatar, avatarButton);
        box.addView(avatarRow, settingSpacing(0, 10));
        changeAvatar.setOnClickListener(v -> a.appearanceUi.showAvatarPicker(avatarValue[0], value -> {
            avatarValue[0] = value;
            a.bindAvatar(portrait, self, I18n.t("个人头像"), false, value);
        }));

        EditText name = a.fileActionsUi.formField(box, "昵称", prefs.getString("name", Build.MODEL));
        EditText group = a.fileActionsUi.formField(box, "部门", prefs.getString("group", "我的局域网"));

        settingHeading(box, "语言");
        String initialLanguage = I18n.normalize(prefs.getString(I18n.KEY, I18n.ZH));
        final String[] languageValue = {initialLanguage};
        box.addView(a.viewsUi.languageSelector(initialLanguage, value -> languageValue[0] = value),
                settingSpacing(6, 4));

        settingHeading(box, "连接");
        EditText port = a.fileActionsUi.formField(
                box, "端口", String.format(Locale.ROOT, "%d", prefs.getInt("port", 2425)));
        port.setInputType(InputType.TYPE_CLASS_NUMBER);
        Switch autoConnect = settingSwitch("打开应用时自动恢复连接", prefs.getBoolean("auto_connect", true));
        box.addView(autoConnect, settingSpacing(6, 0));
        Switch keepBackground = settingSwitch("息屏保持连接", prefs.getBoolean("keep_background", true));
        Button backgroundClipboard = a.viewsUi.styleCardAction(a.button(I18n.t("后台剪贴板与截图"), false), null);
        Button backgroundRuntime = a.viewsUi.styleCardAction(a.button(I18n.t("后台常驻"), false), null);
        box.addView(backgroundRuntime, settingSpacing(8, 0));
        backgroundRuntime.setOnClickListener(view -> a.backgroundSettingsUi.show());
        box.addView(backgroundClipboard, settingSpacing(8, 8));
        backgroundClipboard.setOnClickListener(view -> showShizukuClipboard());
        box.addView(keepBackground, new LinearLayout.LayoutParams(-1, -2));
        box.addView(a.text(I18n.t("保持局域网收发，耗电会增加；系统回收后尝试恢复。开启剪贴板同步期间也会保持连接。"), 12, a.MUTED));
        Button battery = a.viewsUi.styleCardAction(a.button(I18n.t("电池与后台权限"), false), null);
        box.addView(battery, settingSpacing(4, 8));
        battery.setOnClickListener(v -> openBatterySettings());

        settingHeading(box, "文件接收");
        FileSettings filesSettings = new FileSettings(prefs);
        LinearLayout filesPlaceholder = a.column();
        box.addView(filesPlaceholder);
        filesPlaceholder.setTag((Runnable) () -> {
            LinearLayout page = (LinearLayout) filesPlaceholder.getParent();
            LinearLayout fields = a.column();
            int position = page.indexOfChild(filesPlaceholder);
            page.removeView(filesPlaceholder);
            filesSettings.build(fields);
            while (fields.getChildCount() > 0) {
                View field = fields.getChildAt(0);
                fields.removeView(field);
                page.addView(field, position++);
            }
        });

        settingHeading(box, "外观");
        String initialAccent = prefs.getString("accent", "blue");
        String initialBackground = prefs.getString("chat_background", "orbits");
        String initialBackgroundImage = prefs.getString("background_image", "");
        int initialFontSize = a.messageSize();
        // 只在首次进入外观页时创建预览和选项；未打开该页时保存沿用原值。
        AppearanceSettingsUi.State appearance = a.appearanceUi.newState(prefs, initialAccent, initialBackground);
        LinearLayout appearancePlaceholder = a.column();
        box.addView(appearancePlaceholder);
        appearancePlaceholder.setTag((Runnable) () -> {
            LinearLayout page = (LinearLayout) appearancePlaceholder.getParent();
            page.removeView(appearancePlaceholder);
            appearance.build(page);
        });

        settingHeading(box, "存储管理");
        Button cleanup = a.button(I18n.t("按条件清理聊天记录"), false);
        cleanup.setOnClickListener(v -> cleanupUi.show());
        Button historyStorage = a.button(I18n.t("聊天记录保存、导入与导出"), false);
        historyStorage.setOnClickListener(v -> a.historyStorageUi.show());
        Button clear = a.button(I18n.t("清理已接收文件"), false);
        Button clearOffers = a.button(I18n.t("清理发送缓存"), false);
        box.addView(storageActions(clear, "trash", cleanup, "filter"), settingSpacing(0, 0));
        box.addView(storageActions(clearOffers, "cache", historyStorage, "transfer"), settingSpacing(8, 10));
        clear.setOnClickListener(v -> a.fileActionsUi.clearReceivedFiles(clear));
        TextView cleanHint = a.text(I18n.t("仅清理飞Q登记的接收文件，包含以前保存目录中的文件。"), 12, a.MUTED);
        MenuIcon infoGlyph = new MenuIcon(a, "info", a.MUTED, 14);
        infoGlyph.setBounds(0, 0, a.dp(14), a.dp(14));
        cleanHint.setCompoundDrawables(infoGlyph, null, null, null);
        cleanHint.setCompoundDrawablePadding(a.dp(6));
        cleanHint.setGravity(Gravity.CENTER_VERTICAL);
        box.addView(cleanHint, settingSpacing(0, 0));
        clearOffers.setOnClickListener(v -> a.fileActionsUi.confirm(
                "清理发送缓存", "撤销尚未接收的文件邀请并删除暂存副本？原文件不受影响。", "清理", () -> {
                    if (a.service == null) {
                        a.error("连接服务尚未就绪，请稍后重试");
                        return;
                    }
                    a.service.clearOffers(result -> a.error(result.files == 0
                            ? "没有可清理的发送缓存"
                            : "已撤销未接收的文件邀请，删除 " + result.files
                                    + " 个暂存副本，释放 " + MainActivity.size(result.bytes)));
                }));

        settingHeading(box, "故障诊断");
        final boolean[] diagnosticValue = {prefs.getBoolean("diagnostics", false)};
        LinearLayout diagnosticPlaceholder = a.column();
        box.addView(diagnosticPlaceholder);
        diagnosticPlaceholder.setTag((Runnable) () -> buildDiagnosticsPage(
                (LinearLayout) diagnosticPlaceholder.getParent(), diagnosticPlaceholder, prefs, diagnosticValue));

        settingHeading(box, "关于");
        Switch autoUpdates = settingSwitch("自动检查更新", prefs.getBoolean(UpdateUi.SETTING, true));
        autoUpdates.setContentDescription(I18n.t("自动检查更新"));
        box.addView(a.navigationMenusUi.aboutContent(autoUpdates));

        Dialog settingsDialog = settingsPanel(box, dialog -> saveSettings(
                dialog, prefs, name, group, port, avatarValue[0], languageValue[0], initialLanguage,
                autoConnect, keepBackground, diagnosticValue[0], autoUpdates, filesSettings, appearance,
                initialAccent, initialBackground, initialBackgroundImage, initialFontSize));
        if (initialPage != 0)
            settingsDialog.getWindow().getDecorView().findViewWithTag("settings-tab:" + initialPage).performClick();
    }

    private void buildDiagnosticsPage(
            LinearLayout diagnosticsPage,
            LinearLayout placeholder,
            SharedPreferences prefs,
            boolean[] diagnosticValue) {
        diagnosticsPage.removeView(placeholder);
        TextView connectionDetails = a.text(
                a.service == null ? I18n.t("尚未连接局域网") : I18n.dynamic(a.service.status()), 12, a.MUTED);
        connectionDetails.setTag((Runnable) () -> {
            ChatService source = a.service;
            if (source != null) {
                a.readFile(source::connectionDetails, connectionDetails::isAttachedToWindow,
                        text -> connectionDetails.setText(I18n.dynamic(text)));
            }
        });
        a.selectable(connectionDetails);
        diagnosticsPage.addView(connectionDetails, settingSpacing(0, 10));
        Switch diagnosticSwitch = settingSwitch("记录故障诊断", prefs.getBoolean("diagnostics", false));
        diagnosticSwitch.setOnCheckedChangeListener((button, checked) -> diagnosticValue[0] = checked);
        diagnosticsPage.addView(diagnosticSwitch, new LinearLayout.LayoutParams(-1, -2));
        diagnosticsPage.addView(a.text(I18n.t("仅记时间与事件码（限 128 KiB），不含聊天与路径"), 12, a.MUTED));
        Diagnostics journal = new Diagnostics(a);
        LinearLayout logRow = a.row();
        Button viewLog = a.viewsUi.styleCardAction(a.button(I18n.t("查看诊断记录"), false), null);
        Button clearLog = a.viewsUi.styleCardAction(a.button(I18n.t("清除诊断记录"), false), null);
        LinearLayout.LayoutParams vlP = a.weight();
        vlP.rightMargin = a.dp(8);
        logRow.addView(viewLog, vlP);
        logRow.addView(clearLog, a.weight());
        diagnosticsPage.addView(logRow, settingSpacing(12, 4));
        viewLog.setOnClickListener(v -> {
            try {
                TextView log = a.text(journal.read(), 12, a.INK);
                a.selectable(log);
                a.sheet("诊断记录", log, "确定", Dialog::dismiss);
            } catch (Exception e) {
                a.error("诊断读取失败：" + e.getMessage());
            }
        });
        clearLog.setOnClickListener(v -> {
            try {
                journal.clear();
                a.error("诊断记录已清除");
            } catch (Exception e) {
                a.error("诊断清除失败：" + e.getMessage());
            }
        });
        Runnable details = (Runnable) connectionDetails.getTag();
        connectionDetails.setTag(null);
        details.run();
    }

    private void saveSettings(
            Dialog dialog,
            SharedPreferences prefs,
            EditText name,
            EditText group,
            EditText port,
            String avatarValue,
            String selectedLanguage,
            String initialLanguage,
            Switch autoConnect,
            Switch keepBackground,
            boolean diagnosticValue,
            Switch autoUpdates,
            FileSettings filesSettings,
            AppearanceSettingsUi.State appearance,
            String initialAccent,
            String initialBackground,
            String initialBackgroundImage,
            int initialFontSize) {
        String n = name.getText().toString().trim();
        String g = group.getText().toString().trim();
        int p;
        if (n.isEmpty() || n.length() > 64) {
            settingsError(dialog, name, "昵称须为 1–64 个字符");
            return;
        }
        if (g.length() > 64) {
            settingsError(dialog, group, "分组最多 64 个字符");
            return;
        }
        try {
            p = Integer.parseInt(port.getText().toString().trim());
            if (p < 1024 || p > 65535) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            settingsError(dialog, port, "端口须为 1024–65535");
            return;
        }
        int batchCount;
        int pendingCount;
        int concurrentCount;
        try {
            batchCount = filesSettings.batchLimit == null
                    ? SendFiles.batchLimit(a)
                    : Integer.parseInt(filesSettings.batchLimit.getText().toString().trim());
            if (batchCount < 100 || batchCount > 50000) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            settingsError(dialog, filesSettings.batchLimit, "单批文件上限须为 100–50000");
            return;
        }
        try {
            pendingCount = filesSettings.pendingLimit == null
                    ? SendFiles.limit(prefs, "pending_file_limit", 10000)
                    : Integer.parseInt(filesSettings.pendingLimit.getText().toString().trim());
            if (pendingCount < 100 || pendingCount > 50000) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            settingsError(dialog, filesSettings.pendingLimit, "待处理文件上限须为 100–50000");
            return;
        }
        try {
            concurrentCount = filesSettings.concurrentLimit == null
                    ? ChatService.concurrentReceiveLimit(prefs)
                    : Integer.parseInt(filesSettings.concurrentLimit.getText().toString().trim());
            if (concurrentCount < 1 || concurrentCount > 6) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            settingsError(dialog, filesSettings.concurrentLimit, "同时接收文件数须为 1–6 的整数");
            return;
        }
        int speed;
        try {
            speed = filesSettings.downloadLimit == null ? ServiceConnectionHost.downloadLimit(prefs)
                    : Math.multiplyExact(Integer.parseInt(filesSettings.downloadLimit.getText().toString().trim()),
                            filesSettings.speedUnit);
            if (speed != TransferRate.normalizedLimit(speed)) throw new NumberFormatException();
        } catch (NumberFormatException | ArithmeticException invalid) {
            settingsError(dialog, filesSettings.downloadLimit, filesSettings.speedUnit == 1
                    ? "请输入 0–1048576 的整数（KB/s）" : "请输入 0–1024 的整数（MB/s）");
            return;
        }
        View color = appearance.accent == null ? null
                : appearance.accent.findViewById(appearance.accent.getCheckedRadioButtonId());
        String accentKey = color == null ? initialAccent : color.getTag().toString();
        View backdrop = appearance.backgrounds == null ? null
                : appearance.backgrounds.findViewById(appearance.backgrounds.getCheckedRadioButtonId());
        String backdropKey = backdrop == null ? initialBackground : backdrop.getTag().toString();
        String nextBgImage = appearance.pendingBackgroundImage;
        if (backdropKey.equals("image") && nextBgImage.isEmpty()) {
            dialog.getWindow().getDecorView().findViewWithTag("settings-tab:1").performClick();
            a.error("请先选择背景图片");
            return;
        }
        int nextSize = appearance.fontSize == null ? initialFontSize : appearance.fontSize.getProgress() + 14;
        boolean nextFollow = appearance.follow == null
                ? prefs.getBoolean("follow_system_theme", false)
                : appearance.follow.isChecked();
        boolean nextDark = nextFollow ? a.systemDark()
                : appearance.dark == null
                        ? prefs.getBoolean("dark_mode", false)
                        : appearance.dark.isChecked();
        boolean nextAutomatic = filesSettings.automatic == null
                ? a.receivedStorage.automatic() : filesSettings.automatic.isChecked();
        boolean nextAutoRetry = filesSettings.autoRetry == null
                ? a.receivedStorage.autoRetry() : filesSettings.autoRetry.isChecked();
        String oldAvatar = Protocol.normalizeAvatar(prefs.getString("avatar", "default"));
        boolean profileChanged = !avatarValue.equals(oldAvatar == null ? "default" : oldAvatar)
                || !n.equals(prefs.getString("name", Build.MODEL))
                || !g.equals(prefs.getString("group", "我的局域网"));
        boolean receiveChanged = concurrentCount != ChatService.concurrentReceiveLimit(prefs)
                || speed != ServiceConnectionHost.downloadLimit(prefs)
                || pendingCount != SendFiles.limit(prefs, "pending_file_limit", 10000)
                || nextAutomatic != a.receivedStorage.automatic()
                || nextAutoRetry != a.receivedStorage.autoRetry();
        boolean protectionChanged = keepBackground.isChecked() != prefs.getBoolean("keep_background", true);
        String nextLanguage = I18n.normalize(selectedLanguage);
        boolean languageChanged = !nextLanguage.equals(initialLanguage);
        Map<String, ?> previousSettings = prefs.getAll();
        boolean saved = prefs.edit()
                .putInt("batch_file_limit", batchCount)
                .putInt("pending_file_limit", pendingCount)
                .putInt("concurrent_receive_limit", concurrentCount)
                .putInt("download_limit_kib", speed)
                .putString("avatar", avatarValue)
                .putString("name", n)
                .putString("group", g)
                .putString(I18n.KEY, nextLanguage)
                .putInt("port", p)
                .putBoolean("auto_connect", autoConnect.isChecked())
                .putBoolean("keep_background", keepBackground.isChecked())
                .putBoolean("diagnostics", diagnosticValue)
                .putBoolean(UpdateUi.SETTING, autoUpdates.isChecked())
                .putBoolean(ReceivedStorage.AUTO, nextAutomatic)
                .putBoolean(ReceivedStorage.AUTO_RETRY, nextAutoRetry)
                .putBoolean("follow_system_theme", nextFollow)
                .putBoolean("dark_mode", nextDark)
                .putString("accent", accentKey)
                .putInt("chat_font_size", nextSize)
                .putString("chat_background", backdropKey)
                .putString("background_image", nextBgImage)
                .commit();
        if (!saved) {
            // commit 失败仍已改动 SharedPreferences 内存；恢复本次键，防止自动开关暗中生效。
            SharedPreferences.Editor rollback = prefs.edit();
            String[] keys = {
                "batch_file_limit", "pending_file_limit", "concurrent_receive_limit", "download_limit_kib",
                "avatar", "name", "group", I18n.KEY, "port", "auto_connect", "keep_background", "diagnostics",
                ReceivedStorage.AUTO, ReceivedStorage.AUTO_RETRY, UpdateUi.SETTING,
                "follow_system_theme", "dark_mode", "accent", "chat_font_size", "chat_background", "background_image"
            };
            for (String key : keys) {
                Object value = previousSettings.get(key);
                if (value == null) rollback.remove(key);
                else if (value instanceof Boolean) rollback.putBoolean(key, (Boolean) value);
                else if (value instanceof Integer) rollback.putInt(key, (Integer) value);
                else rollback.putString(key, (String) value);
            }
            if (!rollback.commit()) Log.e("FeiQ", "设置写盘失败，已恢复运行时旧配置，磁盘回写仍失败");
            a.error("设置未保存，请检查设备存储空间");
            return;
        }
        if (languageChanged) I18n.setLanguage(nextLanguage);
        if (a.service == null && !nextAutoRetry && Boolean.TRUE.equals(previousSettings.get(ReceivedStorage.AUTO_RETRY))) {
            try (ChatStore store = new ChatStore(a)) { store.stopWaitingTexts(null, LanNode.Message.STOPPED_TEXT); }
        }
        if (a.service != null) {
            if (receiveChanged) a.service.receiveSettingsChanged();
            if (profileChanged) a.service.profileSettingsChanged();
            if (protectionChanged) a.service.backgroundSettingsChanged();
        }
        dialog.dismiss();
        a.updateUi.schedule();
        boolean layoutChanged = nextDark != a.isDarkTheme()
                || !accentKey.equals(initialAccent)
                || nextSize != initialFontSize
                || languageChanged;
        boolean wallpaperChanged = !backdropKey.equals(initialBackground)
                || !nextBgImage.equals(initialBackgroundImage);
        if (layoutChanged) {
            a.rerenderPreservingState();
        } else {
            if (wallpaperChanged && !a.selected.isEmpty()) a.body.setBackground(a.chatWallpaper());
            if (profileChanged || receiveChanged || protectionChanged || !wallpaperChanged) a.changed();
        }
        a.error("已保存；昵称、头像、主题和接收选项立即生效，端口下次连接生效");
    }

    private final class FileSettings {
        private final SharedPreferences prefs;
        EditText batchLimit;
        EditText pendingLimit;
        EditText concurrentLimit;
        EditText downloadLimit;
        int speedUnit;
        Switch automatic;
        Switch autoRetry;

        FileSettings(SharedPreferences prefs) {
            this.prefs = prefs;
        }

        private Button speedSelector() {
            Button unit = a.viewsUi.unitSelector(speedUnit == 1 ? "KB/s" : "MB/s", "下载限速单位");
            unit.setOnClickListener(v -> {
                int style = a.isDarkTheme() ? android.R.style.Theme_Material : android.R.style.Theme_Material_Light;
                PopupMenu menu = new PopupMenu(new android.view.ContextThemeWrapper(a, style), unit, Gravity.END);
                menu.getMenu().add(1, 1, 0, "KB/s");
                menu.getMenu().add(1, 1024, 1, "MB/s");
                menu.getMenu().setGroupCheckable(1, true, true);
                menu.getMenu().findItem(speedUnit).setChecked(true);
                menu.setOnMenuItemClickListener(item -> {
                    speedUnit = item.getItemId();
                    unit.setText(item.getTitle());
                    downloadLimit.setError(null);
                    return true;
                });
                menu.show();
            });
            return unit;
        }

        void build(LinearLayout box) {
            batchLimit = a.fileActionsUi.formField(
                    box, "单批文件上限（100–50000）", Integer.toString(SendFiles.batchLimit(a)));
            pendingLimit = a.fileActionsUi.formField(
                    box, "待处理文件上限（已完成不计，100–50000）",
                    Integer.toString(SendFiles.limit(prefs, "pending_file_limit", 10000)));
            concurrentLimit = a.fileActionsUi.formField(
                    box, "同时接收文件数（1–6）",
                    Integer.toString(ChatService.concurrentReceiveLimit(prefs)));
            concurrentLimit.setInputType(InputType.TYPE_CLASS_NUMBER);
            int speed = ServiceConnectionHost.downloadLimit(prefs);
            speedUnit = speed > 0 && speed % 1024 == 0 ? 1024 : 1;
            downloadLimit = a.fileActionsUi.formField(box, "下载总限速（0 不限速）",
                    Integer.toString(speed / speedUnit), speedSelector());
            downloadLimit.setInputType(InputType.TYPE_CLASS_NUMBER);
            batchLimit.setInputType(InputType.TYPE_CLASS_NUMBER);
            pendingLimit.setInputType(InputType.TYPE_CLASS_NUMBER);
            automatic = settingSwitch("自动接收文件", a.receivedStorage.automatic());
            automatic.setContentDescription(I18n.t("自动接收文件"));
            box.addView(automatic, new LinearLayout.LayoutParams(-1, -2));
            autoRetry = settingSwitch("断网/重启自动重试收发", a.receivedStorage.autoRetry());
            autoRetry.setContentDescription(I18n.t("自动重试收发"));
            autoRetry.setTooltipText(I18n.t("向已配对设备发送的文字可等待上线，文件继续重试"));
            box.addView(autoRetry, new LinearLayout.LayoutParams(-1, -2));
            a.receivedDirectoryUi.build(box);
        }
    }

    LinearLayout.LayoutParams settingSpacing(int top, int bottom) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.setMargins(0, a.dp(top), 0, a.dp(bottom));
        return p;
    }

    private LinearLayout storageActions(Button left, String leftIcon, Button right, String rightIcon) {
        LinearLayout row = a.row();
        row.setBaselineAligned(false);
        Button[] buttons = {left, right};
        String[] icons = {leftIcon, rightIcon};
        for (int i = 0; i < buttons.length; i++) {
            Button button = buttons[i];
            button.setSingleLine(false);
            button.setTextSize(13.5f);
            button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            button.setMinHeight(a.dp(46));
            button.setPadding(a.dp(10), a.dp(10), a.dp(8), a.dp(10));
            a.viewsUi.styleCardAction(button, icons[i]);
            LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(0, -1, 1f);
            if (i == 0) slot.rightMargin = a.dp(8);
            row.addView(button, slot);
        }
        return row;
    }

    LinearLayout settingActions(Button... buttons) {
        LinearLayout actions = new LinearLayout(a) {
            @Override protected void onMeasure(int width, int height) {
                int available = View.MeasureSpec.getSize(width);
                int largest = 0;
                for (Button button : buttons) {
                    int measured = (int) Math.ceil(button.getPaint().measureText(button.getText().toString()))
                            + button.getPaddingLeft() + button.getPaddingRight();
                    largest = Math.max(largest, measured);
                }
                boolean vertical = largest * buttons.length + a.dp(8) * (buttons.length - 1) > available;
                setOrientation(vertical ? VERTICAL : HORIZONTAL);
                for (int i = 0; i < buttons.length; i++) {
                    LinearLayout.LayoutParams slot = vertical
                            ? new LinearLayout.LayoutParams(-1, -2)
                            : new LinearLayout.LayoutParams(0, -2, 1);
                    if (vertical) slot.topMargin = i == 0 ? 0 : a.dp(8);
                    else slot.rightMargin = i == buttons.length - 1 ? 0 : a.dp(8);
                    LinearLayout.LayoutParams current = (LinearLayout.LayoutParams) buttons[i].getLayoutParams();
                    if (current.width != slot.width
                            || current.height != slot.height
                            || current.weight != slot.weight
                            || current.topMargin != slot.topMargin
                            || current.rightMargin != slot.rightMargin) {
                        buttons[i].setLayoutParams(slot);
                    }
                }
                super.onMeasure(width, height);
            }
        };
        actions.setBaselineAligned(false);
        for (Button button : buttons) {
            button.setSingleLine(false);
            a.viewsUi.styleCardAction(button, null);
            actions.addView(button);
        }
        return actions;
    }

    void settingHeading(LinearLayout box, String title) {
        if (box.getChildCount() > 0) {
            View line = new View(a);
            line.setTag("settings-divider");
            line.setBackgroundColor(MainActivity.blendColor(a.INK, a.SURFACE, .09f));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, a.dp(1));
            p.topMargin = a.dp(20);
            p.bottomMargin = a.dp(16);
            box.addView(line, p);
        }
        TextView heading = a.text(I18n.t(title), 15, a.INK);
        heading.setTag("section:" + title);
        heading.setTypeface(null, Typeface.BOLD);
        heading.setPadding(0, a.dp(4), 0, a.dp(2));
        box.addView(heading, new LinearLayout.LayoutParams(-1, -2));
    }

    Switch settingSwitch(String label, boolean checked) {
        String display = I18n.t(label);
        Switch toggle = new Switch(a);
        toggle.setText(display);
        toggle.setContentDescription(display);
        toggle.setTextSize(15);
        toggle.setTextColor(a.INK);
        toggle.setMinHeight(a.dp(48));
        toggle.setPadding(0, a.dp(8), 0, a.dp(8));
        toggle.setChecked(checked);
        // 与 Windows ToggleSwitch 同一外观：38×22 胶囊轨道，关闭取次要文字淡色、开启取强调色，禁用时向底色减半；
        // 白色 16dp 滑块留 3dp 边距，下方 0.6dp 浅投影。
        GradientDrawable track = new GradientDrawable();
        track.setCornerRadius(a.dp(11));
        track.setSize(a.dp(38), a.dp(22));
        track.setColor(switchTrackColors());
        LayerDrawable trackFrame = new LayerDrawable(new Drawable[]{track});
        trackFrame.setPadding(a.dp(3), 0, a.dp(3), 0);
        GradientDrawable shadow = new GradientDrawable();
        GradientDrawable knob = new GradientDrawable();
        shadow.setShape(GradientDrawable.OVAL);
        shadow.setColor(0x28000000);
        shadow.setSize(a.dp(16), a.dp(16));
        knob.setShape(GradientDrawable.OVAL);
        knob.setColor(Color.WHITE);
        knob.setSize(a.dp(16), a.dp(16));
        LayerDrawable thumb = new LayerDrawable(new Drawable[]{shadow, knob});
        int lift = Math.max(1, a.dp(.6f));
        thumb.setLayerInset(0, 0, a.dp(3) + lift, 0, a.dp(3) - lift);
        thumb.setLayerInset(1, 0, a.dp(3), 0, a.dp(3));
        toggle.setThumbDrawable(thumb);
        toggle.setTrackDrawable(trackFrame);
        toggle.setSwitchMinWidth(a.dp(38));
        toggle.refreshDrawableState();
        return toggle;
    }

    ColorStateList switchTrackColors() {
        int off = MainActivity.blendColor(a.MUTED, a.SURFACE, a.isDarkTheme() ? .58f : .54f);
        return new ColorStateList(
                new int[][]{
                    new int[]{-android.R.attr.state_enabled, android.R.attr.state_checked},
                    new int[]{-android.R.attr.state_enabled},
                    new int[]{android.R.attr.state_checked},
                    new int[]{}
                },
                new int[]{
                    MainActivity.blendColor(a.BLUE, a.SURFACE, .5f),
                    MainActivity.blendColor(off, a.SURFACE, .5f),
                    a.BLUE,
                    off
                });
    }

    private void settingsError(Dialog dialog, EditText field, String message) {
        View page = field;
        while (page.getParent() instanceof View
                && !(page.getTag() instanceof String && ((String) page.getTag()).startsWith("settings-page:"))) {
            page = (View) page.getParent();
        }
        if (page.getTag() instanceof String && ((String) page.getTag()).startsWith("settings-page:")) {
            String index = ((String) page.getTag()).substring("settings-page:".length());
            View tab = dialog.getWindow().getDecorView().findViewWithTag("settings-tab:" + index);
            if (tab != null) tab.performClick();
        }
        field.setError(I18n.dynamic(message));
        field.requestFocus();
        // 切回所属页后再定位输入框，避免隐藏页的错误气泡贴到另一页控件上。
        field.post(() -> field.requestRectangleOnScreen(
                new Rect(0, 0, field.getWidth(), field.getHeight()), true));
    }

    private Dialog settingsPanel(View content, Consumer<Dialog> handler) {
        a.fileClick++;
        a.finishSelection();
        Dialog dialog = new Dialog(a, R.style.AppTheme) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                a.dismissSelectionOutside(event);
                return super.dispatchTouchEvent(event);
            }
        };
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setOnDismissListener(d -> {
            if (a.selectionOwner != null && a.selectionOwner.getRootView() == dialog.getWindow().getDecorView()) {
                a.finishSelection();
            }
            a.wallpaperChoices = null;
            a.folderRequest++;
            a.wallpaperRequest++;
        });
        LinearLayout frame = a.column();
        frame.setTag("settings-full-page");
        frame.setBackgroundColor(a.SURFACE);
        LinearLayout heading = a.row();
        heading.setPadding(a.dp(22), a.dp(8), a.dp(10), 0);
        TextView caption = a.text(I18n.t("设置"), 20, a.INK);
        caption.setContentDescription(I18n.t("设置"));
        caption.setTypeface(null, Typeface.BOLD);
        heading.addView(caption, a.weight());
        IconButton close = new IconButton(a, "close", "关闭设置", a.MUTED);
        heading.addView(close, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
        close.setOnClickListener(v -> dialog.dismiss());
        frame.addView(heading);

        String[] names = {"通用", "外观", "文件", "诊断", "关于"};
        LinearLayout[] pages = new LinearLayout[names.length];
        Button[] tabs = new Button[names.length];
        LinearLayout original = (LinearLayout) content;
        List<View> fields = new ArrayList<>();
        for (int i = 0; i < original.getChildCount(); i++) fields.add(original.getChildAt(i));
        original.removeAllViews();
        for (int i = 0; i < pages.length; i++) {
            pages[i] = a.viewsUi.settingsCardPage();
            pages[i].setTag("settings-page:" + i);
            pages[i].setVisibility(i == 0 ? View.VISIBLE : View.GONE);
            original.addView(pages[i], new LinearLayout.LayoutParams(-1, -2));
        }
        int page = 0;
        for (View field : fields) {
            Object tag = field.getTag();
            if ("settings-divider".equals(tag)) continue;
            if ("section:外观".equals(tag)) page = 1;
            else if ("section:文件接收".equals(tag) || "section:存储管理".equals(tag)) page = 2;
            else if ("section:故障诊断".equals(tag)) page = 3;
            else if ("section:关于".equals(tag)) page = 4;
            pages[page].addView(field);
        }
        for (LinearLayout cardPage : pages) a.viewsUi.layoutSettingsCards(cardPage);
        ScrollView scroller = new ScrollView(a);
        scroller.setFillViewport(false);
        scroller.setBackgroundColor(a.viewsUi.settingsCanvas());
        a.themeScrollbar(scroller);
        LinearLayout inset = a.column();
        inset.setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(20));
        inset.addView(content, new LinearLayout.LayoutParams(-1, -2));
        scroller.addView(inset);

        LinearLayout navigation = a.row();
        navigation.setTag("settings-navigation");
        navigation.setPadding(a.dp(14), 0, a.dp(14), 0);
        IntConsumer select = index -> {
            a.finishSelection();
            List<View> lazy = new ArrayList<>();
            for (int i = 0; i < pages[index].getChildCount(); i++) {
                if (pages[index].getChildAt(i).getTag() instanceof Runnable) {
                    lazy.add(pages[index].getChildAt(i));
                }
            }
            for (View field : lazy) {
                Runnable create = (Runnable) field.getTag();
                field.setTag(null);
                create.run();
            }
            if (!lazy.isEmpty()) a.viewsUi.layoutSettingsCards(pages[index]);
            for (int i = 0; i < pages.length; i++) {
                pages[i].setVisibility(i == index ? View.VISIBLE : View.GONE);
                tabs[i].setSelected(i == index);
                tabs[i].setTextColor(i == index ? a.BLUE : a.MUTED);
                tabs[i].setContentDescription(I18n.tf(
                        i == index ? "设置标签：{0}，已选择" : "设置标签：{0}", I18n.t(names[i])));
            }
            scroller.scrollTo(0, 0);
            scroller.requestLayout();
            InputMethodManager keyboard = a.getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(frame.getWindowToken(), 0);
            View focused = dialog.getCurrentFocus();
            if (focused instanceof EditText) focused.clearFocus();
        };
        for (int i = 0; i < names.length; i++) {
            final int index = i;
            Button tab = new Button(a) {
                private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);

                @Override protected void onDraw(Canvas canvas) {
                    super.onDraw(canvas);
                    ink.setColor(MainActivity.blendColor(a.INK, a.SURFACE, .09f));
                    canvas.drawRect(0, getHeight() - a.dp(1), getWidth(), getHeight(), ink);
                    if (isSelected()) {
                        ink.setColor(a.BLUE);
                        canvas.drawRoundRect(
                                getWidth() / 2f - a.dp(16), getHeight() - a.dp(3),
                                getWidth() / 2f + a.dp(16), getHeight(),
                                a.dp(1), a.dp(1), ink);
                    }
                }
            };
            tab.setText(I18n.t(names[i]));
            tab.setTextSize(15);
            tab.setSingleLine(true);
            tab.setAutoSizeTextTypeUniformWithConfiguration(
                    11, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            tab.setAllCaps(false);
            tab.setGravity(Gravity.CENTER);
            tab.setMinHeight(a.dp(48));
            tab.setMinimumWidth(0);
            tab.setPadding(a.dp(2), a.dp(10), a.dp(2), a.dp(10));
            tab.setStateListAnimator(null);
            tab.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(a.accentSoftColor()), a.shape(a.SURFACE, 0), null));
            tab.setTag("settings-tab:" + i);
            tabs[i] = tab;
            navigation.addView(tab, new LinearLayout.LayoutParams(0, -2, 1));
            tab.setOnClickListener(v -> select.accept(index));
        }
        frame.addView(navigation);
        frame.addView(scroller, new LinearLayout.LayoutParams(-1, 0, 1));
        View footerLine = new View(a);
        footerLine.setBackgroundColor(a.LINE);
        frame.addView(footerLine, new LinearLayout.LayoutParams(-1, Math.max(1, a.dp(1))));
        LinearLayout footer = a.row();
        footer.setPadding(a.dp(20), a.dp(10), a.dp(20), a.dp(14));
        footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        Button done = a.button(I18n.t("保存"), true);
        footer.addView(done, new LinearLayout.LayoutParams(-1, -2));
        done.setOnClickListener(v -> handler.accept(dialog));
        frame.addView(footer);
        select.accept(0);
        a.fileActionsUi.showFullPage(dialog, frame, false);
        return dialog;
    }
}
