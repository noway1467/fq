package org.feiqlight.android;

import android.graphics.Color;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class ConversationAdapter extends BaseAdapter {
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("HH:mm",Locale.CHINA),
            DATE=DateTimeFormatter.ofPattern("M/d",Locale.CHINA),YEAR_DATE=DateTimeFormatter.ofPattern("yyyy/M/d",Locale.CHINA);
    private static final String[] WEEK={"周一","周二","周三","周四","周五","周六","周日"};
    private final MainActivity host;
    final List<ChatStore.Conversation> items=new ArrayList<>();
    ConversationAdapter(MainActivity host) { this.host=host; }
    void refresh() {
        items.clear();
        String query=host.search==null?"":host.search.getText().toString().toLowerCase(Locale.ROOT);
        host.empty.setText(I18n.t(query.isEmpty() ? "暂无会话" : "没有结果"));
        if(host.service!=null) {
            for(ChatStore.Conversation c:host.service.conversations()) {
                String searchable=c.displayName()+" "+c.peer.name+" "+c.peer.id()+" "+c.preview;
                if(searchable.toLowerCase(Locale.ROOT).contains(query)) items.add(c);
            }
        }
        notifyDataSetChanged();
    }
    @Override public int getCount() { return items.size(); }
    @Override public Object getItem(int p) { return items.get(p); }
    @Override public long getItemId(int p) { return p; }
    static String rowTime(long millis,LocalDate today,ZoneId zone) {
        if(millis==0)return "";
        ZonedDateTime time=Instant.ofEpochMilli(millis).atZone(zone);
        LocalDate day=time.toLocalDate();
        if(day.equals(today))return TIME.format(time);
        if(day.equals(today.minusDays(1)))return I18n.t("昨天");
        if(day.isAfter(today.minusDays(7)))return I18n.t(WEEK[day.getDayOfWeek().getValue()-1]);
        return (day.getYear()==today.getYear()?DATE:YEAR_DATE).format(day);
    }
    private final class ViewHolder {
        final LinearLayout row=host.row(),right=host.column();
        final TextView avatar=host.text("",21,Color.WHITE),name=host.text("",16,host.INK),preview=host.text("",14,host.MUTED),
                time=host.text("",11,host.MUTED),badge=host.text("",11,Color.WHITE);
        final MenuIcon pin=new MenuIcon(host,"置顶会话",host.MUTED);
        ViewHolder() {
            row.setPadding(host.dp(10),host.dp(5),host.dp(16),host.dp(5));
            row.setMinimumHeight(host.dp(82));
            // 禁止按文字基线预先测量加权中栏，先给右侧完整时间留出宽度。
            row.setBaselineAligned(false);
            avatar.setGravity(Gravity.CENTER);
            row.addView(avatar,new LinearLayout.LayoutParams(host.dp(68),host.dp(68)));
            LinearLayout center=host.column();
            LinearLayout.LayoutParams centerParams=host.weight();
            centerParams.leftMargin=host.dp(8);
            row.addView(center,centerParams);
            name.setTypeface(null,Typeface.BOLD); name.setSingleLine();
            pin.setBounds(0,0,host.dp(17),host.dp(17));
            center.addView(name);
            preview.setSingleLine();
            preview.setEllipsize(TextUtils.TruncateAt.END);
            preview.setPadding(0,host.dp(5),0,0);
            center.addView(preview);
            right.setGravity(Gravity.END);
            LinearLayout.LayoutParams rightParams=new LinearLayout.LayoutParams(-2,-2);
            rightParams.leftMargin=host.dp(8);
            row.addView(right,rightParams);
            time.setSingleLine();
            right.addView(time);
            badge.setGravity(Gravity.CENTER);
            badge.setBackground(host.shape(host.BLUE,14));
            LinearLayout.LayoutParams badgeParams=new LinearLayout.LayoutParams(host.dp(28),host.dp(23));
            badgeParams.topMargin=host.dp(7);
            badge.setLayoutParams(badgeParams);
            row.setTag(this);
        }
    }
    @Override public View getView(int position,View convert,ViewGroup parent) {
        ViewHolder holder=convert==null?new ViewHolder():(ViewHolder)convert.getTag();
        ChatStore.Conversation item=items.get(position);
        String title=item.displayName();
        host.bindAvatar(holder.avatar,item.peer.id(),title,item.peer.online,item.peer.avatar);
        holder.name.setEllipsize(item.duplicateName?TextUtils.TruncateAt.MIDDLE:TextUtils.TruncateAt.END);
        if(item.duplicateName) {
            SpannableString caption=new SpannableString(title);
            int start=caption.length()-item.nameSuffix().length();
            caption.setSpan(new android.text.style.ForegroundColorSpan(host.MUTED),start,caption.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            caption.setSpan(new android.text.style.RelativeSizeSpan(.8f),start,caption.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            holder.name.setText(caption);
        } else holder.name.setText(title);
        holder.name.setCompoundDrawables(item.pinned?holder.pin:null,null,null,null);
        holder.name.setCompoundDrawablePadding(item.pinned?host.dp(4):0);
        holder.name.setContentDescription(item.pinned?I18n.t("已置顶，")+title:title);
        holder.preview.setText(item.preview.isEmpty()
                ? I18n.t(item.peer.online ? "在线 · " : "离线 · ") + item.peer.endpoint.getAddress().getHostAddress()
                : I18n.preview(MessageText.normalizeLineBreaks(item.preview).replace('\n', ' ')));
        ZoneId zone=ZoneId.systemDefault();
        holder.time.setText(rowTime(item.time,LocalDate.now(zone),zone));
        holder.badge.setText(item.unread<=0?"":item.unread>99?"99+":Integer.toString(item.unread));
        holder.badge.setVisibility(item.unread>0?View.VISIBLE:View.GONE);
        if(item.unread>0 && holder.badge.getParent()==null)holder.right.addView(holder.badge);
        else if(item.unread<=0 && holder.badge.getParent()!=null)holder.right.removeView(holder.badge);
        ListView list=parent instanceof ListView?(ListView)parent:null;
        holder.row.setSelected(list!=null && list.getSelectedItemPosition()==position);
        holder.row.setActivated(list!=null && list.isItemChecked(position));
        return holder.row;
    }
}
