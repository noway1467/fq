package org.feiqlight.android;

import android.os.Handler;
import android.os.Looper;
import android.text.*;
import android.text.style.BackgroundColorSpan;
import android.view.*;
import android.widget.*;
import java.util.*;

final class GlobalSearchPanel extends LinearLayout {
    private final MainActivity host;
    private final TextView heading;
    private final ListView list;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private final List<ChatStore.Conversation> contacts=new ArrayList<>();
    private final List<CharSequence> summaries=new ArrayList<>();
    private final BaseAdapter adapter;
    private String query="";
    private long revision;
    private final Runnable search=this::load;
    GlobalSearchPanel(MainActivity host) {
        super(host);this.host=host;setOrientation(VERTICAL);setVisibility(GONE);
        heading=host.text(I18n.t("聊天记录"),12,host.MUTED);heading.setPadding(host.dp(16),host.dp(5),0,host.dp(5));addView(heading);
        list=new ListView(host);list.setDivider(null);list.setContentDescription(I18n.t("全局聊天记录搜索"));addView(list,new LinearLayout.LayoutParams(-1,0,1));
        adapter=new BaseAdapter(){
            public int getCount(){return contacts.size();}public Object getItem(int position){return contacts.get(position);}public long getItemId(int position){return position;}
            public View getView(int position,View recycled,ViewGroup parent){
                LinearLayout row;
                if(recycled==null){row=host.column();row.setPadding(host.dp(16),host.dp(10),host.dp(16),host.dp(10));TextView title=host.text("",15,host.INK),preview=host.text("",13,host.INK);title.setSingleLine();preview.setMaxLines(2);preview.setEllipsize(TextUtils.TruncateAt.END);row.addView(title);row.addView(preview);}
                else row=(LinearLayout)recycled;
                ((TextView)row.getChildAt(0)).setText(contacts.get(position).displayName());((TextView)row.getChildAt(1)).setText(summaries.get(position));return row;
            }
        };list.setAdapter(adapter);
        list.setOnItemClickListener((parent,view,position,id)->{if(position>=contacts.size()||host.service==null)return;ChatStore.Conversation target=contacts.get(position);
            if(host.service.conversations().stream().anyMatch(c->c.peer.id().equals(target.peer.id())))host.showHistory(target,query);});
    }
    void queryChanged(String value) {
        revision++;handler.removeCallbacks(search);query=value.trim();contacts.clear();summaries.clear();adapter.notifyDataSetChanged();
        setVisibility(query.isEmpty()?GONE:VISIBLE);
        if(!query.isEmpty()){heading.setText(I18n.t("聊天记录 · 搜索中…"));handler.postDelayed(search,150);}
    }
    private void load() {
        ChatService source=host.service;if(source==null){heading.setText(I18n.t("请先连接后搜索历史"));return;}
        long request=revision;String expected=query;
        source.searchGlobal(expected,()->request==revision&&source==host.service,rows->{
            Map<String,ChatStore.Conversation> known=new HashMap<>();for(ChatStore.Conversation c:source.conversations())known.put(c.peer.id(),c);
            for(ChatStore.GlobalMatch row:rows){ChatStore.Conversation contact=known.get(row.peer);if(contact==null)continue;contacts.add(contact);
                String content=I18n.tf("{0} 条匹配", row.count)+" · "+ChatService.replySummary(row.latest);SpannableString summary=new SpannableString(content);
                for(int at=0;at<=content.length()-expected.length();at++) {
                    if(!content.regionMatches(true,at,expected,0,expected.length()))continue;
                    summary.setSpan(new BackgroundColorSpan(host.PALE),at,at+expected.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    at+=expected.length()-1;
                }
                summaries.add(summary);
            }
            heading.setText(contacts.isEmpty()?I18n.t("没有匹配的聊天记录"):I18n.t("聊天记录")+" · "+I18n.tf("{0} 个会话", contacts.size()));adapter.notifyDataSetChanged();
        }, error -> heading.setText(I18n.dynamic(error)));
    }
    @Override protected void onDetachedFromWindow(){revision++;handler.removeCallbacks(search);super.onDetachedFromWindow();}
}
