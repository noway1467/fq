package org.feiqlight.android;

import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;

/** 负责临时浏览器传输面板、访客文本互传对话以及本机文件夹只读共享设置。 */
final class GuestSharingUi {
    private final MainActivity a;

    GuestSharingUi(MainActivity activity) {
        this.a = activity;
    }

    String folderDisplayName(Uri tree) {
        if (tree == null) return "";
        try {
            String docId = DocumentsContract.getTreeDocumentId(tree);
            Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
            try (Cursor cursor = a.getContentResolver().query(
                    docUri, new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    String name = cursor.getString(0);
                    if (name != null && !name.isEmpty()) return name;
                }
            }
            int colon = docId.indexOf(':');
            String path = colon >= 0 ? docId.substring(colon + 1) : docId;
            if (path.isEmpty()) return "内部存储根目录";
            int slash = path.lastIndexOf('/');
            return slash >= 0 && slash + 1 < path.length() ? path.substring(slash + 1) : path;
        } catch (RuntimeException ignored) {
            return "已授权文件夹";
        }
    }

    String guestFileName(Uri uri) {
        if (DocumentsContract.isTreeUri(uri) && !DocumentsContract.isDocumentUri(a, uri)) {
            uri = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri));
        }
        try (Cursor cursor = a.getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.isEmpty()) return name;
            }
        } catch (RuntimeException ignored) { }
        String segment = uri == null ? null : uri.getLastPathSegment();
        return segment == null || segment.isEmpty() ? "已选文件" : segment;
    }

    void showGuest() {
        if (a.service == null || !a.service.online()) {
            a.error("请先连接局域网");
            return;
        }
        ChatService source = a.service;
        GuestTransfer active = source.guestTransfer();
        boolean running = active != null && active.active();
        LinearLayout box = a.column();
        LinearLayout card = a.column();
        GradientDrawable cardBg = a.shape(a.PALE, MainActivity.CONTROL_RADIUS);
        cardBg.setStroke(a.dp(1), a.LINE);
        card.setBackground(cardBg);
        card.setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12));

        LinearLayout topRow = a.row();
        long leftMinutes = running ? active.remainingMinutes() : 0;
        TextView badge = a.text(running ? "开放中 · 剩余约 " + leftMinutes + " 分钟" : "未开启",
                12, running ? a.ONLINE : a.MUTED);
        badge.setTypeface(null, Typeface.BOLD);
        badge.setPadding(a.dp(10), a.dp(4), a.dp(10), a.dp(4));
        badge.setBackground(a.shape(
                MainActivity.blendColor(running ? a.ONLINE : a.MUTED, a.SURFACE, a.isDarkTheme() ? .28f : .14f), 99));
        topRow.addView(badge);
        card.addView(topRow);

        if (running) {
            showRunningGuest(source, active, box, card, badge);
            return;
        }
        showConfigureGuest(source, box, card);
    }

    private void showRunningGuest(
            ChatService source, GuestTransfer active, LinearLayout box, LinearLayout card, TextView badge) {
        List<String> addresses = new ArrayList<>();
        try {
            addresses.addAll(a.service != null
                    ? a.service.localAddresses()
                    : new LanNetwork(a.getSystemService(ConnectivityManager.class)).addresses());
        } catch (IOException e) {
            a.error(e.getMessage());
        }
        for (String address : addresses) {
            String link = active.url(address);
            LinearLayout linkCard = a.column();
            GradientDrawable linkBg = a.shape(a.SURFACE, MainActivity.CONTROL_RADIUS);
            linkBg.setStroke(a.dp(1), a.LINE);
            linkCard.setBackground(linkBg);
            linkCard.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
            LinearLayout.LayoutParams lcp = new LinearLayout.LayoutParams(-1, -2);
            lcp.topMargin = a.dp(10);

            TextView ipLabel = a.text(address, 12, a.BLUE);
            ipLabel.setTypeface(null, Typeface.BOLD);
            linkCard.addView(ipLabel);
            TextView urlView = a.text(link, 12, a.MUTED);
            urlView.setTypeface(Typeface.MONOSPACE);
            urlView.setSingleLine();
            urlView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            urlView.setPadding(0, a.dp(3), 0, a.dp(8));
            linkCard.addView(urlView);

            LinearLayout btnRow = a.row();
            Button copyBtn = a.button("复制链接", false);
            copyBtn.setTextColor(a.BLUE);
            copyBtn.setMinHeight(a.dp(38));
            copyBtn.setPadding(a.dp(10), a.dp(6), a.dp(10), a.dp(6));
            copyBtn.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(a.accentSoftColor()),
                    a.shape(a.outgoingColor(), MainActivity.CONTROL_RADIUS), null));
            copyBtn.setOnClickListener(v -> a.fileActionsUi.copyText("临时传输链接", link));

            Button qrBtn = a.button("显示二维码", false);
            qrBtn.setMinHeight(a.dp(38));
            qrBtn.setPadding(a.dp(10), a.dp(6), a.dp(10), a.dp(6));
            GradientDrawable qrBg = a.shape(a.PALE, MainActivity.CONTROL_RADIUS);
            qrBg.setStroke(a.dp(1), a.LINE);
            qrBtn.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), qrBg, null));
            qrBtn.setOnClickListener(v -> {
                try {
                    a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link + "&qr")));
                } catch (ActivityNotFoundException e) {
                    a.error("没有可用浏览器，请复制链接");
                }
            });
            LinearLayout.LayoutParams leftBtn = a.weight();
            leftBtn.rightMargin = a.dp(8);
            btnRow.addView(copyBtn, leftBtn);
            btnRow.addView(qrBtn, a.weight());
            linkCard.addView(btnRow);
            card.addView(linkCard, lcp);
        }
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, -2);
        cp.bottomMargin = a.dp(8);
        box.addView(card, cp);
        Dialog dialog = a.sheet("临时浏览器传输", box, null, null);

        LinearLayout sessionActions = a.row();
        Button receivedFiles = a.button("查看已接收文件", false);
        receivedFiles.setTextSize(14);
        receivedFiles.setMinimumWidth(0);
        receivedFiles.setMinWidth(0);
        receivedFiles.setMinimumHeight(0);
        receivedFiles.setMinHeight(a.dp(40));
        receivedFiles.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6));
        receivedFiles.setOnClickListener(v -> {
            dialog.dismiss();
            a.transferTasksUi.showTasks("guest");
        });
        sessionActions.addView(receivedFiles, new LinearLayout.LayoutParams(-2, -2));

        if (active.allowText) {
            Button textTransfer = a.button("文本互传", false);
            textTransfer.setTextSize(14);
            textTransfer.setMinimumWidth(0);
            textTransfer.setMinWidth(0);
            textTransfer.setMinimumHeight(0);
            textTransfer.setMinHeight(a.dp(40));
            textTransfer.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6));
            textTransfer.setOnClickListener(v -> {
                dialog.dismiss();
                showGuestText(source, active);
            });
            LinearLayout.LayoutParams textAction = new LinearLayout.LayoutParams(-2, -2);
            textAction.leftMargin = a.dp(8);
            sessionActions.addView(textTransfer, textAction);
        }
        box.addView(sessionActions);
        a.fileActionsUi.fileAction(box, dialog, "结束临时传输", () -> {
            source.stopGuest();
            a.error("临时传输已结束，完整文件保留");
        });

        Handler countdownHandler = new Handler(Looper.getMainLooper());
        Runnable countdown = new Runnable() {
            @Override public void run() {
                if (!dialog.isShowing() || a.isDestroyed()) return;
                if (source.guestTransfer() != active || !active.active()) {
                    dialog.dismiss();
                    a.error("本次临时传输已结束，请重新开启生成新链接");
                    return;
                }
                badge.setText(String.format(Locale.ROOT, "开放中 · 剩余约 %d 分钟", active.remainingMinutes()));
                countdownHandler.postDelayed(this, 1000);
            }
        };
        countdownHandler.postDelayed(countdown, 1000);
        badge.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { }
            @Override public void onViewDetachedFromWindow(View view) {
                countdownHandler.removeCallbacks(countdown);
            }
        });
    }

    private void showConfigureGuest(ChatService source, LinearLayout box, LinearLayout card) {
        String summaryText = a.guestFiles.isEmpty() ? "未选择分享文件" : "已选 " + a.guestFiles.size() + " 项";
        TextView fileSummary = a.text(summaryText, 14, a.INK);
        fileSummary.setTypeface(null, Typeface.BOLD);
        fileSummary.setPadding(0, a.dp(10), 0, a.dp(4));
        card.addView(fileSummary);
        if (!a.guestFiles.isEmpty()) {
            List<Uri> selectedFiles = new ArrayList<>(a.guestFiles);
            TextView listPreview = a.text("正在读取文件名…", 12, a.MUTED);
            a.readFile(() -> {
                StringBuilder preview = new StringBuilder();
                int show = Math.min(3, selectedFiles.size());
                for (int index = 0; index < show; index++) {
                    if (index > 0) preview.append('\n');
                    preview.append("· ").append(guestFileName(selectedFiles.get(index)));
                }
                if (selectedFiles.size() > show) {
                    preview.append("\n等共 ").append(selectedFiles.size()).append(" 项");
                }
                return preview.toString();
            }, () -> listPreview.isAttachedToWindow() && selectedFiles.equals(a.guestFiles), listPreview::setText);
            listPreview.setLineSpacing(a.dp(2), 1);
            listPreview.setPadding(0, 0, 0, a.dp(8));
            card.addView(listPreview);
        }

        LinearLayout pickRow = a.row();
        pickRow.setPadding(0, a.dp(4), 0, 0);
        Button pickBtn = a.button(a.guestFiles.isEmpty() ? "选择分享文件" : "重新选择", false);
        pickBtn.setTextSize(13.5f);
        pickBtn.setTextColor(a.BLUE);
        pickBtn.setMinimumWidth(0);
        pickBtn.setMinWidth(0);
        pickBtn.setMinimumHeight(0);
        pickBtn.setMinHeight(a.dp(38));
        pickBtn.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6));
        pickBtn.setBackground(new RippleDrawable(
                ColorStateList.valueOf(a.accentSoftColor()),
                a.shape(a.outgoingColor(), MainActivity.CONTROL_RADIUS), null));
        LinearLayout.LayoutParams pickParams = a.weight();
        pickParams.rightMargin = a.dp(8);
        pickRow.addView(pickBtn, pickParams);

        Button folderBtn = a.button("添加文件夹", false);
        folderBtn.setTextSize(13.5f);
        folderBtn.setMinimumWidth(0);
        folderBtn.setMinWidth(0);
        folderBtn.setMinimumHeight(0);
        folderBtn.setMinHeight(a.dp(38));
        folderBtn.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6));
        GradientDrawable folderBg = a.shape(a.SURFACE, MainActivity.CONTROL_RADIUS);
        folderBg.setStroke(a.dp(1), a.LINE);
        folderBtn.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), folderBg, null));
        LinearLayout.LayoutParams folderParams = new LinearLayout.LayoutParams(-2, -2);
        if (!a.guestFiles.isEmpty()) folderParams.rightMargin = a.dp(8);
        pickRow.addView(folderBtn, folderParams);

        Button clearBtn = null;
        if (!a.guestFiles.isEmpty()) {
            clearBtn = a.button("清空", false);
            clearBtn.setTextSize(13.5f);
            clearBtn.setTextColor(0xffd24e54);
            clearBtn.setMinimumWidth(0);
            clearBtn.setMinWidth(0);
            clearBtn.setMinimumHeight(0);
            clearBtn.setMinHeight(a.dp(38));
            clearBtn.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6));
            GradientDrawable clearBg = a.shape(a.SURFACE, MainActivity.CONTROL_RADIUS);
            clearBg.setStroke(a.dp(1), a.LINE);
            clearBtn.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), clearBg, null));
            pickRow.addView(clearBtn, new LinearLayout.LayoutParams(-2, -2));
        }
        card.addView(pickRow);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, -2);
        cp.bottomMargin = a.dp(10);
        box.addView(card, cp);

        LinearLayout uploadCard = a.column();
        GradientDrawable uploadBg = a.shape(a.PALE, MainActivity.CONTROL_RADIUS);
        uploadBg.setStroke(a.dp(1), a.LINE);
        uploadCard.setBackground(uploadBg);
        uploadCard.setPadding(a.dp(14), a.dp(4), a.dp(14), a.dp(8));
        Switch receive = a.settingsUi.settingSwitch("允许对方向我发送文件", a.guestUpload);
        uploadCard.addView(receive);
        receive.setOnCheckedChangeListener((button, checked) -> a.guestUpload = checked);
        Switch allowText = a.settingsUi.settingSwitch("允许文本互传", a.guestText);
        allowText.setContentDescription("允许文本互传");
        allowText.setOnCheckedChangeListener((button, checked) -> a.guestText = checked);
        uploadCard.addView(allowText);
        box.addView(uploadCard, new LinearLayout.LayoutParams(-1, -2));

        TextView lifetimeLabel = a.text("链接有效期（分钟，1–1440）", 12, a.MUTED);
        lifetimeLabel.setPadding(a.dp(4), a.dp(10), 0, a.dp(6));
        box.addView(lifetimeLabel);
        LinearLayout lifetimeRow = a.row();
        EditText lifetime = new EditText(a);
        a.fileActionsUi.configureInput(lifetime);
        lifetime.setSingleLine();
        lifetime.setTextSize(15);
        lifetime.setTextColor(a.INK);
        lifetime.setText(String.valueOf(GuestTransfer.lifetimeMinutes(a)));
        lifetime.setPadding(a.dp(14), a.dp(8), a.dp(14), a.dp(8));
        lifetime.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        lifetime.setMinHeight(a.dp(42));
        lifetime.setContentDescription("链接有效期（分钟）");
        lifetime.setInputType(InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams lpInput = a.weight();
        lpInput.rightMargin = a.dp(8);
        lifetimeRow.addView(lifetime, lpInput);

        Button saveLifetime = a.button("保存有效期", false);
        saveLifetime.setTextSize(14);
        saveLifetime.setMinimumWidth(0);
        saveLifetime.setMinWidth(0);
        saveLifetime.setMinimumHeight(0);
        saveLifetime.setMinHeight(a.dp(42));
        saveLifetime.setPadding(a.dp(14), a.dp(6), a.dp(14), a.dp(6));
        GradientDrawable saveBg = a.shape(a.SURFACE, MainActivity.CONTROL_RADIUS);
        saveBg.setStroke(a.dp(1), a.LINE);
        saveLifetime.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), saveBg, null));
        saveLifetime.setOnClickListener(v -> {
            if (saveGuestLifetime(lifetime)) a.error("有效期已保存，下次开启时使用");
        });
        lifetimeRow.addView(saveLifetime, new LinearLayout.LayoutParams(-2, -2));
        box.addView(lifetimeRow, new LinearLayout.LayoutParams(-1, -2));

        Dialog dialog = a.sheet("临时浏览器传输", box, "开启临时传输", d -> {
            if (!saveGuestLifetime(lifetime)) return;
            source.startGuest(
                    new ArrayList<>(a.guestFiles), receive.isChecked(), allowText.isChecked(),
                    success -> {
                        if (success) a.guestText = false;
                        if (success && !a.isDestroyed() && a.service == source) {
                            d.dismiss();
                            showGuest();
                        }
                    });
        });
        pickBtn.setOnClickListener(v -> {
            dialog.dismiss();
            try {
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .setType("*/*")
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                a.startActivityForResult(pick, 27);
            } catch (ActivityNotFoundException e) {
                a.error("系统文件选择器不可用");
            }
        });
        folderBtn.setOnClickListener(v -> {
            dialog.dismiss();
            try {
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                a.startActivityForResult(pick, 28);
            } catch (ActivityNotFoundException e) {
                a.error("系统没有目录选择器");
            }
        });
        if (clearBtn != null) {
            clearBtn.setOnClickListener(v -> {
                dialog.dismiss();
                a.guestFiles.clear();
                showGuest();
            });
        }
    }

    private boolean saveGuestLifetime(EditText input) {
        try {
            GuestTransfer.saveLifetime(a, input.getText().toString());
            input.setError(null);
            return true;
        } catch (IllegalArgumentException | IOException e) {
            input.setError(e.getMessage());
            input.requestFocus();
            return false;
        }
    }

    void showGuestText(ChatService source, GuestTransfer active) {
        if (a.service != source || source.guestTransfer() != active || !active.active() || !active.allowText) {
            return;
        }
        if (a.guestTextDialog != null && a.guestTextDialog.isShowing()) a.guestTextDialog.dismiss();
        float density = a.getResources().getDisplayMetrics().density;
        LinearLayout box = a.column();
        TextView summary = a.text("收到 0 / 64 条 · 已发布 0 / 64 条", 12, a.MUTED);
        summary.setPadding(a.dp(4), 0, a.dp(4), a.dp(8));
        box.addView(summary);
        // 双方文本按会话内先后排成一条对话：访客在左、本机发布在右，气泡轮廓与主聊天一致。
        LinearLayout thread = a.column();
        thread.setPadding(a.dp(10), a.dp(10), a.dp(10), a.dp(12));
        TextView empty = a.text("还没有文本\n访客发来的显示在左侧，你发布的显示在右侧", 13, a.MUTED);
        empty.setGravity(Gravity.CENTER);
        empty.setLineSpacing(a.dp(4), 1f);
        empty.setPadding(a.dp(12), 0, a.dp(12), 0);
        thread.addView(empty, new LinearLayout.LayoutParams(-1, -1));

        ScrollView conversation = new ScrollView(a) {
            @Override protected void onMeasure(int width, int height) {
                // 对话区固定高度，条目增减不让面板跳动；键盘或横屏放不下时由整张面板滚动。
                int visible = a.root != null && a.root.getHeight() > 0
                        ? a.root.getHeight()
                        : a.getResources().getDisplayMetrics().heightPixels;
                int targetHeight = Math.max(a.dp(168), (int) (visible * .42f));
                super.onMeasure(width, View.MeasureSpec.makeMeasureSpec(targetHeight, View.MeasureSpec.EXACTLY));
            }
        };
        conversation.setFillViewport(true);
        conversation.setBackground(a.shape(a.PALE, 14));
        conversation.setClipToOutline(true);
        conversation.setNestedScrollingEnabled(true);
        conversation.setContentDescription("文本对话");
        a.themeScrollbar(conversation);
        conversation.addView(thread);
        box.addView(conversation, new LinearLayout.LayoutParams(-1, -2));

        EditText draft = new EditText(a);
        a.fileActionsUi.configureInput(draft);
        draft.setTextSize(16);
        draft.setTextColor(a.INK);
        draft.setHint("输入要发布给访客的纯文本");
        draft.setHintTextColor(a.MUTED);
        draft.setPadding(a.dp(15), a.dp(10), a.dp(15), a.dp(10));
        draft.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        draft.setMinHeight(a.dp(48));
        draft.setContentDescription("发送给访客的纯文本");
        draft.setSingleLine(false);
        draft.setMinLines(2);
        draft.setMaxLines(5);
        draft.setGravity(Gravity.TOP | Gravity.START);
        draft.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        draft.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        LinearLayout.LayoutParams draftParams = new LinearLayout.LayoutParams(-1, -2);
        draftParams.topMargin = a.dp(12);
        box.addView(draft, draftParams);

        LinearLayout sendRow = a.row();
        sendRow.setPadding(0, a.dp(8), 0, 0);
        TextView status = a.text("仅本次会话可见，结束自动清空", 12, a.MUTED);
        status.setPadding(a.dp(4), 0, 0, 0);
        sendRow.addView(status, a.weight());
        Button send = a.button("发布给访客", true);
        send.setTextSize(14);
        send.setMinimumWidth(0);
        send.setMinWidth(0);
        send.setMinimumHeight(0);
        send.setMinHeight(a.dp(38));
        send.setPadding(a.dp(14), a.dp(6), a.dp(14), a.dp(6));
        LinearLayout.LayoutParams sendParams = new LinearLayout.LayoutParams(-2, -2);
        sendParams.leftMargin = a.dp(8);
        sendRow.addView(send, sendParams);
        box.addView(sendRow, new LinearLayout.LayoutParams(-1, -2));

        Dialog dialog = a.sheet("文本互传", box, null, null);
        a.guestTextDialog = dialog;
        Handler handler = new Handler(Looper.getMainLooper());
        int[] shown = {0, 0};
        boolean[] stick = {true};
        boolean[] filled = {false};

        // 每条对话行：组首显示「访客/我 · 时间」，同一方 3 分钟内连续的归为一组，组尾画尾角。
        class Line {
            GuestTransfer.TextEntry entry;
            boolean own;
            LinearLayout block;
            LinearLayout bubble;
            TextView stamp;

            boolean joins(Line previous) {
                return previous.own == own && Math.abs(entry.time - previous.entry.time) < 180_000L;
            }
        }
        List<Line> lines = new ArrayList<>();
        SimpleDateFormat clock = new SimpleDateFormat("HH:mm", Locale.getDefault());
        Runnable clear = () -> {
            draft.setText("");
            lines.clear();
            while (thread.getChildCount() > 1) thread.removeViewAt(1);
            empty.setVisibility(View.VISIBLE);
            summary.setText("会话已结束");
            status.setText("");
        };
        Runnable regroup = () -> {
            empty.setVisibility(lines.isEmpty() ? View.VISIBLE : View.GONE);
            for (int i = 0; i < lines.size(); i++) {
                Line line = lines.get(i);
                boolean first = i == 0 || !line.joins(lines.get(i - 1));
                boolean last = i == lines.size() - 1 || !lines.get(i + 1).joins(line);
                line.stamp.setVisibility(first ? View.VISIBLE : View.GONE);
                ((LinearLayout.LayoutParams) line.block.getLayoutParams()).topMargin =
                        i == 0 ? 0 : first ? a.dp(12) : a.dp(3);
                line.bubble.setBackground(new BubbleDrawable(
                        line.own ? a.outgoingColor() : a.SURFACE, a.bubbleShadow(), density,
                        line.own, first, last));
                line.bubble.setPadding(a.dp(line.own ? 14 : 21), a.dp(8), a.dp(line.own ? 21 : 14), a.dp(3));
            }
            thread.requestLayout();
        };
        BiConsumer<GuestTransfer.TextEntry, Boolean> append = (entry, own) -> {
            Line line = new Line();
            line.entry = entry;
            line.own = own;
            line.block = a.column();
            line.block.setGravity(own ? Gravity.END : Gravity.START);
            line.stamp = a.text((own ? "我" : "访客") + " · " + clock.format(new Date(entry.time)), 11.5f, a.MUTED);
            line.stamp.setPadding(own ? 0 : a.dp(11), 0, own ? a.dp(11) : 0, a.dp(4));
            line.block.addView(line.stamp, new LinearLayout.LayoutParams(-2, -2));
            line.bubble = a.column();
            TextView content = a.text(MessageText.normalizeLineBreaks(entry.text), 15, a.INK);
            content.setTextIsSelectable(true);
            content.setLineSpacing(a.dp(2), 1f);
            // 竖向 LinearLayout 默认子项铺满宽度，会让气泡按「复制」按钮收窄并截断正文；正文显式按内容宽度测量。
            line.bubble.addView(content, new LinearLayout.LayoutParams(-2, -2));
            Button copy = a.button("复制", false);
            copy.setContentDescription(own ? "复制我发布的文本" : "复制访客文本");
            copy.setTextSize(12.5f);
            copy.setTextColor(a.BLUE);
            copy.setMinimumWidth(0);
            copy.setMinWidth(0);
            copy.setMinimumHeight(0);
            copy.setMinHeight(a.dp(30));
            copy.setPadding(a.dp(10), a.dp(2), a.dp(10), a.dp(2));
            copy.setBackground(new RippleDrawable(
                    ColorStateList.valueOf((a.BLUE & 0xffffff) | 0x2e000000), null, a.shape(Color.WHITE, 8)));
            copy.setOnClickListener(v -> {
                if (a.guestTextDialog != dialog
                        || a.service != source
                        || source.guestTransfer() != active
                        || !active.active()) {
                    clear.run();
                    dialog.dismiss();
                    return;
                }
                a.fileActionsUi.copyText("文本", entry.text);
            });
            LinearLayout.LayoutParams copyParams = new LinearLayout.LayoutParams(-2, -2);
            copyParams.topMargin = a.dp(2);
            copyParams.gravity = Gravity.END;
            line.bubble.addView(copy, copyParams);
            LinearLayout.LayoutParams bubbleParams = new LinearLayout.LayoutParams(-2, -2);
            if (own) bubbleParams.leftMargin = a.dp(44);
            else bubbleParams.rightMargin = a.dp(44);
            line.block.addView(line.bubble, bubbleParams);
            // 两个方向各自轮询；偶发跨方向迟到的条目按会话内先后插回原位。
            int at = lines.size();
            while (at > 0 && lines.get(at - 1).entry.order > entry.order) at--;
            lines.add(at, line);
            thread.addView(line.block, at + 1, new LinearLayout.LayoutParams(-1, -2));
        };
        Runnable refresh = new Runnable() {
            @Override public void run() {
                if (!dialog.isShowing() || a.isDestroyed()) return;
                if (a.guestTextDialog != dialog
                        || a.service != source
                        || source.guestTransfer() != active
                        || !active.active()) {
                    clear.run();
                    dialog.dismiss();
                    return;
                }
                List<GuestTransfer.TextEntry> inbox = active.texts(false);
                List<GuestTransfer.TextEntry> outbox = active.texts(true);
                if (inbox.size() > shown[0] || outbox.size() > shown[1]) {
                    // 首次填充与本机刚发布时跳到最新；正在看旧文本时新到条目不抢滚动位置。
                    boolean follow = stick[0] || !filled[0]
                            || conversation.getScrollY() + conversation.getHeight() >= thread.getHeight() - a.dp(48);
                    for (int i = shown[0]; i < inbox.size(); i++) append.accept(inbox.get(i), false);
                    for (int i = shown[1]; i < outbox.size(); i++) append.accept(outbox.get(i), true);
                    regroup.run();
                    stick[0] = false;
                    boolean animate = filled[0];
                    filled[0] = true;
                    if (follow) {
                        conversation.post(() -> {
                            if (animate) conversation.smoothScrollTo(0, thread.getHeight());
                            else conversation.scrollTo(0, thread.getHeight());
                        });
                    }
                }
                shown[0] = inbox.size();
                shown[1] = outbox.size();
                summary.setText("收到 " + shown[0] + " / 64 条 · 已发布 " + shown[1] + " / 64 条");
                handler.postDelayed(this, 250);
            }
        };
        Runnable ended = () -> handler.post(() -> {
            clear.run();
            if (dialog.isShowing()) dialog.dismiss();
        });
        active.textEnded = ended;
        send.setOnClickListener(v -> {
            if (a.guestTextDialog != dialog
                    || a.service != source
                    || source.guestTransfer() != active
                    || !active.active()) {
                clear.run();
                dialog.dismiss();
                return;
            }
            try {
                active.publishText(draft.getText().toString());
                draft.setText("");
                stick[0] = true;
                status.setText("已发布给本次会话的访客");
                status.setTextColor(a.MUTED);
            } catch (IOException error) {
                status.setText(error.getMessage());
                status.setTextColor(0xffd24e54);
            }
        });
        draft.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { }

            @Override public void onViewDetachedFromWindow(View view) {
                handler.removeCallbacks(refresh);
                if (active.textEnded == ended) active.textEnded = () -> { };
                clear.run();
                if (a.guestTextDialog == dialog) a.guestTextDialog = null;
            }
        });
        handler.post(refresh);
    }

    void sharing() {
        if (a.service == null || !a.service.online()) {
            a.error("请先连接局域网");
            return;
        }
        SharedFiles current = a.service.sharedFiles();
        List<Uri> savedTrees;
        try {
            savedTrees = new SharedFolderSettings(a).trees();
        } catch (IOException e) {
            a.error(e.getMessage());
            return;
        }
        LinearLayout box = a.column();
        LinearLayout card = a.column();
        GradientDrawable cardBg = a.shape(a.PALE, MainActivity.CONTROL_RADIUS);
        cardBg.setStroke(a.dp(1), a.LINE);
        card.setBackground(cardBg);
        card.setPadding(a.dp(14), a.dp(14), a.dp(14), a.dp(14));
        LinearLayout topRow = a.row();
        boolean active = current != null;
        TextView badge = a.text(active ? "正在共享 · 只读" : "未开启共享", 12, active ? a.ONLINE : a.MUTED);
        badge.setTypeface(null, Typeface.BOLD);
        badge.setPadding(a.dp(10), a.dp(4), a.dp(10), a.dp(4));
        badge.setBackground(a.shape(
                MainActivity.blendColor(active ? a.ONLINE : a.MUTED, a.SURFACE, a.isDarkTheme() ? .28f : .14f), 99));
        topRow.addView(badge);
        TextView safeNote = a.text("仅允许只读浏览与下载", 12, a.MUTED);
        safeNote.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams safeParams = a.weight();
        safeParams.leftMargin = a.dp(8);
        topRow.addView(safeNote, safeParams);
        card.addView(topRow);

        String folderText = savedTrees.isEmpty()
                ? "添加需要共享的文件夹"
                : "已选择 " + savedTrees.size() + " / 20 个文件夹";
        TextView folderTextView = a.text(folderText, 14, a.INK);
        folderTextView.setPadding(0, a.dp(10), 0, active ? a.dp(12) : 0);
        folderTextView.setMaxLines(2);
        folderTextView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        card.addView(folderTextView);

        if (active) {
            String codeValue = current.code();
            boolean validCode = codeValue.length() == 6;
            LinearLayout codeCard = a.row();
            GradientDrawable codeBg = a.shape(a.SURFACE, MainActivity.CONTROL_RADIUS);
            codeBg.setStroke(a.dp(1), a.LINE);
            codeCard.setBackground(codeBg);
            codeCard.setPadding(a.dp(14), a.dp(10), a.dp(10), a.dp(10));
            LinearLayout codeLeft = a.column();
            codeLeft.addView(a.text("6 位连接码（10 分钟内有效）", 11, a.MUTED));
            TextView codeView = a.text(codeValue, validCode ? 24 : 14, validCode ? a.INK : 0xffd24e54);
            if (validCode) {
                codeView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                codeView.setLetterSpacing(0.18f);
            }
            codeView.setTextIsSelectable(true);
            codeView.setPadding(0, a.dp(2), 0, 0);
            codeLeft.addView(codeView);
            codeCard.addView(codeLeft, a.weight());
            if (validCode) {
                Button copy = a.button("复制", false);
                copy.setTextColor(a.BLUE);
                copy.setMinHeight(a.dp(38));
                copy.setPadding(a.dp(14), a.dp(6), a.dp(14), a.dp(6));
                copy.setBackground(new RippleDrawable(
                        ColorStateList.valueOf(a.accentSoftColor()),
                        a.shape(a.outgoingColor(), MainActivity.CONTROL_RADIUS), null));
                copy.setOnClickListener(v -> a.fileActionsUi.copyText("连接码", codeValue));
                LinearLayout.LayoutParams copyParams = new LinearLayout.LayoutParams(-2, -2);
                copyParams.leftMargin = a.dp(8);
                codeCard.addView(copy, copyParams);
            }
            card.addView(codeCard);
        }
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(-1, -2);
        cardParams.bottomMargin = a.dp(10);
        box.addView(card, cardParams);

        Dialog dialog = a.sheet("共享本机文件夹", box, null, null);
        for (Uri folder : savedTrees) {
            LinearLayout item = a.row();
            item.setPadding(a.dp(10), a.dp(6), 0, a.dp(6));
            TextView title = a.text("正在读取文件夹名…", 14, a.INK);
            a.readFile(() -> folderDisplayName(folder), dialog::isShowing, title::setText);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            item.addView(title, a.weight());
            IconButton remove = new IconButton(a, "close", "移除共享文件夹", a.MUTED);
            item.addView(remove, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
            remove.setOnClickListener(v -> a.fileActionsUi.confirm(
                    "移除共享文件夹",
                    "仅取消这个目录的共享，不删除文件；其他目录的连接保留，移除最后一个目录时停止共享。",
                    "移除",
                    () -> {
                        ChatService expected = a.service;
                        if (expected != null) {
                            expected.removeSharedFolder(folder, success -> {
                                if (success && !a.isDestroyed()) {
                                    dialog.dismiss();
                                    sharing();
                                }
                            });
                        }
                    }));
            box.addView(item);
        }
        if (current == null && !savedTrees.isEmpty()) {
            a.fileActionsUi.fileAction(box, dialog, "开启已选文件夹", () -> {
                ChatService expected = a.service;
                if (expected != null) {
                    expected.shareFolders(savedTrees, success -> {
                        if (success && !a.isFinishing() && !a.isDestroyed() && a.service == expected) {
                            sharing();
                        }
                    });
                }
            });
        }
        a.fileActionsUi.fileAction(box, dialog, "添加文件夹并开启", () -> {
            try {
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                if (!savedTrees.isEmpty()) {
                    pick.putExtra(DocumentsContract.EXTRA_INITIAL_URI, savedTrees.get(0));
                }
                a.startActivityForResult(pick, 24);
            } catch (ActivityNotFoundException e) {
                a.error("系统没有可用的文件夹选择器");
            }
        });
        if (current != null) {
            a.fileActionsUi.fileAction(box, dialog, "停止共享", () -> {
                if (a.service != null) a.service.stopSharing();
            });
        }
        a.fileActionsUi.fileAction(box, dialog, "清除已配对设备", () -> {
            try {
                SharedFiles activeShared = a.service == null ? null : a.service.sharedFiles();
                if (activeShared != null) activeShared.forgetPairings();
                else new ToolsPairings(a).clearScope(false);
            } catch (IOException e) {
                a.error(e.getMessage());
            }
        });
    }
}
