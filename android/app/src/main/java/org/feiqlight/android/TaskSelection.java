package org.feiqlight.android;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.drawable.InsetDrawable;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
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
    private final Set<String> keys = new LinkedHashSet<>();
    private TextView caption;
    private View back, queueMenu;
    private IconButton exit;
    private final List<IconButton> actions = new ArrayList<>();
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
            button.setTooltipText(action.label);
            button.setVisibility(View.GONE);
            button.setOnClickListener(v -> start(action));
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
        back.setVisibility(active() ? View.GONE : View.VISIBLE);
        queueMenu.setVisibility(back.getVisibility());
        exit.setVisibility(active() ? View.VISIBLE : View.GONE);
        for (IconButton action : actions) action.setVisibility(exit.getVisibility());
        adapter.notifyDataSetChanged();
    }

    private boolean current(ChatService service, long version) {
        return host.service == service && host.taskAdapter == adapter && adapter.dialog.isShowing()
                && host.resumed && !host.isDestroyed() && generation == version;
    }

    private void start(Action action) {
        ChatService service = host.service;
        if (!active() || loading || service == null || !current(service, generation)
                || sheet != null && sheet.isShowing()) return;
        long version = ++generation;
        setLoading(true);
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
        setLoading(false);
    }

    private void setLoading(boolean busy) {
        loading = busy;
        caption.setText(busy ? "正在读取…" : active() ? "已选 " + keys.size() + " 项" : "传输任务");
        caption.setTextSize(active() ? 15 : 18);
        for (IconButton action : actions) {
            action.setEnabled(!busy);
            action.setAlpha(busy ? .4f : 1f);
        }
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
            sheet = host.fileActionsUi.confirm("删除所选文件？", deletion.detail(keys.size()), "删除文件", () -> {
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
