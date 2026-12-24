package org.feiqlight.android;

import android.app.Dialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.text.InputType;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.Switch;
import android.widget.TextView;
import java.io.IOException;
import java.util.List;

/** 临时传输的选择、配置持久化、有效期与启动反馈，异步结果只更新当前窗口。 */
final class GuestConfigurationUi {
    private final MainActivity a;
    private final ChatService source;
    private Dialog dialog;
    private LinearLayout card;
    private LinearLayout pickRow;
    private List<Uri> selection;
    private int pickerRequest;

    GuestConfigurationUi(MainActivity activity, ChatService source) {
        a = activity;
        this.source = source;
    }

    void dismiss() {
        dialog.dismiss();
    }

    private void pick(Intent intent, int request) {
        if (pickerRequest != 0 || !dialog.isShowing()) return;
        pickerRequest = request;
        if (!DocumentPicker.open(a, intent, request, a::error)) pickerRequest = 0;
    }

    void pickerResult(int request, int result, Intent data) {
        if (request != pickerRequest) return;
        pickerRequest = 0;
        if (result != MainActivity.RESULT_OK || !dialog.isShowing() || a.isFinishing() || a.isDestroyed()) return;
        if (source != a.service || !source.online()) {
            a.error("连接已变化，请重新选择文件");
            return;
        }
        try {
            if (data == null) throw new IOException("未取得有效内容，请重新选择");
            List<Uri> chosen;
            if (request == 28) {
                Uri tree = data.getData();
                if (tree == null || !DocumentsContract.isTreeUri(tree)) throw new IOException("请选择系统授权的文件夹");
                chosen = source.guestHost.guestFiles();
                if (!chosen.contains(tree)) chosen.add(tree);
            } else {
                chosen = MainActivity.selectedFiles(data);
            }
            source.guestHost.selectGuestFiles(chosen);
        } catch (IOException | RuntimeException e) {
            a.error((request == 28 ? "文件夹授权失败：" : "文件授权失败：") + e.getMessage());
            return;
        }
        refreshFiles();
    }

