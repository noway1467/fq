package org.feiqlight.android;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.TransferStage;

/** 负责传输任务页面、筛选/搜索、任务状态文案、快捷操作及批量暂停/继续。 */
final class TransferTasksUi {
    private final MainActivity a;
    final TransferBatchActions batchActions;

    TransferTasksUi(MainActivity activity) {
        this.a = activity;
        this.batchActions = new TransferBatchActions(activity, this);
    }

    void showTasks(String sourceKey) {
        if (a.tasksDialog != null) {
            a.tasksDialog.dismiss();
            return;
        }
        Dialog dialog = new Dialog(a) {
            // 系统返回手势和旧版返回键都经过 Dialog.cancel，主动关闭页面仍直接 dismiss。
            @Override public void cancel() {
                if (a.tasksDialog == this && a.taskAdapter != null && a.taskAdapter.selected.exit()) return;
                super.cancel();
            }
        };
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        a.tasksDialog = dialog;
        LinearLayout page = a.column();
        page.setBackgroundColor(a.SURFACE);
        page.setFocusableInTouchMode(true);

        LinearLayout header = a.row();
        header.setPadding(a.dp(8), a.dp(6), a.dp(12), a.dp(6));
        IconButton back = new IconButton(a, "back", "返回", a.MUTED);
        header.addView(back, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
        back.setOnClickListener(v -> dialog.dismiss());
        TextView caption = a.text(I18n.t("传输任务"), 18, a.INK);
        caption.setTypeface(null, Typeface.BOLD);
        caption.setSingleLine();
        caption.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(caption, a.weight());
        page.addView(header);

        IconButton queueMenu = new IconButton(a, "more", "传输任务操作", a.MUTED);
        header.addView(queueMenu, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
        queueMenu.setOnClickListener(v -> showQueueMenu());

        LinearLayout controls = a.column();
        ScrollView controlScroll = new ScrollView(a) {
            @Override protected void onMeasure(int width, int height) {
                // 横屏、键盘和大字号下让顶部可滚动，列表始终保留剩余空间。
                int cap = Math.max(1, (int) (View.MeasureSpec.getSize(height) * .55f));
                super.onMeasure(width, View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST));
            }
        };
        controlScroll.addView(controls);
        page.addView(controlScroll, new LinearLayout.LayoutParams(-1, -2));

        EditText input = buildTaskSearchInput();
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(-1, -2);
        ip.setMargins(a.dp(16), a.dp(4), a.dp(16), a.dp(6));
        controls.addView(input, ip);

        TextView count = a.text(I18n.t("正在读取传输记录…"), 12, a.MUTED);
        count.setPadding(0, a.dp(8), 0, a.dp(6));
        TaskAdapter tasks = new TaskAdapter(a, count, input, dialog, sourceKey);
        a.taskAdapter = tasks;
        tasks.selected.install(header, back, caption, queueMenu);
        controls.addView(tasks.sourceBar, 0);

        LinearLayout filters = buildFilterBar(tasks);
        controls.addView(filters);
        LinearLayout paging = a.row();
        paging.setGravity(Gravity.CENTER_VERTICAL);
        paging.setPadding(a.dp(16), 0, a.dp(16), 0);
        paging.addView(count, a.weight());
        Button quickRetry = a.button(I18n.t("重试失败"), false);
        quickRetry.setTextSize(12);
        quickRetry.setSingleLine(true);
        quickRetry.setMinWidth(0);
        quickRetry.setMinimumWidth(0);
        quickRetry.setMinHeight(a.dp(30));
        quickRetry.setMinimumHeight(a.dp(30));
        quickRetry.setPadding(a.dp(10), a.dp(4), a.dp(10), a.dp(4));
        quickRetry.setTextColor(taskButtonInk(true));
        quickRetry.setBackground(taskButtonBackground(true));
        quickRetry.setVisibility(View.GONE);
        quickRetry.setTag("quick-retry-failed");
        quickRetry.setOnClickListener(v -> showFailedRetrySheet());
        LinearLayout.LayoutParams retryPlace = new LinearLayout.LayoutParams(-2, -2);
        retryPlace.setMarginStart(a.dp(8));
        paging.addView(quickRetry, retryPlace);
        tasks.quickRetryFailed = quickRetry;
        tasks.previous = new IconButton(a, "previousPage", "上一页", a.BLUE);
        tasks.next = new IconButton(a, "nextPage", "下一页", a.BLUE);
        for (IconButton button : new IconButton[]{tasks.previous, tasks.next}) {
            button.setTooltipText(button.getContentDescription());
            button.setVisibility(View.GONE);
            LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(a.dp(48), a.dp(48));
            place.setMarginStart(button == tasks.next ? a.dp(12) : a.dp(4));
            paging.addView(button, place);
        }
        tasks.previous.setOnClickListener(v -> tasks.turnPage(-1));
        tasks.next.setOnClickListener(v -> tasks.turnPage(1));
        controls.addView(paging);

        FrameLayout area = new FrameLayout(a);
        ListView rows = tasks.rows;
        rows.setDivider(null);
        rows.setAdapter(tasks);
        rows.setContentDescription(I18n.t("传输任务列表"));
        area.addView(rows, new FrameLayout.LayoutParams(-1, -1));
        TextView emptyTasks = a.text(I18n.t("暂无传输任务\n收到或发送的文件会显示在这里"), 15, a.MUTED);
        tasks.empty = emptyTasks;
        emptyTasks.setGravity(Gravity.CENTER);
        emptyTasks.setLineSpacing(a.dp(8), 1);
        area.addView(emptyTasks, new FrameLayout.LayoutParams(-1, -1));
        rows.setEmptyView(emptyTasks);
        page.addView(area, new LinearLayout.LayoutParams(-1, 0, 1));

        AbsListView.OnScrollListener taskScrollListener = new AbsListView.OnScrollListener() {
            public void onScroll(AbsListView view, int first, int visible, int total) {
                tasks.thumbnails.schedule();
            }

            public void onScrollStateChanged(AbsListView view, int state) {
                boolean moving = state != SCROLL_STATE_IDLE;
                if (tasks.scrolling == moving) return;
                tasks.scrolling = moving;
                if (!moving) tasks.refresh();
                tasks.thumbnails.schedule();
            }
        };
        FastScrollRail.attachList(a, area, rows, taskScrollListener, dragging -> {
            if (tasks.scrolling == dragging) return;
            tasks.scrolling = dragging;
            if (!dragging) tasks.refresh();
            tasks.thumbnails.schedule();
        });
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int n, int after) { }
            public void onTextChanged(CharSequence s, int start, int before, int n) { tasks.requestSearch(); }
            public void afterTextChanged(Editable e) { }
        });

        dialog.setContentView(page);
        page.requestFocus();
        dialog.setOnDismissListener(d -> {
            tasks.stop();
            batchActions.reset();
            if (a.selectionOwner == input) a.finishSelection();
            if (a.tasksDialog == dialog) {
                if (a.service != null) a.service.transfers.resumed.clear();
                a.tasksDialog = null;
                a.taskAdapter = null;
                a.loadingTasks = false;
                a.reloadTasksPending = false;
                if (a.visible && !a.isDestroyed()) a.changed();
            }
        });
        dialog.show();
        tasks.scheduleDayRefresh();
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(a.SURFACE));
        window.setLayout(-1, -1);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        SystemBars.apply(window, a.SURFACE, a.isDarkTheme());
        page.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets pad = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(pad.left, pad.top, pad.right, pad.bottom);
            } else {
                v.setPadding(
                        insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        page.requestApplyInsets();
        loadTaskRows();
    }

    private void showQueueMenu() {
        if (a.service == null) return;
        ChatService source = a.service;
        LinearLayout options = a.column();
        Dialog menu = a.sheet("传输任务操作", options, null, null);
        a.fileActionsUi.fileAction(options, menu, "继续当前列表中的接收", this::continueCurrentReceives);
        a.fileActionsUi.fileAction(options, menu, "暂停当前列表中的接收", batchActions::pauseCurrentScope);
        a.fileActionsUi.fileAction(options, menu, "查看待重试失败项", this::showFailedRetrySheet);
        a.fileActionsUi.fileAction(options, menu, "只重试当前列表中的失败项", batchActions::retryFailedCurrentScope);
        a.fileActionsUi.fileAction(options, menu, "取消当前列表中的未完成任务",
                () -> batchActions.cancelCurrentScope(true));
        int queued = source.queuedTransfers();
        if (queued > 0) {
            a.fileActionsUi.fileAction(options, menu, "取消排队发送任务", () -> a.fileActionsUi.confirm(
                    "取消排队发送任务？",
                    I18n.tf("取消尚未开始的 {0} 项发送任务？正在传输和已保存的文件不受影响。", queued),
                    "取消排队",
                    () -> {
                        if (a.service == source) source.cancelQueuedTransfers();
                    }));
        }
    }

    private EditText buildTaskSearchInput() {
        EditText input = new EditText(a);
        a.fileActionsUi.configureInput(input);
        input.setSingleLine();
        input.setTextSize(15);
        input.setTextColor(a.INK);
        input.setHintTextColor(a.MUTED);
        input.setHint(I18n.t("搜索文件或设备"));
        input.setPadding(a.dp(12), a.dp(5), a.dp(12), a.dp(5));
        input.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        MenuIcon taskSearchIcon = new MenuIcon(a, "搜索", a.MUTED);
        taskSearchIcon.setBounds(0, 0, a.dp(17), a.dp(17));
        input.setCompoundDrawables(taskSearchIcon, null, null, null);
        input.setCompoundDrawablePadding(a.dp(7));
        input.setMinHeight(a.dp(40));
        input.setMinimumHeight(a.dp(40));
        return input;
    }

    private LinearLayout buildFilterBar(TaskAdapter tasks) {
        LinearLayout filters = a.row();
        filters.setPadding(a.dp(3), a.dp(3), a.dp(3), a.dp(3));
        filters.setBackground(a.shape(a.PALE, 12));
        LinearLayout.LayoutParams strip = new LinearLayout.LayoutParams(-1, -2);
        strip.setMargins(a.dp(16), a.dp(2), a.dp(16), 0);
        filters.setLayoutParams(strip);
        String[] names = {"全部", "进行中", "待处理", "已完成"};
        List<Button> picks = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            final int index = i;
            Button pick = a.button(I18n.t(names[i]), false);
            pick.setTextSize(13);
            pick.setMinWidth(0);
            pick.setMinimumWidth(0);
            pick.setMinHeight(a.dp(36));
            pick.setMinimumHeight(a.dp(36));
            pick.setSingleLine();
            pick.setEllipsize(TextUtils.TruncateAt.END);
            pick.setPadding(0, a.dp(4), 0, a.dp(4));
            filters.addView(pick, new LinearLayout.LayoutParams(0, -2, 1));
            picks.add(pick);
            pick.setOnClickListener(v -> {
                boolean changed = tasks.filter != index;
                tasks.filter = index;
                for (int j = 0; j < picks.size(); j++) {
                    Button tab = picks.get(j);
                    boolean selected = j == index;
                    tab.setSelected(selected);
                    tab.setTextColor(selected ? a.INK : a.MUTED);
                    tab.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
                    tab.setBackground(a.shape(selected ? a.SURFACE : android.graphics.Color.TRANSPARENT, 9));
                }
                if (changed) tasks.resetPage();
                else tasks.refresh();
            });
        }
        picks.get(0).performClick();
        return filters;
    }

    void loadTaskRows() {
        if (a.tasksDialog == null || a.taskAdapter == null || a.service == null) return;
        if (a.loadingTasks) {
            a.reloadTasksPending = true;
            return;
        }
        TaskAdapter expected = a.taskAdapter;
        ChatService source = a.service;
        TaskPageQuery selected = expected.selection();
        long generation = expected.selectionGeneration;
        TaskPageQuery query = expected.completeCatalog ? new TaskPageQuery("", "", 0, 0) : selected;
        a.loadingTasks = true;
        a.reloadTasksPending = false;
        source.receivedFiles.fileTasks(query, false, page -> {
            if (a.taskAdapter != expected) return;
            a.loadingTasks = false;
            if (a.isDestroyed() || !a.resumed || !expected.dialog.isShowing()) return;
            if (source == a.service && generation == expected.selectionGeneration
                    && (expected.completeCatalog || selected.same(expected.selection()))) {
                if (page.number < query.page) {
                    expected.retreatTo(page.number);
                    loadTaskRows();
                    return;
                }
                expected.completeCatalog = page.sources.isEmpty() || query.source.isEmpty() && query.search.isEmpty()
                        && query.filter == 0 && query.page == 0 && !page.more;
                if (!expected.completeCatalog && !query.same(expected.selection())) {
                    loadTaskRows();
                    return;
                }
                expected.applyPage(page);
            }
            if (a.reloadTasksPending || expected.turningPage()) loadTaskRows();
        }, () -> {
            if (a.taskAdapter != expected) return;
            a.loadingTasks = false;
            if (a.isDestroyed() || !a.resumed || !expected.dialog.isShowing()) return;
            if (source == a.service && generation == expected.selectionGeneration
                    && selected.same(expected.selection())) expected.loadFailed();
            if (a.reloadTasksPending || expected.turningPage()) loadTaskRows();
        });
    }

    ChatService.FileProgress taskProgress(ChatStore.FileTask item) {
        ChatService.FileProgress live = a.service == null ? null
                : a.service.progress(item.peer, item.message.number, item.file.id, item.message.outgoing);
        return taskProgress(item, live);
    }

    static ChatService.FileProgress taskProgress(ChatStore.FileTask item, ChatService.FileProgress live) {
        ChatStore.TransferState saved = item.savedProgress;
        ChatService.FileProgress snapshot = saved == null ? null : saved.snapshot();
        return IncomingOfferCompletion.displayProgress(item.message.outgoing, snapshot, live);
    }

    String taskState(ChatStore.FileTask item) {
        return taskState(item, taskProgress(item));
    }

    static String taskState(ChatStore.FileTask item, ChatService.FileProgress progress) {
        if (item.savedSinceCheck(progress)) return "已保存";
        if (item.unavailable) return ReceivedStorage.UNAVAILABLE;
        if (item.guestFile != null) return item.stored ? "已保存" : "本机文件已删除";
        if (!item.message.outgoing) {
            if (progress != null && taskActive(progress.state)) return progress.state;
            if (progress != null && "本机文件已删除".equals(progress.state)) return "本机文件已删除";
            if (item.stored) return "已保存";
            if (ChatService.wasStored(item.message.state)
                    || progress != null && ChatService.wasStored(progress.state)) return "本机文件已删除";
        }
        if (progress != null) return progress.state;
        if (item.message.state != null
                && (item.message.state.equals("对方已取消发送")
                        || item.message.state.equals("已拒绝")
                        || item.message.state.equals("已取消发送")
                        || item.message.state.equals("已导入记录"))) {
            return item.message.state;
        }
        return item.message.outgoing ? "等待对方接收" : "待接收";
    }

    static boolean taskComplete(String state) {
        return state.equals("已保存") || state.equals("对方已校验保存");
    }

    static boolean taskEnded(String state) {
        return taskComplete(state)
                || state.contains("已拒绝")
                || state.contains("已取消发送")
                || state.equals("原附件已改变")
                || state.equals("本机文件已删除")
                || state.equals(ReceivedStorage.UNAVAILABLE)
                || state.equals("已导入记录");
    }

    static boolean taskActive(String state) {
        return TransferStage.active(state) && !taskEnded(state);
    }

    String taskLabel(ChatStore.FileTask item, String state, ChatService.FileProgress progress) {
        if (state.equals("本机文件已删除")) return I18n.t("本机已删除");
        int percent = taskComplete(state) ? 100 : progress == null ? 0 : progress.percent;
        String stage = I18n.dynamic(progress == null ? state : progress.displayStage(state));
        String label = TransferStage.showsPercent(state, percent) ? percent + "% · " + stage : stage;
        if (item.message.outgoing && taskComplete(state)) {
            if (item.sourceState == ReceivedStorage.SourceState.MISSING) return I18n.t("本机已删除") + " · " + label;
            if (item.sourceState == ReceivedStorage.SourceState.UNAVAILABLE) return I18n.t("原文件不可用") + " · " + label;
        }
        if (progress != null && progress.bytesPerSecond > 0 && TransferStage.movingBytes(state)) {
            double seconds = item.file.size * (1 - progress.percent / 100.0) / progress.bytesPerSecond;
            String remaining = seconds >= 60
                    ? I18n.tf("{0} 分钟", (long) Math.ceil(seconds / 60))
                    : I18n.tf("{0} 秒", Math.max(1, (long) Math.ceil(seconds)));
            label += " · " + MainActivity.size((long) progress.bytesPerSecond) + "/s · "
                    + I18n.tf("剩余约 {0}", remaining);
        }
        return label;
    }

    Uri taskUri(ChatStore.FileTask item) {
        ChatService source = a.service;
        if (item.message.outgoing || source == null && item.guestFile == null) return null;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            File local = item.guestFile != null
                    ? item.guestFile
                    : source.receivedFile(item.peer, item.message.number, item.file);
            return a.receivedStorage.readableUri(local, item.file.name);
        }
        ChatService.FileProgress live = source == null || item.guestFile != null ? null
                : source.progress(item.peer, item.message.number, item.file.id, false);
        if (item.savedSinceCheck(live)) return live.openUri;
        if (item.unavailable || live != null && "本机文件已删除".equals(live.state)) return null;
        return item.stored ? item.openUri : null;
    }

    void openTaskFile(ChatStore.FileTask item) {
        if (a.service == null || item.message.outgoing) return;
        Dialog owner = a.tasksDialog;
        long click = ++a.fileClick;
        File local = item.guestFile == null
                ? a.service.receivedFile(item.peer, item.message.number, item.file)
                : item.guestFile;
        a.readFile(
                () -> a.receivedStorage.readableUri(local, item.file.name),
                () -> a.fileClick == click && owner == a.tasksDialog && owner != null && owner.isShowing(),
                uri -> {
                    if (uri != null) {
                        a.openFile(uri, item.file.name, false);
                    } else {
                        loadTaskRows();
                        a.error(a.receivedStorage.saved(local) == null
                                ? "本机文件已删除" : ReceivedStorage.UNAVAILABLE);
                    }
                });
    }

    List<String> taskQuickActions(
            ChatStore.FileTask item,
            String state,
            ChatService.FileProgress progress,
            ChatStore.Conversation contact) {
        List<String> actions = new ArrayList<>();
        if (item.guestFile == null
                && !item.message.outgoing
                && a.service != null
                && contact != null
                && !taskEnded(state)) {
            if (progress != null && progress.task != null) {
                actions.add("暂停");
                actions.add("取消");
            } else if (state.equals("排队中")) {
                actions.add("暂停排队");
                actions.add("拒绝");
            } else {
                actions.add((progress == null || progress.percent == 0) && state.startsWith("待接收")
                        ? "接收" : "继续接收");
                actions.add("拒绝");
            }
        }
        if (!item.message.outgoing && taskComplete(state) && (item.guestFile != null || a.service != null)) {
            actions.add("打开");
        }
        if (item.message.outgoing
                && a.service != null
                && a.service.canCancelOutgoingFile(item.peer, item.message.number, item.file.id)) {
            actions.add("取消发送");
        }
        return actions;
    }

    Drawable taskButtonBackground(boolean danger) {
        int color = taskButtonInk(danger);
        int fill = MainActivity.blendColor(color, a.SURFACE, a.isDarkTheme() ? .14f : .09f);
        GradientDrawable bg = a.shape(fill, MainActivity.CONTROL_RADIUS);
        return new RippleDrawable(ColorStateList.valueOf(color & 0x00ffffff | 0x24000000), bg, null);
    }

    int taskButtonInk(boolean danger) {
        return danger ? (a.isDarkTheme() ? 0xffffa0a5 : 0xffb42330)
                : MainActivity.blendColor(a.BLUE, a.INK, a.isDarkTheme() ? .64f : .74f);
    }

    Button taskButton(LinearLayout row) {
        Button button = a.button("", false);
        button.setTextSize(12);
        button.setSingleLine(true);
        button.setPadding(a.dp(10), a.dp(4), a.dp(10), a.dp(4));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinimumHeight(0);
        button.setMinHeight(a.dp(32));
        button.setFocusable(false);
        button.setFocusableInTouchMode(false);
        row.addView(button, new LinearLayout.LayoutParams(-2, -2));
        return button;
    }

    void requestCancelFile(ChatStore.FileTask item) {
        ChatService source = a.service;
        if (source == null) return;
        a.fileActionsUi.confirm(
                "取消接收", "已下载但尚未完成的数据将被清理，之后需要重新接收。", "取消接收",
                () -> {
                    if (a.service == source) source.cancelFile(item.peer, item.message.number, item.file.id);
                });
    }

    void requestRejectFiles(LanNode.Peer peer, long packet) {
        ChatService source = a.service;
        if (source == null) return;
        a.fileActionsUi.confirm(
                "拒绝这批文件？", "将拒绝该消息中未接收的文件并清理断点；已保存的文件保留。", "拒绝这批文件",
                () -> {
                    if (a.service == source) source.reject(peer, packet);
                });
    }

    void requestRejectFile(LanNode.Peer peer, long packet, Protocol.Attachment file) {
        ChatService source = a.service;
        if (source == null) return;
        a.fileActionsUi.confirmFile(
                "拒绝此文件？", file.name,
                "将拒绝此文件并清理它的接收断点，同批其他文件和聊天记录保留。",
                "拒绝此文件",
                () -> {
                    if (a.service == source) source.reject(peer, packet, file.id);
                });
    }

    void showFailedRetrySheet() {
        if (a.service == null || a.taskAdapter == null) return;
        new FailedRetrySheetUi(a, this).show();
    }

    void requestCancelOutgoingTask(ChatStore.FileTask item) {
        a.messageActionsUi.requestCancelOutgoingFile(
                item.peer, item.message, item.file.id, this::loadTaskRows);
    }

    void continueCurrentReceives() {
        currentScopeTasks(this::continueReceives, null);
    }

    ChatStore.Conversation resumeContact(ChatStore.FileTask item, String state) {
        if (item.guestFile != null || item.message.outgoing || taskEnded(state) || taskActive(state)) return null;
        return a.conversation(item.peer);
    }

    int continueReceives(List<ChatStore.FileTask> rows) {
        ChatService source = a.service;
        ResumeProgress batch = null;
        int count = 0;
        for (ChatStore.FileTask item : rows) {
            ChatStore.Conversation contact = resumeContact(item, taskState(item));
            if (contact == null) continue;
            if (batch == null) {
                batch = source.transfers.resumed;
                batch.clear();
            }
            String key = ChatService.fileKey(item.peer, item.message.number, item.file.id, false);
            source.receive(contact.peer, item.message.number, item.file);
            count++;
            File target = source.receivedFile(item.peer, item.message.number, item.file);
            batch.add(key, source.activeReceives.containsKey(key) || source.waiting.containsKey(target.getName()));
        }
        a.taskAdapter.requestRefresh();
        return count;
    }

    void currentScopeTasks(
            java.util.function.Consumer<List<ChatStore.FileTask>> action,
            Runnable onAbort) {
        currentScopeTasks(Collections.emptySet(), action, onAbort);
    }

    void currentScopeTasks(Set<String> chosen,
            java.util.function.Consumer<List<ChatStore.FileTask>> action, Runnable onAbort) {
        TaskAdapter expected = a.taskAdapter;
        ChatService source = a.service;
        if (expected == null || source == null || chosen.isEmpty() && expected.selected.active()) {
            if (onAbort != null) onAbort.run();
            return;
        }
        expected.refreshForBatch();
        TaskPageQuery scope = expected.selection();
        TaskPageQuery query = new TaskPageQuery(scope.source, scope.search, scope.filter, 0, null, chosen);
        long generation = expected.selectionGeneration;
        long selection = expected.selected.generation();
        if (expected.completeCatalog && !a.loadingTasks) {
            List<ChatStore.FileTask> items = new ArrayList<>(expected.items);
            if (!chosen.isEmpty()) items.removeIf(item -> !chosen.contains(TaskPageQuery.taskKey(item)));
            action.accept(items);
            return;
        }
        BooleanSupplier current = () -> a.service == source && a.taskAdapter == expected && expected.dialog.isShowing()
                && generation == expected.selectionGeneration && selection == expected.selected.generation()
                && query.sameFilter(expected.selection());
        source.receivedFiles.fileTasks(query, true, result -> {
            if (!current.getAsBoolean()) {
                if (onAbort != null) onAbort.run();
                return;
            }
            result.rows.removeIf(item -> !query.matchesState(taskState(item)));
            action.accept(result.rows);
        }, () -> {
            if (onAbort != null) onAbort.run();
            if (current.getAsBoolean()) a.error("读取批量接收任务失败，请重试");
        });
    }

    static String taskTime(long time, long now) {
        if (time <= 0) return "";
        Calendar day = Calendar.getInstance();
        Calendar current = Calendar.getInstance();
        day.setTimeInMillis(time);
        current.setTimeInMillis(now);
        if (day.get(Calendar.ERA) != GregorianCalendar.AD || day.get(Calendar.YEAR) > 9999) return "";
        boolean sameYear = day.get(Calendar.YEAR) == current.get(Calendar.YEAR);
        boolean today = sameYear && day.get(Calendar.DAY_OF_YEAR) == current.get(Calendar.DAY_OF_YEAR);
        String fmt = today ? "HH:mm" : sameYear ? "MM-dd HH:mm" : "yyyy-MM-dd HH:mm";
        return new SimpleDateFormat(fmt, Locale.CHINA).format(new Date(time));
    }

    void taskActions(ChatStore.FileTask item) {
        Dialog owner = a.tasksDialog;
        long click = ++a.fileClick;
        if (item.message.outgoing) {
            int index = item.message.files.indexOf(item.file);
            if (index < 0 || item.message.localPaths.size() != item.message.files.size()) {
                showTaskActions(item);
                return;
            }
            a.readFile(() -> a.receivedStorage.outgoingState(item.message, index),
                    () -> a.fileClick == click && owner == a.tasksDialog && (owner == null || owner.isShowing()),
                    state -> {
                        item.sourceState = state;
                        if (a.taskAdapter != null) a.taskAdapter.refresh();
                        showTaskActions(item);
                    });
            return;
        }
        if (a.service == null && item.guestFile == null) return;
        File local = item.guestFile != null
                ? item.guestFile
                : a.service.receivedFile(item.peer, item.message.number, item.file);
        ChatService.FileProgress before = taskProgress(item);
        a.readFile(
                () -> a.receivedStorage.readableUri(local, item.file.name),
                () -> a.fileClick == click && owner == a.tasksDialog && (owner == null || owner.isShowing()),
                uri -> {
                    item.checkedSave = before != null && "已保存".equals(before.state) ? before : null;
                    ChatService.FileProgress current = taskProgress(item);
                    item.openUri = item.savedSinceCheck(current) ? current.openUri : uri;
                    item.stored = item.openUri != null;
                    item.unavailable = !item.stored && a.receivedStorage.saved(local) != null;
                    if (a.taskAdapter != null) a.taskAdapter.refresh();
                    showTaskActions(item);
                });
    }

    private void showTaskActions(ChatStore.FileTask item) {
        if (item.guestFile != null) {
            showGuestTaskActions(item);
            return;
        }
        if (a.service == null) return;
        ChatStore.Conversation contact = a.conversation(item.peer);
        if (contact == null && !TaskRecordDeletion.eligible(item, taskState(item))) {
            a.error("联系人已移除，请重新添加后操作");
            return;
        }
        ChatService source = a.service;
        String state = taskState(item);
        Uri uri = item.openUri;
        LinearLayout content = a.column();
        String status = taskLabel(item, state, taskProgress(item));
        content.addView(a.text(status + " · " + MainActivity.size(item.file.size), 13, a.MUTED));
        Dialog actions = a.fileActionsUi.itemSheet(item.file.name, content);
        if (!item.message.outgoing && uri != null) {
            File local = source.receivedFile(item.peer, item.message.number, item.file);
            a.fileActionsUi.fileAction(content, actions, "打开文件", () -> a.openFile(uri, item.file.name, false));
            a.fileActionsUi.fileAction(content, actions, "打开方式",
                    () -> a.fileActionsUi.openFileWith(uri, item.file.name, false, true));
            a.fileActionsUi.fileAction(content, actions, "分享文件", () -> a.openFile(uri, item.file.name, true));
            a.fileActionsUi.fileAction(content, actions, "查看保存位置",
                    () -> a.fileActionsUi.showFileLocation(local, item.file));
            a.fileActionsUi.fileAction(content, actions, "删除文件", () -> a.fileActionsUi.confirmFile(
                    "删除这个文件？", item.file.name,
                    "将删除已保存的文件，聊天记录与对方文件保留。此操作无法撤销。",
                    "删除文件",
                    () -> {
                        if (a.service == source) {
                            source.deleteReceivedFile(contact.peer, item.message.number, item.file);
                        }
                    }));
        } else if (!item.message.outgoing && state.equals("本机文件已删除") && contact != null) {
            a.fileActionsUi.fileAction(content, actions, "重新接收", () -> {
                if (a.service == source) source.receive(contact.peer, item.message.number, item.file);
            });
        } else if (!item.message.outgoing && !taskEnded(state)) {
            ChatService.FileProgress progress = taskProgress(item);
            if (progress != null && progress.task != null) {
                a.fileActionsUi.fileAction(content, actions, "暂停并保留断点", () -> {
                    if (a.service == source) source.pauseFile(item.peer, item.message.number, item.file.id);
                });
                a.fileActionsUi.fileAction(content, actions, "取消接收并清理断点", () -> requestCancelFile(item));
            } else {
                String receive = (progress == null || progress.percent == 0) && state.startsWith("待接收")
                        ? "接收文件" : "继续接收";
                a.fileActionsUi.fileAction(content, actions, receive, () -> {
                    if (a.service == source) source.receive(contact.peer, item.message.number, item.file);
                });
                if (state.equals("排队中")) {
                    a.fileActionsUi.fileAction(content, actions, "暂停排队", () -> {
                        if (a.service == source) source.pauseFile(item.peer, item.message.number, item.file.id);
                    });
                }
                if (progress != null && progress.percent > 0 || state.equals("已暂停")) {
                    a.fileActionsUi.fileAction(content, actions, "取消接收并清理断点", () -> requestCancelFile(item));
                }
            }
            a.fileActionsUi.fileAction(content, actions, "拒绝此文件",
                    () -> requestRejectFile(contact.peer, item.message.number, item.file));
            a.fileActionsUi.fileAction(content, actions, "继续当前列表中的接收", this::continueCurrentReceives);
        }
        if (item.message.outgoing && contact != null && TransferBatchActions.isFailedRetryableOutgoing(item, state)) {
            a.fileActionsUi.fileAction(content, actions, "重新发送", () -> {
                if (a.service == source) source.retryMessage(contact.peer, item.message, ignored -> loadTaskRows());
            });
            a.fileActionsUi.fileAction(content, actions, "停止重试", () -> {
                if (a.service == source) {
                    source.transfers.stopOutgoingRetry(item.peer, item.message, ignored -> loadTaskRows());
                }
            });
        }
        if (item.message.outgoing
                && a.service.canCancelOutgoingFile(item.peer, item.message.number, item.file.id)) {
            a.fileActionsUi.fileAction(content, actions, "取消发送", () -> requestCancelOutgoingTask(item));
        }
        if (a.taskAdapter != null) a.taskAdapter.selected.addRecordAction(content, actions, item);
        if (contact != null) a.fileActionsUi.fileAction(content, actions, "查看所在会话", () -> {
            if (a.tasksDialog != null) a.tasksDialog.dismiss();
            a.messageListUi.locateHistoryMessage(item.peer, item.message);
        });
        a.fileActionsUi.fileAction(content, actions, "复制文件名", () -> a.fileActionsUi.copyText("文件名", item.file.name));
    }

    private void showGuestTaskActions(ChatStore.FileTask item) {
        LinearLayout box = a.column();
        box.addView(a.text(I18n.t("浏览器访客") + " · " + taskLabel(item, taskState(item), null), 13, a.MUTED));
        Dialog dialog = a.fileActionsUi.itemSheet(item.file.name, box);
        Uri uri = item.openUri;
        if (uri != null) {
            a.fileActionsUi.fileAction(box, dialog, "打开文件", () -> a.openFile(uri, item.file.name, false));
            a.fileActionsUi.fileAction(box, dialog, "打开方式",
                    () -> a.fileActionsUi.openFileWith(uri, item.file.name, false, true));
            a.fileActionsUi.fileAction(box, dialog, "分享文件", () -> a.openFile(uri, item.file.name, true));
            ChatService source = a.service;
            a.fileActionsUi.fileAction(box, dialog, "删除文件", () -> a.fileActionsUi.confirmFile(
                    "删除这个文件？", item.file.name,
                    "将删除已保存的文件，接收记录保留，无法重新接收。此操作无法撤销。",
                    "删除文件",
                    () -> {
                        if (source != null && a.service == source) source.deleteGuestFile(item.guestFile);
                    }));
        }
        if (a.taskAdapter != null) a.taskAdapter.selected.addRecordAction(box, dialog, item);
        a.fileActionsUi.fileAction(box, dialog, "查看保存位置",
                () -> a.fileActionsUi.showFileLocation(item.guestFile, item.file));
        a.fileActionsUi.fileAction(box, dialog, "复制文件名", () -> a.fileActionsUi.copyText("文件名", item.file.name));
    }
}
