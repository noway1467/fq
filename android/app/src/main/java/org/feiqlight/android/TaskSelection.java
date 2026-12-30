package org.feiqlight.android;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.drawable.InsetDrawable;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 每个任务窗口独立持有跨页选择，批量操作时从当前范围重新读取附件。 */
final class TaskSelection {
    private enum Action {
        PAUSE("pause", "暂停接收"), RESUME("play", "继续接收"), DELETE("trash", "删除文件");

        final String icon, label;
        Action(String icon, String label) {
            this.icon = icon;
            this.label = label;
        }
    }

    private final MainActivity host;
    private final TaskAdapter adapter;
    private final Map<String, ChatStore.FileTask> selected = new LinkedHashMap<>();
    private final Set<String> keys = selected.keySet();
    private final Set<String> records = new LinkedHashSet<>();
    private final Set<String> files = new LinkedHashSet<>();
    private TextView caption;
    private View back, queueMenu;
    private IconButton exit;
    private final List<IconButton> actions = new ArrayList<>();
    private Dialog sheet;
    private long generation;
    private boolean loading;
    private boolean refreshingSelection;

    TaskSelection(MainActivity host, TaskAdapter adapter) {
        this.host = host;
        this.adapter = adapter;
    }

    void install(LinearLayout header, View back, TextView caption, View menu) {
        this.caption = caption;
        this.back = back;
        queueMenu = menu;
        exit = new IconButton(host, "close", "退出多选", host.INK);
        exit.setTooltipText(exit.getContentDescription());
        exit.setVisibility(View.GONE);
        int size = host.dp(48);
        header.addView(exit, 0, new LinearLayout.LayoutParams(size, size));
        caption.setPaddingRelative(host.dp(4), 0, host.dp(4), 0);
        exit.setOnClickListener(v -> exit());
        for (Action action : Action.values()) {
            boolean danger = action == Action.DELETE;
            IconButton button = new IconButton(host, action.icon, action.label, host.taskButtonInk(danger));
            button.setBackground(new InsetDrawable(host.taskButtonBackground(danger), host.dp(4)));
            button.setTooltipText(I18n.t(action.label));
            button.setVisibility(View.GONE);
            button.setOnClickListener(v -> {
                if (!v.isEnabled()) return;
                if (action == Action.DELETE) chooseDeletion();
                else start(action);
            });
            actions.add(button);
            header.addView(button, new LinearLayout.LayoutParams(size, size));
        }
        adapter.rows.setOnItemLongClickListener((parent, row, position, id) -> {
            toggle(row, position);
            return true;
        });
        adapter.rows.setOnItemClickListener((parent, row, position, id) -> {
            if (active()) toggle(row, position);
            else if (matches(row, position)) host.transferTasksUi.taskActions(adapter.items.get(position));
        });
    }

    void addCheck(LinearLayout row) {
        CheckBox check = new CheckBox(host);
        check.setTag("task-check");
        check.setFocusable(false);
        check.setClickable(false);
        check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        check.setButtonTintList(ColorStateList.valueOf(host.BLUE));
        row.addView(check);
    }

    void bind(LinearLayout row, String key, String description) {
        boolean checked = keys.contains(key);
        row.setTag(key);
        row.setBackground(checked ? new InsetDrawable(host.shape(
                MainActivity.blendColor(host.BLUE, host.SURFACE, host.isDarkTheme() ? .18f : .10f), 12),
                host.dp(6), host.dp(2), host.dp(6), host.dp(2)) : null);
        row.setPadding(host.dp(16), host.dp(10), host.dp(16), host.dp(10));
        CheckBox check = row.findViewWithTag("task-check");
        check.setVisibility(active() ? View.VISIBLE : View.GONE);
        check.setChecked(checked);
        check.jumpDrawablesToCurrentState();
        row.setContentDescription(active() ? description + I18n.t(checked ? "，已选中" : "，未选中") : description);
    }

    boolean active() { return !keys.isEmpty(); }
    long generation() { return generation; }

    private boolean matches(View row, int position) {
        return position >= 0 && position < adapter.items.size()
                && TaskPageQuery.taskKey(adapter.items.get(position)).equals(row.getTag());
    }

    private void toggle(View row, int position) {
        if (!matches(row, position)) return;
        String key = TaskPageQuery.taskKey(adapter.items.get(position));
        if (selected.remove(key) == null) selected.put(key, adapter.items.get(position));
        changed();
    }

    boolean exit() {
        if (!active()) return false;
        keys.clear();
        changed();
        return true;
    }

    void reconcile() {
        if (!active()) return;
        Set<String> displayed = new HashSet<>();
        for (ChatStore.FileTask item : adapter.items) displayed.add(TaskPageQuery.taskKey(item));
        int previous = keys.size();
        // 当前页立即合并，其他页仅查询仍选中的附件。
        if (adapter.completeCatalog) {
            keys.retainAll(displayed);
        } else {
            for (ChatStore.FileTask item : adapter.all) {
                String id = TaskPageQuery.taskKey(item);
                if (!displayed.contains(id)) keys.remove(id);
            }
        }
        for (ChatStore.FileTask item : adapter.items) {
            String key = TaskPageQuery.taskKey(item);
            selected.replace(key, item);
        }
        if (keys.size() != previous) changed();
        else showActions();
        refreshOtherPages(displayed);
    }