    private void refreshFiles() {
        // 选择器只替换文件区域，保留当前有效期、单位、焦点和输入错误。
        card.removeAllViews();
        List<Uri> selectedFiles = source.guestHost.guestFiles();
        selection = selectedFiles;
        TextView listPreview = a.text(I18n.t("正在读取文件名…"), 12, a.MUTED);
        if (!selectedFiles.isEmpty()) {
            TextView fileSummary = a.text(I18n.tf("已选 {0} 项", selectedFiles.size()), 14, a.INK);
            fileSummary.setTypeface(null, Typeface.BOLD);
            fileSummary.setPadding(0, 0, 0, a.dp(6));
            card.addView(fileSummary);
            listPreview.setLineSpacing(a.dp(2), 1);
            listPreview.setPadding(0, 0, 0, a.dp(8));
            card.addView(listPreview);
        }

        pickRow = a.row();
        Button pickBtn = a.button(I18n.t(selectedFiles.isEmpty() ? "选择文件" : "重新选择"), false);
        pickBtn.setTextSize(13.5f);
        pickBtn.setTextColor(a.BLUE);
        pickBtn.setMinimumWidth(0);
        pickBtn.setMinWidth(0);
        pickBtn.setMinimumHeight(0);
        pickBtn.setMinHeight(a.dp(44));
        pickBtn.setPadding(a.dp(4), a.dp(6), a.dp(4), a.dp(6));
        pickBtn.setBackground(new RippleDrawable(
                ColorStateList.valueOf(a.accentSoftColor()),
                a.shape(a.outgoingColor(), MainActivity.CONTROL_RADIUS), null));
        LinearLayout.LayoutParams pickParams = a.weight();
        pickParams.rightMargin = a.dp(8);
        pickRow.addView(pickBtn, pickParams);

        Button folderBtn = a.button(I18n.t("添加文件夹"), false);
        folderBtn.setTextSize(13.5f);
        folderBtn.setMinimumWidth(0);
        folderBtn.setMinWidth(0);
        folderBtn.setMinimumHeight(0);
        folderBtn.setMinHeight(a.dp(44));
        folderBtn.setPadding(a.dp(4), a.dp(6), a.dp(4), a.dp(6));
        GradientDrawable folderBg = a.shape(a.SURFACE, MainActivity.CONTROL_RADIUS);
        folderBg.setStroke(a.dp(1), a.LINE);
        folderBtn.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), folderBg, null));
        LinearLayout.LayoutParams folderParams = a.weight();
        if (!selectedFiles.isEmpty()) folderParams.rightMargin = a.dp(8);
        pickRow.addView(folderBtn, folderParams);

        if (!selectedFiles.isEmpty()) {
            Button clearBtn = a.button(I18n.t("清空"), false);
            clearBtn.setTextSize(13.5f);
            clearBtn.setTextColor(0xffd24e54);
            clearBtn.setMinimumWidth(0);
            clearBtn.setMinWidth(0);
            clearBtn.setMinimumHeight(0);
            clearBtn.setMinHeight(a.dp(44));
            clearBtn.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6));
            GradientDrawable clearBg = a.shape(a.SURFACE, MainActivity.CONTROL_RADIUS);
            clearBg.setStroke(a.dp(1), a.LINE);
            clearBtn.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), clearBg, null));
            pickRow.addView(clearBtn, new LinearLayout.LayoutParams(-2, -2));
            clearBtn.setOnClickListener(v -> {
                source.guestHost.clearGuestFiles();
                refreshFiles();
            });
        }
        card.addView(pickRow);
        pickBtn.setOnClickListener(v -> pick(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), 27));
        folderBtn.setOnClickListener(v -> pick(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION), 28));
        if (!selectedFiles.isEmpty()) {
            a.readFile(() -> {
                StringBuilder preview = new StringBuilder();
                int show = Math.min(3, selectedFiles.size());
                for (int index = 0; index < show; index++) {
                    if (index > 0) preview.append('\n');
                    preview.append("· ").append(a.guestSharingUi.guestFileName(selectedFiles.get(index)));
                }
                if (selectedFiles.size() > show)
                    preview.append("\n").append(I18n.tf("等共 {0} 项", selectedFiles.size()));
                return preview.toString();
            }, () -> dialog.isShowing() && selection == selectedFiles, listPreview::setText);
        }
    }

    void show(LinearLayout box, LinearLayout card) {
        this.card = card;
        GuestSessions sessions = source.guestHost.sessions;
        Button pendingBtn = GuestListUi.addPendingButton(a, box);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, -2);
        cp.bottomMargin = a.dp(10);
        box.addView(card, cp);

        LinearLayout uploadCard = a.column();
        GradientDrawable uploadBg = a.shape(a.PALE, MainActivity.CONTROL_RADIUS);
        uploadBg.setStroke(a.dp(1), a.LINE);
        uploadCard.setBackground(uploadBg);
        uploadCard.setPadding(a.dp(14), a.dp(4), a.dp(14), a.dp(8));
        boolean[] restoringSwitch = {false};
        Switch receive = a.settingsUi.settingSwitch("允许上传", GuestTransfer.allowUpload(a));
        uploadCard.addView(receive);
        Switch allowText = a.settingsUi.settingSwitch("文本互传", GuestTransfer.allowText(a));
        allowText.setContentDescription(I18n.t("允许文本互传"));
        uploadCard.addView(allowText);
        Runnable persistSwitches = () -> {
            if (restoringSwitch[0]) return;
            try {
                GuestTransfer.saveOptions(a, receive.isChecked(), allowText.isChecked());
            } catch (IOException error) {
                restoringSwitch[0] = true;
                try {
                    receive.setChecked(GuestTransfer.allowUpload(a));
                    allowText.setChecked(GuestTransfer.allowText(a));
                } finally {
                    restoringSwitch[0] = false;
                }
                a.error(error.getMessage());
            }
        };
        receive.setOnCheckedChangeListener((button, checked) -> persistSwitches.run());
        allowText.setOnCheckedChangeListener((button, checked) -> persistSwitches.run());
        box.addView(uploadCard, new LinearLayout.LayoutParams(-1, -2));

        TextView lifetimeLabel = a.text(I18n.t("链接有效期"), 12, a.MUTED);
        lifetimeLabel.setPadding(a.dp(4), a.dp(10), 0, a.dp(6));
        box.addView(lifetimeLabel);
        LinearLayout lifetimeRow = a.row();
        String[] selectedUnit = {GuestTransfer.lifetimeUnit(a)};
        String[] lastFinite = {GuestTransfer.lifetimeDisplayValue(a)};

        LinearLayout lifetimeBox = a.row();
        lifetimeBox.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        lifetimeBox.setGravity(Gravity.CENTER_VERTICAL);
        lifetimeBox.setPadding(0, 0, a.dp(4), 0);

        EditText lifetime = new EditText(a);
        a.fileActionsUi.configureInput(lifetime);
        lifetime.setSingleLine();
        lifetime.setTextSize(15);
        lifetime.setTextColor(a.INK);
        lifetime.setHintTextColor(a.MUTED);
        lifetime.setPadding(a.dp(14), a.dp(8), a.dp(8), a.dp(8));
        lifetime.setBackground(null);
        lifetime.setMinHeight(a.dp(44));
        lifetime.setContentDescription(I18n.t("链接有效期"));
        lifetime.setInputType(InputType.TYPE_CLASS_NUMBER);

        Button unitButton = buildLifetimeUnitSelector(lifetime, selectedUnit, lastFinite);
        applyLifetimeMode(lifetime, unitButton, selectedUnit[0], lastFinite, false);

        lifetimeBox.addView(lifetime, new LinearLayout.LayoutParams(0, -2, 1));
        lifetimeBox.addView(unitButton, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams lpInput = a.weight();
        lpInput.rightMargin = a.dp(8);
        lifetimeRow.addView(lifetimeBox, lpInput);

        Button saveLifetime = a.button(I18n.t("保存"), false);
        saveLifetime.setContentDescription(I18n.t("保存有效期"));
        saveLifetime.setTextSize(14);
        saveLifetime.setMinimumWidth(0);
        saveLifetime.setMinWidth(0);
        saveLifetime.setMinimumHeight(0);
        saveLifetime.setMinHeight(a.dp(44));
        saveLifetime.setPadding(a.dp(14), a.dp(6), a.dp(14), a.dp(6));
        GradientDrawable saveBg = a.shape(a.SURFACE, MainActivity.CONTROL_RADIUS);
        saveBg.setStroke(a.dp(1), a.LINE);
        saveLifetime.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), saveBg, null));
        saveLifetime.setOnClickListener(v -> {
            if (saveGuestConfig(lifetime, selectedUnit[0], receive.isChecked(), allowText.isChecked())) {
                a.error("有效期已保存");
            }
        });
        lifetimeRow.addView(saveLifetime, new LinearLayout.LayoutParams(-2, -2));
        box.addView(lifetimeRow, new LinearLayout.LayoutParams(-1, -2));

        boolean[] starting = {false};
        dialog = a.sheet("临时浏览器传输", box, "开启临时传输", d -> {
            if (starting[0]) return;
            if (a.service != source || !source.online()) {
                a.error("请先连接局域网");
                return;
            }
            if (!selection.equals(source.guestHost.guestFiles())) {
                refreshFiles();
                a.error("所选文件已变化，请重新确认");
                return;
            }
            if (!saveGuestConfig(lifetime, selectedUnit[0], receive.isChecked(), allowText.isChecked())) return;
            starting[0] = true;
            Button primary = d.getWindow().getDecorView().findViewWithTag("sheet-primary");
            primary.setEnabled(false);
            primary.setText(I18n.t("正在准备…"));
            receive.setEnabled(false);
            allowText.setEnabled(false);
            lifetime.setEnabled(false);
            unitButton.setEnabled(false);
            saveLifetime.setEnabled(false);
            pickRow.setEnabled(false);
            for (int index = 0; index < pickRow.getChildCount(); index++)
                pickRow.getChildAt(index).setEnabled(false);
            source.guestHost.startGuestForResult(
                    selection, receive.isChecked(), allowText.isChecked(),
                    created -> {
                        starting[0] = false;
                        if (a.isDestroyed() || a.isFinishing() || a.service != source || !d.isShowing()) return;
                        primary.setEnabled(true);
                        primary.setText(I18n.t("开启临时传输"));
                        receive.setEnabled(true);
                        allowText.setEnabled(true);
                        lifetime.setEnabled(!GuestTransfer.UNIT_NEVER.equals(selectedUnit[0]));
                        unitButton.setEnabled(true);
                        saveLifetime.setEnabled(true);
                        pickRow.setEnabled(true);
                        for (int index = 0; index < pickRow.getChildCount(); index++)
                            pickRow.getChildAt(index).setEnabled(true);
                        if (created != null && source.guestHost.sessions.contains(created)) {
                            d.dismiss();
                            a.guestSharingUi.showPanel(created);
                        }
                    });
        });
        Runnable refreshPending = () -> {
            if (!dialog.isShowing() || a.isDestroyed() || a.service != source) return;
            GuestListUi.updatePendingButton(pendingBtn, sessions.suspended().size(), sessions.isRestoring());
        };
        pendingBtn.setOnClickListener(v -> {
            if (a.service != source) return;
            dialog.dismiss();
            new GuestListUi(a, source).showSuspended();
        });
        sessions.observe(refreshPending);
        box.addOnAttachStateChangeListener(new android.view.View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(android.view.View view) { }
            @Override public void onViewDetachedFromWindow(android.view.View view) {
                sessions.unobserve(refreshPending);
                if (a.guestConfiguration == GuestConfigurationUi.this) a.guestConfiguration = null;
            }
        });
        refreshPending.run();
        refreshFiles();
    }

    private Button buildLifetimeUnitSelector(EditText lifetime, String[] selectedUnit, String[] lastFinite) {
        Button unit = a.viewsUi.unitSelector(I18n.t(GuestTransfer.unitLabel(selectedUnit[0])), I18n.t("链接有效期单位"));
        String[] units = {
            GuestTransfer.UNIT_MINUTES,
            GuestTransfer.UNIT_HOURS,
            GuestTransfer.UNIT_DAYS,
            GuestTransfer.UNIT_NEVER
        };
        unit.setOnClickListener(v -> {
            int style = a.isDarkTheme() ? android.R.style.Theme_Material : android.R.style.Theme_Material_Light;
            PopupMenu menu = new PopupMenu(new android.view.ContextThemeWrapper(a, style), unit, Gravity.END);
            for (int i = 0; i < units.length; i++) {
                menu.getMenu().add(1, i, i, I18n.t(GuestTransfer.unitLabel(units[i])));
            }
            menu.getMenu().setGroupCheckable(1, true, true);
            for (int i = 0; i < units.length; i++) {
                if (units[i].equals(selectedUnit[0])) menu.getMenu().findItem(i).setChecked(true);
            }
            menu.setOnMenuItemClickListener(item -> {
                String next = units[item.getItemId()];
                applyLifetimeMode(lifetime, unit, next, lastFinite, true);
                selectedUnit[0] = next;
                return true;
            });
            menu.show();
        });
        return unit;
    }

    private void applyLifetimeMode(
            EditText lifetime, Button unitButton, String nextUnit, String[] lastFinite, boolean fromSwitch) {
        boolean never = GuestTransfer.UNIT_NEVER.equals(nextUnit);
        if (fromSwitch && never) {
            String current = lifetime.getText().toString().trim();
            if (!current.isEmpty()) lastFinite[0] = current;
        }
        unitButton.setText(I18n.t(GuestTransfer.unitLabel(nextUnit)));
        lifetime.setError(null);
        lifetime.setEnabled(!never);
        if (never) {
            lifetime.setText("");
            lifetime.setHint(I18n.t("不过期"));
        } else {
            lifetime.setHint(I18n.t("输入时长"));
            if (!fromSwitch || lifetime.getText().toString().trim().isEmpty()) {
                lifetime.setText(lastFinite[0] != null && !lastFinite[0].isEmpty()
                        ? lastFinite[0]
                        : GuestTransfer.UNIT_MINUTES.equals(nextUnit) ? "60" : "1");
            }
        }
    }

    private boolean saveGuestConfig(EditText input, String unit, boolean allowUpload, boolean allowText) {
        try {
            GuestTransfer.saveConfig(a, input.getText().toString(), unit, allowUpload, allowText);
            input.setError(null);
            return true;
        } catch (IllegalArgumentException | IOException e) {
            if (!GuestTransfer.UNIT_NEVER.equals(unit)) {
                input.setError(I18n.dynamic(e.getMessage()));
                input.requestFocus();
            } else {
                a.error(e.getMessage());
            }
            return false;
        }
    }
}
