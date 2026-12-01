package org.feiqlight.android;

import android.graphics.*;
import android.text.Selection;
import android.text.Spannable;
import android.text.Spanned;
import android.view.View;
import android.widget.*;
import java.lang.reflect.*;
import java.time.*;
import org.feiqlight.android.core.LanNode;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.robolectric.android.controller.ActivityController;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class) @Config(sdk=35)
public class GroupBViewsTest {
    private static Object field(Object value,String name)throws Exception {
        Field field=value.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(value);
    }
    @Test public void phoneCodeSelectionAndBadgeSurvivePolling()throws Exception {
        try(ActivityController<PhoneRemoteActivity> controller=Robolectric.buildActivity(PhoneRemoteActivity.class).setup()){
            PhoneRemoteActivity activity=controller.get();Method show=PhoneRemoteActivity.class.getDeclaredMethod("showStatus",boolean.class,String.class,String.class);show.setAccessible(true);
            TextView state=(TextView)field(activity,"state"),badge=(TextView)field(activity,"badge");Button copy=(Button)field(activity,"copyCode");
            show.invoke(activity,true,"","001234");assertEquals(View.VISIBLE,copy.getVisibility());assertEquals("连接码  001234",state.getText().toString());
            Spannable text=(Spannable)state.getText();Selection.setSelection(text,5,8);Object drawable=badge.getBackground();
            show.invoke(activity,true,"","001234");assertSame(text,state.getText());assertSame(drawable,badge.getBackground());assertEquals(5,state.getSelectionStart());assertEquals(8,state.getSelectionEnd());
            for(String status:new String[]{"准备中","等待已配对设备","１２３４５６","12345a",""}){
                show.invoke(activity,true,"",status);assertEquals(View.GONE,copy.getVisibility());assertEquals(status.isEmpty()?"等待连接":status,state.getText().toString());assertEquals(0f,state.getLetterSpacing(),0f);
            }
        }
    }
    @Test public void recycledConversationResetsAllRowState()throws Exception {
        android.app.Application app=RuntimeEnvironment.getApplication();
        app.getSharedPreferences("settings",0).edit().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).commit();
        org.robolectric.android.controller.ServiceController<ChatService> service=Robolectric.buildService(ChatService.class).create();
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(new android.content.ComponentName(app,ChatService.class),service.get().onBind(new android.content.Intent()));
        try(ActivityController<MainActivity> controller=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity host=controller.get();ConversationAdapter adapter=new ConversationAdapter(host);ListView list=new ListView(host);
            for(int index=0;index<2;index++){
                ChatStore.Conversation item=new ChatStore.Conversation();item.peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:31111"),"user"+index,"host","联系人"+index,"");
                item.peer.avatar="builtin:"+index;item.peer.online=index==0;item.duplicateName=item.pinned=index==0;item.unread=index==0?101:0;item.number=7;item.preview=index==0?"一\r\n二":"";adapter.items.add(item);
            }
            View row=adapter.getView(0,null,list);Object holder=row.getTag();TextView name=(TextView)field(holder,"name"),badge=(TextView)field(holder,"badge"),avatar=(TextView)field(holder,"avatar");
            assertNotNull(name.getCompoundDrawables()[0]);assertTrue(name.getText() instanceof Spanned);assertEquals("99+",badge.getText().toString());row.setSelected(true);row.setActivated(true);
            assertSame(row,adapter.getView(1,row,list));assertNull(name.getCompoundDrawables()[0]);assertEquals("联系人1",name.getText().toString());assertEquals("联系人1",name.getContentDescription());assertEquals(View.GONE,badge.getVisibility());assertEquals("",badge.getText().toString());
            assertFalse(row.isSelected());assertFalse(row.isActivated());assertEquals("builtin:1",((AvatarDrawable)avatar.getBackground()).avatarValue());assertTrue(avatar.getContentDescription().toString().contains("离线"));
            assertSame(row,adapter.getView(0,row,list));assertEquals(View.VISIBLE,badge.getVisibility());assertNotNull(name.getCompoundDrawables()[0]);assertTrue(name.getText().toString().endsWith("#7"));
        } finally {service.destroy();}
    }
    @Test public void calendarLabelsUseLocalDatesAcrossDstAndYearBoundaries(){
        ZoneId zone=ZoneId.of("America/New_York");LocalDate today=LocalDate.of(2026,3,10);
        int[] days={0,1,2,6,7,80};String[] expected={"08:05","昨天","周日","周三","3/3","2025/12/20"};
        for(int index=0;index<days.length;index++)assertEquals(expected[index],ConversationAdapter.rowTime(today.minusDays(days[index]).atTime(8,5).atZone(zone).toInstant().toEpochMilli(),today,zone));
        assertEquals("",ConversationAdapter.rowTime(0,today,zone));
    }
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) public void reusedTileDrawsFoldedPageAndOnlyActiveProgressArc(){
        Bitmap bitmap=Bitmap.createBitmap(88,88,Bitmap.Config.ARGB_8888);Canvas canvas=new Canvas(bitmap);FileBadge.TileDrawable tile=new FileBadge.TileDrawable(88);tile.setBounds(0,0,88,88);
        try{
            // 88 像素即 44 单位网格的两倍：页面 x 10..78、y 2..86，折角占右上 22 像素，进度环圆心 (44,51)、半径 26。
            int fill=FileBadge.kindColors("a.txt",false)[0];
            tile.bind("a.txt",false,false,0,0);tile.draw(canvas);
            assertEquals(fill,bitmap.getPixel(14,44));assertEquals(fill,bitmap.getPixel(70,51));
            assertNotEquals(fill,bitmap.getPixel(60,18));assertEquals(255,Color.alpha(bitmap.getPixel(60,18)));
            assertEquals(0,Color.alpha(bitmap.getPixel(76,4)));
            tile.bind("a.txt",false,false,0,0,50);tile.draw(canvas);assertEquals(Color.WHITE,bitmap.getPixel(70,51));assertNotEquals(fill,bitmap.getPixel(18,51));assertNotEquals(bitmap.getPixel(18,51),bitmap.getPixel(70,51));
            tile.bind("a.txt",false,false,0,0);tile.draw(canvas);assertEquals(fill,bitmap.getPixel(70,51));
            tile.bind("a.txt",false,true,0xfff1f4f7,0xff738392);tile.draw(canvas);assertEquals(0xfff1f4f7,bitmap.getPixel(14,44));
        }finally{bitmap.recycle();}
    }
}
