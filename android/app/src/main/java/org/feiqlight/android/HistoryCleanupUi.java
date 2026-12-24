package org.feiqlight.android;

import android.app.Dialog;
import android.database.sqlite.SQLiteException;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

/** Android 聊天记录与已接收文件按条件筛选预览及分级清理弹窗。 */
final class HistoryCleanupUi {
    private final MainActivity host;
    private HistoryCleanup.Preview currentPreview;
    private int previewVersion;
    private boolean busy;
    private Dialog currentDialog;

    HistoryCleanupUi(MainActivity host) {
        this.host = host;
    }

    HistoryCleanup.Preview currentPreview() {
        return currentPreview;
    }

    private final class PreviewCard {
        final LinearLayout view = host.column();
        final TextView header = host.text(I18n.t("正在统计…"), 14, host.INK);
        final TextView records;
        final TextView files;
        final TextView size;
        final TextView protectedItems = host.text("", 12, host.MUTED);
        final View divider = new View(host);

        PreviewCard() {
            view.setPadding(host.dp(16), host.dp(12), host.dp(16), host.dp(12));
            view.setBackground(host.shape(host.PALE, 12));
            header.setContentDescription(I18n.t("清理预览"));
            header.setTypeface(null, Typeface.BOLD);
            header.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            view.addView(header);
            records = addMetric("聊天记录", host.INK);
            files = addMetric("接收文件", host.INK);
            size = addMetric("可释放空间", MainActivity.blendColor(host.BLUE, host.INK, .6f));
            divider.setBackgroundColor(host.LINE);
            LinearLayout.LayoutParams line = new LinearLayout.LayoutParams(-1, Math.max(1, host.dp(.5f)));
            line.setMargins(0, host.dp(10), 0, host.dp(8));
            view.addView(divider, line);
            protectedItems.setLineSpacing(host.dp(2), 1f);
            view.addView(protectedItems);
            status(I18n.t("正在统计…"));
        }

        private TextView addMetric(String title, int color) {
            LinearLayout row = host.row();
            row.setPadding(0, host.dp(6), 0, 0);
            row.addView(host.text(I18n.t(title), 14, host.MUTED));
            TextView value = host.text("—", 16, color);
            value.setGravity(Gravity.END);
            value.setTypeface(null, Typeface.BOLD);
            value.setTag(title);
            row.addView(value, host.weight());
            view.addView(row, new LinearLayout.LayoutParams(-1, -2));
            return value;
        }

        void status(String message) {
            header.setText(I18n.dynamic(message));
            records.setText("—");
            files.setText("—");
            size.setText("—");
            divider.setVisibility(View.GONE);
            protectedItems.setVisibility(View.GONE);
        }

        void render(HistoryCleanup.Preview result) {
            header.setText(I18n.t(result.deletableRecordCount == 0 && result.receivedTargets.isEmpty()
                    ? "没有可清理的记录或文件" : "清理预览"));
            records.setText(I18n.tf("{0} 条", result.deletableRecordCount));
            files.setText(I18n.tf("{0} 个", result.receivedTargets.size()));
            size.setText(MainActivity.size(result.deletableReceivedBytes));
            String protectedText = I18n.dynamic(result.protectedSummary());
            protectedItems.setText(protectedText);
            int visibility = protectedText.isEmpty() ? View.GONE : View.VISIBLE;
            divider.setVisibility(visibility);
            protectedItems.setVisibility(visibility);
        }
    }

