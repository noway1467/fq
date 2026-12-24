package org.feiqlight.android;

import android.app.Dialog;
import android.content.*;
import android.net.Uri;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.function.Consumer;
import org.feiqlight.android.core.*;

final class ConversationBrowser extends Dialog {
    private final MainActivity host;
    private final ChatService service;
    private final ChatStore.Conversation conversation;
    private final Consumer<LanNode.Message> locate;
    private final TextView status;
    private final GridView grid;
    private final ListView list;
    private final Button previous, next, last;
    private final List<Button> categoryButtons=new ArrayList<>();
    private final Set<FrameLayout> previewOwners=new HashSet<>();
    private final List<Entry> entries=new ArrayList<>();
    private final MediaPreview media;
    private final BaseAdapter adapter;
    private int category=1,page=1,pages;
    private long revision;
    private boolean closed;
    private final LinearLayout frame;
    private String query="";
    private static final class Entry {
        LanNode.Message message;Protocol.Attachment file;Uri uri;String link,title,detail;
    }
    ConversationBrowser(MainActivity host,ChatStore.Conversation conversation,Consumer<LanNode.Message> locate) {
        this(host,conversation,locate,false);
    }
    ConversationBrowser(MainActivity host,ChatStore.Conversation conversation,Consumer<LanNode.Message> locate,boolean embedded) {
        super(host);this.host=host;this.service=host.service;this.conversation=conversation;this.locate=locate;media=new MediaPreview(host);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        frame=host.column();frame.setPadding(embedded?0:host.dp(12),embedded?0:host.dp(12),embedded?0:host.dp(12),host.dp(8));frame.setBackgroundColor(host.SURFACE);
        LinearLayout heading=host.row();heading.setGravity(Gravity.CENTER_VERTICAL);
        TextView title=host.text(I18n.t("媒体、文件与链接"),18,host.INK);title.setSingleLine();title.setEllipsize(TextUtils.TruncateAt.END);heading.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        IconButton close=new IconButton(host,"close","关闭媒体浏览",host.MUTED);close.setOnClickListener(v->dismiss());
        LinearLayout.LayoutParams closeParams=new LinearLayout.LayoutParams(host.dp(48),host.dp(48));closeParams.leftMargin=host.dp(12);heading.addView(close,closeParams);
        LinearLayout.LayoutParams headingParams=new LinearLayout.LayoutParams(-1,-2);headingParams.bottomMargin=host.dp(12);frame.addView(heading,headingParams);
        LinearLayout tabs=host.row();String[] labels={"图片/视频","文件","链接"};
        for(int i=0;i<labels.length;i++){
            int chosen=i+1;Button tab=host.button(I18n.t(labels[i]),i==0);tab.setMinWidth(0);tab.setMinimumWidth(0);tab.setTextSize(14);tab.setPadding(host.dp(6),host.dp(8),host.dp(6),host.dp(8));tab.setSingleLine();tab.setAutoSizeTextTypeUniformWithConfiguration(12,14,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            tab.setMinHeight(0);tab.setMinimumHeight(0);tab.setPadding(host.dp(6),0,host.dp(6),0);
            LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(0,host.dp(38),1);if(i>0)slot.leftMargin=host.dp(8);
            tabs.addView(tab,slot);categoryButtons.add(tab);tab.setOnClickListener(v->{category=chosen;page=1;load();});
        }
        frame.addView(tabs);status=host.text(I18n.t("正在读取…"),12,host.MUTED);status.setPadding(0,host.dp(8),0,host.dp(8));frame.addView(status);
        android.widget.FrameLayout content=new android.widget.FrameLayout(host);frame.addView(content,new LinearLayout.LayoutParams(-1,0,1));
        grid=new GridView(host);grid.setNumColumns(2);grid.setHorizontalSpacing(host.dp(8));grid.setVerticalSpacing(host.dp(8));
        list=new ListView(host);list.setDivider(null);
        FrameLayout gridWrap = new FrameLayout(host);
        gridWrap.addView(grid, new FrameLayout.LayoutParams(-1, -1));
        FastScrollRail.attachList(host, gridWrap, grid, null, null);
        FrameLayout listWrap = new FrameLayout(host);
        listWrap.addView(list, new FrameLayout.LayoutParams(-1, -1));
        FastScrollRail.attachList(host, listWrap, list, null, null);
        content.addView(gridWrap, new FrameLayout.LayoutParams(-1, -1));
        content.addView(listWrap, new FrameLayout.LayoutParams(-1, -1));
        adapter=new BaseAdapter(){
            public int getCount(){return entries.size();}public Object getItem(int position){return entries.get(position);}public long getItemId(int position){return position;}
            public View getView(int position,View recycled,ViewGroup parent){
                LinearLayout row;
                if(recycled instanceof LinearLayout)row=(LinearLayout)recycled;
                else {row=host.column();row.setPadding(host.dp(8),host.dp(8),host.dp(8),host.dp(8));row.setBackgroundColor(host.PALE);FrameLayout preview=new FrameLayout(host);row.addView(preview,new LinearLayout.LayoutParams(-1,host.dp(112)));TextView name=host.text("",14,host.INK),detail=host.text("",12,host.MUTED);name.setMaxLines(2);name.setEllipsize(TextUtils.TruncateAt.END);row.addView(name);row.addView(detail);}
                Entry entry=entries.get(position);FrameLayout preview=(FrameLayout)row.getChildAt(0);
                if(row.getTag()!=entry){releasePreview(row);preview.setVisibility(category==1?View.VISIBLE:View.GONE);
                    if(category==1&&entry.uri!=null&&previewOwners.size()<24){int width=Math.max(host.dp(100),(host.getResources().getDisplayMetrics().widthPixels-host.dp(64))/2);
                        previewOwners.add(preview);preview.addView(media.thumbnail(entry.uri,entry.file.name,width,()->actions(entry),()->actions(entry)),new FrameLayout.LayoutParams(-1,-1));}
                    else if(category==1){TextView placeholder=host.text(I18n.t(entry.uri==null?"尚未保存\n点击定位消息":"点击查看媒体"),12,host.MUTED);placeholder.setGravity(Gravity.CENTER);preview.addView(placeholder,new FrameLayout.LayoutParams(-1,-1));}
                    ((TextView)row.getChildAt(1)).setText(entry.title);((TextView)row.getChildAt(2)).setText(entry.detail);row.setTag(entry);
                }
                row.setOnClickListener(v->actions(entry));return row;
            }
        };grid.setAdapter(adapter);list.setAdapter(adapter);grid.setRecyclerListener(this::releasePreview);list.setRecyclerListener(this::releasePreview);
        LinearLayout navigation = host.row();
        previous = HistorySearchUi.pageButton(host, "上一页", false);
        next = HistorySearchUi.pageButton(host, "下一页", false);
        last = HistorySearchUi.pageButton(host, "末页", false);
        Button refresh = HistorySearchUi.pageButton(host, "刷新", false);
        for (Button action : new Button[] {previous, refresh, next, last}) {
            LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(0, host.dp(38), 1);
            if (action != previous) slot.leftMargin = host.dp(8);
            navigation.addView(action, slot);
        }
        LinearLayout.LayoutParams navigationParams=new LinearLayout.LayoutParams(-1,-2);navigationParams.topMargin=host.dp(12);frame.addView(navigation,navigationParams);
        previous.setOnClickListener(v -> goTo(page - 1));
        next.setOnClickListener(v -> goTo(page + 1));
        last.setOnClickListener(v -> goTo(pages));
        refresh.setOnClickListener(v -> load());
        if(embedded){heading.setVisibility(View.GONE);tabs.setVisibility(View.GONE);}else setContentView(frame);
        setOnDismissListener(d->closeContent());
        if(getWindow()!=null){getWindow().setGravity(Gravity.BOTTOM);getWindow().setBackgroundDrawableResource(android.R.color.transparent);}
    }
    @Override public void show(){super.show();if(getWindow()!=null)getWindow().setLayout(-1,(int)(host.getResources().getDisplayMetrics().heightPixels*.92f));load();}
    View content(){return frame;}
    void select(int category,String query){this.category=category;this.query=query;page=1;load();}
    void deactivate() {
        revision++;
        clearPreviews();
        entries.clear();
        adapter.notifyDataSetChanged();
        updateNavigation(0);
    }
    void closeContent(){if(closed)return;closed=true;deactivate();media.close();}
    private void goTo(int wanted) {
        if (wanted < 1 || wanted > pages || wanted == page) return;
        page = wanted;
        load();
    }

    private void updateNavigation(int total) {
        pages = total;
        previous.setEnabled(total > 0 && page > 1);
        next.setEnabled(page < total);
        last.setEnabled(page < total);
        for (Button button : new Button[] {previous, next, last}) {
            button.setAlpha(button.isEnabled() ? 1f : .4f);
        }
    }

    private void load(){
        deactivate();
        long request = revision;
        int wantedCategory = category;
        status.setText(I18n.t("正在读取…"));
        for(int i=0;i<categoryButtons.size();i++){Button tab=categoryButtons.get(i);host.styleButton(tab,tab.getText().toString(),i+1==category);tab.setPadding(host.dp(6),0,host.dp(6),0);tab.setTextSize(14);tab.setMinHeight(0);tab.setMinimumHeight(0);tab.setSelected(i+1==category);}
        grid.setVisibility(category == 1 ? View.VISIBLE : View.GONE);
        list.setVisibility(category == 1 ? View.GONE : View.VISIBLE);
        ((View) grid.getParent()).setVisibility(category == 1 ? View.VISIBLE : View.GONE);
        ((View) list.getParent()).setVisibility(category == 1 ? View.GONE : View.VISIBLE);
        service.browseHistory(conversation.peer.id(),category,page,()->!closed&&revision==request&&host.service==service,found->{
            List<LanNode.Message> rows=new ArrayList<>(found.history.rows);Collections.reverse(rows);
            for(LanNode.Message message:rows){
                if(wantedCategory==3){for(MessageLinks.Link link:MessageLinks.find(message.text)){Entry entry=new Entry();entry.message=message;entry.link=link.url;entry.title=Uri.parse(link.url).getHost();entry.detail=ChatService.replySummary(message);entries.add(entry);}}
                else for(Protocol.Attachment file:message.files){if(wantedCategory==1&&!MediaPreview.supported(file.name))continue;Entry entry=new Entry();entry.message=message;entry.file=file;entry.title=file.name;
                    String key=ChatService.fileKey(conversation.peer.id(),message.number,file.id,message.outgoing);entry.uri=found.snapshot.files.get(key);ChatService.FileProgress progress=found.snapshot.progress.get(key);
                    String stateText = entry.uri != null ? I18n.t("本机可用")
                            : found.snapshot.unavailable.contains(key) ? I18n.t("本机文件不可用")
                            : I18n.dynamic(progress == null ? message.state : progress.state);
                    entry.detail = I18n.t(message.outgoing ? "发送" : "接收") + " · "
                            + MainActivity.size(file.size) + " · " + stateText;
                    entries.add(entry);
                }
            }
            page = found.history.number;
            updateNavigation(found.history.index.pageCount());
            status.setText(entries.isEmpty() ? I18n.t("此分类暂无记录")
                    : I18n.tf("{0} 条消息", found.history.index.total) + " · " + I18n.tf("第 {0} / {1} 页", page, pages));
            adapter.notifyDataSetChanged();
            grid.setSelection(0);
            list.setSelection(0);
        }, error -> status.setText(I18n.dynamic(error)), query);
    }
    private void releasePreview(View view){
        if(!(view instanceof LinearLayout))return;
        LinearLayout row=(LinearLayout)view;if(row.getChildCount()==0||!(row.getChildAt(0) instanceof FrameLayout))return;
        FrameLayout preview=(FrameLayout)row.getChildAt(0);previewOwners.remove(preview);
        for(int i=0;i<preview.getChildCount();i++)MediaPreview.releaseThumbnail(preview.getChildAt(i));
        preview.removeAllViews();row.setTag(null);
    }
    private void clearPreviews(){for(FrameLayout preview:new ArrayList<>(previewOwners))if(preview.getParent() instanceof View)releasePreview((View)preview.getParent());}
    private void actions(Entry entry){
        if(closed||!entries.contains(entry))return;
        List<String> labels=new ArrayList<>();if(entry.uri!=null)labels.add("打开文件");if(entry.link!=null){labels.add("打开链接");labels.add("复制链接");}labels.add("定位到原消息");
        String[] displayLabels = new String[labels.size()];
        for (int i = 0; i < labels.size(); i++) displayLabels[i] = I18n.t(labels.get(i));
        new android.app.AlertDialog.Builder(host).setTitle(entry.title).setItems(displayLabels,(dialog,which)->{
            String action=labels.get(which);
            if(action.equals("打开文件"))host.openFile(entry.uri,entry.file.name,false);
            else if(action.equals("打开链接")){try{host.startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(entry.link)).addCategory(Intent.CATEGORY_BROWSABLE));}catch(RuntimeException error){host.error("无法打开浏览器");}}
            else if(action.equals("复制链接")){android.content.ClipboardManager clipboard=host.getSystemService(android.content.ClipboardManager.class);if(clipboard!=null)clipboard.setPrimaryClip(ClipData.newPlainText("链接",entry.link));}
            else {dismiss();locate.accept(entry.message);}
        }).show();
    }
}
