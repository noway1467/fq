package org.feiqlight.android;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import org.feiqlight.android.core.Protocol;
import java.io.File;
import java.util.*;
import java.util.concurrent.CompletableFuture;

final class TaskAdapter extends BaseAdapter {
    List<ChatStore.FileTask> all=new ArrayList<>(),items=new ArrayList<>();
    final TextView count;
    final EditText input;
    final ListView rows;
    final TaskThumbnails thumbnails;
    final TaskSelection selected;
    int filter;
    int page;
    private int targetPage;
    long selectionGeneration;
    private List<TaskSource> orderedSources;
    private List<ChatStore.FileTask> loadedRows;
    private final List<TaskPageQuery.Key> pageStarts = new ArrayList<>(Collections.singletonList(null));
    boolean more;
    boolean completeCatalog;
    Map<String, Long> sources = Collections.emptyMap();
    IconButton previous, next;
    Button quickRetryFailed;
    private Set<String> otherPageFailures = Collections.emptySet();
    private final MainActivity host;
    final LinearLayout sourceBar,sourceItems;
    final HorizontalScrollView sourceScroll;
    final Dialog dialog;
    TextView empty;
    boolean scrolling;
    private boolean refreshScheduled;
    private int openRequest;
    final Map<Long,String> times=new HashMap<>();
    private String selectedSource,sourceSignature,contentSignature,summaryText;
    // 行签名、绘制与午夜刷新共用时钟；回归可注入时间而不修改系统时钟。
    private java.util.function.LongSupplier clock=System::currentTimeMillis;
    private final Handler clockHandler=new Handler(Looper.getMainLooper());
    private final Runnable dayRefresh;
    private final Runnable deferredRefresh;
    private final Runnable storageRefresh;
    private Runnable searchRefresh;
    TaskAdapter(MainActivity host,TextView count,EditText input,Dialog dialog,String sourceKey) {
        this.host=host;
        rows = new ListView(host);
        sourceBar=host.row();
        sourceItems=host.row();
        sourceScroll=new HorizontalScrollView(host);
        this.count=count;
        this.input=input;
        this.dialog=dialog;
        thumbnails = new TaskThumbnails(host, this);
        selected = new TaskSelection(host, this);
        selectedSource=sourceKey;
        deferredRefresh=()->{
            refreshScheduled=false;
            if(host.resumed&&host.taskAdapter==this&&dialog.isShowing()&&!scrolling)refresh();
        };
        storageRefresh=()->{
            if(host.resumed&&host.taskAdapter==this&&dialog.isShowing()){
                if(scrolling)scheduleStorageRefresh();
                else host.loadTaskRows();
            }
        };
        dayRefresh=()->{
            if(host.resumed&&host.taskAdapter==this&&dialog.isShowing()&&!host.isDestroyed()){
                times.clear();
                if(!scrolling)refresh();
                scheduleDayRefresh();
            }
        };
        sourceBar.setPadding(host.dp(12),0,host.dp(12),0);
        sourceItems.setGravity(Gravity.TOP);
        sourceItems.setPadding(0,host.dp(2),0,0);
        sourceScroll.setHorizontalScrollBarEnabled(false);
        sourceScroll.setContentDescription(I18n.t("传输来源"));
        sourceScroll.addView(sourceItems);
        sourceBar.addView(sourceScroll,new LinearLayout.LayoutParams(0,-2,1));
        sourceScroll.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{if(r-l!=or-ol)showSelectedSource();});
        sourceItems.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{if(r-l!=or-ol)showSelectedSource();});
    }
    void requestSearch() {
        selected.exit();
        selectionGeneration++;
        if (searchRefresh == null) searchRefresh = this::resetPage;
        else clockHandler.removeCallbacks(searchRefresh);
        clockHandler.postDelayed(searchRefresh, 120);
    }
    void refreshForBatch() {
        // 批量操作不能沿用上一次搜索的分页边界，也不能被尚未执行的防抖回调作废。
        if (searchRefresh != null) resetPage();
        else refresh();
    }
    TaskPageQuery selection() {
        int number = Math.min(targetPage, pageStarts.size() - 1);
        return new TaskPageQuery(selectedSource, input.getText().toString(), filter, number, pageStarts.get(number));
    }
    boolean turningPage() {
        return targetPage != page;
    }
    void turnPage(int delta) {
        if (delta < 0 && targetPage == 0) return;
        if (delta > 0 && !more && targetPage >= page) return;
        targetPage += delta;
        updatePaging();
        if (!host.loadingTasks) host.loadTaskRows();
    }
    void resetPage() {
        resetPage(!completeCatalog);
    }

    private void resetPage(boolean reload) {
        selected.exit();
        if (searchRefresh != null) {
            clockHandler.removeCallbacks(searchRefresh);
            searchRefresh = null;
        }
        selectionGeneration++;
        page = 0;
        targetPage = 0;
        pageStarts.clear();
        otherPageFailures = Collections.emptySet();
        pageStarts.add(null);
        more = false;
        updatePaging();
        showFromTop();
        if (reload && host.taskAdapter == this && dialog.isShowing()) host.loadTaskRows();
    }
    private void showFromTop() {
        if (scrolling) {
            scrolling = false;
            rows.smoothScrollBy(0, 0);
        }
        refresh();
        rows.setSelection(0);
    }
    void applyPage(TaskPageQuery.Page result) {
        boolean moved = page != result.number;
        page = result.number;
        all = result.rows;
        otherPageFailures = result.otherPageFailures;
        loadedRows = all;
        orderedSources = result.orderedSources;
        sources = result.sources;
        more = result.more;
        pageStarts.subList(page + 1, pageStarts.size()).clear();
        if (more) pageStarts.add(new TaskPageQuery.Key(all.get(all.size() - 1)));
        else targetPage = page;
        times.clear();
        updatePaging();
        if (moved) showFromTop();
        else if (!scrolling) refresh();
        thumbnails.schedule();
        scheduleStorageRefresh();
    }
    void retreatTo(int number) {
        targetPage = number;
        updatePaging();
    }
    private void updatePaging() {
        int visibility = page != 0 || more ? View.VISIBLE : View.GONE;
        previous.setVisibility(visibility);
        next.setVisibility(visibility);
        previous.setEnabled(targetPage > 0);
        next.setEnabled(more || targetPage < page);
        previous.setColor(previous.isEnabled() ? host.BLUE : host.MUTED);
        next.setColor(next.isEnabled() ? host.BLUE : host.MUTED);
        previous.setAlpha(previous.isEnabled() ? 1f : .38f);
        next.setAlpha(next.isEnabled() ? 1f : .38f);
    }
    void loadFailed() {
        retreatTo(page);
        summaryText = null;
        count.setText(I18n.t("传输记录刷新失败"));
    }
    void requestRefresh() {
        if (host.resumed && !scrolling && !refreshScheduled) {
            refreshScheduled = true;
            clockHandler.postDelayed(deferredRefresh, 200);
        }
    }
    void requestImmediateRefresh() {
        if (!host.resumed || scrolling) return;
        clockHandler.removeCallbacks(deferredRefresh);
        refreshScheduled = false;
        refresh();
    }
    void scheduleStorageRefresh() {
        clockHandler.removeCallbacks(storageRefresh);
        if(host.resumed&&dialog.isShowing())clockHandler.postDelayed(storageRefresh,3000);
    }
    private String time(ChatStore.FileTask item,long now) {
        return times.computeIfAbsent(item.message.time,value->MainActivity.taskTime(value,now));
    }
    void scheduleDayRefresh() {
        clockHandler.removeCallbacks(dayRefresh);
        long now=clock.getAsLong();
        Calendar midnight=Calendar.getInstance();
        midnight.setTimeInMillis(now);
        midnight.add(Calendar.DAY_OF_MONTH,1);
        midnight.set(Calendar.HOUR_OF_DAY,0);
        midnight.set(Calendar.MINUTE,0);
        midnight.set(Calendar.SECOND,0);
        midnight.set(Calendar.MILLISECOND,0);
        clockHandler.postDelayed(dayRefresh,Math.max(1,midnight.getTimeInMillis()-now));
    }
    void resume() {
        times.clear();
        scheduleDayRefresh();
        if (searchRefresh != null) {
            resetPage(false);
        }
        host.loadTaskRows();
    }

    void stop() {
        selected.exit();
        thumbnails.stop();
        selectionGeneration++;
        scrolling = false;
        // 保留 searchRefresh 标记以便回到前台时落实尚未执行的搜索并复位分页。
        if (searchRefresh != null) clockHandler.removeCallbacks(searchRefresh);
        openRequest++;
        refreshScheduled=false;
        clockHandler.removeCallbacks(dayRefresh);
        clockHandler.removeCallbacks(deferredRefresh);
        clockHandler.removeCallbacks(storageRefresh);
    }
    private void showSelectedSource() {
        if(sourceScroll.getWidth()==0)return;
        View selected=sourceItems.findViewWithTag("task-source:"+selectedSource);
        if(selected==null)return;
        int x=sourceScroll.getScrollX();
        if(selected.getLeft()<x)x=selected.getLeft();
        else if(selected.getRight()>x+sourceScroll.getWidth())x=selected.getRight()-sourceScroll.getWidth();
        sourceScroll.scrollTo(x,0);
    }
    private void refreshSources() {
        List<TaskSource> sources;
        boolean present;
        if (all == loadedRows && orderedSources != null) {
            sources = new ArrayList<>(orderedSources);
            present = this.sources.containsKey(selectedSource);
        } else {
            Map<String, Long> latest = new HashMap<>(this.sources);
            Map<String, String> names = new HashMap<>(), avatars = new HashMap<>();
            for (ChatStore.FileTask item : all) {
                String key = item.guestFile != null ? "guest" : "peer:" + item.peer;
                latest.merge(key, Math.max(0, item.message.time), Math::max);
                ChatStore.Conversation contact = host.conversation(item.peer);
                if (contact == null) continue;
                names.put(item.peer, contact.displayName());
                avatars.put(item.peer, contact.peer.avatar);
            }
            sources = TaskSource.sorted(latest, names, avatars);
            present = latest.containsKey(selectedSource);
        }
        if (!selectedSource.isEmpty() && !present) sources.add(0, source(selectedSource, 0));
        sources.add(0,new TaskSource("",I18n.t("全部"),null,0));
        StringBuilder signature=new StringBuilder(selectedSource);
        for(TaskSource item:sources)signature.append('\0').append(item.key).append('\0').append(item.name).append('\0').append(item.avatar);
        String value=signature.toString();
        if(value.equals(sourceSignature))return;
        sourceSignature=value;
        sourceItems.removeAllViews();
        for(TaskSource item:sources) {
            boolean chosen=item.key.equals(selectedSource);
            String label = item.key.isEmpty() ? I18n.t("全部")
                    : item.key.equals("guest") ? I18n.t("浏览器访客") : item.name;
            LinearLayout pick=host.column();
            pick.setGravity(Gravity.CENTER_HORIZONTAL);
            pick.setPadding(host.dp(2),0,host.dp(2),0);
            pick.setTag("task-source:"+item.key);
            pick.setSelected(chosen);
            pick.setFocusable(true);
            pick.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            pick.setContentDescription(label+"，"+I18n.t(chosen?"已选中":"未选中"));
            FrameLayout circle=new FrameLayout(host);
            GradientDrawable ring=host.shape(host.PALE,99);
            ring.setStroke(host.dp(2),chosen?host.BLUE:Color.TRANSPARENT);
            circle.setBackground(ring);
            circle.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            if(item.key.isEmpty()||item.key.equals("guest")) {
                ImageView icon=new ImageView(host);
                icon.setPadding(host.dp(8),host.dp(8),host.dp(8),host.dp(8));
                icon.setImageDrawable(new MenuIcon(host,item.key.isEmpty()?"传输任务":"临时浏览器传输",chosen?host.BLUE:host.MUTED));
                circle.addView(icon,new FrameLayout.LayoutParams(host.dp(40),host.dp(40),Gravity.CENTER));
            } else {
                TextView avatar=host.text("",18,Color.WHITE);
                avatar.setBackground(new AvatarDrawable(host,item.key.substring(5),false,0,host.SURFACE,
                        host.ONLINE,item.avatar));
                circle.addView(avatar,new FrameLayout.LayoutParams(host.dp(40),host.dp(40),Gravity.CENTER));
            }
            pick.addView(circle,new LinearLayout.LayoutParams(host.dp(44),host.dp(44)));
            TextView name=host.text(label,12,chosen?host.BLUE:host.MUTED);
            name.setSingleLine();
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            name.setGravity(Gravity.CENTER);
            name.setIncludeFontPadding(false);
            name.setPadding(0,host.dp(1),0,0);
            name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            pick.addView(name,new LinearLayout.LayoutParams(-1,-2));
            int preferred = (int) Math.ceil(name.getPaint().measureText(label)) + host.dp(8);
            int width = Math.max(host.dp(68), Math.min(host.dp(120), preferred));
            sourceItems.addView(pick, new LinearLayout.LayoutParams(width, -2));
            pick.setOnClickListener(v->{if(!selectedSource.equals(item.key)){selectedSource=item.key;resetPage();}});
        }
        sourceItems.post(()->{if(host.taskAdapter==this&&dialog.isShowing())showSelectedSource();});
    }
    private TaskSource source(String key,long time) {
        if(key.equals("guest"))return new TaskSource(key,I18n.t("浏览器访客"),null,time);
        ChatStore.Conversation contact=host.conversation(key.substring(5));
        return new TaskSource(key,contact==null?I18n.t("已移除的设备"):contact.displayName(),
                contact==null?null:Protocol.normalizeAvatar(contact.peer.avatar),time);
    }
    void refresh() {
        refreshScheduled=false;
        clockHandler.removeCallbacks(deferredRefresh);
        refreshSources();
        long now=clock.getAsLong();
        TaskPageQuery selection = selection();
        String query = selection.search;
        List<ChatStore.FileTask> next=new ArrayList<>();
        int completed=0;
        double total=0,done=0;
        StringBuilder content=new StringBuilder(I18n.language()).append('\0');
        for(ChatStore.FileTask item:all){String source=item.guestFile!=null?"guest":"peer:"+item.peer;
            if(!selectedSource.isEmpty()&&!selectedSource.equals(source))continue;
            String state=host.taskState(item);
            ChatStore.Conversation contact=host.conversation(item.peer);
            String rawName=item.guestFile!=null?"浏览器访客":contact==null?"已移除的设备":contact.displayName();
            String name=item.guestFile!=null?I18n.t("浏览器访客"):contact==null?I18n.t("已移除的设备"):contact.displayName();
            if ((!selection.matchesText(item, name) && !selection.matchesText(item, rawName))
                    || !selection.matchesState(state)) continue;
            next.add(item);
            if (MediaPreview.supported(item.file.name)) {
                content.append(TaskThumbnails.origin(host, item)).append('\0');
            }
            if(MainActivity.taskComplete(state))completed++;
            ChatService.FileProgress p=host.taskProgress(item);
            int percent=MainActivity.taskComplete(state)?100:state.equals("本机文件已删除")?0:p==null?0:p.percent;
            total+=item.file.size;
            done+=item.file.size*percent/100.0;
            content.append(item.peer).append('\0').append(item.message.number).append('\0').append(item.message.outgoing).append('\0').append(item.file.id).append('\0')
                .append(item.file.name).append('\0').append(item.file.size).append('\0').append(name).append('\0').append(time(item,
                        now)).append('\0').append(state).append('\0').append(percent).append('\0')
                .append(host.taskLabel(item,state,
                        p)).append('\0').append(item.guestFile==null?"":item.guestFile.getAbsolutePath()).append('\0')
                .append(host.taskQuickActions(item,state,p,contact)).append('\0');
        }
        String signature=content.toString();int queued=host.service==null?0:host.service.queuedTransfers();
        boolean paged = page > 0 || more;
        String batch = host.service == null ? "" : host.service.transfers.resumed.summary();
        String totals = next.size() == 1 ? I18n.tf("1 个文件 · {0} 个已完成", completed)
                : I18n.tf("{0} 个文件 · {1} 个已完成", next.size(), completed);
        String summary = (paged ? I18n.tf("第 {0} 页 · ", page + 1) : "")
                + totals
                + (total > 0 ? (paged ? "\n" : " · ") + MainActivity.size((long) done) + " / " + MainActivity.size((long) total) : "")
                + (queued > 0 ? "\n" + I18n.tf("另有 {0} 项文件操作排队中", queued) : "")
                + (batch.isEmpty() ? "" : "\n" + batch);
        boolean rowsChanged=!signature.equals(contentSignature),summaryChanged=!summary.equals(summaryText);
        items=next;
        // 其他页勾选的任务也会收到进度，当前页没有变化时仍需更新操作栏。
        selected.reconcile();
        updateQuickRetryBadge();
        String emptyText=!query.isEmpty()?I18n.t("没有匹配的文件或设备"):!selectedSource.isEmpty()||
                filter!=0?I18n.t("当前筛选下没有传输任务"):I18n.t("暂无传输任务\n收到或发送的文件会显示在这里");
        if(empty!=null&&!emptyText.contentEquals(empty.getText()))empty.setText(emptyText);
        if(!rowsChanged&&!summaryChanged)return;
        contentSignature=signature;summaryText=summary;
        if(summaryChanged&&!summary.contentEquals(count.getText()))count.setText(summary);
        if(rowsChanged)notifyDataSetChanged();
    }

    int failedCount(List<ChatStore.FileTask> rows, boolean allPages) {
        Set<String> others = allPages ? Collections.emptySet() : otherPageFailures;
        Set<String> failures = new HashSet<>();
        for (ChatStore.FileTask item : rows) {
            String key = TransferBatchActions.failedKey(item, host.taskProgress(item));
            if (key != null && !others.contains(key)) failures.add(key);
        }
        return failures.size() + others.size();
    }

    void updateQuickRetryBadge() {
        if (quickRetryFailed == null) return;
        int failedCount = failedCount(items, false);
        boolean show = failedCount > 0 && !selected.active();
        quickRetryFailed.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            String label = I18n.tf("重试失败 ({0})", failedCount);
            if (!label.contentEquals(quickRetryFailed.getText())) quickRetryFailed.setText(label);
        }
    }
    public int getCount(){return items.size();}
    public Object getItem(int position){return items.get(position);}
    public long getItemId(int position){return position;}
    public View getView(int position,View old,ViewGroup parent) {
        ChatStore.FileTask item=items.get(position);LinearLayout box;
        if(old==null){
            box=host.column();
            LinearLayout mainRow=host.row();mainRow.setTag("task-main");
            mainRow.setGravity(Gravity.CENTER_VERTICAL);
            box.addView(mainRow,new LinearLayout.LayoutParams(-1,-2));
            ImageView icon = thumbnails.createIcon();
            mainRow.addView(icon,new LinearLayout.LayoutParams(host.dp(38),host.dp(38)));
            LinearLayout info=host.column();info.setTag("task-info");
            LinearLayout.LayoutParams ip=new LinearLayout.LayoutParams(0,-2,1);ip.leftMargin=host.dp(10);
            mainRow.addView(info,ip);
            TextView name = host.text("", 15, host.INK);
            name.setTag("task-name");
            name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            name.setSingleLine();
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            name.setGravity(Gravity.CENTER_VERTICAL);
            info.addView(name,new LinearLayout.LayoutParams(-1,-2));
            TextView meta = host.text("", 12, host.MUTED);
            // 长设备名后还有文件大小和日期，限行会优先截掉这两项。
            meta.setTag("task-meta");
            meta.setPadding(0, host.dp(4), 0, 0);
            info.addView(meta,new LinearLayout.LayoutParams(-1,-2));
            TextView status=host.text("",12,host.MUTED);
            status.setTag("task-status");
            status.setPadding(0, host.dp(3), 0, 0);
            info.addView(status,new LinearLayout.LayoutParams(-1,-2));
            LinearLayout actions = host.row();
            actions.setTag("task-actions");
            actions.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams ap=new LinearLayout.LayoutParams(-2,-2);ap.leftMargin=host.dp(8);
            mainRow.addView(actions,ap);
            selected.addCheck(mainRow);
            ProgressBar bar=new ProgressBar(host,null,android.R.attr.progressBarStyleHorizontal);
            bar.setTag("task-progress");
            bar.setMax(100);
            bar.setProgressTintList(android.content.res.ColorStateList.valueOf(host.BLUE));
            bar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(host.LINE));
            LinearLayout.LayoutParams bp=new LinearLayout.LayoutParams(-1,host.dp(3));
            bp.leftMargin=host.dp(48);
            bp.topMargin=host.dp(7);
            box.addView(bar,bp);
        }else box=(LinearLayout)old;
        ChatStore.Conversation contact=host.conversation(item.peer);
        String state=host.taskState(item);
        ChatService.FileProgress p=host.taskProgress(item);
        String time=time(item,clock.getAsLong());
        TextView nameView=box.findViewWithTag("task-name");
        nameView.setText(item.file.name);
        TaskThumbnails.Icon icon = box.findViewWithTag("task-icon");
        int percent=MainActivity.taskComplete(state)?100:state.equals("本机文件已删除")||p==null?0:p.percent;
        icon.bind(item, state, percent);
        String peerName = item.guestFile != null
                ? I18n.t("浏览器访客")
                : contact == null ? I18n.t("已移除的设备") : contact.displayName();
        String metaText = I18n.tf(item.message.outgoing ? "发送给 {0}" : "来自 {0}", peerName)
                + " · " + MainActivity.size(item.file.size)
                + (time.isEmpty() ? "" : " · " + time);
        ((TextView) box.findViewWithTag("task-meta")).setText(metaText);
        String label=host.taskLabel(item,state,p);
        TextView status=box.findViewWithTag("task-status");
        status.setText(label);
        boolean failed=state.contains("失败")||state.contains("拒绝")||state.contains("取消")||state.contains("改变")||state.equals("本机文件已删除");
        int color = failed ? host.taskButtonInk(true) : host.MUTED;
        if (MainActivity.taskActive(state)) color = host.BLUE;
        if (MainActivity.taskComplete(state)) {
            color = MainActivity.blendColor(host.ONLINE, host.INK, host.isDarkTheme() ? .90f : .70f);
            if (item.sourceState == ReceivedStorage.SourceState.MISSING
                    || item.sourceState == ReceivedStorage.SourceState.UNAVAILABLE) color = host.MUTED;
        }
        status.setTextColor(color);
        ProgressBar bar=box.findViewWithTag("task-progress");
        bar.setProgress(percent);
        boolean showProgress = !MainActivity.taskEnded(state) && (percent > 0 || MainActivity.taskActive(state));
        bar.setVisibility(showProgress ? View.VISIBLE : View.GONE);
        LinearLayout actions=box.findViewWithTag("task-actions");ChatService source=host.service;
        List<String> labels = selected.active() ? Collections.emptyList() : host.taskQuickActions(item, state, p, contact);
        String key = TaskPageQuery.taskKey(item);
        for (int index = labels.size(); index < actions.getChildCount(); index++) {
            View unused = actions.getChildAt(index);
            unused.setVisibility(View.GONE);
            unused.setTag(null);
            unused.setOnClickListener(null);
        }
        for (int index = 0; index < labels.size(); index++) {
            String action = labels.get(index);
            String kind = MenuIcon.iconFor(action);
            boolean danger = "close".equals(kind);
            int ink = host.taskButtonInk(danger);
            IconButton button;
            if (index < actions.getChildCount()) {
                button = (IconButton) actions.getChildAt(index);
                button.setIcon(kind, ink);
            } else {
                button = new IconButton(host, kind, action, ink);
                button.setFocusable(false);
                button.setFocusableInTouchMode(false);
                LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(host.dp(40), host.dp(40));
                if (index > 0) place.setMarginStart(host.dp(6));
                actions.addView(button, place);
            }
            button.setVisibility(View.VISIBLE);
            button.setTag(key);
            String displayAction = I18n.t(action);
            button.setContentDescription(displayAction);
            button.setTooltipText(displayAction);
            button.setBackground(new InsetDrawable(host.taskButtonBackground(danger), host.dp(3)));
            button.setOnClickListener(v->{
                if (host.service != source || selected.active()) return;
                int request=++openRequest;
                switch(action) {
                    case "暂停":case "暂停排队":source.pauseFile(item.peer,item.message.number,item.file.id);break;
                    case "取消":host.requestCancelFile(item);break;
                    case "接收":case "继续接收":source.receive(contact.peer,item.message.number,item.file);break;
                    case "拒绝":host.requestRejectFile(contact.peer,item.message.number,item.file);break;
                    case "打开":openFileAsync(item,source,button,key,request);break;
                    case "取消发送":host.requestCancelOutgoingTask(item);break;
                }
            });
        }
        actions.setVisibility(labels.isEmpty()?View.GONE:View.VISIBLE);
        selected.bind(box, key, item.file.name + "，" + label);
        return box;
    }
    private void openFileAsync(ChatStore.FileTask item, ChatService source, IconButton button,
            String key, int request) {
        CompletableFuture.supplyAsync(()->{
            File local=item.guestFile!=null?item.guestFile:source.receivedFile(item.peer,item.message.number,item.file);
            if(local.isFile())return ReceivedFileProvider.uri(host,local,item.file.name);
            ReceivedStorage storage=new ReceivedStorage(host.getApplicationContext());
            Uri uri=storage.existingSaved(local);
            if(uri==null&&storage.saved(local)!=null)throw new SecurityException(ReceivedStorage.UNAVAILABLE);
            return uri;
        }).whenComplete((uri,error)->host.runOnUiThread(()->{
            if(openRequest!=request||host.service!=source||host.taskAdapter!=this||!host.resumed||!dialog.isShowing()||host.isDestroyed())return;
            if (selected.active() || !button.isShown() || !key.equals(button.getTag())
                    || !I18n.t("打开").contentEquals(button.getContentDescription())) return;
            if(error!=null){
                Throwable cause=error.getCause()==null?error:error.getCause();
                host.loadTaskRows();
                host.error(cause instanceof SecurityException?ReceivedStorage.UNAVAILABLE:"无法检查已接收文件："+cause.getMessage());
            } else if (uri == null) {
                host.loadTaskRows();
                host.error("本机文件已删除");
            } else host.openFile(uri,item.file.name,false);
        }));
    }
}