    void show() {
        if (currentDialog != null && currentDialog.isShowing()) return;
        ChatService source = host.service;
        if (source == null) {
            host.error("连接服务尚未就绪");
            return;
        }
        busy = false;
        currentPreview = null;
        previewVersion++;
        List<ChatStore.Conversation> conversations = new ArrayList<>(source.conversations());
        List<String> peerLabels = new ArrayList<>();
        peerLabels.add(I18n.t("全部联系人"));
        for (ChatStore.Conversation c : conversations) {
            peerLabels.add(c.displayName());
        }

        String[] dateLabels = {
            I18n.t("全部日期"), I18n.t("7 天前"), I18n.t("30 天前"), I18n.t("90 天前"), I18n.t("180 天前")
        };
        int[] dateDays = {0, 7, 30, 90, 180};
        String[] sizeLabels = {
            I18n.t("不限大小"), I18n.t("仅含附件"), "≥ 1 MiB", "≥ 10 MiB", "≥ 50 MiB", "≥ 100 MiB"
        };
        long[] sizeThresholds = {
            0L, 1L, 1L * 1024 * 1024, 10L * 1024 * 1024, 50L * 1024 * 1024, 100L * 1024 * 1024
        };

        LinearLayout box = host.column();
        Spinner peerSpinner = buildSpinner(box, "联系人", peerLabels.toArray(new String[0]), conversations);

        LinearLayout filterRow = host.row();
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
        rowLp.topMargin = host.dp(8);
        LinearLayout dateCol = host.column();
        LinearLayout sizeCol = host.column();
        Spinner dateSpinner = buildSpinner(dateCol, "日期范围", dateLabels, null);
        Spinner sizeSpinner = buildSpinner(sizeCol, "附件大小", sizeLabels, null);
        LinearLayout.LayoutParams leftCol = new LinearLayout.LayoutParams(0, -2, 1f);
        leftCol.rightMargin = host.dp(8);
        filterRow.addView(dateCol, leftCol);
        filterRow.addView(sizeCol, new LinearLayout.LayoutParams(0, -2, 1f));
        box.addView(filterRow, rowLp);

        PreviewCard preview = new PreviewCard();
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = host.dp(12);
        box.addView(preview.view, cardLp);

        Button deleteRecords = host.button(I18n.t("删除聊天记录"), false);
        Button deleteFiles = host.button(I18n.t("清理接收文件"), false);
        Button cancel = host.button(I18n.t("取消"), false);
        for (Button action : new Button[]{deleteRecords, deleteFiles}) {
            action.setSingleLine(false);
            action.setMaxLines(2);
            action.setEllipsize(null);
            action.setTextSize(14);
            action.setMinHeight(host.dp(44));
            action.setPadding(host.dp(10), host.dp(8), host.dp(10), host.dp(8));
        }
        cancel.setMinHeight(host.dp(42));
        applyActionState(deleteRecords, false);
        applyActionState(deleteFiles, false);

        LinearLayout primaryActions = host.row();
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(-1, -2);
        actionsLp.topMargin = host.dp(12);
        LinearLayout.LayoutParams leftBtn = new LinearLayout.LayoutParams(0, -2, 1f);
        leftBtn.rightMargin = host.dp(8);
        primaryActions.addView(deleteRecords, leftBtn);
        primaryActions.addView(deleteFiles, new LinearLayout.LayoutParams(0, -2, 1f));
        box.addView(primaryActions, actionsLp);

        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(-1, -2);
        cancelLp.topMargin = host.dp(8);
        cancelLp.bottomMargin = host.dp(4);
        box.addView(cancel, cancelLp);

        Dialog dialog = host.sheet("按条件清理聊天记录", box, null, null);
        currentDialog = dialog;
        cancel.setOnClickListener(v -> dialog.dismiss());

        Runnable refreshPreview = () -> {
            if (currentDialog != dialog || !dialog.isShowing() || busy) return;
            int version = ++previewVersion;
            currentPreview = null;
            applyActionState(deleteRecords, false);
            applyActionState(deleteFiles, false);
            if (host.service != source || source.stopped) {
                preview.status("文件服务已停止，请重新连接后清理");
                return;
            }
            int peerIdx = Math.max(0, peerSpinner.getSelectedItemPosition());
            int dateIdx = Math.max(0, Math.min(dateDays.length - 1, dateSpinner.getSelectedItemPosition()));
            int sizeIdx = Math.max(0, Math.min(sizeThresholds.length - 1, sizeSpinner.getSelectedItemPosition()));
            HistoryCleanup.Filter filter = new HistoryCleanup.Filter();
            filter.peerId = peerIdx == 0 ? "" : conversations.get(peerIdx - 1).peer.id();
            if (dateDays[dateIdx] > 0) {
                ZoneId zone = ZoneId.systemDefault();
                filter.beforeMillis = LocalDate.now(zone).minusDays(dateDays[dateIdx])
                        .atStartOfDay(zone).toInstant().toEpochMilli();
            }
            filter.minAttachmentBytes = sizeThresholds[sizeIdx];
            String peerLabel = peerLabels.get(peerIdx);
            preview.status("正在统计…");
            Runnable load = () -> {
                try (ChatStore reader = new ChatStore(host)) {
                    HistoryCleanup.Preview result = HistoryCleanup.preview(source, reader, filter, peerLabel);
                    source.main.post(() -> {
                        if (version != previewVersion || !dialog.isShowing()) return;
                        if (host.service != source || source.stopped) {
                            preview.status("文件服务已停止，请重新连接后清理");
                            return;
                        }
                        currentPreview = result;
                        preview.render(result);
                        applyActionState(deleteRecords, !busy && result.deletableRecordCount > 0);
                        applyActionState(deleteFiles, !busy && !result.receivedTargets.isEmpty());
                    });
                } catch (RuntimeException error) {
                    source.main.post(() -> {
                        if (version != previewVersion || !dialog.isShowing()) return;
                        preview.status("预览失败：" + error.getMessage());
                    });
                }
            };
            try {
                source.archive.execute(load);
            } catch (RejectedExecutionException stopped) {
                preview.status("文件服务已停止，请重新连接后清理");
            }
        };

        AdapterView.OnItemSelectedListener onPick = new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                // Spinner 初次布局会分别回调默认项，只在用户改动筛选后重新扫描。
                if (Integer.valueOf(pos).equals(parent.getTag())) return;
                parent.setTag(pos);
                refreshPreview.run();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        };
        Spinner[] filters = {peerSpinner, dateSpinner, sizeSpinner};
        for (Spinner picker : filters) {
            picker.setTag(picker.getSelectedItemPosition());
            picker.setOnItemSelectedListener(onPick);
        }

