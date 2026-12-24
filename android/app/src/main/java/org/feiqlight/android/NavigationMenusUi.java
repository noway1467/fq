package org.feiqlight.android;

import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.PairingCode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.ToolsHttp;

/** 负责主菜单、关于、检查更新、联系人资料与头像大图、会话菜单、添加/删除联系人、系统分享及配对确认。 */
final class NavigationMenusUi {
    private final MainActivity a;
    private Dialog connectionCodeDialog;
    private int connectionCodeRequest;

    NavigationMenusUi(MainActivity activity) {
        this.a = activity;
    }

    Dialog showMenu(View anchor) {
        a.finishSelection();
        SharedPreferences prefs = a.getSharedPreferences("settings", MainActivity.MODE_PRIVATE);
        Dialog dialog = new Dialog(a, R.style.AppTheme);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout page = a.column();
        page.setBackgroundColor(a.SURFACE);
        page.setTag("main-menu-page");
        LinearLayout heading = a.row();
        heading.setPadding(a.dp(8), 0, a.dp(8), 0);
        IconButton close = new IconButton(a, "back", "关闭菜单", a.MUTED);
        heading.addView(close, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
        close.setOnClickListener(v -> dialog.dismiss());
        page.addView(heading, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(a);
        a.themeScrollbar(scroll);
        scroll.setFillViewport(true);
        LinearLayout options = a.column();
        options.setPadding(a.dp(20), a.dp(12), a.dp(20), a.dp(24));
        TextView portrait = a.text("", 24, a.INK);
        a.bindAvatar(portrait, "device:" + prefs.getString("device_id", ""),
                I18n.t("个人头像"), false, prefs.getString("avatar", "default"));
        portrait.setContentDescription(I18n.t("个人头像，打开设置"));
        portrait.setFocusable(true);
        LinearLayout.LayoutParams portraitParams = new LinearLayout.LayoutParams(a.dp(112), a.dp(112));
        portraitParams.gravity = Gravity.CENTER_HORIZONTAL;
        portraitParams.bottomMargin = a.dp(28);
        options.addView(portrait, portraitParams);
        portrait.setOnClickListener(v -> {
            dialog.dismiss();
            a.settingsUi.settings();
        });
        scroll.addView(options, new ScrollView.LayoutParams(-1, -2));
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        Intent lastRemote = RemoteActivity.lastConnection(a);
        if (lastRemote != null) {
            a.fileActionsUi.fileAction(options, dialog, "上次远程连接", () -> {
                ChatStore.Conversation remembered = a.conversation(
                        a.getSharedPreferences("settings", MainActivity.MODE_PRIVATE)
                                .getString("last_remote_peer", ""));
                if (remembered == null) {
                    a.error("请从联系人重新打开一次远控，以核对设备身份");
                    return;
                }
                if (lastRemote.getBooleanExtra("phone", false)) openPhone(remembered);
                else openTools(remembered, true);
            });
        }
        // 传输任务已移到主页顶栏；刷新改为会话列表下拉，菜单不再重复提供。
        String[] labels = {
            "添加联系人", "共享本机文件夹", "允许控制本机", "已移除的联系人",
            "设置", "关于",
            a.service != null && a.service.canDisconnect() ? "断开" : "连接"
        };
        for (String label : labels) {
            if (label.equals("设置")) addThemeModes(options, dialog, page, close);
            a.fileActionsUi.fileAction(options, dialog, label, () -> {
                if (label.equals("允许控制本机")) {
                    a.startActivity(new Intent(a, PhoneRemoteActivity.class));
                } else if (label.equals("共享本机文件夹")) {
                    a.guestSharingUi.sharing();
                } else if (label.equals("已移除的联系人")) {
                    hiddenConversations();
                } else if (label.equals("设置")) {
                    a.settingsUi.settings();
                } else if (label.equals("添加联系人")) {
                    addPeer();
                } else if (label.equals("断开")) {
                    if (a.service != null) a.service.disconnect();
                } else if (label.equals("关于")) {
                    showAbout();
                } else {
                    a.connectService();
                }
            });
        }
        a.fileActionsUi.showFullPage(dialog, page, true);
        refreshTheme();
        return dialog;
    }

    private enum ThemeMode {
        AUTOMATIC("theme-auto", "自动（跟随系统）"), DAY("sun", "日间"), NIGHT("moon", "夜间");

        final String icon;
        final String label;

        ThemeMode(String icon, String label) {
            this.icon = icon;
            this.label = label;
        }
    }

    private Runnable refreshMenu;

    void refreshTheme() {
        if (refreshMenu != null) refreshMenu.run();
    }

    private void addThemeModes(LinearLayout options, Dialog dialog, View page, IconButton close) {
        SharedPreferences prefs = a.getSharedPreferences("settings", MainActivity.MODE_PRIVATE);
        LinearLayout row = a.row();
        row.setTag("menu-night-mode");
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(a.dp(52));
        row.setPadding(a.dp(12), 0, a.dp(6), 0);
        TextView title = a.text(I18n.t("主题模式"), 15, a.INK);
        title.setCompoundDrawablePadding(a.dp(14));
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(title, a.weight());
        LinearLayout group = a.row();
        group.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(group, new LinearLayout.LayoutParams(-2, a.dp(48)));
        for (ThemeMode mode : ThemeMode.values()) {
            IconButton button = new IconButton(a, mode.icon, mode.label, a.MUTED);
            button.setTooltipText(I18n.t(mode.label));
            button.setTag(mode);
            button.setOnClickListener(v -> {
                if (!v.isSelected()) selectTheme(prefs, mode);
            });
            group.addView(button, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
        }
        options.addView(row, a.settingsUi.settingSpacing(2, 2));
        Runnable refresh = () -> {
            // 复用当前窗口和控件；重新 show 会重播侧滑动画并触发全屏尺寸、Insets 重算。
            page.setBackgroundColor(a.SURFACE);
            close.setColor(a.MUTED);
            a.themeScrollbar((ScrollView) options.getParent());
            title.setTextColor(a.INK);
            title.setCompoundDrawablesWithIntrinsicBounds(new MenuIcon(a, "主题模式", a.MUTED), null, null, null);
            ThemeMode selected = prefs.getBoolean("follow_system_theme", false) ? ThemeMode.AUTOMATIC
                    : a.isDarkTheme() ? ThemeMode.NIGHT : ThemeMode.DAY;
            for (ThemeMode mode : ThemeMode.values()) {
                IconButton button = row.findViewWithTag(mode);
                button.updateThemeMode(mode == selected);
            }
            for (int index = 0; index < options.getChildCount(); index++) {
                View child = options.getChildAt(index);
                if (child == row) continue;
                if (child instanceof Button) {
                    Button item = (Button) child;
                    String key = item.getTag() instanceof String ? (String) item.getTag() : item.getText().toString();
                    boolean danger = key.equals("断开");
                    item.setTextColor(danger ? 0xffd24e54 : a.INK);
                    item.setCompoundDrawablesWithIntrinsicBounds(
                            new MenuIcon(a, key, danger ? 0xffd24e54 : a.MUTED), null, null, null);
                    RippleDrawable background = (RippleDrawable) item.getBackground();
                    background.setColor(ColorStateList.valueOf(a.accentSoftColor()));
                    ((GradientDrawable) background.getDrawable(0)).setColor(a.SURFACE);
                } else if (!(child instanceof TextView)) {
                    child.setBackgroundColor(MainActivity.blendColor(a.INK, a.SURFACE, .09f));
                }
            }
            SystemBars.apply(dialog.getWindow(), a.SURFACE, a.isDarkTheme());
        };
        refreshMenu = refresh;
        dialog.setOnDismissListener(d -> {
            if (refreshMenu == refresh) refreshMenu = null;
        });
    }

    private void selectTheme(SharedPreferences prefs, ThemeMode mode) {
        boolean follow = mode == ThemeMode.AUTOMATIC;
        boolean dark = follow ? a.systemDark() : mode == ThemeMode.NIGHT;
        boolean hadDark = prefs.contains("dark_mode");
        boolean hadFollow = prefs.contains("follow_system_theme");
        boolean oldDark = prefs.getBoolean("dark_mode", false);
        boolean oldFollow = prefs.getBoolean("follow_system_theme", false);
        if (!prefs.edit().putBoolean("dark_mode", dark).putBoolean("follow_system_theme", follow).commit()) {
            SharedPreferences.Editor rollback = prefs.edit();
            if (hadDark) rollback.putBoolean("dark_mode", oldDark);
            else rollback.remove("dark_mode");
            if (hadFollow) rollback.putBoolean("follow_system_theme", oldFollow);
            else rollback.remove("follow_system_theme");
            if (!rollback.commit()) android.util.Log.e("FeiQ", "主题模式保存失败，旧配置回写失败");
            a.error("主题模式未保存，请检查设备存储空间");
            return;
        }
        if (dark != a.isDarkTheme()) a.rerenderPreservingState();
        else refreshTheme();
    }

    void checkUpdates() { a.updateUi.checkManually(); }

    void showAbout() {
        a.settingsUi.settings(4);
    }

    LinearLayout aboutContent(android.widget.Switch automatic) {
        LinearLayout content = a.column();
        LinearLayout brand = a.row();
        brand.setPadding(0, a.dp(4), 0, a.dp(10));
        ImageView logo = new ImageView(a);
        logo.setImageDrawable(a.getApplicationInfo().loadIcon(a.getPackageManager()));
        logo.setContentDescription(I18n.t("飞Q图标"));
        brand.addView(logo, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
        LinearLayout identity = a.column();
        identity.setPadding(a.dp(14), 0, 0, 0);
        TextView name = a.text(I18n.t("飞Q"), 20, a.INK);
        name.setTypeface(null, Typeface.BOLD);
        identity.addView(name);
        identity.addView(a.text(
                "Android  " + BuildConfig.VERSION_NAME + " · " + I18n.t("局域网聊天与文件传输"),
                12, a.MUTED));
        brand.addView(identity, a.weight());
        content.addView(brand);

        LinearLayout repository = a.row();
        repository.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
        GradientDrawable repoBg = a.shape(a.PALE, MainActivity.CONTROL_RADIUS);
        repoBg.setStroke(a.dp(1), a.LINE);
        repository.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), repoBg, null));
        repository.setFocusable(true);
        repository.setContentDescription("GitHub 仓库：github.com/noway1467/fq");
        IconButton source = new IconButton(a, "code", "源码", a.BLUE);
        source.setClickable(false);
        source.setFocusable(false);
        source.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        repository.addView(source, new LinearLayout.LayoutParams(a.dp(38), a.dp(40)));
        LinearLayout labels = a.column();
        labels.setPadding(a.dp(8), 0, 0, 0);
        labels.addView(a.text(I18n.t("GitHub 仓库"), 14, a.BLUE));
        labels.addView(a.text("github.com/noway1467/fq", 12, a.MUTED));
        repository.addView(labels, a.weight());
        repository.setOnClickListener(v -> {
            try {
                a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.REPOSITORY))
                        .addCategory(Intent.CATEGORY_BROWSABLE));
            } catch (ActivityNotFoundException e) {
                a.error("没有可用的浏览器");
            }
        });
        content.addView(repository, new LinearLayout.LayoutParams(-1, -2));

        TextView note = a.text(
                I18n.t("默认 TLS 加密 · 首次核对配对码\n内置头像：Twemoji · CC BY 4.0（© Twitter, Inc. 及贡献者）"),
                12, a.MUTED);
        note.setPadding(a.dp(2), a.dp(12), a.dp(2), 0);
        note.setLineSpacing(a.dp(3), 1);
        content.addView(note);
        content.addView(automatic, a.settingsUi.settingSpacing(16, 0));
        Button update = a.viewsUi.styleCardAction(a.button(I18n.t("检查更新"), false), null);
        update.setContentDescription(I18n.t("关于：检查更新"));
        update.setOnClickListener(v -> checkUpdates());
        content.addView(update, a.settingsUi.settingSpacing(16, 0));
        TextView updateStatus = a.text(I18n.dynamic(a.updateUi.statusSummary()), 12, a.MUTED);
        updateStatus.setContentDescription(I18n.t("最近更新检查状态"));
        content.addView(updateStatus, a.settingsUi.settingSpacing(8, 0));
        a.updateUi.observeStatus(() -> {
            if (updateStatus.isAttachedToWindow()) updateStatus.setText(I18n.dynamic(a.updateUi.statusSummary()));
        });
        return content;
    }

    private void hiddenConversations() {
        ChatService source = a.service;
        if (source == null) return;
        LinearLayout box = a.column();
        Dialog dialog = a.sheet("已移除的联系人", box, null, null);
        List<ChatStore.Conversation> hidden = source.hiddenConversations();
        if (hidden.isEmpty()) {
            box.addView(a.text(I18n.t("没有已移除的联系人"), 14, a.MUTED));
        }
        for (ChatStore.Conversation c : hidden) {
            LinearLayout item = a.conversationChoice(c, c.peer.online);
            item.setContentDescription(I18n.tf("恢复联系人 {0}，{1}", c.displayName(),
                    c.peer.endpoint.getAddress().getHostAddress()));
            item.addView(a.text(I18n.t("恢复"), 14, a.BLUE), new LinearLayout.LayoutParams(-2, -2));
            item.setOnClickListener(v -> {
                dialog.dismiss();
                if (a.service == source) source.removeConversation(c.peer.id(), false, false, success -> { });
            });
            box.addView(item, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    void showContactProfile(ChatStore.Conversation c) {
        String peer = a.selected;
        int generation = a.editorGeneration;
        ChatService source = a.service;
        LinearLayout content = a.column();
        TextView avatar = a.text("", 18, a.INK);
        a.bindAvatar(avatar, c.peer.id(), c.displayName(), c.peer.online, c.peer.avatar);
        avatar.setContentDescription(I18n.t("联系人资料头像，点击查看大图"));
        LinearLayout.LayoutParams portrait = new LinearLayout.LayoutParams(a.dp(76), a.dp(76));
        portrait.gravity = Gravity.CENTER_HORIZONTAL;
        portrait.bottomMargin = a.dp(6);
        content.addView(avatar, portrait);
        avatar.setOnClickListener(v -> showAvatarPreview(c.peer));

        EditText nickname = a.fileActionsUi.formField(
                content, "昵称", c.note == null || c.note.isEmpty() ? c.peer.name : c.note);
        nickname.setContentDescription(I18n.t("联系人资料昵称"));
        nickname.setHint(I18n.t("留空恢复对方昵称"));
        nickname.setHintTextColor(a.MUTED);
        nickname.setFilters(new InputFilter[]{new InputFilter.LengthFilter(64)});

        LinearLayout infoCard = a.column();
        GradientDrawable cardBg = a.shape(a.PALE, MainActivity.CONTROL_RADIUS);
        cardBg.setStroke(a.dp(1), a.LINE);
        infoCard.setBackground(cardBg);
        infoCard.setPadding(a.dp(14), a.dp(4), a.dp(14), a.dp(10));
        if (c.peer.group != null && !c.peer.group.trim().isEmpty()) {
            profileField(infoCard, "部门", c.peer.group, "联系人资料部门");
        }
        profileField(
                infoCard, "IP 地址",
                c.peer.endpoint.getAddress().getHostAddress() + ":" + c.peer.endpoint.getPort(),
                "联系人资料地址");
        profileField(infoCard, "传输安全",
                I18n.t(c.peer.fingerprint == null ? "旧版不支持" : "TLS 加密"), "联系人安全状态");
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(-1, -2);
        cardParams.topMargin = a.dp(12);
        content.addView(infoCard, cardParams);

        if (c.peer.fingerprint != null) {
            Button forget = a.button(I18n.t("撤销设备信任"), false);
            LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(-1, -2);
            fp.topMargin = a.dp(10);
            content.addView(forget, fp);
            forget.setOnClickListener(v -> a.fileActionsUi.confirm(
                    "撤销设备信任", "下次连接将重新核对两端配对码。", "撤销",
                    () -> {
                        if (a.service != null) a.service.forgetSecurity(c.peer);
                    }));
        }
        Dialog dialog = a.sheet("联系人资料", content, "保存", d -> {
            if (a.service != source
                    || source == null
                    || !a.selected.equals(peer)
                    || a.editorGeneration != generation) {
                d.dismiss();
                return;
            }
            String value = nickname.getText().toString().trim();
            source.editConversation(c.peer.id(), value.equals(c.peer.name) ? "" : value, c.pinned);
            d.dismiss();
        });
        dialog.getWindow().setGravity(Gravity.CENTER);
        dialog.getWindow().setLayout(
                Math.min(a.getResources().getDisplayMetrics().widthPixels - a.dp(24), a.dp(420)),
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void profileField(LinearLayout content, String name, String value, String description) {
        if (content.getChildCount() > 0) {
            View divider = new View(a);
            divider.setBackgroundColor(a.LINE);
            LinearLayout.LayoutParams dpLine = new LinearLayout.LayoutParams(-1, a.dp(1));
            dpLine.topMargin = a.dp(8);
            content.addView(divider, dpLine);
        }
        TextView label = a.text(I18n.t(name), 11, a.MUTED);
        label.setPadding(0, a.dp(8), 0, a.dp(2));
        content.addView(label);
        TextView field = a.text(value, 14, a.INK);
        field.setContentDescription(I18n.t(description));
        a.selectable(field);
        content.addView(field);
    }

    private void showAvatarPreview(LanNode.Peer peer) {
        String value = Protocol.normalizeAvatar(peer.avatar);
        Bitmap bitmap;
        if (value != null && value.startsWith("image:")) {
            byte[] data = Base64.getDecoder().decode(value.substring(6));
            bitmap = BitmapFactory.decodeByteArray(data, 0, data.length);
        } else {
            bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888);
            AvatarDrawable face = new AvatarDrawable(a, peer.id(), false, 0, a.SURFACE, a.ONLINE, value);
            face.setBounds(0, 0, 320, 320);
            face.draw(new Canvas(bitmap));
        }
        if (bitmap == null) {
            a.error("头像图片无法解码");
            return;
        }
        int theme = a.isDarkTheme()
                ? android.R.style.Theme_Material_NoActionBar
                : android.R.style.Theme_Material_Light_NoActionBar;
        Dialog dialog = new Dialog(a, theme);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout content = a.column();
        content.setBackgroundColor(a.SURFACE);
        if (Build.VERSION.SDK_INT >= 30) {
            content.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(b.left, b.top, b.right, b.bottom);
                return insets;
            });
        } else {
            content.setFitsSystemWindows(true);
        }
        LinearLayout topBar = a.row();
        topBar.setGravity(Gravity.END);
        topBar.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(6));
        Button close = a.button(I18n.t("关闭头像"), false);
        close.setTextSize(14);
        close.setMinimumWidth(0);
        close.setMinWidth(0);
        close.setMinimumHeight(0);
        close.setMinHeight(a.dp(36));
        close.setPadding(a.dp(14), a.dp(6), a.dp(14), a.dp(6));
        close.setBackground(new RippleDrawable(
                ColorStateList.valueOf(a.accentSoftColor()), a.shape(a.PALE, 99), null));
        topBar.addView(close, new LinearLayout.LayoutParams(-2, -2));
        content.addView(topBar, new LinearLayout.LayoutParams(-1, -2));

        MediaPreview.ZoomImage image = new MediaPreview.ZoomImage(a);
        image.setContentDescription(I18n.t("头像大图"));
        image.setBackgroundColor(a.SURFACE);
        image.setImageBitmap(bitmap);
        content.addView(image, new LinearLayout.LayoutParams(-1, 0, 1));
        dialog.setContentView(content);
        close.setOnClickListener(v -> dialog.dismiss());
        dialog.setOnDismissListener(d -> {
            image.setImageDrawable(null);
            bitmap.recycle();
        });
        SystemBars.apply(dialog.getWindow(), a.SURFACE, a.isDarkTheme());
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            SystemBars.apply(dialog.getWindow(), a.SURFACE, a.isDarkTheme());
        }
    }

    void conversationMenu(ChatStore.Conversation c) {
        LinearLayout options = a.column();
        Dialog menu = a.sheet(c.displayName(), options, null, null);
        a.fileActionsUi.fileAction(options, menu, "设置备注", () -> {
            LinearLayout box = a.column();
            EditText note = a.fileActionsUi.formField(box, "仅本机显示，留空恢复昵称", c.note == null ? "" : c.note);
            note.setFilters(new InputFilter[]{new InputFilter.LengthFilter(64)});
            a.sheet("联系人备注", box, "保存", dialog -> {
                if (a.service != null) a.service.editConversation(c.peer.id(), note.getText().toString(), c.pinned);
                dialog.dismiss();
            });
        });
        a.fileActionsUi.fileAction(options, menu, c.pinned ? "取消置顶" : "置顶会话", () -> {
            if (a.service != null) a.service.editConversation(c.peer.id(), c.note, !c.pinned);
        });
        a.fileActionsUi.fileAction(options, menu, "关联旧会话", () -> a.historyStorageUi.associate(c));

        Switch sync = a.settingsUi.settingSwitch("剪贴板同步", a.service != null && a.service.clipboardSync.enabled(c.peer));
        sync.setContentDescription(I18n.t("剪贴板同步"));
        sync.setMinHeight(a.dp(52));
        sync.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
        sync.setCompoundDrawablesWithIntrinsicBounds(new MenuIcon(a, "剪贴板同步", a.MUTED), null, null, null);
        sync.setCompoundDrawablePadding(a.dp(14));
        options.addView(sync, a.settingsUi.settingSpacing(2, 2));
        boolean[] restoringSync = {false};
        boolean[] verifyingSync = {false};
        sync.setOnCheckedChangeListener((view, enabled) -> {
            if (a.service == null || restoringSync[0]) return;
            if (!enabled) {
                try {
                    a.service.clipboardSync.setEnabled(c.peer, false);
                } catch (IOException failure) {
                    restoringSync[0] = true;
                    try {
                        sync.setChecked(a.service.clipboardSync.enabled(c.peer));
                    }
                    finally {
                        restoringSync[0] = false;
                    }
                    a.error(failure.getMessage());
                }
                return;
            }
            restoringSync[0] = true;
            try {
                sync.setChecked(false);
            }
            finally {
                restoringSync[0] = false;
            }
            if (verifyingSync[0]) return;
            ChatService source = a.service;
            a.clipboardSettingsUi.confirmSync(c.displayName(), screenshots -> {
                if (a.service != source || a.isFinishing() || a.isDestroyed()) return;
                LanNode activeNode = source.node;
                if (activeNode == null) {
                    a.error("请先连接局域网");
                    return;
                }
                if (activeNode.isPeerTrusted(c.peer)) {
                    try {
                        source.clipboardSync.setEnabled(c.peer, true);
                        a.clipboardSettingsUi.applyScreenshotChoice(screenshots);
                        restoringSync[0] = true;
                        try {
                            sync.setChecked(source.clipboardSync.enabled(c.peer));
                        }
                        finally {
                            restoringSync[0] = false;
                        }
                    } catch (IOException failure) {
                        a.error(failure.getMessage());
                    }
                    return;
                }
                verifyingSync[0] = true;
                source.enableClipboardSync(c.peer, () -> {
                    verifyingSync[0] = false;
                    if (a.service != source || a.isFinishing() || a.isDestroyed()) return;
                    a.clipboardSettingsUi.applyScreenshotChoice(screenshots);
                    restoringSync[0] = true;
                    try {
                        sync.setChecked(source.clipboardSync.enabled(c.peer));
                    }
                    finally {
                        restoringSync[0] = false;
                    }
                }, message -> {
                    verifyingSync[0] = false;
                    if (a.service == source && !a.isFinishing() && !a.isDestroyed()) a.error(message);
                });
            });
        });

        a.fileActionsUi.fileAction(options, menu, "后台剪贴板与截图", a.settingsUi::showShizukuClipboard);
        a.fileActionsUi.fileAction(options, menu, "浏览共享文件", () -> openTools(c, false));
        a.fileActionsUi.fileAction(options, menu, "控制 Windows 桌面", () -> openTools(c, true));
        a.fileActionsUi.fileAction(options, menu, "控制 Android 手机", () -> openPhone(c));
        a.fileActionsUi.fileAction(options, menu, "清空聊天记录", () -> deleteConversation(c, true));
        a.fileActionsUi.fileAction(options, menu, "删除联系人", () -> deleteConversation(c, false));
    }

    private void openTools(ChatStore.Conversation conversation, boolean remote) {
        if (a.service == null) {
            a.error("请先连接局域网");
            return;
        }
        ChatService source = a.service;
        source.openTool(
                conversation.peer, ToolsHttp.portFor(conversation.peer.endpoint.getPort()),
                remote ? "remote" : "share", false,
                intent -> {
                    if (a.service == source && !a.isFinishing() && !a.isDestroyed()) a.launchTool(intent);
                });
    }

    private void openPhone(ChatStore.Conversation conversation) {
        if (a.service == null) {
            a.error("请先连接局域网");
            return;
        }
        a.service.openTool(
                conversation.peer, PhoneRemoteAccess.portFor(conversation.peer.endpoint.getPort()),
                "remote", true,
                intent -> {
                    if (!a.isFinishing() && !a.isDestroyed()) a.startActivity(intent);
                });
    }

    private void deleteConversation(ChatStore.Conversation c, boolean clearOnly) {
        LinearLayout box = a.column();
        String hintText = clearOnly
                ? "仅清空本机聊天记录，已接收文件保留。"
                : "仅从列表移除，已接收文件保留，新消息会自动恢复。";
        TextView hint = a.text(I18n.t(hintText), 13, a.MUTED);
        hint.setPadding(a.dp(2), 0, a.dp(2), a.dp(10));
        box.addView(hint);
        LinearLayout toggleCard = a.column();
        GradientDrawable cardBg = a.shape(a.PALE, MainActivity.CONTROL_RADIUS);
        cardBg.setStroke(a.dp(1), a.LINE);
        toggleCard.setBackground(cardBg);
        toggleCard.setPadding(a.dp(14), a.dp(2), a.dp(14), a.dp(2));
        Switch clear = a.settingsUi.settingSwitch("同时删除聊天记录", clearOnly);
        clear.setEnabled(!clearOnly);
        toggleCard.addView(clear);
        box.addView(toggleCard);
        a.sheet(clearOnly ? "清空聊天记录" : "删除联系人", box, "确认删除", dialog -> {
            if (a.service == null) return;
            String id = c.peer.id();
            a.service.removeConversation(id, clear.isChecked(), !clearOnly, success -> {
                if (!success || a.isDestroyed()) return;
                dialog.dismiss();
                if (a.selected.equals(id)) {
                    if (clearOnly) {
                        a.historySignature = "";
                        a.changed();
                    } else {
                        a.open("");
                    }
                }
            });
        });
    }

    void closeConnectionCode() {
        if (connectionCodeDialog != null) connectionCodeDialog.dismiss();
    }

    void addPeer() {
        if (a.service == null || !a.service.online()) {
            a.error("请先连接");
            return;
        }
        LinearLayout content = a.column();
        EditText input = a.fileActionsUi.formField(content, "IP 地址或连接码串", "");
        input.setHint("192.168.1.100:2425");
        input.setHintTextColor(a.MUTED);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        Button scan = a.button(I18n.t("扫一扫 / 从图片识别"), false);
        content.addView(scan, a.settingsUi.settingSpacing(12, 0));
        scan.setOnClickListener(v -> a.startActivityForResult(new Intent(a, QrScanActivity.class), 49));
        Button own = a.button(I18n.t("我的连接二维码"), false);
        content.addView(own, a.settingsUi.settingSpacing(10, 0));
        own.setOnClickListener(v -> {
            ChatService source = a.service;
            if (source == null || (connectionCodeDialog != null && connectionCodeDialog.isShowing())) return;
            int request = ++connectionCodeRequest;
            source.connectionCode(code -> {
                LanNode node = source.node;
                if (a.isFinishing() || a.isDestroyed() || a.service != source || node == null
                        || request != connectionCodeRequest || !own.isAttachedToWindow()) return;
                LinearLayout box = a.column();
                Bitmap bitmap = QrImages.create(code, a.dp(280));
                ImageView picture = new ImageView(a);
                picture.setImageBitmap(bitmap);
                picture.setBackgroundColor(Color.WHITE);
                picture.setContentDescription(I18n.t("本机连接二维码"));
                picture.setAdjustViewBounds(true);
                box.addView(picture, new LinearLayout.LayoutParams(-1, a.dp(300)));
                box.addView(a.text(I18n.t("让另一台设备扫码；本机确认允许后完成配对。"), 13, a.INK));
                Dialog dialog = a.sheet("我的连接二维码", box, "复制连接码串", d -> a.fileActionsUi.copyText("连接码", code));
                connectionCodeDialog = dialog;
                Runnable stopWatching = PairingCode.watchScannedPairing(node, () -> a.mainHandler().post(() -> {
                    if (connectionCodeDialog == dialog && a.service == source && source.node == node) dialog.dismiss();
                }));
                dialog.setOnDismissListener(d -> {
                    stopWatching.run();
                    if (connectionCodeDialog == dialog) connectionCodeDialog = null;
                    picture.setImageDrawable(null);
                    bitmap.recycle();
                });
            });
        });
        a.sheet("添加联系人", content, "添加", dialog -> {
            try {
                String value = input.getText().toString().trim();
                if (value.startsWith("feiq://")) {
                    a.service.pairCode(value);
                    dialog.dismiss();
                    return;
                }
                LanNode.endpoint(value);
                a.service.probe(value);
                dialog.dismiss();
            } catch (Exception e) {
                input.setError(I18n.dynamic(e.getMessage()));
            }
        });
    }

    void acceptSystemShare() {
        if (a.shareHandled || a.systemSharePicker != null || a.service == null || !a.service.online()) return;
        Intent request = a.getIntent();
        String action = request.getAction();
        if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action)) return;
        List<ChatStore.Conversation> choices = new ArrayList<>();
        for (ChatStore.Conversation c : a.service.conversations()) {
            if (c.peer.online) choices.add(c);
        }
        if (choices.isEmpty()) return;
        LinearLayout box = a.column();
        Dialog dialog = a.sheet("分享到飞Q · 选择联系人", box, null, null);
        a.systemSharePicker = dialog;
        dialog.setOnDismissListener(d -> {
            a.systemSharePicker = null;
            if (!a.isChangingConfigurations() && !a.isDestroyed()) a.shareHandled = true;
        });
        for (ChatStore.Conversation contact : choices) {
            a.fileActionsUi.fileAction(box, dialog, contact.displayName(), () -> {
                a.shareHandled = true;
                try {
                    ArrayList<Uri> uris = Intent.ACTION_SEND_MULTIPLE.equals(action)
                            ? request.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                            : new ArrayList<>();
                    if (uris == null) uris = new ArrayList<>();
                    if (Intent.ACTION_SEND.equals(action)) {
                        Uri uri = request.getParcelableExtra(Intent.EXTRA_STREAM);
                        if (uri != null) uris.add(uri);
                    }
                    if (uris.isEmpty() && request.getClipData() != null) {
                        for (int i = 0; i < request.getClipData().getItemCount(); i++) {
                            Uri uri = request.getClipData().getItemAt(i).getUri();
                            if (uri != null) uris.add(uri);
                        }
                    }
                    CharSequence text = request.getCharSequenceExtra(Intent.EXTRA_TEXT);
                    if (!uris.isEmpty()) a.service.sendFiles(contact.peer, uris);
                    if (text != null && !text.toString().trim().isEmpty()) {
                        a.service.send(
                                contact.peer, MessageText.normalizeLineBreaks(text.toString()),
                                false, success -> { });
                    }
                    a.open(contact.peer.id());
                } catch (RuntimeException error) {
                    a.error("分享内容无效：" + error.getMessage());
                }
            });
        }
    }

    boolean confirmSecurity(String name, String code) {
        boolean scanned = code.startsWith("QR\n");
        String pairingCode = scanned ? code.substring(3) : code;
        if (a.isFinishing() || a.isDestroyed() || !a.visible) return false;
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean accepted = new AtomicBoolean();
        AtomicReference<Dialog> prompt = new AtomicReference<>();
        AtomicBoolean expired = new AtomicBoolean();
        a.mainHandler().post(() -> {
            if (a.isFinishing() || a.isDestroyed() || !a.visible || expired.get()) {
                done.countDown();
                return;
            }
            Dialog dialog = ConnectionPrompt.pairing(a, name, pairingCode, scanned, () -> {
                if (!expired.get() && a.visible) accepted.set(true);
                done.countDown();
            });
            prompt.set(dialog);
            dialog.setOnDismissListener(d -> done.countDown());
        });
        try {
            if (!done.await(30, TimeUnit.SECONDS)) expired.set(true);
        } catch (InterruptedException e) {
            expired.set(true);
            Thread.currentThread().interrupt();
        } finally {
            a.mainHandler().post(() -> {
                Dialog dialog = prompt.get();
                if (dialog != null) dialog.dismiss();
            });
        }
        return !expired.get() && accepted.get() && !a.isFinishing() && !a.isDestroyed();
    }
}
