package org.feiqlight.android;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 每个任务窗口独立持有跨页选择，批量操作时从当前范围重新读取附件。 */
final class TaskSelection {
    private enum Action {
        PAUSE("暂停所选接收"), RESUME("继续所选接收"), DELETE("删除所选本机文件");

        final String label;
        Action(String label) { this.label = label; }
    }

    private final MainActivity host;
    private final TaskAdapter adapter;
    private final Set<String> keys = new LinkedHashSet<>();
    private TextView caption;
    private View back, queueMenu;
    private Button exit, actions;
    private Dialog sheet;
    private long generation;
    private boolean loading;

    TaskSelection(MainActivity host, TaskAdapter adapter) {
        this.host = host;
        this.adapter = adapter;
    }

    void install(LinearLayout header, View back, TextView caption, View menu) {
        this.caption = caption;
        this.back = back;
        queueMenu = menu;
        exit = button("退出多选");
        actions = button("所选操作");
        header.addView(exit, 0);
        header.addView(actions);
        caption.setPaddingRelative(host.dp(8), 0, host.dp(8), 0);
        exit.setOnClickListener(v -> exit());
        actions.setOnClickListener(v -> menu());
        adapter.rows.setOnItemLongClickListener((parent, row, position, id) -> {
            toggle(row, position);
            return true;
        });
        adapter.rows.setOnItemClickListener((parent, row, position, id) -> {
            if (active()) toggle(row, position);
            else if (matches(row, position)) host.transferTasksUi.taskActions(adapter.items.get(position));
        });
    }

    private Button button(String text) {
        Button button = host.button(text, false);
        button.setTextSize(14);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(host.dp(8), 0, host.dp(8), 0);
        button.setTextColor(host.BLUE);
        button.setVisibility(View.GONE);
        return button;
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
        row.setBackgroundColor(checked ? host.accentSoftColor() : Color.TRANSPARENT);
        CheckBox check = row.findViewWithTag("task-check");
        check.setVisibility(active() ? View.VISIBLE : View.GONE);
        check.setChecked(checked);
        check.jumpDrawablesToCurrentState();
        row.setContentDescription(active() ? description + (checked ? "，已选中" : "，未选中") : description);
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
        if (!keys.add(key)) keys.remove(key);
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
        // 分页快照只足以判断本页明确离开筛选范围的项，其余页在执行时再核对。
        if (adapter.completeCatalog) {
            keys.retainAll(displayed);
        } else {
            for (ChatStore.FileTask item : adapter.all) {
                String id = TaskPageQuery.taskKey(item);
                if (!displayed.contains(id)) keys.remove(id);
            }
        }
        if (keys.size() != previous) changed();
    }

    private void changed() {
        generation++;
        host.fileClick++;
        if (sheet != null) {
            sheet.dismiss();
            sheet = null;
        }
        ready(generation);
        caption.setText(active() ? "已选 " + keys.size() + " 项" : "传输任务");
        back.setVisibility(active() ? View.GONE : View.VISIBLE);
        queueMenu.setVisibility(back.getVisibility());
        exit.setVisibility(active() ? View.VISIBLE : View.GONE);
        actions.setVisibility(exit.getVisibility());
        adapter.notifyDataSetChanged();
    }

    private void menu() {
        if (!active() || loading || host.service == null || sheet != null && sheet.isShowing()) return;
        LinearLayout options = host.column();
        sheet = host.sheet("已选 " + keys.size() + " 项", options, null, null);
        long version = ++generation;
        for (Action action : Action.values()) {
            host.fileActionsUi.fileAction(options, sheet, action.label, () -> start(action, version));
        }
    }

    private boolean current(ChatService service, long version) {
        return host.service == service && host.taskAdapter == adapter && adapter.dialog.isShowing()
                && host.resumed && !host.isDestroyed() && generation == version;
    }

    private void start(Action action, long version) {
        ChatService service = host.service;
        if (loading || service == null || !current(service, version)) return;
        loading = true;
        actions.setEnabled(false);
        actions.setText("正在读取…");
        host.transferTasksUi.currentScopeTasks(new HashSet<>(keys), selected -> {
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
        loading = false;
        actions.setEnabled(true);
        actions.setText("所选操作");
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
            sheet = host.fileActionsUi.confirm("删除所选本机文件？", deletion.detail(keys.size()), "删除文件", () -> {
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