        deleteRecords.setOnClickListener(v -> {
            HistoryCleanup.Preview snapshot = currentPreview;
            if (busy || snapshot == null || snapshot.deletableRecordCount == 0) return;
            CharSequence detail = confirmationDetail(
                    I18n.tf("{0} 条聊天记录", snapshot.deletableRecordCount), I18n.dynamic(snapshot.scopeText));
            host.fileActionsUi.confirm("确认删除聊天记录？", detail, "删除记录", () -> {
                runCleanup(source, dialog, deleteRecords, deleteFiles, cancel, preview, filters, refreshPreview, () -> {
                    int deleted = HistoryCleanup.deleteMatchedRecords(source, snapshot);
                    return I18n.tf("已删除 {0} 条聊天记录，已接收文件与原件保留", deleted);
                }, null);
            });
        });

        deleteFiles.setOnClickListener(v -> {
            HistoryCleanup.Preview snapshot = currentPreview;
            if (busy || snapshot == null || snapshot.receivedTargets.isEmpty()) return;
            CharSequence detail = confirmationDetail(
                    I18n.tf("{0} 个文件", snapshot.receivedTargets.size()) + " · "
                            + MainActivity.size(snapshot.deletableReceivedBytes),
                    I18n.dynamic(snapshot.scopeText));
            host.fileActionsUi.confirm("确认删除本机接收文件？", detail, "删除文件", () -> {
                HistoryCleanup.FileDeletion deletion = new HistoryCleanup.FileDeletion(source, snapshot);
                runCleanup(source, dialog, deleteRecords, deleteFiles, cancel, preview, filters, refreshPreview, () -> {
                    HistoryCleanup.FilesCleanupResult res = deletion.delete();
                    return "已删除 " + res.deleted + " 个本机接收文件"
                            + (res.skippedBusy > 0 ? "，跳过 " + res.skippedBusy + " 个在途文件" : "")
                            + (res.protectedUnauthorized > 0
                                    ? "，保留 " + res.protectedUnauthorized + " 个未授权或变更文件" : "")
                            + (res.failed > 0 ? "，失败 " + res.failed + " 个 · " + res.firstError : "");
                }, deletion::close);
            });
        });