    private void refreshOtherPages(Set<String> displayed) {
        ChatService service = host.service;
        if (adapter.completeCatalog || refreshingSelection || loading || service == null
                || !current(service, generation) || sheet != null && sheet.isShowing()) return;
        Set<String> other = new HashSet<>(keys);
        other.removeAll(displayed);
        if (other.isEmpty()) return;
        long version = generation;
        long scope = adapter.selectionGeneration;
        TaskPageQuery query = new TaskPageQuery(adapter.selection(), other);
        refreshingSelection = true;
        service.receivedFiles.fileTasks(query, true, page -> {
            refreshingSelection = false;
            if (!current(service, version) || scope != adapter.selectionGeneration
                    || !query.sameFilter(adapter.selection())) return;
            int previous = keys.size();
            keys.removeAll(other);
            for (ChatStore.FileTask item : page.rows) {
                if (query.matchesState(host.taskState(item))) selected.put(TaskPageQuery.taskKey(item), item);
            }
            if (keys.size() != previous) changed();
            else showActions();
        }, () -> refreshingSelection = false);
    }

    private void changed() {
        generation++;
        host.fileClick++;
        if (sheet != null) {
            sheet.dismiss();
            sheet = null;
        }
        ready(generation);
        back.setVisibility(active() ? View.GONE : View.VISIBLE);
        queueMenu.setVisibility(back.getVisibility());
        exit.setVisibility(active() ? View.VISIBLE : View.GONE);
        adapter.updateQuickRetryBadge();
        adapter.notifyDataSetChanged();
    }

    private void showActions() {
        boolean pause = false, resume = false;
        records.clear();
        files.clear();
        ChatService service = host.service;
        if (service != null && !service.stopped) {
            TaskPageQuery scope = adapter.selection();
            for (Map.Entry<String, ChatStore.FileTask> entry : selected.entrySet()) {
                ChatStore.FileTask item = entry.getValue();
                String state = host.taskState(item);
                if (!scope.matchesState(state)) continue;
                pause |= host.transferTasksUi.batchActions.canPauseReceive(item, state);
                resume |= host.transferTasksUi.resumeContact(item, state) != null;
                if (TaskFileDeletion.candidate(service, item) != null) files.add(entry.getKey());
                if (TaskRecordDeletion.available(service, item, state)) records.add(entry.getKey());
            }
        }
        showAction(Action.PAUSE, pause, Action.PAUSE.label);
        showAction(Action.RESUME, resume, Action.RESUME.label);
        String label = Action.DELETE.label;
        if (!records.isEmpty() && files.isEmpty()) label = "删除记录";
        else if (!files.containsAll(records)) label = "选择删除方式";
        showAction(Action.DELETE, !records.isEmpty() || !files.isEmpty(), label);
    }

    private void chooseDeletion() {
        if (loading || sheet != null && sheet.isShowing()) return;
        Set<String> chosen = new LinkedHashSet<>(records);
        if (files.isEmpty()) {
            reviewRecords(chosen, keys.size(), null);
        } else if (files.containsAll(chosen)) {
            start(Action.DELETE);
        } else {
            ChatService source = host.service;
            long version = generation;
            long scope = adapter.selectionGeneration;
            Set<String> chosenFiles = new LinkedHashSet<>(files);
            LinearLayout options = host.column();
            sheet = host.sheet("选择删除方式", options, null, null);
            host.fileActionsUi.fileAction(options, sheet, "删除所选文件", I18n.tf("删除所选文件 ({0})", files.size()), () -> {
                if (current(source, version) && scope == adapter.selectionGeneration) start(Action.DELETE, chosenFiles);
            });
            host.fileActionsUi.fileAction(options, sheet, "删除所选记录", I18n.tf("删除所选记录 ({0})", chosen.size()), () -> {
                if (current(source, version) && scope == adapter.selectionGeneration) {
                    reviewRecords(chosen, keys.size(), null);
                }
            });
        }
    }

    private void showAction(Action action, boolean enabled, String label) {
        IconButton button = actions.get(action.ordinal());
        button.setVisibility(active() ? View.VISIBLE : View.GONE);
        button.setEnabled(!loading && enabled);
        button.setAlpha(button.isEnabled() ? 1f : .38f);
        String display = I18n.t(label);
        button.setContentDescription(display);
        button.setTooltipText(display);
    }

    private boolean current(ChatService service, long version) {
        return host.service == service && host.taskAdapter == adapter && adapter.dialog.isShowing()
                && host.resumed && !host.isDestroyed() && generation == version;
    }

    private void start(Action action) {
        start(action, new HashSet<>(action == Action.DELETE ? files : keys));
    }

