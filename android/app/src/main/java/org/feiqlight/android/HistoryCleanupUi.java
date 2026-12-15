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
        peerLabels.add("全部联系人");
        for (ChatStore.Conversation c : conversations) {
            peerLabels.add(c.displayName());
        }

        String[] dateLabels = {"全部日期", "7 天前", "30 天前", "90 天前", "180 天前"};
        int[] dateDays = {0, 7, 30, 90, 180};
        String[] sizeLabels = {"不限大小", "仅含附件", "≥ 1 MiB", "≥ 10 MiB", "≥ 50 MiB", "≥ 100 MiB"};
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

        LinearLayout previewCard = host.column();
        previewCard.setPadding(host.dp(14), host.dp(12), host.dp(14), host.dp(12));
        previewCard.setBackground(host.shape(host.PALE, 12));
        TextView previewHeader = host.text("清理预览", 12, host.MUTED);
        previewHeader.setTypeface(null, Typeface.BOLD);
        previewCard.addView(previewHeader);
        TextView previewText = host.text("正在统计命中范围…", 13, host.INK);
        previewText.setContentDescription("清理预览");
        previewText.setLineSpacing(host.dp(3), 1f);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(-1, -2);
        textLp.topMargin = host.dp(6);
        previewCard.addView(previewText, textLp);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = host.dp(12);
        box.addView(previewCard, cardLp);

        Button deleteRecords = host.button("删除聊天记录…", false);
        Button deleteFiles = host.button("清理本机接收文件…", false);
        Button cancel = host.button("取消", false);
        for (Button action : new Button[]{deleteRecords, deleteFiles}) {
            action.setSingleLine(false);
            action.setMaxLines(2);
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

        Dialog dialog = host.sheet("按条件筛选清理", box, null, null);
        currentDialog = dialog;
        cancel.setOnClickListener(v -> dialog.dismiss());

        Runnable refreshPreview = () -> {
            if (currentDialog != dialog || !dialog.isShowing()) return;
            int version = ++previewVersion;
            currentPreview = null;
            applyActionState(deleteRecords, false);
            applyActionState(deleteFiles, false);
            if (host.service != source || source.stopped) {
                previewText.setText("文件服务已停止，请重新连接后清理");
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
            previewText.setText("正在统计命中范围…");
            Runnable load = () -> {
                try (ChatStore reader = new ChatStore(host)) {
                    HistoryCleanup.Preview result = HistoryCleanup.preview(source, reader, filter, peerLabel);
                    source.main.post(() -> {
                        if (version != previewVersion || host.service != source || !dialog.isShowing()) return;
                        currentPreview = result;
                        previewText.setText(result.summaryText());
                        applyActionState(deleteRecords, !busy && result.deletableRecordCount > 0);
                        applyActionState(deleteFiles, !busy && !result.receivedTargets.isEmpty());
                    });
                } catch (RuntimeException error) {
                    source.main.post(() -> {
                        if (version != previewVersion || !dialog.isShowing()) return;
                        previewText.setText("预览失败：" + error.getMessage());
                    });
                }
            };
            try {
                source.archive.execute(load);
            } catch (RejectedExecutionException stopped) {
                previewText.setText("文件服务已停止，请重新连接后清理");
            }
        };

        AdapterView.OnItemSelectedListener onPick = new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                refreshPreview.run();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        };
        peerSpinner.setOnItemSelectedListener(onPick);
        dateSpinner.setOnItemSelectedListener(onPick);
        sizeSpinner.setOnItemSelectedListener(onPick);

        deleteRecords.setOnClickListener(v -> {
            HistoryCleanup.Preview snapshot = currentPreview;
            if (busy || snapshot == null || snapshot.deletableRecordCount == 0) return;
            String detail = "范围：" + snapshot.scopeText
                    + "\n将删除 " + snapshot.deletableRecordCount + " 条本机聊天记录。"
                    + "\n已接收文件与发送原件保留；在途任务已自动保护。此操作无法撤销。";
            host.fileActionsUi.confirm("确认删除聊天记录？", detail, "删除记录", () -> {
                runCleanup(source, dialog, deleteRecords, deleteFiles, cancel, previewText, refreshPreview, () -> {
                    int deleted = HistoryCleanup.deleteMatchedRecords(source, snapshot);
                    return "已删除 " + deleted + " 条聊天记录，已接收文件与原件保留";
                });
            });
        });

        deleteFiles.setOnClickListener(v -> {
            HistoryCleanup.Preview snapshot = currentPreview;
            if (busy || snapshot == null || snapshot.receivedTargets.isEmpty()) return;
            String detail = "范围：" + snapshot.scopeText
                    + "\n将删除 " + snapshot.receivedTargets.size() + " 个本机已接收文件（"
                    + MainActivity.size(snapshot.deletableReceivedBytes) + "）。"
                    + "\n聊天记录、发送原件、在途任务及未授权目录均保留。此操作无法撤销。";
            host.fileActionsUi.confirm("确认删除本机接收文件？", detail, "删除文件", () -> {
                runCleanup(source, dialog, deleteRecords, deleteFiles, cancel, previewText, refreshPreview, () -> {
                    HistoryCleanup.FilesCleanupResult res =
                            HistoryCleanup.deleteMatchedReceivedFiles(source, snapshot);
                    return "已删除 " + res.deleted + " 个本机接收文件"
                            + (res.skippedBusy > 0 ? "，跳过 " + res.skippedBusy + " 个在途文件" : "")
                            + (res.protectedUnauthorized > 0
                                    ? "，保留 " + res.protectedUnauthorized + " 个未授权或变更文件" : "")
                            + (res.failed > 0 ? "，失败 " + res.failed + " 个 · " + res.firstError : "");
                });
            });
        });

        refreshPreview.run();
    }

    private void applyActionState(Button button, boolean enabled) {
        button.setEnabled(enabled);
        button.setTextColor(enabled ? host.taskButtonInk(true) : host.MUTED);
        button.setAlpha(enabled ? 1f : 0.72f);
    }

    private void runCleanup(ChatService source, Dialog dialog, Button records, Button files, Button cancel,
            TextView preview, Runnable refresh, Supplier<String> operation) {
        if (busy || host.service != source || !dialog.isShowing()) return;
        busy = true;
        applyActionState(records, false);
        applyActionState(files, false);
        cancel.setText("关闭窗口");
        preview.setText("正在处理已确认的清理范围…");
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
                    if (currentDialog != dialog) return;
                    busy = false;
                    cancel.setText("取消");
                    if (!dialog.isShowing() || host.service != source) return;
                    if (result != null) host.error(result);
                    refresh.run();
                });
            }
        });
        if (!queued) {
            busy = false;
            cancel.setText("取消");
            preview.setText("文件服务已停止，请重新连接后清理");
        }
    }

    private Spinner buildSpinner(LinearLayout box, String label, String[] items,
            List<ChatStore.Conversation> contacts) {
        TextView title = host.text(label, 12, host.MUTED);
        title.setTypeface(null, Typeface.BOLD);
        box.addView(title);
        FrameLayout shell = new FrameLayout(host);
        shell.setBackground(host.shape(host.PALE, 10));
        Spinner spinner = new Spinner(host, Spinner.MODE_DROPDOWN);
        spinner.setContentDescription("清理筛选" + label);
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