        refreshPreview.run();
    }

    private CharSequence confirmationDetail(String metric, String scope) {
        android.text.SpannableString detail = new android.text.SpannableString(
                metric + "\n" + scope + "\n" + I18n.t("删除后无法撤销"));
        detail.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), 0, metric.length(), 0);
        detail.setSpan(new android.text.style.RelativeSizeSpan(1.35f), 0, metric.length(), 0);
        detail.setSpan(new android.text.style.ForegroundColorSpan(host.INK), 0, metric.length(), 0);
        return detail;
    }

    private void applyActionState(Button button, boolean enabled) {
        button.setEnabled(enabled);
        button.setTextColor(enabled ? host.taskButtonInk(true) : host.MUTED);
        button.setAlpha(enabled ? 1f : 0.72f);
    }

    private void runCleanup(ChatService source, Dialog dialog, Button records, Button files, Button cancel,
            PreviewCard preview, Spinner[] filters, Runnable refresh, Supplier<String> operation, Runnable release) {
        if (busy || currentDialog != dialog || !dialog.isShowing()) {
            if (release != null) release.run();
            return;
        }
        currentPreview = null;
        applyActionState(records, false);
        applyActionState(files, false);
        if (host.service != source || source.stopped) {
            preview.status("文件服务已停止，请重新连接后清理");
            if (release != null) release.run();
            return;
        }
        busy = true;
        for (Spinner picker : filters) picker.setEnabled(false);
        cancel.setText(I18n.t("关闭窗口"));
        preview.status("正在清理…");
        boolean queued = source.queue(() -> {
            String feedback = null;
            try {
                feedback = operation.get();
            } catch (SQLiteException | SecurityException error) {
                source.fail(error);
                feedback = "清理未完成，请检查存储空间和权限后重试";
            } catch (RuntimeException error) {
                source.fail(error);
                feedback = "清理未完成：" + error.getMessage();
            } finally {
                String result = feedback;
                source.main.post(() -> {
                    if (release != null) release.run();
                    if (currentDialog != dialog) return;
                    busy = false;
                    for (Spinner picker : filters) picker.setEnabled(true);
                    cancel.setText(I18n.t("取消"));
                    if (!dialog.isShowing()) return;
                    if (result != null) host.error(result);
                    refresh.run();
                });
            }
        });
        if (!queued) {
            if (release != null) release.run();
            busy = false;
            for (Spinner picker : filters) picker.setEnabled(true);
            cancel.setText(I18n.t("取消"));
            preview.status("文件服务已停止，请重新连接后清理");
        }
    }

    private Spinner buildSpinner(LinearLayout box, String label, String[] items,
            List<ChatStore.Conversation> contacts) {
        TextView title = host.text(I18n.t(label), 12, host.MUTED);
        title.setTypeface(null, Typeface.BOLD);
        box.addView(title);
        FrameLayout shell = new FrameLayout(host);
        shell.setBackground(host.shape(host.PALE, 10));
        Spinner spinner = new Spinner(host, Spinner.MODE_DROPDOWN);
        spinner.setContentDescription(I18n.t("清理筛选" + label));
        spinner.setBackground(null);
        spinner.setPopupBackgroundDrawable(host.shape(host.SURFACE, 12));
        spinner.setDropDownWidth(ViewGroup.LayoutParams.MATCH_PARENT);
        spinner.setPadding(host.dp(12), host.dp(8), host.dp(28), host.dp(8));
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(host, android.R.layout.simple_spinner_item, items) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                if (contacts != null && position > 0) {
                    ChatStore.Conversation contact = contacts.get(position - 1);
                    LinearLayout row = host.row();
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    TextView avatar = host.text("", 14, host.INK);
                    host.bindAvatar(avatar, contact.peer.id(), contact.displayName(), contact.peer.online, contact.peer.avatar);
                    row.addView(avatar, new LinearLayout.LayoutParams(host.dp(40), host.dp(40)));
                    TextView name = host.text(contact.displayName(), 14, host.INK);
                    name.setSingleLine();
                    name.setEllipsize(contact.duplicateName ? android.text.TextUtils.TruncateAt.MIDDLE
                            : android.text.TextUtils.TruncateAt.END);
                    name.setPadding(host.dp(6), 0, 0, 0);
                    row.addView(name, host.weight());
                    return row;
                }
                TextView tv = (TextView) super.getView(position, convertView instanceof TextView ? convertView : null, parent);
                tv.setTextColor(host.INK);
                tv.setTextSize(14);
                tv.setSingleLine(false);
                tv.setMaxLines(2);
                tv.setPadding(0, 0, 0, 0);
                return tv;
            }
            @Override public View getDropDownView(int position, View convertView, ViewGroup parent) {
                boolean selected = position == spinner.getSelectedItemPosition();
                LinearLayout row;
                if (contacts != null && position > 0) {
                    ChatStore.Conversation contact = contacts.get(position - 1);
                    row = host.conversationChoice(contact, contact.peer.online);
                    row.setFocusable(false);
                } else {
                    row = host.row();
                    row.setPadding(host.dp(14), host.dp(12), host.dp(10), host.dp(12));
                    row.addView(host.text(items[position], 14, host.INK), host.weight());
                }
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(host.shape(selected ? host.accentSoftColor() : host.SURFACE, MainActivity.CONTROL_RADIUS));
                TextView mark = host.text(selected ? "✓" : "", 18, host.BLUE);
                mark.setGravity(Gravity.CENTER);
                row.addView(mark, new LinearLayout.LayoutParams(host.dp(28), host.dp(24)));
                return row;
            }
        };
        spinner.setAdapter(adapter);
        shell.addView(spinner, new FrameLayout.LayoutParams(-1, -2));

        ImageView chevron = new ImageView(host);
        chevron.setImageDrawable(new MenuIcon(host, "chevron-down", host.MUTED));
        FrameLayout.LayoutParams arrowLp = new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.CENTER_VERTICAL);
        arrowLp.rightMargin = host.dp(12);
        shell.addView(chevron, arrowLp);

        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
        sp.topMargin = host.dp(4);
        box.addView(shell, sp);
        return spinner;
    }
}