    private void start(Action action, Set<String> chosen) {
        ChatService service = host.service;
        if (!active() || loading || service == null || !current(service, generation)
                || sheet != null && sheet.isShowing()) return;
        // 固定点击时的删除范围，读取期间失效的文件不能转成删除记录或替换为新保存的文件。
        if (chosen.isEmpty()) return;
        long version = ++generation;
        setLoading(true);
        host.transferTasksUi.currentScopeTasks(chosen, selected -> {
            if (!current(service, version)) {
                ready(version);
                return;
            }
            if (action == Action.DELETE) {
                review(service, version, selected);
                return;
            }
            int changed = action == Action.PAUSE
                    ? host.transferTasksUi.batchActions.pauseReceives(selected)
                    : host.transferTasksUi.continueReceives(selected);
            if (changed > 0) exit();
            else {
                ready(version);
                host.error(action == Action.PAUSE ? "所选任务中没有可暂停的接收" : "所选任务中没有可继续的接收");
            }
        }, () -> ready(version));
    }

    private void ready(long version) {
        if (generation != version) return;
        setLoading(false);
    }

    private void setLoading(boolean busy) {
        loading = busy;
        caption.setText(busy ? I18n.t("正在读取…")
                : active() ? I18n.tf("已选 {0} 项", keys.size()) : I18n.t("传输任务"));
        caption.setTextSize(active() ? 15 : 18);
        showActions();
    }

    void addRecordAction(LinearLayout content, Dialog menu, ChatStore.FileTask item) {
        ChatService service = host.service;
        if (service == null || !TaskRecordDeletion.available(service, item, host.taskState(item))) return;
        long version = generation;
        long scope = adapter.selectionGeneration;
        host.fileActionsUi.fileAction(content, menu, "删除记录", () -> {
            if (current(service, version) && scope == adapter.selectionGeneration) {
                reviewRecords(Collections.singleton(TaskPageQuery.taskKey(item)), 1, item);
            }
        });
    }

    private void reviewRecords(Set<String> chosen, int count, ChatStore.FileTask single) {
        ChatService service = host.service;
        if (chosen.isEmpty() || loading || service == null || !current(service, generation)
                || sheet != null && sheet.isShowing()) return;
        long version = ++generation;
        long scope = adapter.selectionGeneration;
        TaskPageQuery query = new TaskPageQuery(adapter.selection(), chosen);
        TaskRecordDeletion deletion = new TaskRecordDeletion(service);
        String title = I18n.tf("删除 {0} 条附件记录？", chosen.size());
        String summary = single == null ? "" : single.file.name + "\n";
        if (count > chosen.size()) {
            summary = I18n.tf("已选 {0} 项，跳过 {1} 项。", count, count - chosen.size()) + "\n";
        }
        boolean guestOnly = chosen.stream().allMatch(key -> key.startsWith("guest:"));
        boolean pending = chosen.stream().map(key -> single == null ? selected.get(key) : single)
                .anyMatch(row -> row != null && row.message.outgoing
                        && !TransferTasksUi.taskEnded(host.taskState(row)));
        String detail = summary + I18n.t(guestOnly ? "仅删除本机记录，无法撤销。" : pending
                ? "将同时停止未完成的发送邀请，仅删除本机记录并从聊天中移除，本机原文件与已保存文件均保留，无法撤销。"
                : "仅删除本机记录并从本机聊天中移除，本机原文件与已保存文件均保留，无法撤销。");
        sheet = host.fileActionsUi.confirm(title, detail, "删除记录", () -> {
            if (!current(service, version) || loading || scope != adapter.selectionGeneration
                    || !query.sameFilter(adapter.selection())) return;
            setLoading(true);
            service.receivedFiles.fileTasks(query, true, page -> {
                ready(version);
                if (!current(service, version) || scope != adapter.selectionGeneration
                        || !query.sameFilter(adapter.selection())) return;
                page.rows.removeIf(item -> !query.matchesState(host.taskState(item)));
                if (!exit()) generation++;
                deletion.execute(page.rows, chosen.size(), result -> {
                    if (host.service == service && host.taskAdapter == adapter && adapter.dialog.isShowing()
                            && host.resumed && !host.isDestroyed()) host.error(result);
                });
            }, () -> {
                ready(version);
                if (current(service, version)) host.error("读取记录失败，请重试");
            });
        });
    }

    private void review(ChatService service, long version, List<ChatStore.FileTask> rows) {
        TaskFileDeletion deletion = new TaskFileDeletion(service);
        deletion.review(rows, () -> {
            ready(version);
            if (!current(service, version)) return;
            if (deletion.count() == 0) {
                host.error(deletion.emptyReason());
                return;
            }
            sheet = host.fileActionsUi.confirm("删除所选文件？", I18n.dynamic(deletion.detail(keys.size())), "删除文件", () -> {
                if (!current(service, version) || loading) return;
                exit();
                deletion.execute(result -> {
                    if (host.service == service && host.taskAdapter == adapter && adapter.dialog.isShowing()
                            && host.resumed && !host.isDestroyed()) host.error(result);
                });
            });
        });
    }
}
