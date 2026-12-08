package org.feiqlight.android;

import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** 临时传输的选择、有效期与启动反馈，异步结果只更新当前窗口。 */
final class GuestConfigurationUi {
    private final MainActivity a;

    GuestConfigurationUi(MainActivity activity) {
        a = activity;
    }

    void show(ChatService source, LinearLayout box, LinearLayout card) {
        String summaryText = a.guestFiles.isEmpty() ? "未选择分享文件" : "已选 " + a.guestFiles.size() + " 项";
        TextView fileSummary = a.text(summaryText, 14, a.INK);
        fileSummary.setTypeface(null, Typeface.BOLD);
        fileSummary.setPadding(0, a.dp(10), 0, a.dp(4));
        card.addView(fileSummary);
        List<Uri> selectedFiles = new ArrayList<>(a.guestFiles);
        TextView listPreview = a.text("正在读取文件名…", 12, a.MUTED);
        if (!selectedFiles.isEmpty()) {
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

        boolean[] starting = {false};
        Dialog dialog = a.sheet("临时浏览器传输", box, "开启临时传输", d -> {
            if (starting[0]) return;
            if (!saveGuestLifetime(lifetime)) return;
            starting[0] = true;
            Button primary = d.getWindow().getDecorView().findViewWithTag("sheet-primary");
            primary.setEnabled(false);
            primary.setText("正在准备…");
            pickRow.setEnabled(false);
            for (int index = 0; index < pickRow.getChildCount(); index++)
                pickRow.getChildAt(index).setEnabled(false);
            source.startGuest(
                    new ArrayList<>(a.guestFiles), receive.isChecked(), allowText.isChecked(),
                    success -> {
                        starting[0] = false;
                        if (success) a.guestText = false;
                        if (a.isDestroyed() || a.isFinishing() || a.service != source || !d.isShowing()) return;
                        primary.setEnabled(true);
                        primary.setText("开启临时传输");
                        pickRow.setEnabled(true);
                        for (int index = 0; index < pickRow.getChildCount(); index++)
                            pickRow.getChildAt(index).setEnabled(true);
                        if (success) {
                            d.dismiss();
                            a.guestSharingUi.showGuest();
                        }
                    });
        });
        if (!selectedFiles.isEmpty()) {
            a.readFile(() -> {
                StringBuilder preview = new StringBuilder();
                int show = Math.min(3, selectedFiles.size());
                for (int index = 0; index < show; index++) {
                    if (index > 0) preview.append('\n');
                    preview.append("· ").append(a.guestSharingUi.guestFileName(selectedFiles.get(index)));
                }
                if (selectedFiles.size() > show)
                    preview.append("\n等共 ").append(selectedFiles.size()).append(" 项");
                return preview.toString();
            }, () -> dialog.isShowing() && selectedFiles.equals(a.guestFiles), listPreview::setText);
        }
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
                source.guestHost.clearGuestFiles();
                a.guestFiles.clear();
                a.guestSharingUi.showGuest();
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

}
