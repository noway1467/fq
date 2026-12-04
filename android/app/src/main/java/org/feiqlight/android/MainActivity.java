package org.feiqlight.android;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.ClipboardManager;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.text.*;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import org.feiqlight.android.core.*;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/** 原生 View 界面：借鉴 Telegram 的信息层级，不加载 WebView 或第三方 UI 运行时。 */
public final class MainActivity extends Activity implements ChatService.Observer {
    private static final String GITHUB_REPOSITORY=UpdateChecker.REPOSITORY;
    int BLUE=0xff3390ec, INK=0xff17212b, MUTED=0xff64727f, PALE=0xfff1f4f7, LINE=0xffe7ecf0;
    int SURFACE=Color.WHITE, ONLINE=0xff3cb34f;
    private int WALL=0xffd1dff5, BUBBLE=0xffd6e9fb, OUTGOING=0xffe0eefc;
    private int[] WALLS={0xffd6e9fa,0xffc6d6f6,0xffcbe5ee,0xffdbd6f5};
    private boolean DARK;
    boolean isDarkTheme() { return DARK; }
    int accentSoftColor() { return BUBBLE; }
    static int[] themePalette(Context context,boolean dark) {
        String accent=context.getSharedPreferences("settings",MODE_PRIVATE).getString("accent","blue");
        return palette(accent,dark);
    }
    // 十二套配色与 Windows Theme.Configure 同表：强调、表面、正文、次要文字、输入底、分隔线、壁纸四色；派生色按同一公式换算。
    private static final int[][] PALETTES={
        {0xff3390ec,0xffffffff,0xff17212b,0xff64727f,0xfff1f4f7,0xffe7ecf0,0xffd6e9fa,0xffc6d6f6,0xffcbe5ee,0xffdbd6f5},
        {0xff3390ec,0xff17212b,0xffe9eef3,0xff8a9aab,0xff22303d,0xff2b3a48,0xff0e1a28,0xff16294a,0xff0c1f2b,0xff1c2141},
        {0xff229974,0xfff7fbf8,0xff1d3328,0xff5e7368,0xffeaf2ec,0xffdce8df,0xffdaecce,0xffbedebe,0xffe2eac8,0xffc8e2cd},
        {0xff2cb385,0xff14221d,0xffe2f1e8,0xff8fae9f,0xff1e3129,0xff29423a,0xff0f241c,0xff16382b,0xff0e2a21,0xff1b3a31},
        {0xff8b67d7,0xfffcf9fd,0xff33263d,0xff6e6478,0xfff2ebf6,0xffe7ddec,0xffecdef6,0xffd7ccf2,0xfff2e0ec,0xffded6f4},
        {0xff9a78e6,0xff211b2e,0xffeee7f6,0xffa897ba,0xff2d253d,0xff3a3050,0xff1c1330,0xff2d1e47,0xff25162f,0xff2a2045},
        {0xffd97706,0xfffffdf9,0xff2d2216,0xff786958,0xfff8f1e6,0xffede1cf,0xfffcecd2,0xfff6dbb8,0xfffbe8dc,0xfff3dfc1},
        {0xffdd8014,0xff221b15,0xfff5ede3,0xffb3a18e,0xff2e241c,0xff3d3025,0xff24180f,0xff362313,0xff2b1b15,0xff322418},
        {0xffe0537c,0xfffff9fb,0xff341f27,0xff7d616b,0xfffaecf1,0xfff0dce3,0xfffce0ea,0xfff3d3e6,0xfffde4df,0xffeed5eb},
        {0xffe25b84,0xff24181e,0xfff6eaef,0xffb393a0,0xff312129,0xff422c37,0xff24111b,0xff38192a,0xff2b1522,0xff351e30},
        {0xff4b647d,0xfffafbfd,0xff1e252d,0xff64707d,0xffedf1f5,0xffdfe5ec,0xffdfe6ee,0xffd2dce7,0xffe5eaef,0xffd8dfe8},
        {0xff5f7e9e,0xff181c21,0xffeaeef2,0xff939fab,0xff222830,0xff2f3742,0xff12161b,0xff1b222c,0xff161b22,0xff1f2530}
        };
    private void applyTheme() {
        SharedPreferences prefs=getSharedPreferences("settings",MODE_PRIVATE); DARK=SystemBars.isDark(this);
        int[] p=palette(prefs.getString("accent","blue"),DARK);
        BLUE=p[0];
        SURFACE=p[1];
        INK=p[2];
        MUTED=p[3];
        PALE=p[4];
        LINE=p[5];
        WALLS=new int[]{p[6],p[7],p[8],p[9]};
        WALL=wall(p);
        // BUBBLE 用于选中与按压底色（Windows Sky），OUTGOING 为发出气泡（Windows Outgoing）。
        BUBBLE=blend(BLUE,SURFACE,DARK?.30f:.17f);
        OUTGOING=blend(BLUE,SURFACE,DARK?.42f:.15f);
        ONLINE=DARK?0xff58c468:0xff3cb34f;
        SystemBars.apply(getWindow(),SURFACE,DARK);
    }
    private boolean systemDark() {return SystemBars.systemDark(this);}
    private static int[] palette(String accent,boolean dark) {
        int group="green".equals(accent)?2:"purple".equals(accent)?4:"amber".equals(accent)?6:"rose".equals(accent)?8:"slate".equals(accent)?10:0;
        return PALETTES[group+(dark?1:0)];
    }
    // 纯色背景与日期胶囊取壁纸四色的平均值。
    private static int wall(int[] p) {
        return Color.rgb((Color.red(p[6])+Color.red(p[7])+Color.red(p[8])+Color.red(p[9]))/4,
                (Color.green(p[6])+Color.green(p[7])+Color.green(p[8])+Color.green(p[9]))/4,
                (Color.blue(p[6])+Color.blue(p[7])+Color.blue(p[8])+Color.blue(p[9]))/4);
    }
    // 气泡元信息、日期胶囊与气泡投影：与 Windows OutgoingMeta、ServiceFill 及气泡阴影同一换算。
    private int outgoingMeta(){return DARK?blend(BLUE,INK,.38f):blend(BLUE,INK,.62f);}
    private CharSequence messageMeta(String prefix,LanNode.Message message,boolean includeDelivery) {
        return messageMeta(prefix,message,includeDelivery,false);
    }
    private CharSequence messageMeta(String prefix,LanNode.Message message,boolean includeDelivery,boolean onScrim) {
        boolean canceled=message.outgoing&&message.state.contains("取消");
        if(!message.outgoing||(!includeDelivery&&!canceled))return prefix;
        if(!canceled)return prefix+"  "+message.state;
        SpannableStringBuilder value=new SpannableStringBuilder(prefix).append("  ");
        int start=value.length();value.append("● ").append(message.state);
        value.setSpan(new android.text.style.ForegroundColorSpan(DARK||onScrim?0xffff6e6e:0xffd24e54),start,
                value.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return value;
    }
    private int serviceFill(){return (blend(Color.BLACK,WALL,DARK?.45f:.42f)&0xffffff)|((DARK?150:165)<<24);}
    private int bubbleShadow(){return DARK?0x46000000:(blend(Color.BLACK,BLUE,.7f)&0xffffff)|(26<<24);}
    ChatService service;
    private DraftStore drafts;
    private ReceivedStorage receivedStorage;
    private MediaPreview media;
    private TextView folderLabel;
    private RadioGroup wallpaperChoices;
    private String editorSavedText="";
    boolean visible;
    private boolean bound, rendering, sending;
    private String sendingPeer="";
    private TextView sendStatus;
    private LinearLayout replyBar;
    private TextView replyLabel;
    private boolean restoreAttempted;
    boolean resumed;
    private Bitmap backgroundBitmap;
    private String loadedBackground="";
    private int messageSize(){
        return Math.max(14,Math.min(24,getSharedPreferences("settings",MODE_PRIVATE).getInt("chat_font_size",16)));
    }
    private ChatWallpaper chatWallpaper(){
        SharedPreferences prefs=getSharedPreferences("settings",MODE_PRIVATE);
        String mode=prefs.getString("chat_background","orbits"),uri=prefs.getString("background_image","");
        if(!uri.equals(loadedBackground)){
            Bitmap old=backgroundBitmap;backgroundBitmap=null;loadedBackground=uri;
            if(!uri.isEmpty())try{
                backgroundBitmap=ChatWallpaper.load(this,Uri.parse(uri));
            }catch(Exception e){error("背景图片不可用，已使用内置背景");}
            if(old!=null)old.recycle();
        }
        return new ChatWallpaper(this,WALLS,WALL,BLUE,DARK,mode,backgroundBitmap);
    }
    private long historyRequestVersion, historyAppliedVersion;
    private ActionMode selectionMode;
    private TextView selectionOwner;
    private MessageActionPopup messageActionPopup;
    private ActionMode messagePopupSelectionMode;
    private String selected="", pickerPeer="", historySignature="";
    private String pendingMessageLocation, locatedMessage;
    private LanNode.Message archiveAnchor;
    private Button returnToLatest;
    private boolean shareHandled;
    private Dialog systemSharePicker;
    private final SecureIdentity.Confirmation securityPrompt=this::confirmSecurity;
    private final Set<Long> displayedOutgoing=new HashSet<>();
    private final List<Runnable> fileProgressViews=new ArrayList<>();
    private final Map<String,Uri> chatFiles=new HashMap<>();
    private final Set<String> unavailableChatFiles=new HashSet<>();
    private final Map<String,int[]> chatMedia=new HashMap<>();
    private final Map<String,ChatService.FileProgress> chatFileProgress=new HashMap<>();
    private final Map<String,ChatRow> chatRows=new HashMap<>();
    final Handler chatUpdates=new Handler(Looper.getMainLooper());
    private boolean chatLoading,chatReloadPending;
    private volatile long chatLoadGeneration;
    List<LanNode.Message> deferredChatRows;
    private boolean chatProgressPending;
    private final Runnable refreshChatProgress=()->{
        chatProgressPending=false;
        if(!visible||service==null||!selected.equals(this.progressPeer)||this.historyDialog!=null&&
                this.historyDialog.isShowing()||this.tasksDialog!=null&&this.tasksDialog.isShowing()||
                this.scroll instanceof ChatScroll&&((ChatScroll)this.scroll).moving())return;
        for(Runnable update:new ArrayList<>(fileProgressViews))update.run();
    };
    private String progressPeer="";
    private boolean forceLatest;
    private LinearLayout root, body, toolbar, messages, connectionBar;
    private TextView title, subtitle, transferStatus, empty, chatAvatar, ownAvatar;
    private AvatarDrawable incomingMessageAvatar, outgoingMessageAvatar;
    private String messageAvatarSignature="";
    private final List<View> messageAvatarViews=new ArrayList<>();
    EditText search;
    private EditText editor;
    private ListView list;
    ScrollView scroll;
    private Button connect;
    private IconButton sendButton;
    Dialog historyDialog;
    Dialog tasksDialog;
    TaskAdapter taskAdapter;
    private boolean loadingTasks,reloadTasksPending;
    private final List<Uri> guestFiles=new ArrayList<>();
    private boolean guestUpload;
    private boolean guestText;
    private Dialog guestTextDialog;
    private android.window.OnBackInvokedCallback backCallback;
    private ConversationAdapter adapter;
    private final java.util.concurrent.ExecutorService avatarLoader=java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ExecutorService fileQueries=java.util.concurrent.Executors.newSingleThreadExecutor();
    private long fileClick,folderRequest,wallpaperRequest;
    private <T> void readFile(java.util.concurrent.Callable<T> read,java.util.function.BooleanSupplier relevant,java.util.function.Consumer<T> ready) {
        if(isDestroyed()||isFinishing()||fileQueries.isShutdown())return;
        ChatService source=service;int page=editorGeneration;String peer=selected;
        Dialog owner=tasksDialog!=null&&tasksDialog.isShowing()?tasksDialog:historyDialog!=null&&historyDialog.isShowing()?historyDialog:null;
        java.util.function.BooleanSupplier current=()->!isDestroyed()&&!isFinishing()&&service==source&&page==editorGeneration&&Objects.equals(selected,peer)&&(owner==null||owner.isShowing())&&relevant.getAsBoolean();
        fileQueries.execute(()->{try{T result=read.call();runOnUiThread(()->{if(current.getAsBoolean())ready.accept(result);});}
            catch(Exception failure){runOnUiThread(()->{if(current.getAsBoolean())error("文件操作未完成："+failure.getMessage());});}});
    }
    private AvatarSelection avatarSelection, avatarImageRequest;
    private int avatarImageRevision;
    private boolean selectingMessages;
    private final Set<String> messageMarks=new LinkedHashSet<>();
    private final Map<String,View> messageViews=new HashMap<>();
    private List<LanNode.Message> messageRows=new ArrayList<>();
    private final Map<String,LinearLayout> preparationRows=new HashMap<>();
    private LinearLayout messageSelectionBar;
    private TextView messageSelectionCount;
    private Button deleteSelectedMessages;
    private Button deleteSelectedFiles;
    private Integer themeScrollPosition;
    private final HistoryStorageUi historyStorageUi=new HistoryStorageUi(this);
    private final ServiceConnection connection=new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name,IBinder binder) {
            service=((ChatService.LocalBinder)binder).service(); if(visible) service.observe(MainActivity.this);
            service.securityConfirmation=securityPrompt;
            service.active(visible?selected:""); saveDraft(); renderPage(); restoreConnection();
            if(resumed)service.clipboardSync.readCurrent();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            service=null;
            restoreAttempted=false;
            renderPage();
        }
    };
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        historyStorageUi.restore(state);
        drafts=new DraftStore(this); receivedStorage=new ReceivedStorage(this); media=new MediaPreview(this);
        if(state!=null) {
            selected=state.getString("peer","");
            pickerPeer=state.getString("picker","");
            shareHandled=state.getBoolean("share_handled",false);
        }
        if(Build.VERSION.SDK_INT>=33) {
            backCallback=()->{
                if(tasksDialog!=null)tasksDialog.onBackPressed();
                else if(selectingMessages)endMessageSelection();
                else if(!selected.isEmpty()) open("");
                else finish();
            };
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    backCallback);
        }
        renderPage(); bound=bindService(new Intent(this,ChatService.class),connection,BIND_AUTO_CREATE);
    }
    // 熄屏期间对端可能已切网离开，亮屏回到页面时立即复核头像在线光晕。
    @Override protected void onStart() {
        super.onStart();
        visible=true;
        if(SystemBars.isDark(this)!=DARK)rerenderPreservingState();
        if(service!=null) { service.observe(this); service.active(selected); service.verifyPresence(); changed(); }
        restoreConnection();
    }
    @Override protected void onResume() {
        super.onResume();
        resumed=true;
        if(service!=null)service.clipboardInbox.copyPending(getIntent());
        restoreConnection();
        if(taskAdapter!=null){taskAdapter.times.clear();taskAdapter.scheduleDayRefresh();loadTaskRows();}
    }
    @Override protected void onPause() { resumed=false;if(taskAdapter!=null)taskAdapter.stop();super.onPause(); }
    @Override public boolean foreground(){return resumed;}
    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if(hasFocus) {SystemBars.appearance(getWindow(),DARK);if(service!=null)service.clipboardSync.readCurrent();}
    }
    @Override protected void onStop() {
        pendingMessageLocation=null;
        scrollPositionVersion++;
        historyAppliedVersion=++historyRequestVersion;
        visible=false;
        closeHistory();
        finishSelection();
        saveDraft();
        chatUpdates.removeCallbacksAndMessages(null);
        deferredChatRows=null;
        chatProgressPending=false;
        if(service!=null) { service.remove(this); service.active(""); }
        super.onStop();
    }
    @Override protected void onDestroy() {
        historyStorageUi.close();
        if(systemSharePicker!=null)systemSharePicker.dismiss();
        if(guestTextDialog!=null)guestTextDialog.dismiss();
        if(tasksDialog!=null)tasksDialog.dismiss();
        avatarLoader.shutdownNow();
        fileQueries.shutdownNow();
        avatarImageRequest=null;
        if(avatarSelection!=null&&avatarSelection.dialog!=null)avatarSelection.dialog.dismiss();
        if(media!=null) media.close();
        if(backgroundBitmap!=null){backgroundBitmap.recycle();backgroundBitmap=null;}
        if(service!=null){
            service.remove(this);
            if(service.securityConfirmation==securityPrompt)service.securityConfirmation=null;
        }
        if(bound) unbindService(connection);
        if(Build.VERSION.SDK_INT>=33&&
                backCallback!=null) getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        super.onDestroy();
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        historyStorageUi.save(state);
        saveDraft();
        state.putString("peer",selected);
        state.putString("picker",pickerPeer);
        state.putBoolean("share_handled",shareHandled || systemSharePicker!=null && !systemSharePicker.isShowing());
        super.onSaveInstanceState(state);
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if(!getSharedPreferences("settings",MODE_PRIVATE).getBoolean("follow_system_theme",false))return;
        rerenderPreservingState();
    }
    private void rerenderPreservingState() {
        saveDraft();
        themeScrollPosition=scroll==null?null:scroll.getScrollY();
        boolean choosing=selectingMessages;
        Set<String> marks=new LinkedHashSet<>(messageMarks);
        renderPage();selectingMessages=choosing;messageMarks.addAll(marks);updateMessageSelection();
    }
    int dp(float n) { return Math.round(n*getResources().getDisplayMetrics().density); }
    GradientDrawable shape(int color,int radius) {
        GradientDrawable d=new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }
    private static final int CONTROL_RADIUS=10;
    // 滚动条与 Windows 覆盖式细滚动条同一观感：5dp 半透明圆角拇指，离右缘 4dp，不占内容宽度。
    private void themeScrollbar(View view) {
        view.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);view.setScrollBarSize(dp(9));
        if(Build.VERSION.SDK_INT>=29)view.setVerticalScrollbarThumbDrawable(new android.graphics.drawable.InsetDrawable(
                shape((INK&0xffffff)|0x5c000000,99),0,dp(2),dp(4),dp(2)));
    }
    private static int blend(int front,int back,float amount){
        return Color.rgb((int)(Color.red(front)*amount+Color.red(back)*(1-amount)),
                (int)(Color.green(front)*amount+Color.green(back)*(1-amount)),
                (int)(Color.blue(front)*amount+Color.blue(back)*(1-amount)));
    }
    TextView text(String value,float size,int color) {
        TextView v=new TextView(this); v.setText(value); v.setTextSize(size); v.setTextColor(color); return v;
    }
    LinearLayout column() {
        LinearLayout box=new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }
    LinearLayout row() {
        LinearLayout box=new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        return box;
    }
    LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1);
    }
    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        dismissSelectionOutside(event); return super.dispatchTouchEvent(event);
    }
    private void dismissSelectionOutside(MotionEvent event) {
        if(event.getActionMasked()!=MotionEvent.ACTION_DOWN || selectionMode==null || selectionOwner==null) return;
        Rect bounds=new Rect(); int[] location=new int[2];
        selectionOwner.getLocationOnScreen(location);
        boolean shown=selectionOwner.getLocalVisibleRect(bounds); bounds.offset(location[0],location[1]);
        // 不吞掉触摸；原生工具栏与选区手柄的独立窗口不经过这里。
        if(!shown || !bounds.contains((int)event.getRawX(),(int)event.getRawY())) finishSelection();
    }
    private void finishSelection() {
        ActionMode mode=selectionMode; selectionMode=null; selectionOwner=null;
        closeMessagePopup();
        if(mode!=null) mode.finish();
    }
    private void closeMessagePopup() {
        MessageActionPopup popup=messageActionPopup;messageActionPopup=null;messagePopupSelectionMode=null;
        if(popup!=null)popup.dismiss();
    }
    private void trackSelection(TextView owner,ActionMode mode) {
        if(selectionMode!=mode) finishSelection(); selectionOwner=owner; selectionMode=mode;
    }
    private void releaseSelection(ActionMode mode) {
        if(selectionMode==mode) { selectionMode=null; selectionOwner=null; }
    }
    private void selectable(TextView view) {
        view.setTextIsSelectable(true);
        view.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            public boolean onCreateActionMode(ActionMode mode,Menu menu) { trackSelection(view,mode); return true; }
            public boolean onPrepareActionMode(ActionMode mode,Menu menu) { return false; }
            public boolean onActionItemClicked(ActionMode mode,MenuItem item) { return false; }
            public void onDestroyActionMode(ActionMode mode) { releaseSelection(mode); }
        });
    }
    private void selectableMessage(TextView view,LanNode.Message message,LanNode.Peer source,View anchor,String peer,int generation) {
        view.setTextIsSelectable(true);
        view.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            public boolean onCreateActionMode(ActionMode mode,Menu menu) {
                if(selectingMessages||!selected.equals(peer)||generation!=editorGeneration)return false;
                trackSelection(view,mode);menu.clear();
                if(view.getText() instanceof Spannable)Selection.setSelection((Spannable)view.getText(),0,view.length());
                showMessagePopup(message,source,anchor,view,null,mode);return true;
            }
            public boolean onPrepareActionMode(ActionMode mode,Menu menu) {
                menu.clear();if(messageActionPopup!=null&&messagePopupSelectionMode==mode)messageActionPopup.reposition();return true;
            }
            public boolean onActionItemClicked(ActionMode mode,MenuItem item){return false;}
            public void onDestroyActionMode(ActionMode mode){releaseSelection(mode);if(messagePopupSelectionMode==mode)closeMessagePopup();}
        });
    }
    private void renderPage() {
        pendingMessageLocation=null;locatedMessage=null;archiveAnchor=null;
        selectingMessages=false;
        messageMarks.clear();
        messageViews.clear();
        messageRows.clear();
        messageAvatarViews.clear();
        messageAvatarSignature="";
        messageSelectionBar=null;
        closeHistory();
        chatRows.clear();
        chatFiles.clear();unavailableChatFiles.clear();
        chatMedia.clear();
        chatFileProgress.clear();
        fileProgressViews.clear();
        deferredChatRows=null;
        chatLoading=false;
        chatReloadPending=false;
        chatLoadGeneration++;
        chatUpdates.removeCallbacksAndMessages(null);chatProgressPending=false;
        historyAppliedVersion=++historyRequestVersion;
        finishSelection();
        applyTheme();
        historySignature="";
        displayedOutgoing.clear();
        forceLatest=false;
        editor=null;
        search=null;
        messages=null;
        list=null;
        chatAvatar=null;
        ownAvatar=null;
        sendStatus=null;
        replyBar=null;replyLabel=null;
        sendButton=null;
        root=column(); root.setBackgroundColor(SURFACE); setContentView(root);
        SystemBars.apply(getWindow(),SURFACE,DARK);
        root.setOnApplyWindowInsetsListener((view,insets)->{
            if(Build.VERSION.SDK_INT>=30) {
                Insets i=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
                view.setPadding(i.left,i.top,i.right,i.bottom);
            }
            else view.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets;
        }); root.requestApplyInsets();
        toolbar=row();
        toolbar.setPadding(dp(8),0,dp(8),0);
        toolbar.setMinimumHeight(dp(64));
        root.addView(toolbar,new LinearLayout.LayoutParams(-1,-2));
        View menu;
        if(selected.isEmpty()) {
            SharedPreferences prefs=getSharedPreferences("settings",MODE_PRIVATE);
            ownAvatar=text("",18,INK);
            bindAvatar(ownAvatar,"device:"+prefs.getString("device_id",""),"个人头像",false,prefs.getString("avatar","default"));
            ownAvatar.setContentDescription("个人头像，打开菜单");ownAvatar.setFocusable(true);
            menu=ownAvatar;
        } else menu=new IconButton(this,"back","返回会话列表",MUTED);
        toolbar.addView(menu,new LinearLayout.LayoutParams(dp(48),dp(48)));
        menu.setOnClickListener(v->{
            if(selectingMessages)endMessageSelection();
            else if(selected.isEmpty()) showMenu(v);
            else open("");
        });
        if(!selected.isEmpty()) {
            ChatStore.Conversation current=conversation(selected); String name=current==null?"?":current.displayName();
            TextView avatar=text("",18,Color.WHITE);
            avatar.setGravity(Gravity.CENTER);
            bindAvatar(avatar,selected,name,current!=null&&current.peer.online,current==null?null:current.peer.avatar);
            chatAvatar=avatar;
            avatar.setOnClickListener(v->{
                ChatStore.Conversation contact=conversation(selected);
                if(contact!=null)showContactProfile(contact);
            });
            LinearLayout.LayoutParams ap=new LinearLayout.LayoutParams(dp(54),dp(54));
            ap.leftMargin=-dp(6);
            ap.rightMargin=dp(4);
            toolbar.addView(avatar,ap);
        }
        LinearLayout headings=column();
        title=text("飞Q",20,INK);
        title.setTypeface(null,Typeface.BOLD);
        subtitle=text("",12,MUTED);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        subtitle.setSingleLine();
        subtitle.setEllipsize(TextUtils.TruncateAt.END);
        if(selected.isEmpty()){title.setVisibility(View.GONE);subtitle.setTextSize(15);headings.setPadding(dp(8),0,0,0);}
        headings.addView(title); headings.addView(subtitle); toolbar.addView(headings,weight());
        if(selected.isEmpty()) {
            IconButton guest=new IconButton(this,"link","临时浏览器传输",MUTED);
            toolbar.addView(guest,new LinearLayout.LayoutParams(dp(48),dp(48)));
            guest.setOnClickListener(v->showGuest());
        }
        // 主页与聊天页顶栏都有传输任务入口：主页默认「全部」，聊天页默认当前联系人。
        IconButton transfers=new IconButton(this,"transfer","传输任务",MUTED);
        toolbar.addView(transfers,new LinearLayout.LayoutParams(dp(48),dp(48)));
        transfers.setOnClickListener(v->{if(selected.isEmpty())showTasks();else showTasks("peer:"+selected);});
        if(!selected.isEmpty()) {
            IconButton history=new IconButton(this,"history","聊天记录",MUTED);
            toolbar.addView(history,new LinearLayout.LayoutParams(dp(48),dp(48)));
            history.setOnClickListener(v->{ChatStore.Conversation c=conversation(selected);if(c!=null)showHistory(c);});
        }
        IconButton action=new IconButton(this,selected.isEmpty()?"add":"more",selected.isEmpty()?"手动添加联系人":"会话菜单",MUTED);
        toolbar.addView(action,new LinearLayout.LayoutParams(dp(48),dp(48)));
        action.setOnClickListener(v->{
            if(selected.isEmpty()) addPeer();
            else {ChatStore.Conversation c=conversation(selected);if(c!=null)conversationMenu(c);}
        });
        View line=new View(this);
        line.setBackgroundColor(LINE);
        root.addView(line,new LinearLayout.LayoutParams(-1,dp(1)));
        if(!selected.isEmpty()) {
            messageSelectionBar=row();
            messageSelectionBar.setContentDescription("消息多选操作栏");
            messageSelectionBar.setPadding(dp(12),dp(4),dp(12),dp(4));
            messageSelectionBar.setVisibility(View.GONE);
            messageSelectionCount=text("已选 0 条",14,INK);
            messageSelectionCount.setSingleLine();
            messageSelectionCount.setEllipsize(TextUtils.TruncateAt.END);
            messageSelectionBar.addView(messageSelectionCount,weight());
            Button all=button("全选",false);
            deleteSelectedFiles=button("删除文件",false);
            deleteSelectedFiles.setTextColor(0xffd24e54);
            deleteSelectedMessages=button("删除",false);
            deleteSelectedMessages.setTextColor(0xffd24e54);
            Button cancel=button("取消",false);
            for(Button button:new Button[]{all,deleteSelectedFiles,deleteSelectedMessages,cancel}){
                button.setTextSize(13.5f);
                button.setPadding(dp(10),dp(4),dp(10),dp(4));
                button.setMinWidth(0);
                button.setMinimumWidth(0);
                button.setMinimumHeight(0);
                button.setMinHeight(dp(36));
                LinearLayout.LayoutParams gap=new LinearLayout.LayoutParams(-2,-2);
                gap.leftMargin=dp(6);
                messageSelectionBar.addView(button,gap);
            }
            all.setOnClickListener(v->{
                messageMarks.clear();
                for(LanNode.Message message:messageRows)messageMarks.add(messageKey(message));
                updateMessageSelection();
            });
            cancel.setOnClickListener(v->endMessageSelection());
            deleteSelectedMessages.setOnClickListener(v->{
                List<LanNode.Message> selectedRows=new ArrayList<>();
                for(LanNode.Message message:messageRows)if(messageMarks.contains(messageKey(message)))selectedRows.add(message);
                requestDeleteMessages(selectedRows);
            });
            deleteSelectedFiles.setOnClickListener(v->requestDeleteSelectedFiles());
            root.addView(messageSelectionBar,new LinearLayout.LayoutParams(-1,-2));
        }
        body=column(); root.addView(body,new LinearLayout.LayoutParams(-1,0,1));
        if(selected.isEmpty()) renderList(); else renderChat();
        changed();
    }
    private void renderList() {
        LinearLayout searchWrap=column(); searchWrap.setPadding(dp(16),dp(10),dp(16),dp(10)); body.addView(searchWrap);
        search=new EditText(this);
        configureInput(search);
        search.setSingleLine();
        search.setTextSize(15);
        search.setHint("搜索");
        search.setHintTextColor(MUTED);
        search.setTextColor(INK);
        search.setPadding(dp(12),dp(9),dp(14),dp(9));
        search.setBackground(shape(PALE,CONTROL_RADIUS));
        MenuIcon listSearchIcon=new MenuIcon(this,"搜索",MUTED);
        listSearchIcon.setBounds(0,0,dp(18),dp(18));
        search.setCompoundDrawables(listSearchIcon,null,null,null);
        search.setCompoundDrawablePadding(dp(8));
        search.setContentDescription("搜索联系人或最近消息");
        searchWrap.addView(search,new LinearLayout.LayoutParams(-1,dp(46)));
        PullRefreshLayout content=new PullRefreshLayout(this,SURFACE,LINE,BLUE);
        body.addView(content,new LinearLayout.LayoutParams(-1,0,1));
        list=new ListView(this); list.setDivider(null); list.setClipToPadding(false); list.setPadding(0,0,0,dp(12));
        adapter=new ConversationAdapter(this);
        list.setAdapter(adapter);
        content.addView(list,new FrameLayout.LayoutParams(-1,-1));
        empty=text("",15,MUTED);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(38),dp(24),dp(38),dp(24));
        empty.setLineSpacing(dp(8),1);
        content.addView(empty,new FrameLayout.LayoutParams(-1,-1));
        list.setEmptyView(empty);
        ListView target=list;
        content.setTarget(()->!target.canScrollVertically(-1));content.setOnRefresh(this::pullRefresh);
        content.setContentDescription("会话列表，下拉刷新");
        content.setAccessibilityDelegate(new View.AccessibilityDelegate(){
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info){
                super.onInitializeAccessibilityNodeInfo(host,info);
                info.addAction(new android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
                        "刷新联系人"));
            }
            @Override public boolean performAccessibilityAction(View host,int action,Bundle args){
                if(action==android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD){
                    pullRefresh();
                    return true;
                }
                return super.performAccessibilityAction(host,action,args);
            }
        });
        list.setOnItemClickListener((p,v,index,id)->open(adapter.items.get(index).peer.id()));
        list.setOnItemLongClickListener((p,v,index,id)->{conversationMenu(adapter.items.get(index));return true;});
        GlobalSearchPanel globalSearch=new GlobalSearchPanel(this);
        body.addView(globalSearch,new LinearLayout.LayoutParams(-1,dp(230)));
        search.addTextChangedListener(new TextWatcher() { public void beforeTextChanged(CharSequence s,int start,
                int count,int after) { } public void onTextChanged(CharSequence s,int start,int before,int count) {
            adapter.refresh();
            globalSearch.queryChanged(s.toString());
        }
        public void afterTextChanged(Editable e) { }
        });
        LinearLayout footer=column();
        connectionBar=footer;
        footer.setPadding(dp(20),dp(8),dp(20),dp(16));
        body.addView(footer);
        connect=button("连接",true);
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-1,dp(50));
        params.topMargin=dp(12);
        footer.addView(connect,params);
        connect.setOnClickListener(v->{
            if(service!=null&&service.connectionActive()) service.refresh();
            else connect();
        });
    }
    private boolean pullRefresh() {
        if(service==null||!service.connectionActive()){error("请先点击“连接”，再下拉刷新联系人");return false;}
        service.refresh();return true;
    }
    private int editorGeneration;
    private void renderChat() {
        body.setBackground(chatWallpaper());
        scroll=new ChatScroll(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        messages=column();
        messages.setPadding(dp(4),dp(18),dp(4),dp(18));
        scroll.addView(messages,new ScrollView.LayoutParams(-1,-2));
        body.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        returnToLatest=button("回到最新消息",false);
        returnToLatest.setTextSize(13.5f);
        returnToLatest.setTextColor(BLUE);
        returnToLatest.setMinimumHeight(0);
        returnToLatest.setMinHeight(dp(34));
        returnToLatest.setPadding(dp(16),dp(4),dp(16),dp(4));
        returnToLatest.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),shape(OUTGOING,99),null));
        returnToLatest.setVisibility(View.GONE);
        LinearLayout.LayoutParams latestParams=new LinearLayout.LayoutParams(-2,-2);
        latestParams.gravity=Gravity.CENTER_HORIZONTAL;
        latestParams.topMargin=dp(6);
        latestParams.bottomMargin=dp(6);
        body.addView(returnToLatest,latestParams);
        returnToLatest.setOnClickListener(view->{forceLatest=true;changed();});
        transferStatus=text("",12,BLUE);
        transferStatus.setMaxLines(2);
        transferStatus.setEllipsize(TextUtils.TruncateAt.END);
        transferStatus.setPadding(dp(16),dp(8),dp(16),dp(8));
        transferStatus.setBackgroundColor(SURFACE);
        transferStatus.setOnClickListener(v->{
            if(service!=null&&service.busy()) confirm("文件传输","取消当前任务？","取消任务",()->service.cancelTransfer());
        });
        body.addView(transferStatus);
        sendStatus=text("正在发送…",12,MUTED);
        sendStatus.setPadding(dp(16),dp(4),dp(16),dp(4));
        sendStatus.setBackgroundColor(SURFACE);
        sendStatus.setVisibility(View.GONE);
        sendStatus.setContentDescription("消息发送状态");
        body.addView(sendStatus);
        replyBar=row();
        replyBar.setPadding(dp(16),dp(4),dp(8),dp(4));
        replyBar.setGravity(Gravity.CENTER_VERTICAL);
        replyBar.setBackgroundColor(SURFACE);
        replyLabel=text("",13,INK);
        replyLabel.setSingleLine();
        replyLabel.setEllipsize(TextUtils.TruncateAt.END);
        replyBar.addView(replyLabel,new LinearLayout.LayoutParams(0,-2,1));
        IconButton cancelReply=new IconButton(this,"close","取消引用回复",MUTED);
        replyBar.addView(cancelReply,new LinearLayout.LayoutParams(dp(48),dp(40)));
        String replyPeer=selected;
        cancelReply.setOnClickListener(v->{if(service!=null&&replyPeer.equals(selected)){service.setReply(replyPeer,null);updateReplyBar();}});
        body.addView(replyBar);
        updateReplyBar();
        LinearLayout composer=new LinearLayout(this) {
            @Override protected void onMeasure(int width,int height) {
                super.onMeasure(width,height);
                if(editor!=null&&editor.getParent()==this) {
                    int padding=editor.getCompoundPaddingTop()+editor.getCompoundPaddingBottom();
                    // Emoji 和字体回退会增高实际行框；用本次排版的前三行，避免截掉第三行文字。
                    android.text.Layout layout=editor.getLayout();
                    int textHeight=layout==null?editor.getLineHeight()*3:layout.getLineBottom(Math.min(3,layout.getLineCount())-1);
                    int natural=textHeight+padding;
                    int budget=View.MeasureSpec.getMode(height)==View.MeasureSpec.UNSPECIFIED?natural:View.MeasureSpec.getSize(height)-getPaddingTop()-getPaddingBottom()-dp(48);
                    int limit=Math.min(natural,Math.max(editor.getLineHeight()+padding,budget));
                    if(editor.getMaxHeight()!=limit){editor.setMaxHeight(limit);super.onMeasure(width,height);}
                }
            }
        };
        composer.setOrientation(LinearLayout.HORIZONTAL);
        composer.setGravity(Gravity.CENTER_VERTICAL);
        composer.setPadding(dp(4),dp(8),dp(8),dp(8));
        composer.setBackgroundColor(SURFACE);
        body.addView(composer);
        IconButton file=new IconButton(this,"clip","发送文件",MUTED);
        composer.addView(file,new LinearLayout.LayoutParams(dp(48),dp(48)));
        file.setOnClickListener(v->pickFile());
        IconButton emoji=new IconButton(this,"smile","表情",MUTED);
        composer.addView(emoji,new LinearLayout.LayoutParams(dp(48),dp(48)));
        emoji.setOnClickListener(v->showEmoji());
        final String inputPeer=selected;
        final int inputGeneration=++editorGeneration;
        editor=new ChatInput(this,(uri,mime,release)->{
            if(isDestroyed()||isFinishing()||inputGeneration!=editorGeneration||!selected.equals(inputPeer)||
                    service==null) return false;
            ChatStore.Conversation target=conversation(inputPeer);
            return target!=null && service.sendKeyboardImage(target.peer,uri,mime,release);
        });
        configureInput(editor);
        editor.setContentDescription("消息输入框");
        editor.setHint("消息");
        editor.setTextSize(messageSize());
        editor.setTextColor(INK);
        editor.setHintTextColor(MUTED);
        editor.setBackground(shape(PALE,CONTROL_RADIUS));
        editor.setPadding(dp(16),dp(12),dp(16),dp(12));
        editor.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE|android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        editor.setMaxLines(3);
        editor.setMinHeight(dp(48));
        editor.setFilters(new InputFilter[]{(source,start,end,dest,dstart,dend)->{
            String value=source.subSequence(start,end).toString();
            if(value.equals(MessageText.normalizeLineBreaks(value)))return null;
            // 保留输入法和剪贴板的 Span；仅改换行字符，再交给 LengthFilter 保护长度和代理对。
            SpannableStringBuilder normalized=new SpannableStringBuilder(source,start,end);
            for(int i=normalized.length()-1;i>=0;i--){
                char ch=normalized.charAt(i);
                if(ch=='\r'&&i+1<normalized.length()&&normalized.charAt(i+1)=='\n')normalized.delete(i,i+1);
                else if(ch=='\r'||ch=='\u000b'||ch=='\u2028'||ch=='\u2029')normalized.replace(i,i+1,"\n");
            }
            return normalized;
        },new InputFilter.LengthFilter(MessageText.INPUT_LIMIT)});
        String rawDraft=drafts.read(selected),normalizedDraft=MessageText.normalizeLineBreaks(rawDraft);
        if(!normalizedDraft.equals(rawDraft))drafts.save(selected,normalizedDraft);
        editorSavedText=normalizedDraft; editor.setText(editorSavedText); composer.addView(editor,weight());
        editor.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s,int start,int count,int after) { }
            public void onTextChanged(CharSequence s,int start,int before,int count) {
                saveDraft();
                updateSendFeedback();
            }
            public void afterTextChanged(Editable value) { }
        });
        sendButton=new IconButton(this,"send","发送消息",Color.WHITE);
        sendButton.setBackground(shape(BLUE,28));
        LinearLayout.LayoutParams sendParams=new LinearLayout.LayoutParams(dp(48),dp(48));
        sendParams.leftMargin=dp(8);
        composer.addView(sendButton,sendParams);
        sendButton.setOnClickListener(v->send());
        updateSendFeedback();
    }
    private static final String[] EMOJI_GROUPS={
        "😀 😃 😄 😁 😆 😅 😂 🤣 😊 😇 🙂 🙃 😉 😌 😍 🥰 😘 😋 😎 🤔 😭 😴 😡 🥺",
        "👍 👎 👏 🙌 🤝 🙏 👋 ✋ 👌 ✌️ 💪 👀 🧠 👩 👨 🧑 👧 👦 👶 👩‍💻 👨‍💻 👨‍👩‍👧‍👦 👍🏽 🫶",
        "❤️ 🧡 💛 💚 💙 💜 🖤 🤍 💕 💖 💗 💝 💔 💯 🔥 ✨ ⭐ 🌟 🎉 🎊 🎈 🎁 🎂 🥳",
        "🐶 🐱 🐭 🐹 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐸 🐷 🐵 🐔 🐧 🦄 🦋 🌸 🌹 🌻 🌈 ☀️ 🌙",
        "🍎 🍊 🍋 🍌 🍉 🍇 🍓 🍒 🥑 🍞 🥐 🍔 🍟 🍕 🍜 🍣 🍙 🍰 🍪 🍫 🍦 ☕ 🍵 🧋",
        "⚽ 🏀 🎾 🏆 🎮 🎯 🎵 🎧 🎤 🎸 🚀 ✈️ 🚗 🚲 🏠 🌍 💡 📚 ✏️ 📎 📁 ✅ ❌ 🇨🇳"
    };
    private void showEmoji() {
        if(editor==null)return;
        EditText input=editor;String peer=selected;int generation=editorGeneration;
        int start=Math.max(0,Math.min(input.getSelectionStart(),input.getSelectionEnd())),end=Math.max(start,
                Math.max(input.getSelectionStart(),input.getSelectionEnd()));
        LinearLayout content=column();content.setContentDescription("表情网格");List<Button> picks=new ArrayList<>();
        String[] categories={"笑脸与心情","手势与人物","爱心与庆祝","动物与自然","食物与饮料","活动与物品"};
        int cell=Math.max(dp(48),
                (int)Math.ceil(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,24,
                getResources().getDisplayMetrics()))+dp(16));
        int columns=Math.max(1,Math.min(8,(getResources().getDisplayMetrics().widthPixels-dp(52))/cell));
        for(int group=0;group<EMOJI_GROUPS.length;group++) {
            TextView heading=text(categories[group],12,MUTED);
            heading.setPadding(dp(4),dp(group==0?0:12),0,dp(8));
            content.addView(heading);
            GridLayout grid=new GridLayout(this);
            grid.setColumnCount(columns);
            content.addView(grid,new LinearLayout.LayoutParams(-1,-2));
            int index=0;
            for(String emoji:EMOJI_GROUPS[group].split(" ")) {
                Button pick=button(emoji,false);
                pick.setTextSize(24);
                pick.setContentDescription(emoji);
                pick.setMinWidth(0);
                pick.setMinimumWidth(0);
                pick.setPadding(0,dp(4),0,dp(4));
                pick.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                        null,shape(Color.WHITE,CONTROL_RADIUS)));
                // 系统大字号时按文字实际高度展开，保留最小触摸高度。
                pick.setMinHeight(dp(48));pick.setMinimumHeight(dp(48));
                GridLayout.LayoutParams p=new GridLayout.LayoutParams(GridLayout.spec(index/columns),
                        GridLayout.spec(index%columns,1f));
                p.width=0;
                p.height=ViewGroup.LayoutParams.WRAP_CONTENT;
                grid.addView(pick,p);
                index++;
                picks.add(pick);
            }
        }
        Dialog dialog=sheet("表情",content,null,null);
        for(Button pick:picks) pick.setOnClickListener(v->{
            String emoji=pick.getText().toString();
            dialog.dismiss();
            if(editor!=input||editorGeneration!=generation||!selected.equals(peer))return;
            if(insertEmoji(input,emoji,start,end))input.requestFocus();
            else error("输入已满，未插入表情");
        });
    }
    static boolean insertEmoji(EditText input,String emoji,int start,int end) {
        int length=input.length();start=Math.max(0,Math.min(start,length));end=Math.max(start,Math.min(end,length));
        if(length-(end-start)+emoji.length()>MessageText.INPUT_LIMIT)return false;
        input.getText().replace(start,end,emoji);input.setSelection(start+emoji.length());return true;
    }
    ChatStore.Conversation conversation(String id) {
        if(service!=null) for(ChatStore.Conversation item:service.conversations()) if(item.peer.id().equals(id)) return item;
        return null;
    }
    private void open(String peer) {
        themeScrollPosition=null;
        saveDraft();
        selected=peer;
        if(service!=null) service.active(peer);
        renderPage();
    }
    private void acceptSystemShare(){
        if(shareHandled||systemSharePicker!=null||service==null||!service.online())return;
        Intent request=getIntent();
        String action=request.getAction();
        if(!Intent.ACTION_SEND.equals(action)&&!Intent.ACTION_SEND_MULTIPLE.equals(action))return;
        List<ChatStore.Conversation> choices=new ArrayList<>();
        for(ChatStore.Conversation c:service.conversations())if(c.peer.online)choices.add(c);
        if(choices.isEmpty())return;
        LinearLayout box=column();Dialog dialog=sheet("分享到飞Q · 选择联系人",box,null,null);
        systemSharePicker=dialog;
        dialog.setOnDismissListener(d->{
            systemSharePicker=null;
            if(!isChangingConfigurations()&&!isDestroyed())shareHandled=true;
        });
        for(ChatStore.Conversation contact:choices)fileAction(box,dialog,contact.displayName(),()->{
            shareHandled=true;
            try{
                ArrayList<Uri> uris=Intent.ACTION_SEND_MULTIPLE.equals(action)?request.getParcelableArrayListExtra(Intent.EXTRA_STREAM):new ArrayList<>();
                if(uris==null)uris=new ArrayList<>();
                if(Intent.ACTION_SEND.equals(action)){
                    Uri uri=request.getParcelableExtra(Intent.EXTRA_STREAM);
                    if(uri!=null)uris.add(uri);
                }
                if(uris.isEmpty()&&request.getClipData()!=null)for(int i=0;i<request.getClipData().getItemCount();i++){
                    Uri uri=request.getClipData().getItemAt(i).getUri();
                    if(uri!=null)uris.add(uri);
                }
                CharSequence text=request.getCharSequenceExtra(Intent.EXTRA_TEXT);
                if(!uris.isEmpty())service.sendFiles(contact.peer,uris);
                if(text!=null&&!text.toString().trim().isEmpty())service.send(contact.peer,
                        MessageText.normalizeLineBreaks(text.toString()),false,success->{});
                open(contact.peer.id());
            }catch(RuntimeException error){error("分享内容无效："+error.getMessage());}
        });
    }
    private void saveDraft() {
        if(isDestroyed() || editor==null || selected.isEmpty()) return;
        String text=editor.getText().toString();
        // 每次编辑即时保存；onStop 不再把已被服务清除的旧输入重新写回。
        if(!text.equals(editorSavedText)) { drafts.save(selected,text); editorSavedText=text; }
    }
    @Override public void sent(String peer) {
        if(archiveAnchor!=null && selected.equals(peer)){forceLatest=true;changed();}
    }
    @Override public void preparationAdded(String peer) {if(selected.equals(peer)){forceLatest=true;changed();}}
    @Override public void changed() {
        acceptSystemShare();
        updateReplyBar();
        if(resumed&&service!=null)service.clipboardInbox.copyPending(getIntent());
        loadTaskRows();
        if(tasksDialog!=null&&tasksDialog.isShowing()||historyDialog!=null&&historyDialog.isShowing())return;
        if(root==null || rendering) return; rendering=true;
        try {
            if(selected.isEmpty()) {
                SharedPreferences prefs=getSharedPreferences("settings",MODE_PRIVATE);
                long online=service==null?0:service.conversations().stream().filter(item->!item.hidden&&item.peer.online).count();
                subtitle.setText(online+" 人在线");
                if(ownAvatar!=null){bindAvatar(ownAvatar,"device:"+prefs.getString("device_id",""),"个人头像",false,prefs.getString("avatar","default"));ownAvatar.setContentDescription("个人头像，打开菜单");}
                if(adapter!=null) adapter.refresh();
                if(connect!=null) connect.setText(service!=null&&service.connectionActive()?"重试":"连接");
                if(connectionBar!=null) connectionBar.setVisibility(service!=null&&
                        service.online()?View.GONE:View.VISIBLE);
                if(empty!=null) empty.setText(search!=null&&!search.getText().toString().isEmpty()?"没有结果":"暂无会话");
            } else {
                String rawSaved=drafts.read(selected),saved=MessageText.normalizeLineBreaks(rawSaved);
                if(!saved.equals(rawSaved))drafts.save(selected,saved);
                if(editor!=null && !editor.getText().toString().equals(saved)) {
                    editorSavedText=saved;
                    editor.setText(saved);
                }
                ChatStore.Conversation item=conversation(selected);
                title.setText(item==null?"聊天":item.displayName());
                if(chatAvatar!=null) bindAvatar(chatAvatar,selected,item==null?"?":item.displayName(),item!=null&&
                        item.peer.online,item==null?null:item.peer.avatar);
                subtitle.setText(item==null?"正在读取会话…":(item.peer.online?"在线":"离线"));
                if(item!=null)title.setContentDescription(item.displayName()+" · "+item.peer.id());
                if(service!=null) {
                    transferStatus.setText(service.transferStatus().isEmpty()?"":service.transferStatus()+ (service.busy()?" · 点击取消":""));
                    transferStatus.setVisibility(service.transferStatus().isEmpty()||!service.preparing(selected).isEmpty()?View.GONE:View.VISIBLE);
                    if(chatLoading){chatReloadPending=true;return;}
                    String request=selected;
                    LinearLayout target=messages;
                    ChatService source=service;
                    long version=++historyRequestVersion,load=++chatLoadGeneration;
                    chatLoading=true;
                    // 同一联系人也可能已切出再切回；同时校验页面实例和请求版本，不能只比较 ID。
                    // 只拒绝已应用结果之前的回调，不因还有更新请求排队而让当前页面一直空白。
                    if(forceLatest){archiveAnchor=null;pendingMessageLocation=null;}
                    LanNode.Message anchor=archiveAnchor;
                    returnToLatest.setVisibility(anchor==null?View.GONE:View.VISIBLE);
                    source.chatPage(request,anchor,()->load==chatLoadGeneration&&!isDestroyed(),found->{
                        chatLoading=false;
                        if(!visible||isDestroyed()||isFinishing()||tasksDialog!=null&&tasksDialog.isShowing()||
                                historyDialog!=null&&historyDialog.isShowing()||service!=source||
                                !selected.equals(request)||messages!=target||anchor!=archiveAnchor||
                                version<historyAppliedVersion){
                            if(chatReloadPending){chatReloadPending=false;changed();}
                            return;
                        }
                        historyAppliedVersion=version;
                        if(anchor!=null && found.rows.isEmpty()) {
                            archiveAnchor=null;pendingMessageLocation=null;error("这条消息已删除");changed();return;
                        }
                        renderChatPage(found);
                        if(chatReloadPending){chatReloadPending=false;changed();}
                    },failure->{chatLoading=false;chatReloadPending=false;error(failure);});
                }
            }
        } finally { rendering=false; }
    }
    private void renderChatPage(ChatService.ChatPage page) {
        chatFiles.clear();
        chatFiles.putAll(page.files);
        unavailableChatFiles.clear();unavailableChatFiles.addAll(page.unavailable);
        chatMedia.clear();
        chatMedia.putAll(page.media);
        chatFileProgress.clear();
        chatFileProgress.putAll(page.progress);
        renderMessages(page.rows);
    }
    private ChatService.FileProgress chatProgress(LanNode.Message message,Protocol.Attachment file) {
        ChatService.FileProgress live=service==null?null:service.progress(selected,message.number,file.id,
                message.outgoing);
        return live!=null?live:chatFileProgress.get(ChatService.fileKey(selected,message.number,file.id,
                message.outgoing));
    }
    private boolean chatSaved(LanNode.Message message,Protocol.Attachment file) {
        String key=ChatService.fileKey(selected,message.number,file.id,message.outgoing);
        ChatService.FileProgress progress=service==null?null:service.progress(selected,message.number,file.id,
                message.outgoing);
        // 后台快照之后的新保存/删除结果优先，旧进度不能覆盖重新检查的文件存在性。
        if(progress!=null&&progress!=chatFileProgress.get(key)&&
                ChatService.wasStored(progress.state))return !progress.state.equals("本机文件已删除");
        return chatFiles.get(key)!=null;
    }
    void renderMessages(List<LanNode.Message> rows) {
        boolean sent=rows.stream().anyMatch(message->message.outgoing&&!displayedOutgoing.contains(message.number));
        if(!historySignature.isEmpty()&&!sent&&!forceLatest&&pendingMessageLocation==null&&
                scroll instanceof ChatScroll&&((ChatScroll)scroll).moving()){
            deferredChatRows=rows;
            return;
        }
        deferredChatRows=null;
        messageRows=new ArrayList<>(rows);
        Set<String> availableKeys=new HashSet<>();
        for(LanNode.Message message:rows)availableKeys.add(messageKey(message));
        messageMarks.retainAll(availableKeys);
        updateMessageSelection();
        StringBuilder fingerprint=new StringBuilder(selected);
        List<SendPreparationQueue.Preparation> preparing=service==null||archiveAnchor!=null?Collections.emptyList():service.preparing(selected);
        for(SendPreparationQueue.Preparation item:preparing)fingerprint.append('\0').append(item.id).append('\0').append(item.state);
        ChatStore.Conversation conversation=conversation(selected);
        SharedPreferences prefs=getSharedPreferences("settings",MODE_PRIVATE);
        String ownIdentity="device:"+prefs.getString("device_id",""), ownAvatar=prefs.getString("avatar","default"),
                peerAvatar=conversation==null?null:conversation.peer.avatar;
        String avatarSignature=selected+"\u0001"+peerAvatar+"\u0001"+ownIdentity+"\u0001"+ownAvatar;
        if(!avatarSignature.equals(messageAvatarSignature)) {
            // 每个会话只复用两张头像；资料变化不重建气泡，也不改变滚动位置。
            incomingMessageAvatar=new AvatarDrawable(this,selected,false,dp(2),SURFACE,ONLINE,peerAvatar);
            outgoingMessageAvatar=new AvatarDrawable(this,ownIdentity,false,dp(2),SURFACE,ONLINE,ownAvatar);
            messageAvatarSignature=avatarSignature;for(View avatar:messageAvatarViews)avatar.invalidate();
        }
        Map<String,String> rowSignatures=new HashMap<>();
        fingerprint.append(dayKey(System.currentTimeMillis()));
        for(LanNode.Message message:rows) {
            StringBuilder value=new StringBuilder(messageKey(message)).append('\0').append(message.state).append('\0').append(message.text).append('\0').append(message.time);
            value.append('\0').append(message.replyPacket).append('/').append(message.replyOutgoing)
                    .append('\0').append(message.replySender).append('\0').append(message.replyPreview);
            for(Protocol.Attachment file:message.files) {
                String fileKey=ChatService.fileKey(selected,message.number,file.id,message.outgoing);
                int[] box=chatMedia.get(fileKey);
                value.append('\0').append(file.id).append('\0').append(file.name).append('\0').append(file.size)
                        .append('\0').append(chatFiles.get(fileKey)).append('\0').append(unavailableChatFiles.contains(fileKey)).append('\0').append(box==null?"":box[0]+"x"+box[1]);
            }
            String signature=value.toString();
            rowSignatures.put(messageKey(message),signature);
            fingerprint.append('\0').append(signature);
        }
        boolean newOutgoing=!historySignature.isEmpty()&&rows.stream().anyMatch(m->m.outgoing&&
                !displayedOutgoing.contains(m.number));
        if(fingerprint.toString().equals(historySignature)) {
            transfersChanged();
            if(pendingMessageLocation!=null)positionBeforeDraw(false,scroll.getScrollY());
            else if(forceLatest) {forceLatest=false;scrollToLatest();}
            return;
        }
        fileProgressViews.clear(); progressPeer=selected;
        displayedOutgoing.clear(); for(LanNode.Message m:rows) if(m.outgoing) displayedOutgoing.add(m.number);
        int previousY=scroll.getScrollY();
        boolean bottom=scroll.getChildAt(0).getHeight()-previousY-scroll.getHeight()<dp(100);
        boolean first=historySignature.isEmpty();
        historySignature=fingerprint.toString();
        messageViews.clear();
        messageAvatarViews.clear();
        List<View> children=new ArrayList<>();
        Map<String,ChatRow> nextRows=new HashMap<>();
        Map<String,TextView> dates=new HashMap<>();
        for(int i=0;i<messages.getChildCount();i++){
            View child=messages.getChildAt(i);
            if(child instanceof TextView&&child.getTag() instanceof String)dates.put((String)child.getTag(),
                    (TextView)child);
        }
        int viewport=scroll.getWidth()>0?scroll.getWidth():getResources().getDisplayMetrics().widthPixels;
        int avatarGap=dp(6), avatarSlot=dp(48)+avatarGap;
        int rowWidth=viewport-messages.getPaddingLeft()-messages.getPaddingRight();
        int maxWidth=Math.max(dp(120),Math.min(dp(540),rowWidth-avatarSlot*2));
        String lastDate=""; int previewCount=0; float density=getResources().getDisplayMetrics().density;
        final String cardPeer=selected;final int cardGeneration=editorGeneration;
        for(int index=0;index<rows.size();index++) {
            final LanNode.Message m=rows.get(index); LanNode.Message next=index+1<rows.size()?rows.get(index+1):null;
            String date=dayKey(m.time); boolean newDay=!date.equals(lastDate);
            if(newDay) {
                TextView day=dates.get(date);String label=dayLabel(m.time);
                if(day==null){
                    day=text(label,12,Color.WHITE);
                    day.setTag(date);
                    day.setGravity(Gravity.CENTER);
                    day.setPadding(dp(10),dp(3),dp(10),dp(3));
                    day.setBackground(shape(serviceFill(),99));
                }
                else if(!label.contentEquals(day.getText()))day.setText(label);
                int topMargin=dp(lastDate.isEmpty()?0:6);
                if(day.getLayoutParams()==null||
                        ((LinearLayout.LayoutParams)day.getLayoutParams()).topMargin!=topMargin){
                    LinearLayout.LayoutParams d=new LinearLayout.LayoutParams(-2,-2);
                    d.gravity=Gravity.CENTER_HORIZONTAL;
                    d.topMargin=topMargin;
                    d.bottomMargin=dp(10);
                    day.setLayoutParams(d);
                }
                children.add(day);lastDate=date;
            }
            // 与 Windows 一致：同侧且相隔 5 分钟内的消息成组，组内间距收紧，只有组尾带尾巴。
            boolean groupFirst=newDay||!continues(rows.get(index-1),m), groupLast=next==null||!continues(m,next)||
                    !dayKey(next.time).equals(date);
            String key=messageKey(m),
                    rowSignature=rowSignatures.get(key)+"\0"+maxWidth+"/"+groupFirst+"/"+groupLast+"/"+Math.max(0,
                    24-previewCount);
            ChatRow cached=chatRows.get(key);
            if(cached!=null&&rowSignature.equals(cached.signature)) {
                children.add(cached.row);
                nextRows.put(key,cached);
                messageViews.put(key,cached.bubble);
                messageAvatarViews.add(cached.portrait);
                fileProgressViews.addAll(cached.progress);
                previewCount+=cached.previews;
                continue;
            }
            ChatRow built=new ChatRow();
            built.signature=rowSignature;
            int firstProgress=fileProgressViews.size(),firstPreview=previewCount;
            LinearLayout messageRow=row();messageRow.setGravity((m.outgoing?Gravity.END:Gravity.START)|Gravity.BOTTOM);
            LinearLayout.LayoutParams rp=new LinearLayout.LayoutParams(-1,-2);
            rp.bottomMargin=dp(groupLast?10:3);
            messageRow.setLayoutParams(rp);
            children.add(messageRow);
            View portrait=new View(this) {
                @Override protected void onDraw(Canvas canvas) {
                    super.onDraw(canvas);AvatarDrawable image=m.outgoing?outgoingMessageAvatar:incomingMessageAvatar;
                    image.setBounds(0,0,getWidth(),getHeight());image.draw(canvas);
                }
            };
            portrait.setContentDescription(m.outgoing?"我的资料":(conversation==null?"联系人":conversation.displayName())+"的资料");
            portrait.setFocusable(true);
            portrait.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                    null,shape(Color.WHITE,24)));
            portrait.setOnClickListener(v->{
                if(!cardPeer.equals(selected)||cardGeneration!=editorGeneration)return;
                if(m.outgoing)settings();
                else {
                    ChatStore.Conversation contact=conversation(cardPeer);
                    if(contact!=null)showContactProfile(contact);
                }
            });messageAvatarViews.add(portrait);
            LinearLayout.LayoutParams ap=new LinearLayout.LayoutParams(dp(48),dp(48));ap.bottomMargin=-dp(2);
            if(!m.outgoing){ap.rightMargin=avatarGap;messageRow.addView(portrait,ap);}else ap.leftMargin=avatarGap;
            final TextView[] menuStamp={null},messageText={null};
            final LanNode.Peer messageSource=conversation==null?null:conversation.peer;
            LinearLayout bubble=new LinearLayout(this) {
                private boolean cardTouch;
                @Override public boolean dispatchTouchEvent(MotionEvent event) {
                    // 整个手势固定路由，空白时间行交给卡片处理长按；滚动取消仍走原生触摸语义。
                    Rect menu=new Rect();
                    TextView target=menuStamp[0];
                    boolean row=target!=null&&target.getParent()==this;
                    if(row){target.getHitRect(menu);menu.left=Math.max(menu.left,menu.right-dp(48));}
                    // 图片上的时间胶囊整块可点；坐标转换后仍可在多选模式打开消息菜单。
                    else if(target!=null&&target.getWidth()>0){
                        menu.set(0,0,target.getWidth(),target.getHeight());
                        offsetDescendantRectToMyCoords(target,menu);
                    }
                    if(event.getActionMasked()==MotionEvent.ACTION_DOWN) {
                        boolean stampBlank=row&&event.getY()>=target.getTop()&&!menu.contains((int)event.getX(),
                                (int)event.getY());
                        cardTouch=(selectingMessages||stampBlank)&&!menu.contains((int)event.getX(),(int)event.getY());
                    }
                    if(cardTouch) {
                        boolean handled=onTouchEvent(event);
                        if(event.getActionMasked()==MotionEvent.ACTION_UP||
                                event.getActionMasked()==MotionEvent.ACTION_CANCEL)cardTouch=false;
                        return handled;
                    }
                    return super.dispatchTouchEvent(event);
                }
                @Override public boolean performClick() {
                    boolean handled=super.performClick();
                    if(!cardPeer.equals(selected)||cardGeneration!=editorGeneration)return handled;
                    if(selectingMessages){toggleMessage(m);return true;}
                    return handled;
                }
            };
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setClickable(true);
            bubble.setContentDescription("消息："+m.text);
            messageViews.put(messageKey(m),bubble);
            bubble.setBackground(new BubbleDrawable(m.outgoing?OUTGOING:SURFACE,bubbleShadow(),density,m.outgoing,
                    groupFirst,groupLast));
            boolean retryRow=m.outgoing&&(m.state.contains("未确认")||m.state.equals("发送失败"));
            boolean solo=m.replyPacket==0&&m.text.isEmpty()&&m.files.size()==1&&!retryRow&&(m.outgoing||conversation!=null)&&
                    previewCount<24;
            if(solo){
                Protocol.Attachment file=m.files.get(0);
                solo=MediaPreview.supported(file.name)&&chatFiles.get(ChatService.fileKey(cardPeer,m.number,file.id,
                        m.outgoing))!=null;
            }
            int mediaInset=dp(3),tail=dp(7);
            if(solo)bubble.setPadding(mediaInset+(m.outgoing?0:tail),mediaInset,mediaInset+(m.outgoing?tail:0),
                    mediaInset+dp(1));
            else bubble.setPadding(dp(m.outgoing?14:21),dp(8),dp(m.outgoing?21:14),0);
            FrameLayout soloFrame=null;
            messageRow.addView(bubble,new LinearLayout.LayoutParams(-2,-2));
            if(m.outgoing)messageRow.addView(portrait,ap);
            if(m.replyPacket>0) {
                LinearLayout quote=row();quote.setPadding(0,dp(4),0,dp(6));
                View marker=new View(this);marker.setBackgroundColor(BLUE);
                quote.addView(marker,new LinearLayout.LayoutParams(dp(3),-1));
                TextView summary=text((m.replySender==null?"引用消息":m.replySender)+"\n"+
                        (m.replyPreview==null?"原消息未在本机历史中":m.replyPreview),13,INK);
                summary.setPadding(dp(8),0,0,0);summary.setMaxLines(2);
                summary.setMaxWidth(maxWidth-dp(40));summary.setEllipsize(TextUtils.TruncateAt.END);
                quote.addView(summary);quote.setContentDescription("定位引用消息");quote.setFocusable(true);
                quote.setOnClickListener(v->{
                    if(service==null||!cardPeer.equals(selected)||cardGeneration!=editorGeneration)return;
                    ChatService source=service;
                    source.findMessage(cardPeer,m.replyPacket,m.replyOutgoing,original->{
                        if(service!=source||!cardPeer.equals(selected)||cardGeneration!=editorGeneration)return;
                        if(original==null)error("原消息已删除或未在本机历史中");
                        else locateHistoryMessage(cardPeer,original);
                    });
                });
                bubble.addView(quote);
            }
            if(!m.text.isEmpty()) {
                String normalized=MessageText.normalizeLineBreaks(m.text),preview=MessageText.preview(normalized);
                TextView content=text(preview,messageSize(),INK);
                messageText[0]=content;
                selectableMessage(content,m,messageSource,bubble,cardPeer,cardGeneration);
                MessageLinks.apply(content,BLUE);
                content.setMaxWidth(maxWidth-dp(35));
                content.setLineSpacing(dp(3),1);
                bubble.addView(content);
                if(!preview.equals(normalized)){
                    TextView more=text("查看全文",14,BLUE);
                    more.setMinHeight(dp(44));
                    more.setGravity(Gravity.CENTER_VERTICAL);
                    more.setFocusable(true);
                    more.setOnClickListener(v->showFullText(m.text));
                    bubble.addView(more);
                }
            }
            for(int fileIndex=0;fileIndex<m.files.size();fileIndex++) {
                Protocol.Attachment f=m.files.get(fileIndex);
                String fileKey=ChatService.fileKey(cardPeer,m.number,f.id,m.outgoing);Uri uri=chatFiles.get(fileKey);
                Runnable actions=m.outgoing?()->sentFileActions(uri,f.name,m,
                        conversation==null?null:conversation.peer,f.id):conversation==null?()->copyText("文件名",
                        f.name):()->fileActions(conversation.peer,m.number,f);
                Runnable tap=!m.outgoing&&conversation!=null&&uri==null?()->fileInvite(conversation.peer,m.number,
                        f):actions;
                Runnable longActions=()->{
                    if(cardPeer.equals(selected)&&cardGeneration==editorGeneration)showMessagePopup(m,messageSource,bubble,null,f.id,null);
                };
                int gap=bubble.getChildCount()==0?0:dp(fileIndex==0?6:4);
                if(uri!=null&&(m.outgoing||conversation!=null)&&MediaPreview.supported(f.name)&&previewCount++<24) {
                    int[] original=chatMedia.get(fileKey);if(original==null)original=new int[]{1600,900};
                    int width=Math.min(dp(solo?280:260),maxWidth-(solo?mediaInset*2+tail:dp(35)));
                    int[] box=mediaBox(original[0],original[1],width,dp(solo?320:240),dp(solo?148:120),dp(solo?100:76),
                            density);
                    int badgeBand=0;
                    if(solo){android.text.TextPaint paint=new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);paint.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,11,getResources().getDisplayMetrics()));
                        badgeBand=dp(10)+paint.getFontMetricsInt(null);box[1]=Math.max(box[1],2*badgeBand+dp(48));}
                    float round=dp(solo?12:10),sharp=dp(4);float[] corners={round,round,round,round};
                    if(solo)corners=m.outgoing?new float[]{round,groupFirst?round:sharp,sharp,
                            round}:new float[]{groupFirst?round:sharp,round,round,sharp};
                    int back=m.outgoing?OUTGOING:SURFACE;
                    FrameLayout frame=media.thumbnail(uri,f.name,new MediaPreview.Look(box[0],box[1],corners,blend(INK,
                            back,DARK?.14f:.07f),MUTED,DARK?0x24ffffff:0x14000000),()->openFile(uri,f.name,false),
                            longActions);
                    if(solo)((MediaPreview.Picture)frame.getChildAt(0)).reserveBadges(badgeBand);
                    LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(box[0],box[1]);
                    layout.topMargin=gap;
                    bubble.addView(frame,layout);
                    addMediaStatus(frame,m,f,conversation);
                    if(solo)soloFrame=frame;
                    else {
                        TextView caption=text(f.name,12,m.outgoing?outgoingMeta():MUTED);
                        caption.setSingleLine();
                        caption.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                        caption.setMinHeight(dp(26));
                        caption.setGravity(Gravity.CENTER_VERTICAL);
                        caption.setContentDescription(f.name+"，文件操作");
                        bubble.addView(caption,new LinearLayout.LayoutParams(box[0],-2));
                        caption.setOnClickListener(v->actions.run());
                        caption.setOnLongClickListener(v->{longActions.run();return true;});
                    }
                } else addFileCard(bubble,m,f,conversation,uri,Math.min(dp(250),maxWidth-dp(35)),gap,tap,longActions);
            }
            if(m.files.size()>1){
                TextView total=text("",12,MUTED);
                total.setMaxWidth(maxWidth-dp(35));
                bubble.addView(total);
                ChatService sourceService=service;
                ChatStore.Conversation sourceConversation=conversation;
                Runnable update=()->{
                    if(service!=sourceService||!cardPeer.equals(selected))return;
                    double bytes=0,done=0;int savedCount=0;
                    for(Protocol.Attachment file:m.files) {
                        ChatService.FileProgress p=chatProgress(m,file);
                        boolean saved=p!=null&&taskComplete(p.state);int percent=p==null?0:p.percent;
                        if(!m.outgoing&&sourceConversation!=null) {
                            saved=chatSaved(m,file);
                            if(!saved&&
                                    (p==null?ChatService.wasStored(m.state):ChatService.wasStored(p.state)))percent=0;
                        }
                        double weight=Math.max(1,file.size);
                        bytes+=weight;
                        done+=weight*(saved?100:percent)/100.0;
                        if(saved)savedCount++;
                    }
                    String label="总进度 "+(int)(done*100/bytes)+"% · 已保存 "+savedCount+" / "+m.files.size();
                    if(!label.contentEquals(total.getText()))total.setText(label);
                };fileProgressViews.add(update);update.run();
            }
            if(retryRow) {
                TextView retry=text("发送未确认 · 点击重试",13,BLUE);retry.setPadding(0,dp(8),0,dp(8));bubble.addView(retry);
                retry.setOnClickListener(v->{
                    if(conversation==null||service==null)return;
                    final LanNode.Peer retryPeer=conversation.peer; final int retryGeneration=editorGeneration;
                    confirm("重新发送","将更新原消息，不新增气泡；对方旧版客户端可能无法长期去重。","重新发送",()->{
                        if(service==null||retryGeneration!=editorGeneration||!selected.equals(retryPeer.id()))return;
                        retry.setEnabled(false);
                        service.retryMessage(retryPeer,m,success->{
                            if(isDestroyed())return;
                            retry.setEnabled(!success);
                            if(success&&retryGeneration==editorGeneration&&selected.equals(retryPeer.id())){
                                forceLatest=true;
                                changed();
                            }
                        });
                    });
                });
            }
            // 时间行保留整行点击高度并延伸到气泡底边，文字在行内垂直居中，气泡底部不再空出一截。
            TextView stamp=text("",10,solo?Color.WHITE:m.outgoing?outgoingMeta():MUTED);
            stamp.setText(messageMeta(new SimpleDateFormat("HH:mm",Locale.CHINA).format(new Date(m.time)),m,true,solo));
            stamp.setMaxWidth(maxWidth-dp(35));
            if(soloFrame!=null) {
                int near=dp(6),reach=dp(10);
                stamp.setSingleLine();
                stamp.setEllipsize(TextUtils.TruncateAt.START);
                stamp.setGravity(Gravity.CENTER);
                stamp.setBackground(new android.graphics.drawable.InsetDrawable(shape(0x73000000,10),reach,reach,near,
                        near));
                stamp.setPadding(reach+dp(7),reach+dp(2),near+dp(7),near+dp(2));
                int frameWidth=soloFrame.getLayoutParams().width;
                stamp.setMaxWidth(MediaPreview.video(m.files.get(0).name)?frameWidth*3/5:frameWidth);
                soloFrame.addView(stamp,new FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM|Gravity.END));
            } else {
                stamp.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
                bubble.addView(stamp,new LinearLayout.LayoutParams(-1,-2));
            }
            menuStamp[0]=stamp;
            final LanNode.Peer source=conversation==null?null:conversation.peer;
            bubble.setOnLongClickListener(v->{
                if(cardPeer.equals(selected)&&cardGeneration==editorGeneration){
                    if(selectingMessages)toggleMessage(m);
                    else if(messageText[0]!=null){
                        TextView text=messageText[0];text.requestFocus();text.performLongClick();
                        text.post(()->{if(cardPeer.equals(selected)&&cardGeneration==editorGeneration&&messageActionPopup==null)showMessagePopup(m,source,bubble,text,null,selectionMode);});
                    }
                    else showMessagePopup(m,source,bubble,null,null,null);
                }
                return true;
            });
            stamp.append("  ···");
            stamp.setContentDescription("消息操作：复制、转发、引用、删除、删除文件、多选");
            stamp.setMinHeight(dp(solo?36:m.files.isEmpty()?40:32));
            stamp.setOnClickListener(v->{if(source!=null) messageActions(m,source);});
            built.row=messageRow;built.bubble=bubble;built.portrait=portrait;built.previews=previewCount-firstPreview;
            built.progress.addAll(fileProgressViews.subList(firstProgress,fileProgressViews.size()));
            nextRows.put(key,built);
        }
        Set<String> preparationKeys=new HashSet<>();
        for(SendPreparationQueue.Preparation item:preparing) {
            preparationKeys.add(item.id);LinearLayout preparation=preparationRows.get(item.id);
            if(preparation==null) {
                preparation=row();preparation.setGravity(Gravity.END);preparation.setTag("preparation:"+item.id);
                LinearLayout.LayoutParams spacing=new LinearLayout.LayoutParams(-1,-2);spacing.bottomMargin=dp(10);preparation.setLayoutParams(spacing);
                LinearLayout card=column();card.setPadding(dp(14),dp(12),dp(21),dp(12));card.setBackground(new BubbleDrawable(OUTGOING,density,true));preparation.addView(card,new LinearLayout.LayoutParams(maxWidth,-2));
                TextView name=text(item.title,15,INK);name.setTypeface(android.graphics.Typeface.DEFAULT,android.graphics.Typeface.BOLD);name.setSingleLine();name.setEllipsize(TextUtils.TruncateAt.END);name.setTag("preparation-name");card.addView(name);
                TextView status=text("",13,outgoingMeta());status.setTag("preparation-status");status.setMaxLines(2);status.setEllipsize(TextUtils.TruncateAt.END);LinearLayout.LayoutParams detail=new LinearLayout.LayoutParams(-1,-2);detail.topMargin=dp(4);card.addView(status,detail);
                Button cancel=button("取消发送",false);cancel.setTag("preparation-cancel");cancel.setMinWidth(0);cancel.setMinimumWidth(0);cancel.setMinHeight(dp(32));cancel.setMinimumHeight(dp(32));cancel.setPadding(dp(10),dp(4),dp(10),dp(4));
                LinearLayout.LayoutParams action=new LinearLayout.LayoutParams(-2,-2);action.gravity=Gravity.END;action.topMargin=dp(8);card.addView(cancel,action);preparationRows.put(item.id,preparation);
            }
            LinearLayout card=(LinearLayout)preparation.getChildAt(0);card.getLayoutParams().width=maxWidth;
            ((TextView)card.findViewWithTag("preparation-name")).setText(item.title);((TextView)card.findViewWithTag("preparation-status")).setText(item.state);
            card.findViewWithTag("preparation-cancel").setOnClickListener(view->{if(service!=null)service.cancelPreparation(item.id);});children.add(preparation);
        }
        preparationRows.keySet().retainAll(preparationKeys);
        // 只移除或插入实际变化的行，保留其余文本布局、选区和已解码媒体。
        Set<View> retained=new HashSet<>(children);
        for(int i=messages.getChildCount()-1;i>=0;i--)if(!retained.contains(messages.getChildAt(i)))messages.removeViewAt(i);
        for(int i=0;i<children.size();i++){
            View child=children.get(i);
            if(messages.getChildAt(i)==child)continue;
            if(child.getParent()==messages)messages.removeView(child);
            messages.addView(child,i);
        }
        chatRows.clear();chatRows.putAll(nextRows);
        updateMessageSelection();
        boolean latest=first||bottom||newOutgoing||forceLatest; forceLatest=false;
        if(themeScrollPosition!=null){previousY=themeScrollPosition;latest=false;themeScrollPosition=null;}
        positionBeforeDraw(latest,previousY);
    }
    private void scrollToLatest() {
        positionBeforeDraw(true,0);
    }
    private static String dayKey(long time) {
        return new SimpleDateFormat("yyyy-MM-dd",Locale.CHINA).format(new Date(time));
    }
    // 日期胶囊文案与 Windows 相同：今天、昨天，其余显示月日，跨年时带年份。
    private static String dayLabel(long time) {
        Calendar now=Calendar.getInstance(),day=Calendar.getInstance();
        day.setTimeInMillis(time);
        String key=dayKey(time);
        if(key.equals(dayKey(now.getTimeInMillis()))) return "今天";
        int year=now.get(Calendar.YEAR);
        now.add(Calendar.DAY_OF_MONTH,-1);
        if(key.equals(dayKey(now.getTimeInMillis()))) return "昨天";
        return new SimpleDateFormat(day.get(Calendar.YEAR)==year?"M月d日":"yyyy年M月d日",
                Locale.CHINA).format(new Date(time));
    }
    private static boolean continues(LanNode.Message previous,LanNode.Message next) {
        long gap=next.time-previous.time;
        return previous.outgoing==next.outgoing&&gap>-60000&&gap<300000;
    }
    @Override public void transfersChanged() {
        if(taskAdapter!=null&&tasksDialog!=null&&tasksDialog.isShowing()){taskAdapter.requestRefresh();return;}
        if(historyDialog!=null&&historyDialog.isShowing())return;
        // 进度只更新当前卡片，不重新查询历史/创建全部气泡，也不改变用户的阅读位置。
        if(!visible||service==null||!selected.equals(progressPeer))return;
        if(scroll instanceof ChatScroll&&((ChatScroll)scroll).moving())return;
        if(!chatProgressPending){chatProgressPending=true;chatUpdates.postDelayed(refreshChatProgress,120);}
    }
    private CardState cardState(LanNode.Message message,Protocol.Attachment file,ChatStore.Conversation conversation) {
        CardState card=new CardState();ChatService.FileProgress progress=chatProgress(message,file);
        int fileIndex=message.files.indexOf(file);
        boolean outgoingUnavailable=message.outgoing&&fileIndex<message.localPaths.size()&&
                chatFiles.get(ChatService.fileKey(selected,message.number,file.id,true))==null;
        boolean saved=!message.outgoing&&conversation!=null&&chatSaved(message,file);
        int percent=progress!=null?progress.percent:saved?100:0;
        String state=progress!=null?progress.state:message.outgoing?(service.offering(selected,message.number,
                file.id)?"等待对方接收":"历史邀请 · 无活动传输"):saved?"已保存":"待接收 · 点击接收";
        if(!message.outgoing&&(progress==null||!taskActive(progress.state))) {
            if(saved){state="已保存";percent=100;}
            else if(unavailableChatFiles.contains(ChatService.fileKey(selected,message.number,file.id,false))){state=ReceivedStorage.UNAVAILABLE;percent=100;}
            else if(ChatService.wasStored(message.state)||progress!=null&&ChatService.wasStored(progress.state)){
                state="本机文件已删除";
                percent=0;
            }
        }
        if(outgoingUnavailable&&!taskEnded(state)&&!state.equals("已发送（非保存确认）")&&!state.contains("已撤销")&&!(progress!=null&&(TransferStage.movingBytes(state)||TransferStage.finishing(state))))state="文件已删除或不可用";
        if(taskComplete(state))percent=100;
        card.percent=percent;card.active=progress!=null&&taskActive(state);
        card.receivable=!message.outgoing&&!saved&&!card.active&&(state.startsWith("待接收")||state.contains("重试")||
                state.contains("续传")||state.contains("点击接收"));
        card.ended=!card.active&&!card.receivable&&(message.outgoing?outgoingUnavailable:!saved);
        String prefix=TransferStage.showsPercent(state,percent)?percent+"% · ":"";
        card.label=progress!=null&&progress.bytesPerSecond>0&&TransferStage.movingBytes(state)
                ?prefix+size((long)progress.bytesPerSecond)+"/s · "+state:prefix+state+" · "+size(file.size);
        return card;
    }
    private void addFileCard(LinearLayout bubble,LanNode.Message message,Protocol.Attachment file,
            ChatStore.Conversation conversation,Uri uri,int width,int gap,Runnable tap,Runnable actions) {
        String peer=selected;ChatService source=service;
        LinearLayout card=row();
        card.setMinimumHeight(dp(52));
        LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(width,-2);
        layout.topMargin=gap;
        bubble.addView(card,layout);
        FileBadge badge=new FileBadge(this,file.name);
        int[] initialColors=FileBadge.kindColors(file.name,isDarkTheme());
        badge.bind(FileBadge.FILE,0,initialColors[0],initialColors[1]);
        card.addView(badge,new LinearLayout.LayoutParams(dp(44),dp(44)));
        LinearLayout words=column();
        LinearLayout.LayoutParams textLayout=weight();
        textLayout.leftMargin=dp(10);
        card.addView(words,textLayout);
        TextView name=text(file.name,15,INK);
        name.setTypeface(null,Typeface.BOLD);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        words.addView(name);
        TextView label=text("",12,message.outgoing?outgoingMeta():MUTED);
        label.setMaxLines(2);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setPadding(0,dp(3),0,0);
        words.addView(label);
        card.setContentDescription(file.name+(message.outgoing&&uri==null?"，文件已删除或不可用":uri!=null?"，文件操作":"，接收文件"));
        card.setOnClickListener(v->tap.run());card.setOnLongClickListener(v->{actions.run();return true;});
        // 取消接收只放在叉号和状态文字上，点击文件名仍打开操作面板，避免误触清除断点。
        View.OnClickListener control=v->{
            if(service!=source||source==null||!selected.equals(peer))return;
            ChatService.FileProgress p=source.progress(peer,message.number,file.id,false);
            if(!message.outgoing&&p!=null&&p.task!=null)source.cancelFile(peer,message.number,file.id);
            else card.performClick();
        };
        badge.setOnClickListener(control);
        label.setOnClickListener(control);
        badge.setOnLongClickListener(v->card.performLongClick());
        label.setOnLongClickListener(v->card.performLongClick());
        Runnable update=()->{
            if(service!=source||source==null||!selected.equals(peer))return;
            CardState state=cardState(message,file,conversation);
            int[] colors=state.ended?new int[]{PALE,MUTED}:FileBadge.kindColors(file.name,isDarkTheme());
            badge.bind(state.active?(message.outgoing?FileBadge.SENDING:FileBadge.RECEIVING):state.receivable?FileBadge.DOWNLOAD:FileBadge.FILE,
                    state.percent,colors[0],colors[1]);
            if(!state.label.contentEquals(label.getText())){
                label.setText(state.label);
                badge.setContentDescription(file.name+"，"+state.label);
            }
        };
        fileProgressViews.add(update);update.run();
    }
    private static int[] mediaBox(int width,int height,int maxWidth,int maxHeight,int minWidth,int minHeight,
            float density) {
        // 普通照片保留比例；极长、极宽和小图才限制最小边，用居中裁切填满圆角框。
        float scale=Math.min(density,Math.min((float)maxWidth/width,(float)maxHeight/height));
        return new int[]{Math.max(Math.min(minWidth,maxWidth),Math.round(width*scale)),Math.max(Math.min(minHeight,
                maxHeight),Math.round(height*scale))};
    }
    private void addMediaStatus(FrameLayout frame,LanNode.Message message,Protocol.Attachment file,
            ChatStore.Conversation conversation) {
        String peer=selected;
        ChatService source=service;
        MediaPreview.Picture picture=(MediaPreview.Picture)frame.getChildAt(0);
        TextView label=text("",11,Color.WHITE);
        label.setSingleLine();
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setMaxWidth(frame.getLayoutParams().width-dp(12));
        label.setPadding(dp(7),dp(2),dp(7),dp(2));
        label.setBackground(shape(0x73000000,10));
        FrameLayout.LayoutParams layout=new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.START);
        layout.leftMargin=dp(6);
        layout.topMargin=dp(6);
        frame.addView(label,layout);
        Runnable update=()->{
            if(service!=source||source==null||!selected.equals(peer))return;
            CardState state=cardState(message,file,conversation);
            if(!state.label.contentEquals(label.getText())){
                label.setText(state.label);
                label.setContentDescription(file.name+"，"+state.label);
            }
            picture.progress(state.active?state.percent:-1);
        };
        fileProgressViews.add(update);update.run();
    }
    private long scrollPositionVersion;
    private void locateHistoryMessage(String peer,LanNode.Message message) {
        if(!selected.equals(peer))open(peer);
        finishSelection();endMessageSelection();forceLatest=false;
        pendingMessageLocation=messageKey(message);
        if(archiveAnchor!=null || !messageViews.containsKey(pendingMessageLocation))archiveAnchor=message;
        historyAppliedVersion=++historyRequestVersion;
        changed();
    }
    private void positionBeforeDraw(boolean latest,int previousY) {
        final ScrollView target=scroll; final String peer=selected;
        if(target==null) return;
        final long version=++scrollPositionVersion;
        // post 不保证在布局后执行；在首帧绘制前定位，避免先展示顶部再跳到末尾。
        target.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                if(target.getViewTreeObserver().isAlive()) target.getViewTreeObserver().removeOnPreDrawListener(this);
                if(!isDestroyed()&&scroll==target&&selected.equals(peer)&&version==scrollPositionVersion) {
                    if(pendingMessageLocation!=null) {
                        String key=pendingMessageLocation;
                        pendingMessageLocation=null;
                        View message=messageViews.get(key);
                        if(message==null){error("该消息已删除或不在当前可加载的聊天记录中。");return true;}
                        Rect bounds=new Rect(0,0,message.getWidth(),message.getHeight());
                        messages.offsetDescendantRectToMyCoords(message,bounds);
                        int available=target.getHeight()-target.getPaddingTop()-target.getPaddingBottom();
                        target.scrollTo(0,messages.getTop()+bounds.top-Math.max(dp(12),
                                (available-Math.min(bounds.height(),available-dp(24)))/2));
                        locatedMessage=key;updateMessageSelection();
                    } else target.scrollTo(0,latest?target.getChildAt(0).getHeight():previousY);
                }
                return true;
            }
        });
        target.invalidate();
    }
    private void forward(LanNode.Message message,LanNode.Peer source) {
        if(service==null||!service.online()) {error("请先连接局域网");return;}
        LinearLayout options=column();
        TextView hint=text(message.files.isEmpty()?"转发文本 · 选择联系人后确认发送":"转发 "+message.files.size()+" 个附件及正文 · 选择联系人",13,
                MUTED);
        hint.setPadding(dp(6),dp(4),dp(6),dp(14));options.addView(hint);
        LinearLayout contacts=column();ScrollView list=new ScrollView(this);list.addView(contacts);
        options.addView(list,new LinearLayout.LayoutParams(-1,dp(280)));
        final ChatStore.Conversation[] target={null};final boolean[] submitted={false};
        List<View> rows=new ArrayList<>();List<TextView> marks=new ArrayList<>();
        Button send=button("确认转发",true);send.setEnabled(false);send.setAlpha(.45f);
        LinearLayout footer=row();
        footer.setGravity(Gravity.END);
        footer.setPadding(0,dp(16),0,0);
        footer.addView(send,new LinearLayout.LayoutParams(-2,-2));
        options.addView(footer);
        for(ChatStore.Conversation c:service.conversations()) {
            if(!c.peer.online)continue;
            LinearLayout item=conversationChoice(c,true);
            TextView mark=text("",18,BLUE);
            mark.setGravity(Gravity.CENTER);
            item.addView(mark,new LinearLayout.LayoutParams(dp(28),dp(40)));
            marks.add(mark);
            item.setContentDescription("转发给 "+c.displayName());
            item.setFocusable(true);
            rows.add(item);
            contacts.addView(item,new LinearLayout.LayoutParams(-1,-2));
            item.setOnClickListener(v->{
                if(submitted[0])return;target[0]=c;
                for(int i=0;i<rows.size();i++){
                    boolean chosen=rows.get(i)==v;
                    rows.get(i).setSelected(chosen);
                    rows.get(i).setBackground(shape(chosen?BUBBLE:SURFACE,CONTROL_RADIUS));
                    marks.get(i).setText(chosen?"✓":"");
                }
                send.setEnabled(true);send.setAlpha(1f);
            });
        }
        if(rows.isEmpty()){
            contacts.addView(text("没有在线联系人，请先连接或添加联系人。",14,MUTED));
            list.getLayoutParams().height=dp(100);
        }
        Dialog chooser=sheet("转发到",options,null,null);
        send.setOnClickListener(v->{
            if(submitted[0]||target[0]==null||service==null)return;
            ChatStore.Conversation chosen=target[0];
            int page=editorGeneration;
            submitted[0]=true;
            send.setEnabled(false);
            send.setText("正在转发…");
            for(View item:rows)item.setEnabled(false);
            service.forward(source,message,chosen.peer,success->{
                if(isDestroyed()||isFinishing())return;
                submitted[0]=success;
                if(success){
                    chooser.dismiss();
                    error("已转发");
                    if(page==editorGeneration&&selected.equals(chosen.peer.id())){forceLatest=true;changed();}
                }
                else if(chooser.isShowing()){
                    hint.setText("转发未完成，请检查附件或连接后重试。");
                    send.setText("确认转发");
                    send.setEnabled(true);
                    for(View item:rows)item.setEnabled(true);
                }
            });
        });
    }
    LinearLayout conversationChoice(ChatStore.Conversation c,boolean online) {
        LinearLayout item=row();
        item.setMinimumHeight(dp(72));
        item.setPadding(dp(4),dp(6),dp(10),dp(6));
        item.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),shape(SURFACE,CONTROL_RADIUS),null));
        item.setFocusable(true);
        TextView avatar=text("",19,Color.WHITE);
        avatar.setGravity(Gravity.CENTER);
        bindAvatar(avatar,c.peer.id(),c.displayName(),online,c.peer.avatar);
        item.addView(avatar,new LinearLayout.LayoutParams(dp(56),dp(56)));
        LinearLayout identity=column();
        LinearLayout.LayoutParams slot=weight();slot.leftMargin=dp(10);item.addView(identity,slot);
        TextView name=text(c.displayName(),16,INK);
        name.setSingleLine();name.setEllipsize(c.duplicateName?TextUtils.TruncateAt.MIDDLE:TextUtils.TruncateAt.END);
        identity.addView(name,new LinearLayout.LayoutParams(-1,-2));
        TextView address=text(c.peer.endpoint.getAddress().getHostAddress()+":"+c.peer.endpoint.getPort(),12,MUTED);
        address.setSingleLine();address.setEllipsize(TextUtils.TruncateAt.END);address.setPadding(0,dp(4),0,0);
        identity.addView(address,new LinearLayout.LayoutParams(-1,-2));
        return item;
    }
    private void showFullText(String value) {
        TextView content=text(MessageText.normalizeLineBreaks(value),messageSize(),INK);
        selectable(content);
        content.setPadding(dp(4),dp(10),dp(4),dp(12));
        sheet("消息全文（长按选择复制）",content,"关闭",Dialog::dismiss);
    }
    private void messageActions(LanNode.Message message,LanNode.Peer source){
        View anchor=messageViews.get(messageKey(message));
        showMessagePopup(message,source,anchor==null?root:anchor,null,null,null);
    }
    private void showMessagePopup(LanNode.Message message,LanNode.Peer source,View anchor,TextView text,Integer fileId,ActionMode mode){
        closeMessagePopup();
        int generation=editorGeneration;
        List<MessageActionPopup.ActionItem> actions=new ArrayList<>();
        String body=MessageText.normalizeLineBreaks(message.text);
        actions.add(new MessageActionPopup.ActionItem("复制",!body.isEmpty()||!message.files.isEmpty(),false,()->{
            CharSequence value=text==null?null:text.getText();int start=text==null?-1:text.getSelectionStart(),end=text==null?-1:text.getSelectionEnd();
            String copied=value!=null&&start>=0&&end>=0&&start!=end?value.subSequence(Math.min(start,end),Math.max(start,end)).toString():body;
            if(copied.isEmpty())copied=String.join("、",message.files.stream().filter(file->fileId==null||file.id==fileId).map(file->file.name).collect(java.util.stream.Collectors.toList()));
            copyText("消息",copied);
        }));
        actions.add(new MessageActionPopup.ActionItem("转发",source!=null,false,()->{if(source!=null)forward(message,source);}));
        actions.add(new MessageActionPopup.ActionItem("引用",source!=null&&service!=null,false,()->{
            if(service==null||!selected.equals(source.id())||generation!=editorGeneration)return;
            service.setReply(source.id(),message);updateReplyBar();
            if(editor!=null)editor.requestFocus();
        }));
        actions.add(new MessageActionPopup.ActionItem(fileId==null?"删除消息":"删除记录",source!=null&&service!=null,true,()->{
            if(!selected.equals(source.id())||generation!=editorGeneration||service==null)return;
            if(fileId==null)requestDeleteMessages(Collections.singletonList(message));
            else {
                Protocol.Attachment file=message.files.stream().filter(item->item.id==fileId).findFirst().orElseThrow();ChatService current=service;
                confirm("删除此附件记录？",file.name+"\n将停止此附件尚未完成的传输并移除记录。同批其他附件、正文和本机文件保留。","删除记录",()->{
                    if(service==current&&selected.equals(source.id())&&generation==editorGeneration)current.deleteAttachmentRecord(source,message,fileId);
                });
            }
        }));
        boolean savedFiles=!message.outgoing&&source!=null&&message.files.stream().anyMatch(file->(fileId==null||file.id==fileId)&&chatFiles.get(ChatService.fileKey(source.id(),message.number,file.id,false))!=null);
        if(savedFiles)actions.add(new MessageActionPopup.ActionItem("删除文件",service!=null,true,()->{
            if(!selected.equals(source.id())||generation!=editorGeneration||service==null)return;
            if(fileId==null)requestDeleteReceivedFiles(Collections.singletonList(message));
            else {
                Protocol.Attachment file=message.files.stream().filter(item->item.id==fileId).findFirst().orElseThrow();ChatService current=service;
                confirm("删除这个文件？",file.name+"\n将删除本机保存的文件，聊天记录与对方文件保留。此操作无法撤销。","删除文件",()->{if(service==current&&selected.equals(source.id())&&generation==editorGeneration)current.deleteReceivedFile(source,message.number,file);});
            }
        }));
        actions.add(new MessageActionPopup.ActionItem("多选",source!=null,false,()->{if(selected.equals(source.id())&&generation==editorGeneration)beginMessageSelection(message);}));
        if(!message.outgoing&&source!=null&&service!=null&&message.files.stream().anyMatch(file->{
            if(fileId!=null&&file.id!=fileId)return false;
            String key=ChatService.fileKey(source.id(),message.number,file.id,false);
            ChatService.FileProgress progress=service.progress(source.id(),message.number,file.id,false);
            String state=progress==null?message.state:progress.state;
            return chatFiles.get(key)==null&&!Arrays.asList("已保存","本机文件已删除","已拒绝","对方已取消发送","已导入记录").contains(state);
        }))actions.add(new MessageActionPopup.ActionItem(fileId==null?"拒绝这批":"拒绝此文件",true,true,()->{
            if(service==null||!selected.equals(source.id())||generation!=editorGeneration)return;
            if(fileId==null)requestRejectFiles(source,message.number);
            else requestRejectFile(source,message.number,message.files.stream().filter(file->file.id==fileId).findFirst().orElseThrow());
        }));
        if(message.outgoing&&source!=null&&service!=null&&(fileId==null?service.canCancelOutgoing(source.id(),message.number):service.canCancelOutgoingFile(source.id(),message.number,fileId)))
            actions.add(new MessageActionPopup.ActionItem("取消发送",true,true,()->{
                if(!selected.equals(source.id())||generation!=editorGeneration)return;
                if(fileId==null)requestCancelOutgoing(message,source);else requestCancelOutgoingFile(source.id(),message,fileId,this::changed);
            }));
        if(!MessageText.preview(body).equals(body))actions.add(new MessageActionPopup.ActionItem("全文",true,false,()->showFullText(body)));
        if(!message.files.isEmpty())actions.add(new MessageActionPopup.ActionItem("文件操作",source!=null,false,()->{
            if(source==null||!selected.equals(source.id())||generation!=editorGeneration)return;
            Protocol.Attachment file=message.files.stream().filter(item->fileId==null||item.id==fileId).findFirst().orElseThrow();
            Uri uri=chatFiles.get(ChatService.fileKey(source.id(),message.number,file.id,message.outgoing));
            if(message.outgoing)sentFileActions(uri,file.name,message,source,file.id);else fileActions(source,message.number,file);
        }));
        MessageActionPopup popup=new MessageActionPopup(this,actions);messageActionPopup=popup;messagePopupSelectionMode=mode;
        popup.setOnDismissListener(()->{if(messageActionPopup==popup){messageActionPopup=null;messagePopupSelectionMode=null;if(mode!=null&&selectionMode==mode)finishSelection();}});
        popup.showNear(anchor);
    }
    private static String messageKey(LanNode.Message message) {return message.number+":"+message.outgoing;}
    private void beginMessageSelection(LanNode.Message message) {
        finishSelection();
        selectingMessages=true;
        messageMarks.clear();
        messageMarks.add(messageKey(message));
        updateMessageSelection();
    }
    private void toggleMessage(LanNode.Message message) {
        String key=messageKey(message);
        if(!messageMarks.add(key))messageMarks.remove(key);
        updateMessageSelection();
    }
    private void endMessageSelection() {selectingMessages=false;messageMarks.clear();updateMessageSelection();}
    private void updateMessageSelection() {
        if(messageSelectionBar!=null){
            messageSelectionBar.setVisibility(selectingMessages?View.VISIBLE:View.GONE);
            messageSelectionCount.setText("已选 "+messageMarks.size()+" 条");
            deleteSelectedMessages.setEnabled(!messageMarks.isEmpty());
            deleteSelectedFiles.setEnabled(messageRows.stream().anyMatch(message->messageMarks.contains(messageKey(message))&&
                    !message.outgoing&&!message.files.isEmpty()));
        }
        for(Map.Entry<String,View> entry:messageViews.entrySet()) {
            if(selectingMessages?messageMarks.contains(entry.getKey()):entry.getKey().equals(locatedMessage)){
                GradientDrawable border=shape(Color.TRANSPARENT,CONTROL_RADIUS);
                border.setStroke(dp(2),BLUE);
                entry.getValue().setForeground(border);
            }
            else entry.getValue().setForeground(null);
        }
    }
    private void requestCancelOutgoing(LanNode.Message message,LanNode.Peer target) {
        if(message==null||target==null||service==null)return;
        ChatService source=service;String peer=target.id();int generation=editorGeneration;
        confirm("取消发送？",message.files.isEmpty()?"将停止继续发送这条尚未确认送达的消息。":"将停止发送并撤销对方尚未接收的文件邀请；本机原文件会保留。","取消发送",()->{
            if(service!=source||!peer.equals(selected)||generation!=editorGeneration)return;
            source.cancelOutgoing(peer,message,success->{
                if(success&&!isDestroyed()&&!isFinishing()&&service==source&&peer.equals(selected)&&
                        generation==editorGeneration)changed();
            });
        });
    }
    private void requestCancelOutgoingFile(String peer,LanNode.Message message,int fileId,Runnable refresh) {
        ChatService source=service;if(source==null)return;
        confirm("取消发送此文件？","同批其他文件不受影响，本机原文件保留。","取消此文件",()->{
            if(service==source)source.cancelOutgoingFile(peer,message,fileId,success->{if(success&&service==source)refresh.run();});
        });
    }
    private void requestDeleteMessages(List<LanNode.Message> messages) {
        if(messages.isEmpty()||service==null)return;
        ChatService source=service;
        String peer=selected;
        int generation=editorGeneration;
        boolean undelivered=messages.stream().anyMatch(message->message.outgoing&&source.hasUndeliveredOutgoing(peer,
                message));
        String body=undelivered?"将停止发送尚未送达的消息并撤销对应文件邀请；只删除本机的消息记录，对方已收到的记录和本机附件文件会保留。":"仅删除这台设备上的记录，对方记录和附件文件会保留。";
        confirm(messages.size()==1?"删除这条消息？":"删除选中的 "+messages.size()+" 条消息？",body,"删除",()->{
            if(service!=source||!peer.equals(selected)||generation!=editorGeneration)return;
            source.deleteMessages(peer,messages,success->{if(success&&!isDestroyed()&&!isFinishing()&&service==source&&
                    peer.equals(selected)&&generation==editorGeneration){
                endMessageSelection();
                changed();
            }
            });
        });
    }
    private void requestDeleteSelectedFiles() {
        List<LanNode.Message> selectedRows=new ArrayList<>();
        for(LanNode.Message message:messageRows)if(messageMarks.contains(messageKey(message)))selectedRows.add(message);
        requestDeleteReceivedFiles(selectedRows);
    }
    private void requestDeleteReceivedFiles(List<LanNode.Message> selectedRows) {
        if(selectedRows.stream().noneMatch(message->!message.outgoing&&!message.files.isEmpty())) {
            error("所选消息没有接收附件，发送的原文件不能通过聊天删除");return;
        }
        if(service==null){error("连接服务尚未就绪，请稍后重试");return;}
        ChatService source=service;String peer=selected;int generation=editorGeneration;
        confirm("删除选中的本机文件？","将删除所选消息中已保存的本机接收文件；聊天记录保留，正在接收或处理的文件及已删除文件自动跳过。此操作无法撤销。","删除文件",()->{
            if(service!=source||!peer.equals(selected)||generation!=editorGeneration)return;
            source.deleteReceivedFiles(peer,selectedRows,result->{
                if(isDestroyed()||isFinishing()||service!=source||!peer.equals(selected)||
                        generation!=editorGeneration)return;
                if(result.skippedBusy==0)endMessageSelection();changed();
                if(result.deleted==0&&result.skippedDeleted==0&&
                        result.skippedBusy==0)error("所选消息没有已保存的本机文件（未接收附件请在传输任务中处理）");
                else error("已删除 "+result.deleted+" 个本机文件，"+result.skippedDeleted+" 个已删除跳过。"
                        +(result.skippedBusy>0?result.skippedBusy+" 个正在接收或处理的文件已跳过。":"")
                        +(result.unreceived>0?"（另有 "+result.unreceived+" 个未接收附件未处理）":""));
            });
        });
    }
    private void send() {
        ChatStore.Conversation current=conversation(selected); if(sending)return;
        if(service==null||!service.online()){error("请先连接局域网");return;}
        if(current==null){error("会话尚未就绪，请稍后重试");return;}
        String value=MessageText.normalizeLineBreaks(editor.getText().toString()); if(value.trim().isEmpty()) return;
        sending=true;sendingPeer=selected;updateSendFeedback();String peer=selected;saveDraft();
        service.send(current.peer,value,success->{
            if(isDestroyed() || isFinishing()) return;
            sending=false;sendingPeer="";updateSendFeedback();
            if(success && selected.equals(peer)) { forceLatest=true; changed(); }
        });
    }
    private void updateSendFeedback() {
        if(sendButton!=null){
            sendButton.setEnabled(!sending);
            sendButton.setAlpha(sending?.5f:1f);
            sendButton.setContentDescription(sending?"正在发送，请勿重复点击":"发送消息");
        }
        if(sendStatus!=null){
            boolean pending=sending&&selected.equals(sendingPeer),longText=editor!=null&&
                    MessageText.asFile(editor.getText().toString());
            sendStatus.setText(pending?"正在发送…":"长文本将作为 TXT 附件发送");
            sendStatus.setVisibility(pending||longText?View.VISIBLE:View.GONE);
        }
    }
    private void updateReplyBar() {
        if(replyBar==null)return;
        LanNode.Message reply=service==null?null:service.replyTarget(selected);
        replyBar.setVisibility(reply==null?View.GONE:View.VISIBLE);
        if(reply!=null){
            ChatStore.Conversation contact=conversation(selected);
            String sender=reply.outgoing?"我":contact==null?"对方":contact.displayName();
            replyLabel.setText(sender+" · "+ChatService.replySummary(reply));
        }
    }
    private void connect() {
        if(Build.VERSION.SDK_INT>=33&&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                10);
        try {
            startForegroundService(new Intent(this,ChatService.class));
        } catch(RuntimeException e) { error("无法启动连接："+e.getMessage()); }
    }
    private void restoreConnection() {
        if(!resumed || !visible || service==null || restoreAttempted) return;
        if(!ChatService.shouldRestoreConnection(this) || service.connectionActive()) return;
        // 安装器返回和服务绑定可能早于 onResume；页面真正回到前台后再启动前台服务。
        try { startForegroundService(new Intent(this,ChatService.class).setAction("restore"));restoreAttempted=true; }
        catch(RuntimeException e) { error("自动连接失败，可在菜单中重试："+e.getMessage()); }
    }
    private void showMenu(View anchor) {
        finishSelection();
        SharedPreferences prefs=getSharedPreferences("settings",MODE_PRIVATE);
        Dialog dialog=new Dialog(this,R.style.AppTheme);dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout page=column();page.setBackgroundColor(SURFACE);page.setTag("main-menu-page");
        LinearLayout heading=row();heading.setPadding(dp(8),0,dp(8),0);
        IconButton close=new IconButton(this,"back","关闭菜单",MUTED);heading.addView(close,new LinearLayout.LayoutParams(dp(48),dp(48)));close.setOnClickListener(v->dialog.dismiss());
        page.addView(heading,new LinearLayout.LayoutParams(-1,-2));
        ScrollView scroll=new ScrollView(this);themeScrollbar(scroll);scroll.setFillViewport(true);
        LinearLayout options=column();options.setPadding(dp(20),dp(12),dp(20),dp(24));
        TextView portrait=text("",24,INK);bindAvatar(portrait,"device:"+prefs.getString("device_id",""),"个人头像",false,prefs.getString("avatar","default"));
        portrait.setContentDescription("个人头像，打开设置");portrait.setFocusable(true);
        LinearLayout.LayoutParams portraitParams=new LinearLayout.LayoutParams(dp(112),dp(112));portraitParams.gravity=Gravity.CENTER_HORIZONTAL;portraitParams.bottomMargin=dp(28);options.addView(portrait,portraitParams);
        portrait.setOnClickListener(v->{dialog.dismiss();settings();});
        scroll.addView(options,new ScrollView.LayoutParams(-1,-2));page.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        Intent lastRemote=RemoteActivity.lastConnection(this);
        if(lastRemote!=null)fileAction(options,dialog,"上次远程连接",()->{
            ChatStore.Conversation remembered=conversation(getSharedPreferences("settings",
                    MODE_PRIVATE).getString("last_remote_peer",""));
            if(remembered==null){error("请从联系人重新打开一次远控，以核对设备身份");return;}
            if(lastRemote.getBooleanExtra("phone",false))openPhone(remembered);else openTools(remembered,true);
        });
        // 传输任务已移到主页顶栏；刷新改为会话列表下拉，菜单不再重复提供。
        String[] labels={"添加联系人","共享本机文件夹","允许控制本机","已移除的联系人","设置","关于","检查更新",service!=null&&
                service.canDisconnect()?"断开":"连接"};
        for(String label:labels) {
            fileAction(options,dialog,label,()->{
                if(label.equals("允许控制本机"))startActivity(new Intent(this,PhoneRemoteActivity.class));
                else if(label.equals("共享本机文件夹")) sharing();
                else if(label.equals("已移除的联系人")) hiddenConversations();
                else if(label.equals("设置")) settings();
                else if(label.equals("添加联系人")) addPeer();
                else if(label.equals("断开")) {
                    if(service!=null) service.disconnect();
                } else if(label.equals("关于")) showAbout();
                else if(label.equals("检查更新"))checkUpdates();
                else connect();
            });
        }
        showFullPage(dialog,page,true);
    }
    private Dialog updateDialog;
    private void checkUpdates() {
        if(updateDialog!=null&&updateDialog.isShowing())return;
        TextView state=text("正在检查更新…",15,INK);
        Dialog dialog=sheet("检查更新",state,null,null);updateDialog=dialog;
        Thread check=new Thread(()->{
            try {
                UpdateChecker result=UpdateChecker.check();
                runOnUiThread(()->{
                    if(isDestroyed()||!dialog.isShowing())return;
                    if(UpdateChecker.compare(result.version,BuildConfig.VERSION_NAME)>0){
                        dialog.dismiss();
                        confirm("发现新版 "+result.version,"当前版本 "+BuildConfig.VERSION_NAME,"打开下载页",()->{
                            try{startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(result.page)));}catch(ActivityNotFoundException unavailable){error("系统没有可用的浏览器");}
                        });
                    }else state.setText("当前已是最新版本 "+BuildConfig.VERSION_NAME);
                });
            }catch(Exception failure){runOnUiThread(()->{if(!isDestroyed()&&dialog.isShowing())state.setText(failure instanceof java.net.SocketTimeoutException?"检查更新超时，请稍后重试":failure instanceof java.net.UnknownHostException?"无法连接更新服务器，请检查网络":failure.getMessage()==null?"检查更新失败，请稍后重试":failure.getMessage());});}
        },"check-update");check.setDaemon(true);check.start();
    }
    private void showAbout() {
        LinearLayout content=column(),brand=row();brand.setPadding(0,dp(4),0,dp(10));
        ImageView logo=new ImageView(this);
        logo.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        logo.setContentDescription("飞Q图标");
        brand.addView(logo,new LinearLayout.LayoutParams(dp(48),dp(48)));
        LinearLayout identity=column();
        identity.setPadding(dp(14),0,0,0);
        TextView name=text("飞Q",20,INK);
        name.setTypeface(null,Typeface.BOLD);
        identity.addView(name);
        identity.addView(text("Android  "+BuildConfig.VERSION_NAME+" · 局域网聊天与文件传输",12,MUTED));
        brand.addView(identity,weight());
        content.addView(brand);
        LinearLayout repository=row();repository.setPadding(dp(12),dp(10),dp(12),dp(10));
        GradientDrawable repoBg=shape(PALE,CONTROL_RADIUS);repoBg.setStroke(dp(1),LINE);
        repository.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                repoBg,null));
        repository.setFocusable(true);
        repository.setContentDescription("GitHub 仓库：github.com/noway1467/fq");
        IconButton source=new IconButton(this,"code","源码",BLUE);
        source.setClickable(false);
        source.setFocusable(false);
        source.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        repository.addView(source,new LinearLayout.LayoutParams(dp(38),dp(40)));
        LinearLayout labels=column();
        labels.setPadding(dp(8),0,0,0);
        labels.addView(text("GitHub 仓库",14,BLUE));
        labels.addView(text("github.com/noway1467/fq",12,MUTED));
        repository.addView(labels,weight());
        repository.setOnClickListener(v->{try{
            startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse(GITHUB_REPOSITORY)).addCategory(Intent.CATEGORY_BROWSABLE));
        }catch(ActivityNotFoundException e){error("没有可用的浏览器");}
        });
        content.addView(repository,new LinearLayout.LayoutParams(-1,-2));
        TextView note=text("默认 TLS 加密 · 首次核对配对码\n内置头像：Twemoji · CC BY 4.0（© Twitter, Inc. 及贡献者）",12,MUTED);
        note.setPadding(dp(2),dp(12),dp(2),0);
        note.setLineSpacing(dp(3),1);
        content.addView(note);
        sheet("关于飞Q",content,"确定",Dialog::dismiss);
    }
    private void hiddenConversations() {
        LinearLayout box=column();Dialog dialog=sheet("已移除的联系人",box,null,null);
        if(service==null)return;
        if(service.hiddenConversations().isEmpty())box.addView(text("没有已移除的联系人",14,MUTED));
        for(ChatStore.Conversation c:service.hiddenConversations())fileAction(box,dialog,"恢复 · "+c.displayName(),()->{
            if(service!=null)service.removeConversation(c.peer.id(),false,false,success->{});
        });
    }
    private void showContactProfile(ChatStore.Conversation c) {
        String peer=selected;int generation=editorGeneration;ChatService source=service;
        LinearLayout content=column();
        TextView avatar=text("",18,INK);
        bindAvatar(avatar,c.peer.id(),c.displayName(),c.peer.online,c.peer.avatar);
        avatar.setContentDescription("联系人资料头像，点击查看大图");
        LinearLayout.LayoutParams portrait=new LinearLayout.LayoutParams(dp(76),dp(76));
        portrait.gravity=Gravity.CENTER_HORIZONTAL;
        portrait.bottomMargin=dp(6);
        content.addView(avatar,portrait);
        avatar.setOnClickListener(v->showAvatarPreview(c.peer));
        EditText nickname=formField(content,"昵称",c.note==null||c.note.isEmpty()?c.peer.name:c.note);
        nickname.setContentDescription("联系人资料昵称");
        nickname.setHint("留空恢复对方昵称");
        nickname.setHintTextColor(MUTED);
        nickname.setFilters(new InputFilter[]{new InputFilter.LengthFilter(64)});
        LinearLayout infoCard=column();
        GradientDrawable cardBg=shape(PALE,CONTROL_RADIUS);
        cardBg.setStroke(dp(1),LINE);
        infoCard.setBackground(cardBg);
        infoCard.setPadding(dp(14),dp(4),dp(14),dp(10));
        if(c.peer.group!=null&&!c.peer.group.trim().isEmpty())profileField(infoCard,"部门",c.peer.group,"联系人资料部门");
        profileField(infoCard,"IP 地址",c.peer.endpoint.getAddress().getHostAddress()+":"+c.peer.endpoint.getPort(),
                "联系人资料地址");
        profileField(infoCard,"传输安全",c.peer.fingerprint==null?"旧版不支持":"TLS 加密","联系人安全状态");
        LinearLayout.LayoutParams cardParams=new LinearLayout.LayoutParams(-1,-2);
        cardParams.topMargin=dp(12);
        content.addView(infoCard,cardParams);
        if(c.peer.fingerprint!=null){
            Button forget=button("撤销设备信任",false);
            LinearLayout.LayoutParams fp=new LinearLayout.LayoutParams(-1,-2);
            fp.topMargin=dp(10);
            content.addView(forget,fp);
            forget.setOnClickListener(v->confirm("撤销设备信任","下次连接将重新核对两端配对码。","撤销",()->{
                if(service!=null)service.forgetSecurity(c.peer);
            }));
        }
        Dialog dialog=sheet("联系人资料",content,"保存",d->{
            if(service!=source||source==null||!selected.equals(peer)||editorGeneration!=generation){d.dismiss();return;}
            String value=nickname.getText().toString().trim();
            source.editConversation(c.peer.id(),value.equals(c.peer.name)?"":value,c.pinned);
            d.dismiss();
        });
        dialog.getWindow().setGravity(Gravity.CENTER);
        dialog.getWindow().setLayout(Math.min(getResources().getDisplayMetrics().widthPixels-dp(24),dp(420)),
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }
    private void profileField(LinearLayout content,String name,String value,String description) {
        if(content.getChildCount()>0){
            View divider=new View(this);
            divider.setBackgroundColor(LINE);
            LinearLayout.LayoutParams dpLine=new LinearLayout.LayoutParams(-1,dp(1));
            dpLine.topMargin=dp(8);
            content.addView(divider,dpLine);
        }
        TextView label=text(name,11,MUTED);label.setPadding(0,dp(8),0,dp(2));content.addView(label);
        TextView field=text(value,14,INK);
        field.setContentDescription(description);
        selectable(field);
        content.addView(field);
    }
    private void showAvatarPreview(LanNode.Peer peer) {
        String value=Protocol.normalizeAvatar(peer.avatar);Bitmap bitmap;
        if(value!=null&&value.startsWith("image:")) {
            byte[] data=java.util.Base64.getDecoder().decode(value.substring(6));
            bitmap=BitmapFactory.decodeByteArray(data,0,data.length);
        }
        else {
            bitmap=Bitmap.createBitmap(320,320,Bitmap.Config.ARGB_8888);
            AvatarDrawable face=new AvatarDrawable(this,peer.id(),false,0,SURFACE,ONLINE,value);
            face.setBounds(0,0,320,320);
            face.draw(new Canvas(bitmap));
        }
        if(bitmap==null){error("头像图片无法解码");return;}
        Dialog dialog=new Dialog(this,
                DARK?android.R.style.Theme_Material_NoActionBar:android.R.style.Theme_Material_Light_NoActionBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout content=column();
        content.setBackgroundColor(SURFACE);
        if(Build.VERSION.SDK_INT>=30){
            content.setOnApplyWindowInsetsListener((v,insets)->{
                Insets b=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
                v.setPadding(b.left,b.top,b.right,b.bottom);
                return insets;
            });
        }else content.setFitsSystemWindows(true);
        LinearLayout topBar=row();
        topBar.setGravity(Gravity.END);
        topBar.setPadding(dp(12),dp(10),dp(12),dp(6));
        Button close=button("关闭头像",false);
        close.setTextSize(14);
        close.setMinimumWidth(0);close.setMinWidth(0);
        close.setMinimumHeight(0);close.setMinHeight(dp(36));
        close.setPadding(dp(14),dp(6),dp(14),dp(6));
        close.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),shape(PALE,99),null));
        topBar.addView(close,new LinearLayout.LayoutParams(-2,-2));
        content.addView(topBar,new LinearLayout.LayoutParams(-1,-2));
        MediaPreview.ZoomImage image=new MediaPreview.ZoomImage(this);
        image.setContentDescription("头像大图");
        image.setBackgroundColor(SURFACE);
        image.setImageBitmap(bitmap);
        content.addView(image,new LinearLayout.LayoutParams(-1,0,1));
        dialog.setContentView(content);
        close.setOnClickListener(v->dialog.dismiss());
        dialog.setOnDismissListener(d->{image.setImageDrawable(null);bitmap.recycle();});
        SystemBars.apply(dialog.getWindow(),SURFACE,DARK);
        dialog.show();
        if(dialog.getWindow()!=null){
            dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT);
            SystemBars.apply(dialog.getWindow(),SURFACE,DARK);
        }
    }
    private void conversationMenu(ChatStore.Conversation c) {
        LinearLayout options=column();Dialog menu=sheet(c.displayName(),options,null,null);
        fileAction(options,menu,"设置备注",()->{
            LinearLayout box=column();
            EditText note=formField(box,"仅本机显示，留空恢复昵称",c.note==null?"":c.note);
            note.setFilters(new InputFilter[]{new InputFilter.LengthFilter(64)});
            sheet("联系人备注",box,"保存",dialog->{
                if(service!=null)service.editConversation(c.peer.id(),note.getText().toString(),c.pinned);
                dialog.dismiss();
            });
        });
        fileAction(options,menu,c.pinned?"取消置顶":"置顶会话",()->{
            if(service!=null)service.editConversation(c.peer.id(),c.note,!c.pinned);
        });
        fileAction(options,menu,"关联旧会话",()->historyStorageUi.associate(c));
        Switch sync=settingSwitch("剪贴板同步",service!=null&&service.clipboardSync.enabled(c.peer));
        sync.setContentDescription("剪贴板同步");
        sync.setMinHeight(dp(52));
        sync.setPadding(dp(12),dp(10),dp(12),dp(10));
        sync.setCompoundDrawablesWithIntrinsicBounds(new MenuIcon(this,"剪贴板同步",MUTED),null,null,null);
        sync.setCompoundDrawablePadding(dp(14));
        options.addView(sync,settingSpacing(2,2));
        boolean[] restoringSync={false},verifyingSync={false};
        sync.setOnCheckedChangeListener((view,enabled)->{
            if(service==null||restoringSync[0])return;
            if(!enabled) {
                try {service.clipboardSync.setEnabled(c.peer,false);}
                catch(java.io.IOException failure){restoringSync[0]=true;try{sync.setChecked(service.clipboardSync.enabled(c.peer));}finally{restoringSync[0]=false;}error(failure.getMessage());}
                return;
            }
            restoringSync[0]=true;try{sync.setChecked(false);}finally{restoringSync[0]=false;}
            if(verifyingSync[0])return;
            ChatService source=service;LanNode current=source.node;
            boolean trusted=current!=null&&current.isPeerTrusted(c.peer);
            String detail=trusted?"信任「"+c.displayName()+"」并开启剪贴板同步？开启后允许与该设备双向同步文字和图片，不写入聊天记录。":"确认信任「"+c.displayName()+"」并开启剪贴板同步？将先核对设备配对身份，开启后允许双向同步文字和图片，不写入聊天记录。";
            confirm("开启剪贴板同步",detail,"确认信任",()->{
                if(service!=source||isFinishing()||isDestroyed())return;
                LanNode activeNode=source.node;
                if(activeNode==null){error("请先连接局域网");return;}
                if(activeNode.isPeerTrusted(c.peer)){
                    try {source.clipboardSync.setEnabled(c.peer,true);restoringSync[0]=true;try{sync.setChecked(source.clipboardSync.enabled(c.peer));}finally{restoringSync[0]=false;}}
                    catch(java.io.IOException failure){error(failure.getMessage());}
                    return;
                }
                verifyingSync[0]=true;
                source.enableClipboardSync(c.peer,()->{
                    verifyingSync[0]=false;
                    if(service!=source||isFinishing()||isDestroyed())return;
                    restoringSync[0]=true;try{sync.setChecked(source.clipboardSync.enabled(c.peer));}finally{restoringSync[0]=false;}
                },message->{verifyingSync[0]=false;if(service==source&&!isFinishing()&&!isDestroyed())error(message);});
            });
        });
        fileAction(options,menu,"后台剪贴板（Shizuku）",this::showShizukuClipboard);
        fileAction(options,menu,"浏览共享文件",()->openTools(c,false));
        fileAction(options,menu,"控制 Windows 桌面",()->openTools(c,true));
        fileAction(options,menu,"控制 Android 手机",()->openPhone(c));
        fileAction(options,menu,"清空聊天记录",()->deleteConversation(c,true));
        fileAction(options,menu,"删除联系人",()->deleteConversation(c,false));
    }
    private void closeHistory() { if(historyDialog!=null){historyDialog.dismiss();historyDialog=null;} }
    private void openTools(ChatStore.Conversation conversation,boolean remote) {
        if(service==null){error("请先连接局域网");return;}
        ChatService source=service;source.openTool(conversation.peer,ToolsHttp.portFor(conversation.peer.endpoint.getPort()),
                remote?"remote":"share",false,intent->{if(service==source&&!isFinishing()&&!isDestroyed())launchTool(intent);});
    }
    void launchTool(Intent intent) {
        try {startActivity(intent);}
        catch(ActivityNotFoundException missing){error("share".equals(intent.getStringExtra("tool_mode"))?"设备没有可用的浏览器，无法打开共享文件夹":"无法打开远程控制页面");}
    }
    private void openPhone(ChatStore.Conversation conversation){
        if(service==null){error("请先连接局域网");return;}
        service.openTool(conversation.peer,PhoneRemoteAccess.portFor(conversation.peer.endpoint.getPort()),"remote",
                true,intent->{
            if(!isFinishing()&&!isDestroyed())startActivity(intent);
        });
    }
    private String folderDisplayName(Uri tree) {
        if(tree==null)return "";
        try {
            String docId=DocumentsContract.getTreeDocumentId(tree);
            Uri docUri=DocumentsContract.buildDocumentUriUsingTree(tree,docId);
            try(android.database.Cursor cursor=getContentResolver().query(docUri,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},null,null,null)) {
                if(cursor!=null&&cursor.moveToFirst()){
                    String name=cursor.getString(0);
                    if(name!=null&&!name.isEmpty())return name;
                }
            }
            int colon=docId.indexOf(':');
            String path=colon>=0?docId.substring(colon+1):docId;
            if(path.isEmpty())return "内部存储根目录";
            int slash=path.lastIndexOf('/');
            return slash>=0&&slash+1<path.length()?path.substring(slash+1):path;
        } catch(RuntimeException ignored) { return "已授权文件夹"; }
    }
    private void showTasks() { showTasks(""); }
    private void showTasks(String sourceKey) {
        if(tasksDialog!=null){tasksDialog.dismiss();return;}
        Dialog dialog=new Dialog(this);dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);tasksDialog=dialog;
        LinearLayout page=column();page.setBackgroundColor(SURFACE);page.setFocusableInTouchMode(true);
        LinearLayout header=row();header.setPadding(dp(8),dp(6),dp(12),dp(6));
        IconButton back=new IconButton(this,"back","返回",MUTED);
        header.addView(back,new LinearLayout.LayoutParams(dp(48),dp(48)));
        back.setOnClickListener(v->dialog.dismiss());
        TextView caption=text("传输任务",20,INK);
        caption.setTypeface(null,Typeface.BOLD);
        caption.setSingleLine();
        caption.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(caption,weight());
        page.addView(header);
        IconButton queueMenu=new IconButton(this,"more","传输任务操作",MUTED);
        header.addView(queueMenu,new LinearLayout.LayoutParams(dp(48),dp(48)));
        queueMenu.setOnClickListener(v->{
            if(service==null)return;
            ChatService source=service;
            LinearLayout options=column();
            Dialog menu=sheet("传输任务操作",options,null,null);
            fileAction(options,menu,"继续当前列表中的接收",this::continueCurrentReceives);
            fileAction(options,menu,"暂停当前列表中的接收",()->{if(service==source&&taskAdapter!=null){
                taskAdapter.refresh();
                source.pauseReceives(new ArrayList<>(taskAdapter.items));
            }
            });
            int queued=source.queuedTransfers();
            if(queued>0)fileAction(options,menu,"取消排队发送任务",()->confirm("取消排队发送任务？",
                    "取消尚未开始的 "+queued+" 项发送任务？正在传输和已保存的文件不受影响。","取消排队",()->{
                if(service==source)source.cancelQueuedTransfers();
            }));
        });
        LinearLayout controls=column();ScrollView controlScroll=new ScrollView(this) {
            @Override protected void onMeasure(int width,int height) {
                // 横屏、键盘和大字号下让顶部可滚动，列表始终保留剩余空间。
                int cap=Math.max(1,(int)(View.MeasureSpec.getSize(height)*.55f));
                super.onMeasure(width,View.MeasureSpec.makeMeasureSpec(cap,View.MeasureSpec.AT_MOST));
            }
        };controlScroll.addView(controls);page.addView(controlScroll,new LinearLayout.LayoutParams(-1,-2));
        EditText input=new EditText(this);
        configureInput(input);
        input.setSingleLine();
        input.setTextSize(15);
        input.setTextColor(INK);
        input.setHintTextColor(MUTED);
        input.setHint("搜索文件或设备");
        input.setPadding(dp(12),dp(5),dp(12),dp(5));
        input.setBackground(shape(PALE,CONTROL_RADIUS));
        MenuIcon taskSearchIcon=new MenuIcon(this,"搜索",MUTED);
        taskSearchIcon.setBounds(0,0,dp(17),dp(17));
        input.setCompoundDrawables(taskSearchIcon,null,null,null);
        input.setCompoundDrawablePadding(dp(7));
        input.setMinHeight(dp(40));
        input.setMinimumHeight(dp(40));
        LinearLayout.LayoutParams ip=new LinearLayout.LayoutParams(-1,-2);
        ip.setMargins(dp(16),dp(2),dp(16),dp(4));
        controls.addView(input,ip);
        TextView count=text("正在读取传输记录…",12,MUTED);count.setPadding(dp(20),dp(4),dp(20),dp(6));
        TaskAdapter tasks=new TaskAdapter(this,count,input,dialog,sourceKey);
        taskAdapter=tasks;
        controls.addView(tasks.sourceBar,0);
        LinearLayout filters=row();
        filters.setPadding(dp(12),0,dp(12),0);
        String[] names={"全部","进行中","待处理","已完成"};
        List<Button> picks=new ArrayList<>();
        for(int i=0;i<names.length;i++){
            final int index=i;
            Button pick=button(names[i],false);
            pick.setMinWidth(0);
            pick.setMinimumWidth(0);
            pick.setMinHeight(dp(36));
            pick.setMinimumHeight(dp(36));
            pick.setSingleLine();
            pick.setEllipsize(TextUtils.TruncateAt.END);
            pick.setPadding(0,dp(4),0,dp(4));
            filters.addView(pick,new LinearLayout.LayoutParams(0,-2,1));
            picks.add(pick);
            pick.setOnClickListener(v->{
                tasks.filter=index;
                for(int j=0;j<picks.size();j++){
                    picks.get(j).setTextColor(j==index?BLUE:MUTED);
                    picks.get(j).setBackground(shape(j==index?BUBBLE:SURFACE,CONTROL_RADIUS));
                }
                tasks.refresh();
            });
        }
        controls.addView(filters);controls.addView(count);picks.get(0).performClick();
        FrameLayout area=new FrameLayout(this);
        ListView rows=new ListView(this);
        rows.setDivider(null);
        rows.setAdapter(tasks);
        rows.setContentDescription("传输任务列表");
        area.addView(rows,new FrameLayout.LayoutParams(-1,-1));
        TextView emptyTasks=text("暂无传输任务\n收到或发送的文件会显示在这里",15,MUTED);
        tasks.empty=emptyTasks;
        emptyTasks.setGravity(Gravity.CENTER);
        emptyTasks.setLineSpacing(dp(8),1);
        area.addView(emptyTasks,new FrameLayout.LayoutParams(-1,-1));
        rows.setEmptyView(emptyTasks);
        page.addView(area,new LinearLayout.LayoutParams(-1,0,1));
        rows.setOnScrollListener(new AbsListView.OnScrollListener(){public void onScroll(AbsListView view,int first,
                int visible,int total){}public void onScrollStateChanged(AbsListView view,int state){
            tasks.scrolling=state!=SCROLL_STATE_IDLE;
            if(!tasks.scrolling)tasks.refresh();
        }
        });
        rows.setOnItemClickListener((parent,view,position,id)->taskActions(tasks.items.get(position)));
        input.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int start,int n,
                int after){}public void onTextChanged(CharSequence s,int start,int before,int n){
            tasks.requestSearch();
        }
        public void afterTextChanged(Editable e){}
        });
        dialog.setContentView(page);
        page.requestFocus();
        dialog.setOnDismissListener(d->{
            tasks.stop();
            if(selectionOwner==input)finishSelection();
            if(tasksDialog==dialog){
                tasksDialog=null;
                taskAdapter=null;
                loadingTasks=false;
                reloadTasksPending=false;
                if(visible&&!isDestroyed())changed();
            }
        });
        dialog.show();
        tasks.scheduleDayRefresh();
        Window window=dialog.getWindow();
        window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(SURFACE));
        window.setLayout(-1,-1);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        SystemBars.apply(window,SURFACE,DARK);
        page.setOnApplyWindowInsetsListener((v,insets)->{
            if(Build.VERSION.SDK_INT>=30){
                Insets pad=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
                v.setPadding(pad.left,pad.top,pad.right,pad.bottom);
            }else v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets;
        });
        page.requestApplyInsets();
        loadTaskRows();
    }
    void loadTaskRows() {
        if(tasksDialog==null||taskAdapter==null||service==null)return;
        if(loadingTasks){reloadTasksPending=true;return;}
        TaskAdapter expected=taskAdapter;ChatService source=service;loadingTasks=true;
        source.fileTasks(rows->{
            if(taskAdapter!=expected)return;
            loadingTasks=false;
            if(isDestroyed())return;
            if(source==service){
                expected.all=rows;
                expected.times.clear();
                if(!expected.scrolling&&resumed)expected.refresh();
                expected.scheduleStorageRefresh();
            }
            if(reloadTasksPending&&tasksDialog!=null&&tasksDialog.isShowing()){reloadTasksPending=false;loadTaskRows();}
        });
    }
    ChatService.FileProgress taskProgress(ChatStore.FileTask item) {
        ChatService.FileProgress live=service==null?null:service.progress(item.peer,item.message.number,item.file.id,
                item.message.outgoing);
        if(live!=null)return live;
        ChatStore.TransferState saved=item.savedProgress;
        return saved==null?null:new ChatService.FileProgress(saved.percent,saved.state,null);
    }
    String taskState(ChatStore.FileTask item) {
        if(item.unavailable)return ReceivedStorage.UNAVAILABLE;
        if(item.guestFile!=null)return item.stored?"已保存":"本机文件已删除";
        ChatService.FileProgress progress=taskProgress(item);
        if(!item.message.outgoing) {
            if(progress!=null&&taskActive(progress.state))return progress.state;
            if(progress!=null&&
                    ChatService.wasStored(progress.state))return progress.state.equals("本机文件已删除")?"本机文件已删除":"已保存";
            if(item.stored)return "已保存";
            if(ChatService.wasStored(item.message.state))return "本机文件已删除";
        }
        if(progress!=null)return progress.state;
        if(item.message.state!=null&&(item.message.state.equals("对方已取消发送")||item.message.state.equals("已拒绝")||
                item.message.state.equals("已取消发送")||item.message.state.equals("已导入记录")))return item.message.state;
        return item.message.outgoing?"等待对方接收":"待接收";
    }
    static boolean taskComplete(String state) { return state.equals("已保存")||state.equals("对方已校验保存"); }
    static boolean taskEnded(String state) {
        return taskComplete(state)||state.contains("已拒绝")||state.contains("已取消发送")||state.equals("本机文件已删除")||state.equals(ReceivedStorage.UNAVAILABLE)||state.equals("已导入记录");
    }
    static boolean taskActive(String state) {
        return TransferStage.active(state)&&!taskEnded(state);
    }
    String taskLabel(ChatStore.FileTask item,String state,ChatService.FileProgress progress) {
        int percent=taskComplete(state)?100:progress==null||state.equals("本机文件已删除")?0:progress.percent;
        String label=TransferStage.showsPercent(state,percent)?percent+"% · "+state:state;
        if(progress!=null&&progress.bytesPerSecond>0&&TransferStage.movingBytes(state)) {
            double seconds=item.file.size*(1-progress.percent/100.0)/progress.bytesPerSecond;
            label+=" · "+size((long)progress.bytesPerSecond)+"/s · 剩余约 "+(seconds>=60?(long)Math.ceil(seconds/60)+" 分钟":Math.max(1,
                    (long)Math.ceil(seconds))+" 秒");
        }
        return label;
    }
    Uri taskUri(ChatStore.FileTask item) {
        ChatService source=service;if(item.message.outgoing||source==null&&item.guestFile==null)return null;
        if(Looper.myLooper()!=Looper.getMainLooper()) {
            File local=item.guestFile!=null?item.guestFile:source.receivedFile(item.peer,item.message.number,item.file);
            return receivedStorage.readableUri(local,item.file.name);
        }
        if(item.unavailable)return null;
        ChatService.FileProgress live=source==null||item.guestFile!=null?null:source.progress(item.peer,item.message.number,item.file.id,false);
        if(live!=null){if("本机文件已删除".equals(live.state))return null;if("已保存".equals(live.state)&&live.openUri!=null)return live.openUri;}
        return item.stored?item.openUri:null;
    }
    void openTaskFile(ChatStore.FileTask item) {
        if(service==null||item.message.outgoing)return;
        Dialog owner=tasksDialog;long click=++fileClick;File local=item.guestFile==null?service.receivedFile(item.peer,item.message.number,item.file):item.guestFile;
        readFile(()->receivedStorage.readableUri(local,item.file.name),()->fileClick==click&&owner==tasksDialog&&owner!=null&&owner.isShowing(),uri->{
            if(uri!=null)openFile(uri,item.file.name,false);else error(receivedStorage.saved(local)==null?"本机文件已删除":ReceivedStorage.UNAVAILABLE);
        });
    }
    List<String> taskQuickActions(ChatStore.FileTask item,String state,ChatService.FileProgress progress,
            ChatStore.Conversation contact) {
        List<String> actions=new ArrayList<>();
        if(item.guestFile==null&&!item.message.outgoing&&service!=null&&contact!=null&&!taskEnded(state)) {
            if(progress!=null&&progress.task!=null) {actions.add("暂停");actions.add("取消");}
            else if(state.equals("排队中")) {actions.add("暂停排队");actions.add("拒绝");}
            else {
                actions.add((progress==null||progress.percent==0)&&state.startsWith("待接收")?"接收":"继续接收");
                actions.add("拒绝");
            }
        }
        if(!item.message.outgoing&&taskComplete(state)&&(item.guestFile!=null||service!=null))actions.add("打开");
        if(item.message.outgoing&&service!=null&&service.canCancelOutgoingFile(item.peer,
                item.message.number,item.file.id))actions.add("取消发送");
        return actions;
    }
    android.graphics.drawable.Drawable taskButtonBackground(boolean danger) {
        int fill=danger?blend(0xffd24e54,SURFACE,DARK?.22f:.10f):OUTGOING;
        GradientDrawable bg=shape(fill,8);
        return new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),bg,null);
    }
    int taskButtonInk(boolean danger) { return danger?(DARK?0xffffa0a5:0xffb42330):outgoingMeta(); }
    Button taskButton(LinearLayout row) {
        Button button=button("",false);button.setTextSize(12);button.setSingleLine(true);
        button.setPadding(dp(10),dp(4),dp(10),dp(4));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinimumHeight(0);
        button.setMinHeight(dp(32));
        button.setFocusable(false);
        button.setFocusableInTouchMode(false);
        LinearLayout.LayoutParams spacing=new LinearLayout.LayoutParams(-2,-2);
        row.addView(button,spacing);
        return button;
    }
    void requestCancelFile(ChatStore.FileTask item) {
        ChatService source=service;if(source==null)return;
        confirm("取消接收","已下载但尚未完成的数据将被清理，之后需要重新接收。","取消接收",()->{
            if(service==source)source.cancelFile(item.peer,item.message.number,item.file.id);
        });
    }
    void requestRejectFiles(LanNode.Peer peer,long packet) {
        ChatService source=service;if(source==null)return;
        confirm("拒绝这批文件？","将拒绝该消息中未接收的文件并清理断点；已保存的文件保留。","拒绝这批文件",()->{if(service==source)source.reject(peer,packet);});
    }
    void requestRejectFile(LanNode.Peer peer,long packet,Protocol.Attachment file) {
        ChatService source=service;if(source==null)return;
        confirm("拒绝此文件？",file.name+"\n将拒绝此文件并清理它的接收断点，同批其他文件和聊天记录保留。","拒绝此文件",()->{if(service==source)source.reject(peer,packet,file.id);});
    }
    void requestCancelOutgoingTask(ChatStore.FileTask item) {
        requestCancelOutgoingFile(item.peer,item.message,item.file.id,this::loadTaskRows);
    }
    private void continueCurrentReceives() {
        ChatService source=service;
        if(source==null||taskAdapter==null)return;
        taskAdapter.refresh();
        for(ChatStore.FileTask item:new ArrayList<>(taskAdapter.items)) {
            ChatStore.Conversation contact=conversation(item.peer);
            String state=taskState(item);
            if(item.guestFile==null&&contact!=null&&!item.message.outgoing&&!taskEnded(state)&&
                    !taskActive(state))source.receive(contact.peer,item.message.number,item.file);
        }
    }
    static String taskTime(long time,long now) {
        if(time<=0)return "";
        Calendar day=Calendar.getInstance(),current=Calendar.getInstance();
        day.setTimeInMillis(time);
        current.setTimeInMillis(now);
        if(day.get(Calendar.ERA)!=GregorianCalendar.AD||day.get(Calendar.YEAR)>9999)return "";
        boolean sameYear=day.get(Calendar.YEAR)==current.get(Calendar.YEAR);
        boolean today=sameYear&&day.get(Calendar.DAY_OF_YEAR)==current.get(Calendar.DAY_OF_YEAR);
        return new SimpleDateFormat(today?"HH:mm":sameYear?"MM-dd HH:mm":"yyyy-MM-dd HH:mm",
                Locale.CHINA).format(new Date(time));
    }
    private void taskActions(ChatStore.FileTask item) {
        if(item.message.outgoing){showTaskActions(item);return;}
        if(service==null&&item.guestFile==null)return;
        File local=item.guestFile!=null?item.guestFile:service.receivedFile(item.peer,item.message.number,item.file);
        Dialog owner=tasksDialog;long click=++fileClick;
        readFile(()->receivedStorage.readableUri(local,item.file.name),()->fileClick==click&&owner==tasksDialog&&(owner==null||owner.isShowing()),uri->{
            item.openUri=uri;item.stored=uri!=null;item.unavailable=uri==null&&receivedStorage.saved(local)!=null;showTaskActions(item);
        });
    }
    private void showTaskActions(ChatStore.FileTask item) {
        if(item.guestFile!=null) {
            LinearLayout box=column();
            box.addView(text("浏览器访客 · "+taskState(item),13,MUTED));
            Dialog dialog=sheet(item.file.name,box,null,null);
            Uri uri=item.openUri;
            if(uri!=null){
                fileAction(box,dialog,"打开文件",()->openFile(uri,item.file.name,false));
                fileAction(box,dialog,"打开方式…",()->openFileWith(uri,item.file.name,false,true));
                fileAction(box,dialog,"分享文件",()->openFile(uri,item.file.name,true));
                ChatService source=service;
                fileAction(box,dialog,"删除本机文件",()->confirm("删除这个文件？",
                        item.file.name+"\n将删除本机保存的文件，接收记录保留，无法重新接收。此操作无法撤销。","删除文件",()->{
                    if(source!=null&&service==source)source.deleteGuestFile(item.guestFile);
                }));
            }
            fileAction(box,dialog,"查看保存位置",()->showFileLocation(item.guestFile,item.file));
            fileAction(box,dialog,"复制文件名",()->copyText("文件名",item.file.name));return;
        }
        if(service==null)return;
        ChatStore.Conversation contact=conversation(item.peer);
        if(contact==null){error("联系人已移除，请重新添加后操作");return;}
        ChatService source=service;String state=taskState(item);Uri uri=item.openUri;
        LinearLayout content=column();
        content.addView(text(state+" · "+size(item.file.size),13,MUTED));
        Dialog actions=sheet(item.file.name,content,null,null);
        if(!item.message.outgoing&&uri!=null) {
            File local=source.receivedFile(item.peer,item.message.number,item.file);
            fileAction(content,actions,"打开文件",()->openFile(uri,item.file.name,false));
            fileAction(content,actions,"打开方式…",()->openFileWith(uri,item.file.name,false,true));
            fileAction(content,actions,"分享文件",()->openFile(uri,item.file.name,true));
            fileAction(content,actions,"查看保存位置",()->showFileLocation(local,item.file));
            fileAction(content,actions,"删除本机文件",()->confirm("删除这个文件？",
                    item.file.name+"\n将删除本机保存的文件，聊天记录与对方文件保留。此操作无法撤销。","删除文件",()->{
                if(service==source)source.deleteReceivedFile(contact.peer,item.message.number,item.file);
            }));
        } else if(!item.message.outgoing&&state.equals("本机文件已删除")) {
            fileAction(content,actions,"重新接收",()->{
                if(service==source)source.receive(contact.peer,item.message.number,item.file);
            });
        } else if(!item.message.outgoing&&!taskEnded(state)) {
            ChatService.FileProgress progress=taskProgress(item);
            if(progress!=null&&progress.task!=null) {
                fileAction(content,actions,"暂停并保留断点",()->{
                    if(service==source)source.pauseFile(item.peer,item.message.number,item.file.id);
                });
                fileAction(content,actions,"取消接收并清理断点",()->requestCancelFile(item));
            } else {
                String receive=(progress==null||progress.percent==0)&&state.startsWith("待接收")?"接收文件":"继续接收";
                fileAction(content,actions,receive,()->{
                    if(service==source)source.receive(contact.peer,item.message.number,item.file);
                });
                if(state.equals("排队中"))fileAction(content,actions,"暂停排队",()->{
                    if(service==source)source.pauseFile(item.peer,item.message.number,item.file.id);
                });
                if(progress!=null&&progress.percent>0||state.equals("已暂停"))fileAction(content,actions,"取消接收并清理断点",
                        ()->requestCancelFile(item));
            }
            fileAction(content,actions,"拒绝此文件",()->requestRejectFile(contact.peer,item.message.number,item.file));
            fileAction(content,actions,"继续当前列表中的接收",this::continueCurrentReceives);
        }
        if(item.message.outgoing&&service.canCancelOutgoing(item.peer,item.message.number)) {
            fileAction(content,actions,"取消发送",()->requestCancelOutgoingTask(item));
        }
        fileAction(content,actions,"查看所在会话",()->{
            if(tasksDialog!=null)tasksDialog.dismiss();
            locateHistoryMessage(item.peer,item.message);
        });
        fileAction(content,actions,"复制文件名",()->copyText("文件名",item.file.name));
    }
    private String guestFileName(Uri uri) {
        if(DocumentsContract.isTreeUri(uri)&&!DocumentsContract.isDocumentUri(this,uri))uri=DocumentsContract.buildDocumentUriUsingTree(uri,DocumentsContract.getTreeDocumentId(uri));
        try(android.database.Cursor cursor=getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME},null,null,null)) {
            if(cursor!=null&&cursor.moveToFirst()){
                String name=cursor.getString(0);
                if(name!=null&&!name.isEmpty())return name;
            }
        }catch(RuntimeException ignored){}
        String segment=uri==null?null:uri.getLastPathSegment();
        return segment==null||segment.isEmpty()?"已选文件":segment;
    }
    private void showGuest() {
        if(service==null||!service.online()){error("请先连接局域网");return;}
        ChatService source=service;
        GuestTransfer active=source.guestTransfer();
        boolean running=active!=null&&active.active();
        LinearLayout box=column();
        LinearLayout card=column();
        GradientDrawable cardBg=shape(PALE,CONTROL_RADIUS);cardBg.setStroke(dp(1),LINE);
        card.setBackground(cardBg);card.setPadding(dp(14),dp(12),dp(14),dp(12));
        LinearLayout topRow=row();
        long leftMinutes=running?active.remainingMinutes():0;
        TextView badge=text(running?"开放中 · 剩余约 "+leftMinutes+" 分钟":"未开启",12,running?ONLINE:MUTED);
        badge.setTypeface(null,Typeface.BOLD);
        badge.setPadding(dp(10),dp(4),dp(10),dp(4));
        badge.setBackground(shape(blend(running?ONLINE:MUTED,SURFACE,DARK?.28f:.14f),99));
        topRow.addView(badge);
        card.addView(topRow);
        if(running) {
            List<String> addresses=new ArrayList<>();
            try{
                addresses.addAll(service!=null?service.localAddresses():new LanNetwork(getSystemService(android.net.ConnectivityManager.class)).addresses());
            }catch(java.io.IOException e){error(e.getMessage());}
            for(String address:addresses) {
                String link=active.url(address);
                LinearLayout linkCard=column();
                GradientDrawable linkBg=shape(SURFACE,CONTROL_RADIUS);linkBg.setStroke(dp(1),LINE);
                linkCard.setBackground(linkBg);linkCard.setPadding(dp(12),dp(10),dp(12),dp(10));
                LinearLayout.LayoutParams lcp=new LinearLayout.LayoutParams(-1,-2);lcp.topMargin=dp(10);
                TextView ipLabel=text(address,12,BLUE);
                ipLabel.setTypeface(null,Typeface.BOLD);
                linkCard.addView(ipLabel);
                TextView urlView=text(link,12,MUTED);
                urlView.setTypeface(Typeface.MONOSPACE);
                urlView.setSingleLine();
                urlView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                urlView.setPadding(0,dp(3),0,dp(8));
                linkCard.addView(urlView);
                LinearLayout btnRow=row();
                Button copyBtn=button("复制链接",false);
                copyBtn.setTextColor(BLUE);copyBtn.setMinHeight(dp(38));copyBtn.setPadding(dp(10),dp(6),dp(10),dp(6));
                copyBtn.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                        shape(OUTGOING,CONTROL_RADIUS),null));
                copyBtn.setOnClickListener(v->copyText("临时传输链接",link));
                Button qrBtn=button("显示二维码",false);
                qrBtn.setMinHeight(dp(38));qrBtn.setPadding(dp(10),dp(6),dp(10),dp(6));
                GradientDrawable qrBg=shape(PALE,CONTROL_RADIUS);qrBg.setStroke(dp(1),LINE);
                qrBtn.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                        qrBg,null));
                qrBtn.setOnClickListener(v->{try{
                    startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(link+"&qr")));
                }catch(ActivityNotFoundException e){error("没有可用浏览器，请复制链接");}
                });
                LinearLayout.LayoutParams leftBtn=weight();
                leftBtn.rightMargin=dp(8);
                btnRow.addView(copyBtn,leftBtn);
                btnRow.addView(qrBtn,weight());
                linkCard.addView(btnRow);card.addView(linkCard,lcp);
            }
            LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,-2);
            cp.bottomMargin=dp(8);
            box.addView(card,cp);
            Dialog dialog=sheet("临时浏览器传输",box,null,null);
            LinearLayout sessionActions=row();
            Button receivedFiles=button("查看已接收文件",false);
            receivedFiles.setTextSize(14);receivedFiles.setMinimumWidth(0);receivedFiles.setMinWidth(0);
            receivedFiles.setMinimumHeight(0);receivedFiles.setMinHeight(dp(40));receivedFiles.setPadding(dp(12),dp(6),dp(12),dp(6));
            receivedFiles.setOnClickListener(v->{dialog.dismiss();showTasks("guest");});
            sessionActions.addView(receivedFiles,new LinearLayout.LayoutParams(-2,-2));
            if(active.allowText) {
                Button textTransfer=button("文本互传",false);
                textTransfer.setTextSize(14);textTransfer.setMinimumWidth(0);textTransfer.setMinWidth(0);
                textTransfer.setMinimumHeight(0);textTransfer.setMinHeight(dp(40));textTransfer.setPadding(dp(12),dp(6),dp(12),dp(6));
                textTransfer.setOnClickListener(v->{dialog.dismiss();showGuestText(source,active);});
                LinearLayout.LayoutParams textAction=new LinearLayout.LayoutParams(-2,-2);textAction.leftMargin=dp(8);
                sessionActions.addView(textTransfer,textAction);
            }
            box.addView(sessionActions);
            fileAction(box,dialog,"结束临时传输",()->{source.stopGuest();error("临时传输已结束，完整文件保留");});
            Handler countdownHandler=new Handler(Looper.getMainLooper());
            Runnable countdown=new Runnable() {
                @Override public void run() {
                    if(!dialog.isShowing()||isDestroyed())return;
                    if(source.guestTransfer()!=active||!active.active()) {
                        dialog.dismiss();
                        error("本次临时传输已结束，请重新开启生成新链接");
                        return;
                    }
                    badge.setText(String.format(Locale.ROOT,"开放中 · 剩余约 %d 分钟",active.remainingMinutes()));
                    countdownHandler.postDelayed(this,1000);
                }
            };
            countdownHandler.postDelayed(countdown,1000);
            badge.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) { }
                @Override public void onViewDetachedFromWindow(View view) { countdownHandler.removeCallbacks(countdown); }
            });
            return;
        }
        String summaryText=guestFiles.isEmpty()?"未选择分享文件":"已选 "+guestFiles.size()+" 项";
        TextView fileSummary=text(summaryText,14,INK);
        fileSummary.setTypeface(null,Typeface.BOLD);
        fileSummary.setPadding(0,dp(10),0,dp(4));
        card.addView(fileSummary);
        if(!guestFiles.isEmpty()) {
            List<Uri> selectedFiles=new ArrayList<>(guestFiles);TextView listPreview=text("正在读取文件名…",12,MUTED);
            readFile(()->{StringBuilder preview=new StringBuilder();int show=Math.min(3,selectedFiles.size());
                for(int index=0;index<show;index++){if(index>0)preview.append('\n');preview.append("· ").append(guestFileName(selectedFiles.get(index)));}
                if(selectedFiles.size()>show)preview.append("\n等共 ").append(selectedFiles.size()).append(" 项");return preview.toString();
            },()->listPreview.isAttachedToWindow()&&selectedFiles.equals(guestFiles),listPreview::setText);
            listPreview.setLineSpacing(dp(2),1);
            listPreview.setPadding(0,0,0,dp(8));
            card.addView(listPreview);
        }
        LinearLayout pickRow=row();pickRow.setPadding(0,dp(4),0,0);
        Button pickBtn=button(guestFiles.isEmpty()?"选择分享文件":"重新选择",false);
        pickBtn.setTextSize(13.5f);pickBtn.setTextColor(BLUE);
        pickBtn.setMinimumWidth(0);pickBtn.setMinWidth(0);
        pickBtn.setMinimumHeight(0);pickBtn.setMinHeight(dp(38));pickBtn.setPadding(dp(12),dp(6),dp(12),dp(6));
        pickBtn.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                shape(OUTGOING,CONTROL_RADIUS),null));
        LinearLayout.LayoutParams pickParams=weight();
        pickParams.rightMargin=dp(8);
        pickRow.addView(pickBtn,pickParams);
        Button folderBtn=button("添加文件夹",false);
        folderBtn.setTextSize(13.5f);
        folderBtn.setMinimumWidth(0);folderBtn.setMinWidth(0);
        folderBtn.setMinimumHeight(0);folderBtn.setMinHeight(dp(38));folderBtn.setPadding(dp(12),dp(6),dp(12),dp(6));
        GradientDrawable folderBg=shape(SURFACE,CONTROL_RADIUS);folderBg.setStroke(dp(1),LINE);
        folderBtn.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                folderBg,null));
        LinearLayout.LayoutParams folderParams=new LinearLayout.LayoutParams(-2,-2);
        if(!guestFiles.isEmpty())folderParams.rightMargin=dp(8);
        pickRow.addView(folderBtn,folderParams);
        Button clearBtn=null;
        if(!guestFiles.isEmpty()) {
            clearBtn=button("清空",false);
            clearBtn.setTextSize(13.5f);clearBtn.setTextColor(0xffd24e54);
            clearBtn.setMinimumWidth(0);clearBtn.setMinWidth(0);
            clearBtn.setMinimumHeight(0);clearBtn.setMinHeight(dp(38));clearBtn.setPadding(dp(12),dp(6),dp(12),dp(6));
            GradientDrawable clearBg=shape(SURFACE,CONTROL_RADIUS);clearBg.setStroke(dp(1),LINE);
            clearBtn.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                    clearBg,null));
            pickRow.addView(clearBtn,new LinearLayout.LayoutParams(-2,-2));
        }
        card.addView(pickRow);
        LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,-2);cp.bottomMargin=dp(10);box.addView(card,cp);

        LinearLayout uploadCard=column();
        GradientDrawable uploadBg=shape(PALE,CONTROL_RADIUS);uploadBg.setStroke(dp(1),LINE);
        uploadCard.setBackground(uploadBg);uploadCard.setPadding(dp(14),dp(4),dp(14),dp(8));
        Switch receive=settingSwitch("允许对方向我发送文件",guestUpload);
        uploadCard.addView(receive);
        receive.setOnCheckedChangeListener((button,checked)->guestUpload=checked);
        Switch allowText=settingSwitch("允许文本互传",guestText);allowText.setContentDescription("允许文本互传");
        allowText.setOnCheckedChangeListener((button,checked)->guestText=checked);uploadCard.addView(allowText);
        box.addView(uploadCard,new LinearLayout.LayoutParams(-1,-2));

        TextView lifetimeLabel=text("链接有效期（分钟，1–1440）",12,MUTED);
        lifetimeLabel.setPadding(dp(4),dp(10),0,dp(6));
        box.addView(lifetimeLabel);
        LinearLayout lifetimeRow=row();
        EditText lifetime=new EditText(this);
        configureInput(lifetime);
        lifetime.setSingleLine();
        lifetime.setTextSize(15);
        lifetime.setTextColor(INK);
        lifetime.setText(String.valueOf(GuestTransfer.lifetimeMinutes(this)));
        lifetime.setPadding(dp(14),dp(8),dp(14),dp(8));
        lifetime.setBackground(shape(PALE,CONTROL_RADIUS));
        lifetime.setMinHeight(dp(42));
        lifetime.setContentDescription("链接有效期（分钟）");
        lifetime.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams lpInput=weight();lpInput.rightMargin=dp(8);
        lifetimeRow.addView(lifetime,lpInput);
        Button saveLifetime=button("保存有效期",false);
        saveLifetime.setTextSize(14);
        saveLifetime.setMinimumWidth(0);saveLifetime.setMinWidth(0);
        saveLifetime.setMinimumHeight(0);saveLifetime.setMinHeight(dp(42));
        saveLifetime.setPadding(dp(14),dp(6),dp(14),dp(6));
        GradientDrawable saveBg=shape(SURFACE,CONTROL_RADIUS);saveBg.setStroke(dp(1),LINE);
        saveLifetime.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),saveBg,null));
        saveLifetime.setOnClickListener(v->{if(saveGuestLifetime(lifetime))error("有效期已保存，下次开启时使用");});
        lifetimeRow.addView(saveLifetime,new LinearLayout.LayoutParams(-2,-2));
        box.addView(lifetimeRow,new LinearLayout.LayoutParams(-1,-2));

        Dialog dialog=sheet("临时浏览器传输",box,"开启临时传输",d->{
            if(!saveGuestLifetime(lifetime))return;
            source.startGuest(new ArrayList<>(guestFiles),receive.isChecked(),allowText.isChecked(),success->{if(success)guestText=false;if(success&&!isDestroyed()&&
                    service==source){
                d.dismiss();
                showGuest();
            }
            });
        });
        pickBtn.setOnClickListener(v->{
            dialog.dismiss();
            try{
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE,
                        true).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),
                        27);
            }catch(ActivityNotFoundException e){error("系统文件选择器不可用");}
        });
        folderBtn.setOnClickListener(v->{dialog.dismiss();try{
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION|Intent.FLAG_GRANT_PREFIX_URI_PERMISSION),28);
        }catch(ActivityNotFoundException e){error("系统没有目录选择器");}});
        if(clearBtn!=null)clearBtn.setOnClickListener(v->{dialog.dismiss();guestFiles.clear();showGuest();});
    }
    private boolean saveGuestLifetime(EditText input) {
        try { GuestTransfer.saveLifetime(this,input.getText().toString());input.setError(null);return true; }
        catch(IllegalArgumentException|java.io.IOException e) { input.setError(e.getMessage());input.requestFocus();return false; }
    }
    private void showGuestText(ChatService source,GuestTransfer active) {
        if(service!=source||source.guestTransfer()!=active||!active.active()||!active.allowText)return;
        if(guestTextDialog!=null&&guestTextDialog.isShowing())guestTextDialog.dismiss();
        float density=getResources().getDisplayMetrics().density;
        LinearLayout box=column();
        TextView summary=text("收到 0 / 64 条 · 已发布 0 / 64 条",12,MUTED);summary.setPadding(dp(4),0,dp(4),dp(8));box.addView(summary);
        // 双方文本按会话内先后排成一条对话：访客在左、本机发布在右，气泡轮廓与主聊天一致。
        LinearLayout thread=column();thread.setPadding(dp(10),dp(10),dp(10),dp(12));
        TextView empty=text("还没有文本\n访客发来的显示在左侧，你发布的显示在右侧",13,MUTED);
        empty.setGravity(Gravity.CENTER);empty.setLineSpacing(dp(4),1f);empty.setPadding(dp(12),0,dp(12),0);
        thread.addView(empty,new LinearLayout.LayoutParams(-1,-1));
        ScrollView conversation=new ScrollView(this) { @Override protected void onMeasure(int width,int height) {
            // 对话区固定高度，条目增减不让面板跳动；键盘或横屏放不下时由整张面板滚动。
            int visible=root!=null&&root.getHeight()>0?root.getHeight():getResources().getDisplayMetrics().heightPixels;
            super.onMeasure(width,View.MeasureSpec.makeMeasureSpec(Math.max(dp(168),(int)(visible*.42f)),View.MeasureSpec.EXACTLY));
        } };
        conversation.setFillViewport(true);conversation.setBackground(shape(PALE,14));conversation.setClipToOutline(true);
        conversation.setNestedScrollingEnabled(true);conversation.setContentDescription("文本对话");themeScrollbar(conversation);
        conversation.addView(thread);box.addView(conversation,new LinearLayout.LayoutParams(-1,-2));
        EditText draft=new EditText(this);configureInput(draft);
        draft.setTextSize(16);draft.setTextColor(INK);draft.setHint("输入要发布给访客的纯文本");draft.setHintTextColor(MUTED);
        draft.setPadding(dp(15),dp(10),dp(15),dp(10));draft.setBackground(shape(PALE,CONTROL_RADIUS));draft.setMinHeight(dp(48));
        draft.setContentDescription("发送给访客的纯文本");
        draft.setSingleLine(false);draft.setMinLines(2);draft.setMaxLines(5);draft.setGravity(Gravity.TOP|Gravity.START);
        draft.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        draft.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        LinearLayout.LayoutParams draftParams=new LinearLayout.LayoutParams(-1,-2);draftParams.topMargin=dp(12);box.addView(draft,draftParams);
        LinearLayout sendRow=row();sendRow.setPadding(0,dp(8),0,0);
        TextView status=text("仅本次会话可见，结束自动清空",12,MUTED);status.setPadding(dp(4),0,0,0);sendRow.addView(status,weight());
        Button send=button("发布给访客",true);
        send.setTextSize(14);send.setMinimumWidth(0);send.setMinWidth(0);send.setMinimumHeight(0);send.setMinHeight(dp(38));send.setPadding(dp(14),dp(6),dp(14),dp(6));
        LinearLayout.LayoutParams sendParams=new LinearLayout.LayoutParams(-2,-2);sendParams.leftMargin=dp(8);
        sendRow.addView(send,sendParams);box.addView(sendRow,new LinearLayout.LayoutParams(-1,-2));
        Dialog dialog=sheet("文本互传",box,null,null);guestTextDialog=dialog;
        Handler handler=new Handler(Looper.getMainLooper());int[] shown={0,0};boolean[] stick={true},filled={false};
        // 每条对话行：组首显示「访客/我 · 时间」，同一方 3 分钟内连续的归为一组，组尾画尾角。
        class Line {
            GuestTransfer.TextEntry entry;boolean own;LinearLayout block,bubble;TextView stamp;
            boolean joins(Line previous){return previous.own==own&&Math.abs(entry.time-previous.entry.time)<180_000L;}
        }
        List<Line> lines=new ArrayList<>();SimpleDateFormat clock=new SimpleDateFormat("HH:mm",Locale.getDefault());
        Runnable clear=()->{draft.setText("");lines.clear();while(thread.getChildCount()>1)thread.removeViewAt(1);empty.setVisibility(View.VISIBLE);summary.setText("会话已结束");status.setText("");};
        Runnable regroup=()->{
            empty.setVisibility(lines.isEmpty()?View.VISIBLE:View.GONE);
            for(int i=0;i<lines.size();i++){
                Line line=lines.get(i);
                boolean first=i==0||!line.joins(lines.get(i-1)),last=i==lines.size()-1||!lines.get(i+1).joins(line);
                line.stamp.setVisibility(first?View.VISIBLE:View.GONE);
                ((LinearLayout.LayoutParams)line.block.getLayoutParams()).topMargin=i==0?0:first?dp(12):dp(3);
                line.bubble.setBackground(new BubbleDrawable(line.own?OUTGOING:SURFACE,bubbleShadow(),density,line.own,first,last));
                line.bubble.setPadding(dp(line.own?14:21),dp(8),dp(line.own?21:14),dp(3));
            }
            thread.requestLayout();
        };
        java.util.function.BiConsumer<GuestTransfer.TextEntry,Boolean> append=(entry,own)->{
            Line line=new Line();line.entry=entry;line.own=own;
            line.block=column();line.block.setGravity(own?Gravity.END:Gravity.START);
            line.stamp=text((own?"我":"访客")+" · "+clock.format(new Date(entry.time)),11.5f,MUTED);
            line.stamp.setPadding(own?0:dp(11),0,own?dp(11):0,dp(4));line.block.addView(line.stamp,new LinearLayout.LayoutParams(-2,-2));
            line.bubble=column();
            TextView content=text(MessageText.normalizeLineBreaks(entry.text),15,INK);content.setTextIsSelectable(true);content.setLineSpacing(dp(2),1f);
            // 竖向 LinearLayout 默认子项铺满宽度，会让气泡按「复制」按钮收窄并截断正文；正文显式按内容宽度测量。
            line.bubble.addView(content,new LinearLayout.LayoutParams(-2,-2));
            Button copy=button("复制",false);copy.setContentDescription(own?"复制我发布的文本":"复制访客文本");
            copy.setTextSize(12.5f);copy.setTextColor(BLUE);
            copy.setMinimumWidth(0);copy.setMinWidth(0);copy.setMinimumHeight(0);copy.setMinHeight(dp(30));copy.setPadding(dp(10),dp(2),dp(10),dp(2));
            copy.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf((BLUE&0xffffff)|0x2e000000),null,shape(Color.WHITE,8)));
            copy.setOnClickListener(v->{
                if(guestTextDialog!=dialog||service!=source||source.guestTransfer()!=active||!active.active()){clear.run();dialog.dismiss();return;}
                copyText("文本",entry.text);
            });
            LinearLayout.LayoutParams copyParams=new LinearLayout.LayoutParams(-2,-2);copyParams.topMargin=dp(2);copyParams.gravity=Gravity.END;
            line.bubble.addView(copy,copyParams);
            LinearLayout.LayoutParams bubbleParams=new LinearLayout.LayoutParams(-2,-2);
            if(own)bubbleParams.leftMargin=dp(44);else bubbleParams.rightMargin=dp(44);
            line.block.addView(line.bubble,bubbleParams);
            // 两个方向各自轮询；偶发跨方向迟到的条目按会话内先后插回原位。
            int at=lines.size();while(at>0&&lines.get(at-1).entry.order>entry.order)at--;
            lines.add(at,line);thread.addView(line.block,at+1,new LinearLayout.LayoutParams(-1,-2));
        };
        Runnable refresh=new Runnable() {
            @Override public void run() {
                if(!dialog.isShowing()||isDestroyed())return;
                if(guestTextDialog!=dialog||service!=source||source.guestTransfer()!=active||!active.active()){clear.run();dialog.dismiss();return;}
                List<GuestTransfer.TextEntry> inbox=active.texts(false),outbox=active.texts(true);
                if(inbox.size()>shown[0]||outbox.size()>shown[1]){
                    // 首次填充与本机刚发布时跳到最新；正在看旧文本时新到条目不抢滚动位置。
                    boolean follow=stick[0]||!filled[0]||conversation.getScrollY()+conversation.getHeight()>=thread.getHeight()-dp(48);
                    for(int i=shown[0];i<inbox.size();i++)append.accept(inbox.get(i),false);
                    for(int i=shown[1];i<outbox.size();i++)append.accept(outbox.get(i),true);
                    regroup.run();stick[0]=false;
                    boolean animate=filled[0];filled[0]=true;
                    if(follow)conversation.post(()->{if(animate)conversation.smoothScrollTo(0,thread.getHeight());else conversation.scrollTo(0,thread.getHeight());});
                }
                shown[0]=inbox.size();shown[1]=outbox.size();summary.setText("收到 "+shown[0]+" / 64 条 · 已发布 "+shown[1]+" / 64 条");
                handler.postDelayed(this,250);
            }
        };
        Runnable ended=()->handler.post(()->{clear.run();if(dialog.isShowing())dialog.dismiss();});active.textEnded=ended;
        send.setOnClickListener(v->{
            if(guestTextDialog!=dialog||service!=source||source.guestTransfer()!=active||!active.active()){clear.run();dialog.dismiss();return;}
            try{active.publishText(draft.getText().toString());draft.setText("");stick[0]=true;status.setText("已发布给本次会话的访客");status.setTextColor(MUTED);}
            catch(java.io.IOException error){status.setText(error.getMessage());status.setTextColor(0xffd24e54);}
        });
        draft.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { }
            @Override public void onViewDetachedFromWindow(View view) {handler.removeCallbacks(refresh);if(active.textEnded==ended)active.textEnded=()->{};clear.run();if(guestTextDialog==dialog)guestTextDialog=null;}
        });
        handler.post(refresh);
    }
    private void sharing() {
        if(service==null||!service.online()){error("请先连接局域网");return;}
        SharedFiles current=service.sharedFiles();List<Uri> savedTrees;
        try{
            savedTrees=new SharedFolderSettings(this).trees();
        }catch(java.io.IOException e){error(e.getMessage());return;}
        LinearLayout box=column();
        LinearLayout card=column();
        GradientDrawable cardBg=shape(PALE,CONTROL_RADIUS);cardBg.setStroke(dp(1),LINE);
        card.setBackground(cardBg);card.setPadding(dp(14),dp(14),dp(14),dp(14));
        LinearLayout topRow=row();
        boolean active=current!=null;
        TextView badge=text(active?"正在共享 · 只读":"未开启共享",12,active?ONLINE:MUTED);
        badge.setTypeface(null,Typeface.BOLD);
        badge.setPadding(dp(10),dp(4),dp(10),dp(4));
        badge.setBackground(shape(blend(active?ONLINE:MUTED,SURFACE,DARK?.28f:.14f),99));
        topRow.addView(badge);
        TextView safeNote=text("仅允许只读浏览与下载",12,MUTED);safeNote.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams safeParams=weight();safeParams.leftMargin=dp(8);topRow.addView(safeNote,safeParams);
        card.addView(topRow);
        String folderText=savedTrees.isEmpty()?"添加需要共享的文件夹":"已选择 "+savedTrees.size()+" / 20 个文件夹";
        TextView folderTextView=text(folderText,14,INK);
        folderTextView.setPadding(0,dp(10),0,active?dp(12):0);
        folderTextView.setMaxLines(2);
        folderTextView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        card.addView(folderTextView);
        if(active) {
            String codeValue=current.code();
            boolean validCode=codeValue.length()==6;
            LinearLayout codeCard=row();
            GradientDrawable codeBg=shape(SURFACE,CONTROL_RADIUS);codeBg.setStroke(dp(1),LINE);
            codeCard.setBackground(codeBg);codeCard.setPadding(dp(14),dp(10),dp(10),dp(10));
            LinearLayout codeLeft=column();
            codeLeft.addView(text("6 位连接码（10 分钟内有效）",11,MUTED));
            TextView codeView=text(codeValue,validCode?24:14,validCode?INK:0xffd24e54);
            if(validCode){codeView.setTypeface(Typeface.MONOSPACE,Typeface.BOLD);codeView.setLetterSpacing(0.18f);}
            codeView.setTextIsSelectable(true);codeView.setPadding(0,dp(2),0,0);
            codeLeft.addView(codeView);codeCard.addView(codeLeft,weight());
            if(validCode) {
                Button copy=button("复制",false);
                copy.setTextColor(BLUE);copy.setMinHeight(dp(38));copy.setPadding(dp(14),dp(6),dp(14),dp(6));
                copy.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                        shape(OUTGOING,CONTROL_RADIUS),null));
                copy.setOnClickListener(v->copyText("连接码",codeValue));
                LinearLayout.LayoutParams copyParams=new LinearLayout.LayoutParams(-2,-2);copyParams.leftMargin=dp(8);
                codeCard.addView(copy,copyParams);
            }
            card.addView(codeCard);
        }
        LinearLayout.LayoutParams cardParams=new LinearLayout.LayoutParams(-1,-2);cardParams.bottomMargin=dp(10);
        box.addView(card,cardParams);
        Dialog dialog=sheet("共享本机文件夹",box,null,null);
        for(Uri folder:savedTrees) {
            LinearLayout item=row();item.setPadding(dp(10),dp(6),0,dp(6));
            TextView title=text("正在读取文件夹名…",14,INK);
            readFile(()->folderDisplayName(folder),dialog::isShowing,title::setText);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            item.addView(title,weight());
            IconButton remove=new IconButton(this,"close","移除共享文件夹",MUTED);
            item.addView(remove,new LinearLayout.LayoutParams(dp(48),dp(48)));
            remove.setOnClickListener(v->confirm("移除共享文件夹","仅取消这个目录的共享，不删除文件；其他目录的连接保留，移除最后一个目录时停止共享。","移除",()->{
                ChatService expected=service;
                if(expected!=null)expected.removeSharedFolder(folder,success->{if(success&&!isDestroyed()){
                    dialog.dismiss();
                    sharing();
                }
                });
            }));
            box.addView(item);
        }
        if(current==null&&!savedTrees.isEmpty())fileAction(box,dialog,"开启已选文件夹",()->{
            ChatService expected=service;
            if(expected!=null)expected.shareFolders(savedTrees,success->{
                if(success&&!isFinishing()&&!isDestroyed()&&service==expected)sharing();
            });
        });
        fileAction(box,dialog,"添加文件夹并开启",()->{
            try {
                Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        |Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION|Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                if(!savedTrees.isEmpty())pick.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                        savedTrees.get(0));
                startActivityForResult(pick,24);
            }
            catch(ActivityNotFoundException e){error("系统没有可用的文件夹选择器");}
        });
        if(current!=null)fileAction(box,dialog,"停止共享",()->{if(service!=null)service.stopSharing();});
        fileAction(box,dialog,"清除已配对设备",()->{try{
            SharedFiles activeShared=service==null?null:service.sharedFiles();
            if(activeShared!=null)activeShared.forgetPairings();
            else new ToolsPairings(this).clearScope(false);
        }catch(java.io.IOException e){error(e.getMessage());}
        });
    }
    private CharSequence searchHighlight(String value,String query) {
        SpannableString spans=new SpannableString(value);
        if(query.isEmpty())return spans;
        for(int i=0;i+query.length()<=value.length();) {
            if(value.regionMatches(true,i,query,0,query.length())) {
                spans.setSpan(new android.text.style.BackgroundColorSpan(blend(0xfff4b92a,SURFACE,.48f)),i,
                        i+query.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i+=query.length();
            } else i++;
        }
        return spans;
    }
    private static String searchPreview(String value,String query) {
        value=MessageText.normalizeLineBreaks(value);
        query=MessageText.normalizeLineBreaks(query);
        String preview=MessageText.preview(value);
        if(ChatStore.contains(preview,query))return preview;
        for(int i=0;i+query.length()<=value.length();i++)if(value.regionMatches(true,i,query,0,query.length())) {
            int start=Math.max(0,i-60),end=Math.min(value.length(),i+Math.max(query.length(),180));
            if(start>0&&Character.isLowSurrogate(value.charAt(start)))start--;
            if(end<value.length()&&Character.isHighSurrogate(value.charAt(end-1)))end--;
            return (start>0?"… ":"")+value.substring(start,end)+(end<value.length()?" …":"");
        }
        return preview;
    }
    private void showHistory(ChatStore.Conversation conversation) {
        showHistory(conversation,"");
    }
    void showHistory(ChatStore.Conversation conversation,String initialQuery) {
        if(service==null)return;
        closeHistory();finishSelection();
        ChatService source=service;String page=selected;int generation=editorGeneration;
        Dialog dialog=new Dialog(this) {
            @Override public boolean dispatchTouchEvent(MotionEvent event){
                dismissSelectionOutside(event);
                return super.dispatchTouchEvent(event);
            }
        };dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);historyDialog=dialog;
        LinearLayout frame=column();
        frame.setBackground(shape(SURFACE,18));
        frame.setPadding(dp(16),dp(12),dp(16),dp(12));
        LinearLayout heading=row();
        TextView caption=text("聊天记录 · "+conversation.displayName(),18,INK);
        caption.setTypeface(null,Typeface.BOLD);
        caption.setMaxLines(2);
        caption.setEllipsize(TextUtils.TruncateAt.END);
        heading.addView(caption,weight());
        IconButton close=new IconButton(this,"close","关闭聊天记录",MUTED);
        heading.addView(close,new LinearLayout.LayoutParams(dp(44),dp(44)));
        close.setOnClickListener(v->dialog.dismiss());
        frame.addView(heading);
        LinearLayout categories=row();
        List<IconButton> filters=new ArrayList<>();
        String[] categoryNames={"全部记录","图片 / 视频","文件","链接"};
        String[] categoryIcons={"history","image","folder","link"};
        for(int index=0;index<categoryNames.length;index++){
            IconButton filter=new IconButton(this,categoryIcons[index],categoryNames[index],INK);
            filter.setTooltipText(categoryNames[index]);
            LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(dp(44),dp(40));slot.rightMargin=dp(8);
            categories.addView(filter,slot);filters.add(filter);
        }
        frame.addView(categories,settingSpacing(4,6));
        EditText input=new EditText(this);
        configureInput(input);
        input.setSingleLine();
        input.setTextSize(15);
        input.setTextColor(INK);
        input.setHintTextColor(MUTED);
        input.setHint("搜索消息或文件名");
        input.setContentDescription("搜索聊天记录");
        input.setText(initialQuery);
        input.setBackground(shape(PALE,CONTROL_RADIUS));
        input.setPadding(dp(12),dp(10),dp(14),dp(10));
        MenuIcon historySearchIcon=new MenuIcon(this,"搜索",MUTED);
        historySearchIcon.setBounds(0,0,dp(17),dp(17));
        input.setCompoundDrawables(historySearchIcon,null,null,null);
        input.setCompoundDrawablePadding(dp(7));
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(200)});
        frame.addView(input,new LinearLayout.LayoutParams(-1,-2));
        TextView count=text("正在读取聊天记录…",12,MUTED);
        count.setContentDescription("聊天记录搜索结果");
        count.setPadding(0,dp(10),0,dp(10));
        frame.addView(count);
        ListView results=new ListView(this);
        results.setContentDescription("聊天记录搜索列表");
        results.setDivider(null);
        results.setBackgroundColor(WALL);
        FrameLayout historyContent=new FrameLayout(this);
        frame.addView(historyContent,new LinearLayout.LayoutParams(-1,0,1));
        historyContent.addView(results,new FrameLayout.LayoutParams(-1,-1));
        ConversationBrowser browser=new ConversationBrowser(this,conversation,message->{dialog.dismiss();locateHistoryMessage(conversation.peer.id(),message);},true);
        View browserContent=browser.content();browserContent.setVisibility(View.GONE);
        historyContent.addView(browserContent,new FrameLayout.LayoutParams(-1,-1));
        LinearLayout navigation=row();
        navigation.setGravity(Gravity.CENTER_VERTICAL);
        navigation.setPadding(0,dp(8),0,0);
        frame.addView(navigation);
        navigation.setVisibility(View.GONE);
        LinearLayout numbers=row();navigation.addView(numbers,new LinearLayout.LayoutParams(0,-2,1));
        EditText destination=new EditText(this);
        configureInput(destination);
        destination.setSingleLine();
        destination.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        destination.setContentDescription("跳转页码");
        destination.setHint("页码");
        destination.setTextColor(INK);
        destination.setHintTextColor(MUTED);
        destination.setSelectAllOnFocus(true);
        destination.setTextSize(14);
        destination.setGravity(Gravity.CENTER);
        destination.setBackground(shape(PALE,CONTROL_RADIUS));
        destination.setPadding(dp(6),dp(4),dp(6),dp(4));
        destination.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_GO);
        LinearLayout.LayoutParams destParams=new LinearLayout.LayoutParams(dp(58),dp(38));
        destParams.leftMargin=dp(4);destParams.rightMargin=dp(6);
        navigation.addView(destination,destParams);
        Button jump=button("跳转",false);
        jump.setTextSize(13.5f);
        jump.setMinWidth(0);jump.setMinimumWidth(0);
        jump.setMinimumHeight(0);jump.setMinHeight(dp(38));
        jump.setPadding(dp(10),0,dp(10),0);
        navigation.addView(jump,new LinearLayout.LayoutParams(-2,dp(38)));
        List<LanNode.Message> matches=new ArrayList<>();
        class Presentation {
            final CharSequence stamp,content;
            final List<CharSequence> files=new ArrayList<>();
            Presentation(LanNode.Message message,String query,SimpleDateFormat date) {
                stamp=messageMeta(date.format(new Date(message.time))+" · "+(message.outgoing?"我":conversation.displayName()),
                        message,false);
                content=searchHighlight(searchPreview(message.text,query),query);
                for(Protocol.Attachment file:message.files)files.add(searchHighlight(file.name,query));
            }
        }
        List<Presentation> presentations=new ArrayList<>();
        java.util.concurrent.atomic.AtomicLong revision=new java.util.concurrent.atomic.AtomicLong();
        class ResultRow extends LinearLayout {
            final LinearLayout bubble=column();
            final TextView stamp=text("",12,MUTED),content=text("",messageSize(),INK);
            final List<TextView> files=new ArrayList<>();
            Presentation bound;
            Boolean outgoing;
            ResultRow(){
                super(MainActivity.this);
                setOrientation(LinearLayout.VERTICAL);
                setPadding(dp(10),dp(8),dp(10),dp(8));
                setFocusable(true);
                setContentDescription("定位到聊天消息");
                bubble.setPadding(dp(14),dp(10),dp(14),dp(10));addView(bubble);bubble.addView(stamp);
                content.setLineSpacing(dp(3),1);content.setPadding(0,dp(6),0,dp(4));bubble.addView(content);
            }
        }
        BaseAdapter adapter=new BaseAdapter() {
            public int getCount(){return matches.size();}
            public Object getItem(int position){return matches.get(position);}
            public long getItemId(int position){return position;}
            public View getView(int position,View recycled,ViewGroup parent) {
                LanNode.Message message=matches.get(position);Presentation display=presentations.get(position);
                ResultRow item=recycled instanceof ResultRow?(ResultRow)recycled:new ResultRow();
                long shown=revision.get();View.OnClickListener locate=v->{
                    if(shown!=revision.get()||historyDialog!=dialog||!dialog.isShowing()||!visible||isDestroyed()||
                            service!=source||generation!=editorGeneration||!page.equals(selected))return;
                    dialog.dismiss();locateHistoryMessage(conversation.peer.id(),message);
                };
                item.setOnClickListener(locate);
                if(item.bound!=display) {
                    item.bound=display;
                    item.stamp.setText(display.stamp);
                    item.content.setText(display.content);
                    item.content.setVisibility(message.text.isEmpty()?View.GONE:View.VISIBLE);
                    if(item.outgoing==null||item.outgoing!=message.outgoing){
                        item.outgoing=message.outgoing;
                        item.bubble.setBackground(shape(message.outgoing?OUTGOING:SURFACE,CONTROL_RADIUS));
                    }
                    while(item.files.size()<display.files.size()) {
                        TextView name=text("",14,INK);
                        name.setPadding(0,dp(6),0,dp(4));
                        item.files.add(name);
                        item.bubble.addView(name);
                    }
                    for(int i=0;i<item.files.size();i++){
                        TextView name=item.files.get(i);
                        boolean used=i<display.files.size();
                        name.setVisibility(used?View.VISIBLE:View.GONE);
                        if(used)name.setText(display.files.get(i));
                    }
                }
                return item;
            }
        };results.setAdapter(adapter);
        class Pages {
            ChatStore.HistoryIndex index;
            int category;
            final Handler handler=new Handler(Looper.getMainLooper());
            final Runnable search=()->load(1);
            void searchChanged(){
                revision.incrementAndGet();
                browser.deactivate();
                index=null;
                handler.removeCallbacks(search);
                handler.postDelayed(search,150);
            }
            void load(int wanted) {
                handler.removeCallbacks(search);
                long request=revision.incrementAndGet();String query=input.getText().toString();
                matches.clear();
                presentations.clear();
                adapter.notifyDataSetChanged();
                count.setText("正在读取聊天记录…");
                navigation.setVisibility(View.GONE);
                results.setVisibility(category==0?View.VISIBLE:View.GONE);browserContent.setVisibility(category==0?View.GONE:View.VISIBLE);
                count.setVisibility(category==0?View.VISIBLE:View.GONE);
                for(int i=0;i<filters.size();i++){filters.get(i).setSelected(i==category);filters.get(i).setBackground(shape(i==category?accentSoftColor():SURFACE,CONTROL_RADIUS));}
                if(category!=0){browser.select(category,query);return;}
                browser.deactivate();
                source.searchHistory(conversation.peer.id(),query,wanted,index,()->revision.get()==request,found->{
                    if(historyDialog!=dialog||!dialog.isShowing()||!visible||service!=source||
                            generation!=editorGeneration||!page.equals(selected))return;
                    matches.addAll(found.rows);SimpleDateFormat date=new SimpleDateFormat("M月d日 HH:mm",Locale.CHINA);
                    for(LanNode.Message message:found.rows)presentations.add(new Presentation(message,query,date));
                    index=found.index;adapter.notifyDataSetChanged();results.setSelection(0);
                    int total=index.pageCount();
                    count.setText(index.total+(query.isEmpty()?" 条记录":" 条匹配记录")+(total==0?"":" · 第 "+found.number+" / "+total+" 页"));
                    numbers.removeAllViews();destination.setText("");destination.setError(null);
                    int first=Math.max(1,Math.min(found.number-1,total-2));
                    for(int number=first;number<=Math.min(total,first+2);number++) {
                        final int chosen=number;boolean active=number==found.number;
                        Button pick=button(Integer.toString(number),active);
                        pick.setMinWidth(0);
                        pick.setMinimumWidth(0);
                        pick.setMinimumHeight(0);
                        pick.setMinHeight(dp(38));
                        pick.setSingleLine();
                        pick.setTextSize(14);
                        pick.setPadding(dp(2),0,dp(2),0);
                        pick.setContentDescription("第 "+number+" 页");
                        pick.setSelected(active);
                        pick.setOnClickListener(view->{if(!active)load(chosen);});
                        LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(0,dp(38),1);
                        slot.rightMargin=dp(6);
                        numbers.addView(pick,slot);
                    }
                    navigation.setVisibility(total>1?View.VISIBLE:View.GONE);
                },count::setText);
            }
            void jump() {
                if(index==null)return;
                int wanted;
                try {
                    wanted=Integer.parseInt(destination.getText().toString());
                }catch(NumberFormatException invalid){wanted=0;}
                if(wanted<1 || wanted>index.pageCount()){
                    destination.setError("请输入 1 至 "+index.pageCount()+" 的页码");
                    destination.requestFocus();
                    return;
                }
                getSystemService(InputMethodManager.class).hideSoftInputFromWindow(destination.getWindowToken(),0);
                load(wanted);
            }
        }
        Pages pages=new Pages();jump.setOnClickListener(view->pages.jump());
        for(int index=0;index<filters.size();index++){
            int category=index;filters.get(index).setOnClickListener(view->{pages.category=category;pages.index=null;pages.load(1);});
        }
        destination.setOnEditorActionListener((view,action,event)->{
            if(action!=android.view.inputmethod.EditorInfo.IME_ACTION_GO)return false;
            pages.jump();
            return true;
        });
        input.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int start,int count,
                int after){}public void onTextChanged(CharSequence s,int start,int before,int count){
            pages.searchChanged();
        }
        public void afterTextChanged(Editable value){}
        });
        dialog.setOnDismissListener(d->{
            revision.incrementAndGet();
            pages.handler.removeCallbacks(pages.search);
            browser.closeContent();
            finishSelection();
            if(historyDialog==dialog){historyDialog=null;if(visible&&!isDestroyed())changed();}
        });
        dialog.setContentView(frame);
        Window window=dialog.getWindow();
        if(window!=null){
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.setGravity(Gravity.BOTTOM);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            SystemBars.applyOverlay(window,DARK);
        }
        dialog.show();
        if(window!=null){
            window.setLayout(-1,Math.max(dp(240),(int)(getResources().getDisplayMetrics().heightPixels*.92f)));
            SystemBars.applyOverlay(window,DARK);
        }
        pages.load(1);
    }
    private void deleteConversation(ChatStore.Conversation c,boolean clearOnly) {
        LinearLayout box=column();
        TextView hint=text(clearOnly?"仅清空本机聊天记录，已接收文件保留。":"仅从列表移除，已接收文件保留，新消息会自动恢复。",13,MUTED);
        hint.setPadding(dp(2),0,dp(2),dp(10));
        box.addView(hint);
        LinearLayout toggleCard=column();
        GradientDrawable cardBg=shape(PALE,CONTROL_RADIUS);
        cardBg.setStroke(dp(1),LINE);
        toggleCard.setBackground(cardBg);
        toggleCard.setPadding(dp(14),dp(2),dp(14),dp(2));
        Switch clear=settingSwitch("同时删除聊天记录",clearOnly);
        clear.setEnabled(!clearOnly);
        toggleCard.addView(clear);
        box.addView(toggleCard);
        sheet(clearOnly?"清空聊天记录":"删除联系人",box,"确认删除",dialog->{
            if(service==null)return;String id=c.peer.id();
            service.removeConversation(id,clear.isChecked(),!clearOnly,success->{
                if(!success||isDestroyed())return;
                dialog.dismiss();
                if(selected.equals(id)){if(clearOnly){historySignature="";changed();}else open("");}
            });
        });
    }
    private void addPeer() {
        if(service==null||!service.online()) { error("请先连接"); return; }
        LinearLayout content=column();
        EditText input=formField(content,"IP 地址或连接码串","");
        input.setHint("192.168.1.100:2425");
        input.setHintTextColor(MUTED);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_URI);
        Button scan=button("扫一扫 / 从图片识别",false);content.addView(scan,settingSpacing(12,0));
        scan.setOnClickListener(v->startActivityForResult(new Intent(this,QrScanActivity.class),49));
        Button own=button("我的连接二维码",false);content.addView(own,settingSpacing(10,0));
        own.setOnClickListener(v->{if(service!=null)service.connectionCode(code->{
            if(isFinishing()||isDestroyed())return;
            LinearLayout box=column();android.graphics.Bitmap bitmap=QrImages.create(code,dp(280));
            ImageView picture=new ImageView(this);picture.setImageBitmap(bitmap);picture.setBackgroundColor(Color.WHITE);picture.setContentDescription("本机连接二维码");picture.setAdjustViewBounds(true);box.addView(picture,new LinearLayout.LayoutParams(-1,dp(300)));
            box.addView(text("让另一台设备扫码；本机确认允许后完成配对。",13,INK));
            Dialog dialog=sheet("我的连接二维码",box,"复制连接码串",d->copyText("连接码",code));
            dialog.setOnDismissListener(d->{picture.setImageDrawable(null);bitmap.recycle();});
        });});
        sheet("添加联系人",content,"添加",dialog->{ try {
            if(input.getText().toString().startsWith("feiq://")){service.pairCode(input.getText().toString());dialog.dismiss();return;}
            LanNode.endpoint(input.getText().toString());
            service.probe(input.getText().toString());
            dialog.dismiss();
        } catch(Exception e) { input.setError(e.getMessage()); }
        });
    }
    private void showShizukuClipboard(){
        if(service==null){error("连接服务尚未就绪，请稍后重试");return;}
        ShizukuClipboard controller=service.shizukuClipboard;
        LinearLayout box=column();
        Switch enabled=settingSwitch("使用 Shizuku 后台读取剪贴板",controller.enabled());box.addView(enabled,settingSpacing(0,8));
        box.addView(text("授权后，在其他应用复制的文字和图片也会同步到已开启同步的联系人。图片须由来源应用提供可读取的剪贴板内容。仅连接期间读取，锁屏暂停；关闭或撤销授权立即停止。",13,MUTED),settingSpacing(0,12));
        TextView state=text(controller.status(),14,INK);state.setContentDescription("Shizuku 剪贴板状态");box.addView(state,settingSpacing(0,12));
        Button authorize=button("授权 / 重试",true);box.addView(authorize,settingSpacing(0,8));
        Button open=button("打开 Shizuku",false);box.addView(open,settingSpacing(0,8));
        Button help=button("安装与启动说明",false);box.addView(help,settingSpacing(0,8));
        box.addView(text("需安装并启动 Shizuku 13+；部分系统重启后需要重新启动。",12,MUTED));
        Dialog dialog=sheet("后台剪贴板",box,null,null);
        boolean[] restoring={false};
        enabled.setOnCheckedChangeListener((view,value)->{
            if(restoring[0])return;
            try{controller.setEnabled(value);}catch(java.io.IOException failure){restoring[0]=true;enabled.setChecked(controller.enabled());restoring[0]=false;error(failure.getMessage());}
            state.setText(controller.status());
        });
        authorize.setOnClickListener(view->{try{if(!controller.enabled()){error("请先开启后台读取开关");return;}controller.requestPermission();}catch(RuntimeException failure){error(failure.getMessage());}});
        open.setOnClickListener(view->{Intent intent=getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");if(intent==null){error("尚未安装 Shizuku，请查看安装与启动说明");return;}try{startActivity(intent);}catch(ActivityNotFoundException unavailable){error("无法打开 Shizuku，请从桌面启动");}});
        help.setOnClickListener(view->{try{startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse("https://shizuku.rikka.app/guide/setup/")));}catch(ActivityNotFoundException unavailable){error("没有可用浏览器");}});
        Handler updates=new Handler(Looper.getMainLooper());Runnable refresh=new Runnable(){public void run(){if(!dialog.isShowing())return;state.setText(controller.status());authorize.setEnabled(controller.enabled()&&controller.running());updates.postDelayed(this,900);}};
        rikka.shizuku.Shizuku.OnRequestPermissionResultListener result=(request,grant)->{if(request==ShizukuClipboard.REQUEST)state.setText(controller.status());};
        rikka.shizuku.Shizuku.addRequestPermissionResultListener(result);updates.post(refresh);
        dialog.setOnDismissListener(ignored->{updates.removeCallbacks(refresh);rikka.shizuku.Shizuku.removeRequestPermissionResultListener(result);});
    }
    private void settings() {
        SharedPreferences prefs=getSharedPreferences("settings",MODE_PRIVATE); LinearLayout box=column();
        settingHeading(box,"个人资料");
        String normalizedAvatar=Protocol.normalizeAvatar(prefs.getString("avatar","default"));
        final String[] avatarValue={normalizedAvatar==null?"default":normalizedAvatar};
        String self="device:"+prefs.getString("device_id","");
        LinearLayout avatarRow=row();
        TextView portrait=text("",18,INK);
        portrait.setContentDescription("个人头像");
        bindAvatar(portrait,self,"个人头像",false,avatarValue[0]);
        avatarRow.addView(portrait,new LinearLayout.LayoutParams(dp(64),dp(64)));
        Button changeAvatar=button("更换头像",false);
        LinearLayout.LayoutParams avatarButton=weight();
        avatarButton.leftMargin=dp(12);
        avatarRow.addView(changeAvatar,avatarButton);
        box.addView(avatarRow,settingSpacing(0,10));
        changeAvatar.setOnClickListener(v->showAvatarPicker(avatarValue[0],value->{
            avatarValue[0]=value;
            bindAvatar(portrait,self,"个人头像",false,value);
        }));
        EditText name=formField(box,"昵称",prefs.getString("name",Build.MODEL)), group=formField(box,"部门",
                prefs.getString("group","我的局域网"));
        settingHeading(box,"连接");
        EditText port=formField(box,"端口",String.format(Locale.ROOT,"%d",prefs.getInt("port",2425)));
        port.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        Switch autoConnect=settingSwitch("打开应用时自动恢复连接",prefs.getBoolean("auto_connect",true));
        box.addView(autoConnect,settingSpacing(6,0));
        Switch keepBackground=settingSwitch("息屏保持连接",prefs.getBoolean("keep_background",true));
        Button backgroundClipboard=button("后台剪贴板（Shizuku）",false);box.addView(backgroundClipboard,settingSpacing(8,8));backgroundClipboard.setOnClickListener(view->showShizukuClipboard());
        box.addView(keepBackground,new LinearLayout.LayoutParams(-1,-2));
        box.addView(text("保持局域网收发，耗电会增加；系统回收后尝试恢复。开启剪贴板同步期间也会保持连接。",12,MUTED));
        Button battery=button("电池与后台权限",false);box.addView(battery,settingSpacing(4,8));
        battery.setOnClickListener(v->{
            Intent intent=new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            try{startActivity(intent);}catch(ActivityNotFoundException e){startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));}
        });
        settingHeading(box,"文件接收");
        class FileSettings {
            EditText batchLimit,pendingLimit,concurrentLimit;Switch automatic,autoRetry;
            void build(LinearLayout box){
                batchLimit=formField(box,"单批文件上限（100–50000）",Integer.toString(SendFiles.batchLimit(MainActivity.this)));
                pendingLimit=formField(box,"待处理文件上限（已完成不计，100–50000）",Integer.toString(SendFiles.limit(prefs,"pending_file_limit",10000)));
                concurrentLimit=formField(box,"同时接收文件数（1–6）",Integer.toString(ChatService.concurrentReceiveLimit(prefs)));
                concurrentLimit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
                batchLimit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);pendingLimit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
                automatic=settingSwitch("自动接收文件",receivedStorage.automatic());
                automatic.setContentDescription("自动接收文件");
                box.addView(automatic,new LinearLayout.LayoutParams(-1,-2));
                autoRetry=settingSwitch("断网/重启自动重试收发",receivedStorage.autoRetry());
                autoRetry.setContentDescription("自动重试收发");
                box.addView(autoRetry,new LinearLayout.LayoutParams(-1,-2));
                folderLabel=text(receivedStorage.folderLabel(),13,MUTED);
                folderLabel.setPadding(0,dp(10),0,dp(10));
                folderLabel.setContentDescription("文件保存目录");
                box.addView(folderLabel);
                Button choose=button("选择保存文件夹",false); Button reset=button("恢复默认目录",false);
                box.addView(settingActions(choose,reset));
                choose.setOnClickListener(v->chooseFolder());
                reset.setOnClickListener(v->{
                    folderRequest++;
                    receivedStorage.useDefault();
                    folderLabel.setText(receivedStorage.folderLabel());
                    if(service!=null) service.receiveSettingsChanged();
                });
                Button openFolder=button("打开保存文件夹",false);
                Button migrate=button("迁移应用内已接收文件",false);
                box.addView(settingActions(openFolder,migrate),settingSpacing(8,0));
                openFolder.setOnClickListener(v->openReceiveFolder(receivedStorage.tree(),ReceivedStorage.DEFAULT_FOLDER));
                migrate.setOnClickListener(v->{
                    ChatService source=service;if(source==null){error("连接服务尚未就绪，请稍后重试");return;}
                    if(!ensureDownloadPermission())return;
                    confirm("迁移已接收文件","将应用内已接收的文件保存到 "+receivedStorage.folderLabel()+"。复制并校验成功后移除内部副本，聊天与传输记录保留。同名文件另取名字。","迁移文件",()->source.migrateReceivedFiles(result->{
                        if(service==source)error("已迁移 "+result.files+" 个文件"+(result.skipped>0?"；保留 "+result.skipped+" 个正在处理或已变动的文件":""));
                    }));
                });
                if(Build.VERSION.SDK_INT<29) {
                    Button grant=button("授权默认下载目录",false);box.addView(grant,settingSpacing(8,0));
                    grant.setOnClickListener(v->{
                        if(checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)==PackageManager.PERMISSION_GRANTED)error("下载目录权限已就绪");
                        else requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,Manifest.permission.WRITE_EXTERNAL_STORAGE},72);
                    });
                }
            }
        }
        FileSettings filesSettings=new FileSettings();
        LinearLayout filesPlaceholder=column();box.addView(filesPlaceholder);
        filesPlaceholder.setTag((Runnable)()->{
            LinearLayout page=(LinearLayout)filesPlaceholder.getParent(),fields=column();int position=page.indexOfChild(filesPlaceholder);page.removeView(filesPlaceholder);filesSettings.build(fields);
            while(fields.getChildCount()>0){View field=fields.getChildAt(0);fields.removeView(field);page.addView(field,position++);}
        });
        settingHeading(box,"外观");
        String initialAccent=prefs.getString("accent","blue"), initialBackground=prefs.getString("chat_background","orbits"), initialBackgroundImage=prefs.getString("background_image","");
        int initialFontSize=messageSize();
        // 只在首次进入外观页时创建预览和选项；未打开该页时保存沿用原值。
        class AppearanceSettings {
            Switch follow,dark; RadioGroup accent,backgrounds; SeekBar fontSize;
            void build(LinearLayout box) {
                follow=settingSwitch("跟随系统切换",prefs.getBoolean("follow_system_theme",false));
                box.addView(follow,settingSpacing(0,8));
                dark=settingSwitch("夜间模式",follow.isChecked()?systemDark():prefs.getBoolean("dark_mode",false));
                dark.setEnabled(!follow.isChecked());
                box.addView(dark,new LinearLayout.LayoutParams(-1,-2));
                accent=settingChoices(6);accent.setContentDescription("主题颜色");
                String selectedAccent=initialAccent;
                String[] keys={"blue","green","purple","amber","rose","slate"},names={"经典蓝","青绿色","紫罗兰","琥珀金","绯樱粉","墨韵灰"};
                // 主题色选项在文字左侧画对应强调色圆点，选中项叠加白色勾选；圆点随夜间开关切到对应明暗色值。
                Swatch[] accentSwatches=new Swatch[keys.length];
                int swatchEdge=DARK?0x38ffffff:0x24000000;
                for(int i=0;i<keys.length;i++){
                    Swatch swatch=new Swatch(dp(18),dp(8)).edge(swatchEdge);
                    accentSwatches[i]=swatch;
                    RadioButton choice=new RadioButton(MainActivity.this){
                        @Override protected void onDraw(Canvas canvas){super.onDraw(canvas);swatch.draw(canvas,this,isChecked());}
                    };
                    choice.setId(View.generateViewId());
                    choice.setTag(keys[i]);
                    choice.setText(names[i]);
                    choice.setTextSize(15);
                    choice.setTextColor(INK);
                    choice.setButtonTintList(new android.content.res.ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},
                            new int[]{}},new int[]{BLUE,MUTED}));
                    choice.setMinHeight(dp(48));
                    choice.setButtonDrawable(null);
                    choice.setGravity(Gravity.CENTER);
                    choice.setPadding(dp(4)+swatch.reserve(),0,dp(4),0);
                    accent.addView(choice,choiceSpacing(i,keys.length));
                    if(keys[i].equals(selectedAccent))accent.check(choice.getId());
                }
                accent.setOnCheckedChangeListener((groupView,checked)->{for(int i=0;i<groupView.getChildCount();i++){
                    View choice=groupView.getChildAt(i);
                    choice.setBackground(shape(choice.getId()==checked?BUBBLE:PALE,CONTROL_RADIUS));
                }
                });
                for(int i=0;i<accent.getChildCount();i++){
                    View choice=accent.getChildAt(i);
                    choice.setBackground(shape(choice.getId()==accent.getCheckedRadioButtonId()?BUBBLE:PALE,CONTROL_RADIUS));
                }
                TextView colorHeading=text("主题颜色",14,INK);box.addView(colorHeading,settingSpacing(12,0));
                box.addView(accent,settingSpacing(8,20));
                LinearLayout preview=column();preview.setPadding(dp(14),dp(12),dp(14),dp(12));
                TextView sampleIn=text("今天也保持联系",messageSize(),INK),sampleOut=text("消息与输入字号预览",messageSize(),INK);
                sampleIn.setPadding(dp(12),dp(8),dp(12),dp(8));sampleOut.setPadding(dp(12),dp(8),dp(12),dp(8));
                LinearLayout.LayoutParams inParams=new LinearLayout.LayoutParams(-2,-2),
                        outParams=new LinearLayout.LayoutParams(-2,-2);
                outParams.gravity=Gravity.END;
                outParams.topMargin=dp(8);
                preview.addView(sampleIn,inParams);
                preview.addView(sampleOut,outParams);
                box.addView(preview,box.indexOfChild(follow),settingSpacing(0,16));
                // 预览与 applyTheme 同表取色：底色为聊天背景，收到/发出样例分别取表面色与发出气泡色。
                Runnable updatePreview=()->{
                    View selectedColor=accent.findViewById(accent.getCheckedRadioButtonId());
                    int[] p=palette(selectedColor==null?"blue":selectedColor.getTag().toString(),dark.isChecked());
                    preview.setBackground(shape(wall(p),CONTROL_RADIUS));
                    sampleIn.setBackground(shape(p[1],CONTROL_RADIUS));
                    sampleOut.setBackground(shape(blend(p[0],p[1],dark.isChecked()?.42f:.15f),CONTROL_RADIUS));
                    sampleIn.setTextColor(p[2]);
                    sampleOut.setTextColor(p[2]);
                    for(int i=0;i<accentSwatches.length;i++){
                        accentSwatches[i].accent(palette(keys[i],dark.isChecked())[0]);
                        accent.getChildAt(i).invalidate();
                    }
                };
                dark.setOnCheckedChangeListener((buttonView,checked)->updatePreview.run());
                follow.setOnCheckedChangeListener((buttonView,checked)->{
                    dark.setEnabled(!checked);
                    if(checked)dark.setChecked(systemDark());
                    updatePreview.run();
                });
                for(int i=0;i<accent.getChildCount();i++)accent.getChildAt(i).setOnClickListener(v->updatePreview.run());
                updatePreview.run();
                TextView sizeCaption=text("聊天字号 · "+messageSize()+" sp",14,INK);
                sizeCaption.setPadding(0,dp(14),0,0);
                box.addView(sizeCaption);
                fontSize=new SeekBar(MainActivity.this);
                fontSize.setContentDescription("聊天字号");
                fontSize.setThumbTintList(android.content.res.ColorStateList.valueOf(BLUE));
                fontSize.setProgressTintList(android.content.res.ColorStateList.valueOf(BLUE));
                fontSize.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(blend(INK,SURFACE,.18f)));
                fontSize.setMax(10);
                fontSize.setProgress(messageSize()-14);
                box.addView(fontSize,new LinearLayout.LayoutParams(-1,dp(48)));
                fontSize.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
                    public void onStartTrackingTouch(SeekBar bar){}
                    public void onStopTrackingTouch(SeekBar bar){}
                    public void onProgressChanged(SeekBar bar,int value,boolean user){
                        sizeCaption.setText("聊天字号 · "+(value+14)+" sp");
                        sampleIn.setTextSize(value+14);
                        sampleOut.setTextSize(value+14);
                    }
                });
                TextView wallpaperHeading=text("聊天背景",14,INK);
                wallpaperHeading.setPadding(0,dp(12),0,dp(8));
                box.addView(wallpaperHeading);
                backgrounds=settingChoices(6);
                wallpaperChoices=backgrounds;
                String[] backgroundKeys={"none","orbits","lines","grid","aurora","image"},backgroundNames={"纯色","星环","流线","网格",
                        "极光","我的图片"};
                for(int i=0;i<backgroundKeys.length;i++){
                    RadioButton choice=new RadioButton(MainActivity.this);
                    choice.setId(View.generateViewId());
                    choice.setTag(backgroundKeys[i]);
                    choice.setText(backgroundNames[i]);
                    choice.setTextColor(INK);
                    choice.setTextSize(14);
                    choice.setMinHeight(dp(48));
                    choice.setButtonDrawable(null);
                    choice.setGravity(Gravity.CENTER);
                    choice.setPadding(dp(2),0,dp(2),0);
                    backgrounds.addView(choice,choiceSpacing(i,backgroundKeys.length));
                    if(backgroundKeys[i].equals(initialBackground))backgrounds.check(choice.getId());
                }
                box.addView(backgrounds,settingSpacing(0,12));
                backgrounds.setOnCheckedChangeListener((groupView,checked)->{wallpaperRequest++;for(int i=0;i<groupView.getChildCount();i++){
                    View choice=groupView.getChildAt(i);
                    choice.setBackground(shape(choice.getId()==checked?BUBBLE:PALE,CONTROL_RADIUS));
                }
                });
                for(int i=0;i<backgrounds.getChildCount();i++){
                    View choice=backgrounds.getChildAt(i);
                    choice.setBackground(shape(choice.getId()==backgrounds.getCheckedRadioButtonId()?BUBBLE:PALE,
                            CONTROL_RADIUS));
                }
                String[] presetNames={"晴空 · 经典","薄荷 · 日间","暖阳 · 日间","绯樱 · 日间","深海 · 夜间","森幽 · 夜间","暮紫 · 夜间","石墨 · 夜间"};
                int[] presetAccentIndex={0,1,3,4,0,1,2,5}, presetBgIndex={1,2,4,1,1,2,4,3};
                boolean[] presetDark={false,false,false,false,true,true,true,true};
                for(int lineIndex=0;lineIndex<4;lineIndex++){
                    LinearLayout presetRow=row();
                    presetRow.setBaselineAligned(false);
                    presetRow.setGravity(Gravity.TOP);
                    box.addView(presetRow,box.indexOfChild(preview)+1+lineIndex,new LinearLayout.LayoutParams(-1,-2));
                    for(int columnIndex=0;columnIndex<2;columnIndex++){
                        int preset=lineIndex*2+columnIndex;
                        // 预设按钮左侧为斜分色块：左上取该预设的聊天背景，右下取强调色，文字保持不变。
                        int[] presetPalette=palette(keys[presetAccentIndex[preset]],presetDark[preset]);
                        Swatch presetSwatch=new Swatch(dp(16),dp(8)).split(wall(presetPalette),presetPalette[0]).edge(swatchEdge);
                        Button pick=styleButton(new Button(MainActivity.this){
                            @Override protected void onDraw(Canvas canvas){super.onDraw(canvas);presetSwatch.draw(canvas,this,false);}
                        },presetNames[preset],false);
                        pick.setPadding(dp(12)+presetSwatch.reserve(),dp(10),dp(12),dp(10));
                        LinearLayout.LayoutParams pp=weight();
                        pp.setMargins(columnIndex==0?0:dp(6),0,columnIndex==0?dp(6):0,dp(12));
                        presetRow.addView(pick,pp);
                        pick.setOnClickListener(v->{
                            follow.setChecked(false);
                            dark.setChecked(presetDark[preset]);
                            accent.check(accent.getChildAt(presetAccentIndex[preset]).getId());
                            backgrounds.check(backgrounds.getChildAt(presetBgIndex[preset]).getId());
                            updatePreview.run();
                        });
                    }
                }
                Button chooseBackground=button("选择背景图片…",false);
                box.addView(chooseBackground,settingSpacing(0,4));
                chooseBackground.setOnClickListener(v->{try{
                    startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                            .addCategory(Intent.CATEGORY_OPENABLE)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),
                            23);
                }catch(ActivityNotFoundException e){error("系统没有可用的图片选择器");}
                });
            }
        }
        AppearanceSettings appearance=new AppearanceSettings();
        LinearLayout appearancePlaceholder=column();box.addView(appearancePlaceholder);
        appearancePlaceholder.setTag((Runnable)()->{LinearLayout page=(LinearLayout)appearancePlaceholder.getParent();page.removeView(appearancePlaceholder);appearance.build(page);});
        settingHeading(box,"存储管理");
        Button historyStorage=button("聊天记录保存、导入与导出",false);historyStorage.setSingleLine(false);box.addView(historyStorage,settingSpacing(8,8));historyStorage.setOnClickListener(v->historyStorageUi.show());
        Button clear=button("清理已接收文件",false); Button clearOffers=button("清理发送缓存",false);
        box.addView(settingActions(clear,clearOffers),settingSpacing(6,8));
        clear.setOnClickListener(v->clearReceivedFiles(clear));
        box.addView(text("仅清理飞Q接收的文件，包含以前保存目录中的文件；其他文件保留。",12,MUTED),settingSpacing(0,8));
        clearOffers.setOnClickListener(v->confirm("清理发送缓存","撤销尚未接收的文件邀请并删除暂存副本？原文件不受影响。","清理",()->{
            if(service==null) { error("连接服务尚未就绪，请稍后重试"); return; }
            service.clearOffers(result->error(result.files==0?"没有可清理的发送缓存":"已撤销未接收的文件邀请，删除 "+result.files+" 个暂存副本，释放 "+size(result.bytes)));
        }));
        settingHeading(box,"故障诊断");
        final boolean[] diagnosticValue={prefs.getBoolean("diagnostics",false)};
        LinearLayout diagnosticPlaceholder=column();box.addView(diagnosticPlaceholder);
        diagnosticPlaceholder.setTag((Runnable)()->{
        LinearLayout diagnosticsPage=(LinearLayout)diagnosticPlaceholder.getParent();diagnosticsPage.removeView(diagnosticPlaceholder);
        TextView connectionDetails=text(service==null?"尚未连接局域网":service.status(),12,MUTED);
        connectionDetails.setTag((Runnable)()->{ChatService source=service;if(source!=null)readFile(source::connectionDetails,connectionDetails::isAttachedToWindow,connectionDetails::setText);});
        selectable(connectionDetails);
        diagnosticsPage.addView(connectionDetails,settingSpacing(0,10));
        Switch diagnosticSwitch=settingSwitch("记录故障诊断",prefs.getBoolean("diagnostics",false));
        diagnosticSwitch.setOnCheckedChangeListener((button,checked)->diagnosticValue[0]=checked);
        diagnosticsPage.addView(diagnosticSwitch,new LinearLayout.LayoutParams(-1,-2));
        diagnosticsPage.addView(text("仅记时间与事件码（限 128 KiB），不含聊天与路径",12,MUTED));
        Diagnostics journal=new Diagnostics(this);
        LinearLayout logRow=row();
        Button viewLog=button("查看诊断记录",false); Button clearLog=button("清除诊断记录",false);
        LinearLayout.LayoutParams vlP=weight();
        vlP.rightMargin=dp(8);
        logRow.addView(viewLog,vlP);
        logRow.addView(clearLog,weight());
        diagnosticsPage.addView(logRow,settingSpacing(12,4));
        viewLog.setOnClickListener(v->{try{
            TextView log=text(journal.read(),12,INK);
            selectable(log);
            sheet("诊断记录",log,"确定",Dialog::dismiss);
        }catch(Exception e){error("诊断读取失败："+e.getMessage());}
        });
        clearLog.setOnClickListener(v->{try{
            journal.clear();
            error("诊断记录已清除");
        }catch(Exception e){error("诊断清除失败："+e.getMessage());}
        });
        Runnable details=(Runnable)connectionDetails.getTag();connectionDetails.setTag(null);details.run();
        });
        sheet("设置",box,"保存",dialog->{
            String n=name.getText().toString().trim(), g=group.getText().toString().trim(); int p;
            if(n.isEmpty()||n.length()>64) { settingsError(dialog,name,"昵称须为 1–64 个字符"); return; }
            if(g.length()>64) { settingsError(dialog,group,"分组最多 64 个字符"); return; }
            try {
                p=Integer.parseInt(port.getText().toString());
                if(p<1024||p>65535) throw new NumberFormatException();
            } catch(NumberFormatException e) { settingsError(dialog,port,"端口须为 1024–65535"); return; }
            int batchCount,pendingCount;
            try {batchCount=filesSettings.batchLimit==null?SendFiles.batchLimit(this):Integer.parseInt(filesSettings.batchLimit.getText().toString().trim());if(batchCount<100||batchCount>50000)throw new NumberFormatException();}
            catch(NumberFormatException e){settingsError(dialog,filesSettings.batchLimit,"单批文件上限须为 100–50000");return;}
            try {pendingCount=filesSettings.pendingLimit==null?SendFiles.limit(prefs,"pending_file_limit",10000):Integer.parseInt(filesSettings.pendingLimit.getText().toString().trim());if(pendingCount<100||pendingCount>50000)throw new NumberFormatException();}
            catch(NumberFormatException e){settingsError(dialog,filesSettings.pendingLimit,"待处理文件上限须为 100–50000");return;}
            int concurrentCount;
            try{concurrentCount=filesSettings.concurrentLimit==null?ChatService.concurrentReceiveLimit(prefs):Integer.parseInt(filesSettings.concurrentLimit.getText().toString().trim());if(concurrentCount<1||concurrentCount>6)throw new NumberFormatException();}
            catch(NumberFormatException e){settingsError(dialog,filesSettings.concurrentLimit,"同时接收文件数须为 1–6 的整数");return;}
            View color=appearance.accent==null?null:appearance.accent.findViewById(appearance.accent.getCheckedRadioButtonId());
            String accentKey=color==null?initialAccent:color.getTag().toString();
            View backdrop=appearance.backgrounds==null?null:appearance.backgrounds.findViewById(appearance.backgrounds.getCheckedRadioButtonId());
            String backdropKey=backdrop==null?initialBackground:backdrop.getTag().toString();
            if(backdropKey.equals("image")&&prefs.getString("background_image","").isEmpty()){
                dialog.getWindow().getDecorView().findViewWithTag("settings-tab:1").performClick();
                error("请先选择背景图片");
                return;
            }
            int nextSize=appearance.fontSize==null?initialFontSize:appearance.fontSize.getProgress()+14;
            boolean nextFollow=appearance.follow==null?prefs.getBoolean("follow_system_theme",false):appearance.follow.isChecked();
            boolean nextDark=nextFollow?systemDark():appearance.dark==null?prefs.getBoolean("dark_mode",false):appearance.dark.isChecked();
            String nextBgImage=prefs.getString("background_image","");
            Map<String,?> previousSettings=prefs.getAll();
            boolean saved=prefs.edit().putInt("batch_file_limit",batchCount).putInt("pending_file_limit",pendingCount).putInt("concurrent_receive_limit",concurrentCount).putString("avatar",avatarValue[0]).putString("name",
                    n).putString("group",g).putInt("port",p).putBoolean("auto_connect",
                    autoConnect.isChecked()).putBoolean("keep_background",keepBackground.isChecked()).putBoolean("diagnostics",
                    diagnosticValue[0]).putBoolean(ReceivedStorage.AUTO,
                    filesSettings.automatic==null?receivedStorage.automatic():filesSettings.automatic.isChecked()).putBoolean(ReceivedStorage.AUTO_RETRY,filesSettings.autoRetry==null?receivedStorage.autoRetry():filesSettings.autoRetry.isChecked()).putBoolean("follow_system_theme",nextFollow).putBoolean("dark_mode",
                    nextDark).putString("accent",accentKey).putInt("chat_font_size",
                    nextSize).putString("chat_background",backdropKey).commit();
            if(!saved){
                // commit 失败仍已改动 SharedPreferences 内存；恢复本次键，防止自动开关暗中生效。
                SharedPreferences.Editor rollback=prefs.edit();
                for(String key:new String[]{"batch_file_limit","pending_file_limit","concurrent_receive_limit","avatar","name","group","port","auto_connect","keep_background","diagnostics",ReceivedStorage.AUTO,ReceivedStorage.AUTO_RETRY,"follow_system_theme","dark_mode","accent","chat_font_size","chat_background"}){
                    Object value=previousSettings.get(key);
                    if(value==null)rollback.remove(key);else if(value instanceof Boolean)rollback.putBoolean(key,(Boolean)value);else if(value instanceof Integer)rollback.putInt(key,(Integer)value);else rollback.putString(key,(String)value);
                }
                if(!rollback.commit())android.util.Log.e("FeiQ","设置写盘失败，已恢复运行时旧配置，磁盘回写仍失败");
                error("设置未保存，请检查设备存储空间");return;
            }
            if(service!=null){service.receiveSettingsChanged();service.profileSettingsChanged();service.backgroundSettingsChanged();service.clipboardSettingsChanged();}
            dialog.dismiss();
            boolean visualChanged=nextDark!=DARK||!accentKey.equals(initialAccent)||nextSize!=initialFontSize||
                    !backdropKey.equals(initialBackground)||!nextBgImage.equals(initialBackgroundImage);
            if(visualChanged) {
                rerenderPreservingState();
            } else {
                if(!selected.isEmpty()&&messages!=null&&!messageRows.isEmpty()) renderMessages(messageRows);
                changed();
            }
            error("已保存；昵称、头像、主题和接收选项立即生效，端口下次连接生效");
        });
    }
    private void showAvatarPicker(String value,java.util.function.Consumer<String> use) {
        AvatarSelection state=new AvatarSelection();
        state.value=Protocol.normalizeAvatar(value);
        if(state.value==null)state.value="default";
        avatarSelection=state;
        LinearLayout box=column();
        String identity="device:"+getSharedPreferences("settings",MODE_PRIVATE).getString("device_id","");
        LinearLayout topCard=row();
        GradientDrawable topBg=shape(PALE,CONTROL_RADIUS);
        topBg.setStroke(dp(1),LINE);
        topCard.setBackground(topBg);
        topCard.setPadding(dp(12),dp(10),dp(12),dp(10));
        state.preview=text("",18,INK);
        state.preview.setContentDescription("所选头像预览");
        topCard.addView(state.preview,new LinearLayout.LayoutParams(dp(56),dp(56)));
        Button local=button("本地图片",false),reset=button("默认头像",false);
        GradientDrawable btnBg1=shape(SURFACE,CONTROL_RADIUS);
        btnBg1.setStroke(dp(1),LINE);
        local.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                btnBg1,null));
        GradientDrawable btnBg2=shape(SURFACE,CONTROL_RADIUS);
        btnBg2.setStroke(dp(1),LINE);
        reset.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                btnBg2,null));
        local.setMinHeight(dp(42));
        reset.setMinHeight(dp(42));
        local.setPadding(dp(8),dp(6),dp(8),dp(6));
        reset.setPadding(dp(8),dp(6),dp(8),dp(6));
        LinearLayout.LayoutParams lp=weight();lp.leftMargin=dp(12);topCard.addView(local,lp);
        LinearLayout.LayoutParams rp=weight();rp.leftMargin=dp(8);topCard.addView(reset,rp);
        box.addView(topCard,settingSpacing(0,10));
        GridLayout grid=new GridLayout(this);
        grid.setColumnCount(6);
        grid.setContentDescription("内置头像列表");
        box.addView(grid,new LinearLayout.LayoutParams(-1,-2));
        EmojiAvatars avatars=EmojiAvatars.get(this);
        for(int i=0;i<avatars.count();i++) {
            String selected="builtin:"+i;
            ImageButton choice=new ImageButton(this);
            choice.setTag(selected);
            choice.setContentDescription("内置头像："+avatars.description(i));
            choice.setPadding(dp(4),dp(4),dp(4),dp(4));
            choice.setImageDrawable(new AvatarDrawable(this,"",false,dp(3),SURFACE,ONLINE,selected));
            GridLayout.LayoutParams spacing=new GridLayout.LayoutParams(GridLayout.spec(i/6),GridLayout.spec(i%6,1f));
            spacing.width=0;
            spacing.height=dp(52);
            spacing.setMargins(dp(2),dp(2),dp(2),dp(2));
            grid.addView(choice,spacing);
            state.choices.add(choice);
            choice.setOnClickListener(v->{
                state.revision++;
                state.loading=false;
                state.value=selected;
                updateAvatarPicker(state,identity);
            });
        }
        state.local=local;
        reset.setOnClickListener(v->{
            state.revision++;
            state.loading=false;
            state.value="default";
            updateAvatarPicker(state,identity);
        });
        local.setOnClickListener(v->{
            avatarImageRequest=state;
            avatarImageRevision=++state.revision;
            state.loading=false;
            updateAvatarPicker(state,identity);
            try{
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                        25);
            }
            catch(ActivityNotFoundException e){avatarImageRequest=null;error("系统没有可用的图片选择器");}
        });
        state.dialog=sheet("更换头像",box,"使用此头像",dialog->{if(!state.loading){use.accept(state.value);dialog.dismiss();}});
        state.confirm=(Button)state.dialog.getWindow().getDecorView().findViewWithTag("sheet-primary");
        state.dialog.setOnDismissListener(d->{if(avatarSelection==state)avatarSelection=null;});
        updateAvatarPicker(state,identity);
    }
    private void updateAvatarPicker(AvatarSelection state,String identity) {
        state.confirm.setEnabled(!state.loading);state.local.setText(state.loading?"读取图片中…":"本地图片");
        bindAvatar(state.preview,identity,"所选头像",false,state.value);
        for(ImageButton choice:state.choices){
            boolean checked=choice.getTag().equals(state.value);
            choice.setSelected(checked);
            choice.setBackground(shape(checked?BUBBLE:PALE,CONTROL_RADIUS));
        }
    }
    Button button(String label,boolean primary) {return styleButton(new Button(this),label,primary);}
    Button styleButton(Button button,String label,boolean primary) {
        button.setText(label);
        button.setTextSize(15);
        button.setAllCaps(false);
        button.setTextColor(primary?Color.WHITE:INK);
        button.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(blend(INK,
                primary?BLUE:PALE,.08f)),shape(primary?BLUE:PALE,CONTROL_RADIUS),null));
        button.setStateListAnimator(null);
        button.setMinHeight(dp(48));
        button.setPadding(dp(16),dp(10),dp(16),dp(10));
        return button;
    }
    private LinearLayout.LayoutParams settingSpacing(int top,int bottom) {
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.setMargins(0,dp(top),0,dp(bottom));return p;
    }
    private LinearLayout settingActions(Button... buttons) {
        LinearLayout actions=new LinearLayout(this) {
            @Override protected void onMeasure(int width,int height) {
                int available=View.MeasureSpec.getSize(width),largest=0;
                for(Button button:buttons)largest=Math.max(largest,(int)Math.ceil(button.getPaint().measureText(button.getText().toString()))+button.getPaddingLeft()+button.getPaddingRight());
                boolean vertical=largest*buttons.length+dp(8)*(buttons.length-1)>available;
                setOrientation(vertical?VERTICAL:HORIZONTAL);
                for(int i=0;i<buttons.length;i++) {
                    LinearLayout.LayoutParams slot=vertical?new LinearLayout.LayoutParams(-1,-2):new LinearLayout.LayoutParams(0,-2,1);
                    if(vertical)slot.topMargin=i==0?0:dp(8);else slot.rightMargin=i==buttons.length-1?0:dp(8);
                    LinearLayout.LayoutParams current=(LinearLayout.LayoutParams)buttons[i].getLayoutParams();
                    if(current.width!=slot.width||current.height!=slot.height||current.weight!=slot.weight||current.topMargin!=slot.topMargin||current.rightMargin!=slot.rightMargin)
                        buttons[i].setLayoutParams(slot);
                }
                super.onMeasure(width,height);
            }
        };
        actions.setBaselineAligned(false);
        for(Button button:buttons){button.setSingleLine(false);actions.addView(button);}
        return actions;
    }
    private RadioGroup.LayoutParams choiceSpacing(int index,int count) {
        RadioGroup.LayoutParams p=new RadioGroup.LayoutParams(0,-2,1);
        p.setMargins(index==0?0:dp(5),0,index==count-1?0:dp(5),0);
        return p;
    }
    private RadioGroup settingChoices(int count) {
        return new RadioGroup(this) {
            private int columns,cellHeight;
            @Override protected void onMeasure(int width,int height) {
                // 小屏用网格保留阅读顺序；大字号再减少列数，不压缩触摸区。
                float scale=getResources().getConfiguration().fontScale;
                int available=View.MeasureSpec.getSize(width),gap=dp(10);
                columns=Math.max(1,Math.min(3,(available+gap)/(dp(88*Math.max(1,scale))+gap)));
                int cellWidth=Math.max(1,(available-gap*(columns-1))/columns);cellHeight=dp(48);
                for(int i=0;i<getChildCount();i++){
                    View child=getChildAt(i);
                    child.measure(View.MeasureSpec.makeMeasureSpec(cellWidth,View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
                    cellHeight=Math.max(cellHeight,child.getMeasuredHeight());
                }
                for(int i=0;i<getChildCount();i++)getChildAt(i).measure(View.MeasureSpec.makeMeasureSpec(cellWidth,
                        View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(cellHeight,
                        View.MeasureSpec.EXACTLY));
                int rows=(getChildCount()+columns-1)/columns;
                setMeasuredDimension(available,rows*cellHeight+Math.max(0,rows-1)*gap);
            }
            @Override protected void onLayout(boolean changed,int left,int top,int right,int bottom) {
                int gap=dp(10);
                for(int i=0;i<getChildCount();i++){
                    View child=getChildAt(i);
                    int x=(i%columns)*(child.getMeasuredWidth()+gap),y=(i/columns)*(cellHeight+gap);
                    child.layout(x,y,x+child.getMeasuredWidth(),y+cellHeight);
                }
            }
        };
    }
    private void settingHeading(LinearLayout box,String title){
        if(box.getChildCount()>0){
            View line=new View(this);
            line.setTag("settings-divider");
            line.setBackgroundColor(blend(INK,SURFACE,.09f));
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,dp(1));
            p.topMargin=dp(20);
            p.bottomMargin=dp(16);
            box.addView(line,p);
        }
        TextView heading=text(title,14,INK);
        heading.setTag("section:"+title);
        heading.setTypeface(null,Typeface.BOLD);
        heading.setPadding(0,dp(6),0,dp(8));
        box.addView(heading,new LinearLayout.LayoutParams(-1,-2));
    }
    private Switch settingSwitch(String label,boolean checked){
        Switch toggle=new Switch(this);
        toggle.setText(label);
        toggle.setContentDescription(label);
        toggle.setTextSize(15);
        toggle.setTextColor(INK);
        toggle.setMinHeight(dp(48));
        toggle.setPadding(0,dp(8),0,dp(8));
        toggle.setChecked(checked);
        // 与 Windows ToggleSwitch 同一外观：38×22 胶囊轨道，关闭取次要文字淡色、开启取强调色，禁用时向底色减半；
        // 白色 16dp 滑块留 3dp 边距，下方 0.6dp 浅投影。
        int off=blend(MUTED,SURFACE,isDarkTheme()?.45f:.38f);
        GradientDrawable track=new GradientDrawable();
        track.setCornerRadius(dp(11));
        track.setSize(dp(38),dp(22));
        track.setColor(new android.content.res.ColorStateList(new int[][]{
                new int[]{-android.R.attr.state_enabled,android.R.attr.state_checked},
                new int[]{-android.R.attr.state_enabled},new int[]{android.R.attr.state_checked},new int[]{}},
                new int[]{blend(BLUE,SURFACE,.5f),blend(off,SURFACE,.5f),BLUE,off}));
        android.graphics.drawable.LayerDrawable trackFrame=new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{track});
        trackFrame.setPadding(dp(3),0,dp(3),0);
        GradientDrawable shadow=new GradientDrawable(),knob=new GradientDrawable();
        shadow.setShape(GradientDrawable.OVAL);shadow.setColor(0x28000000);shadow.setSize(dp(16),dp(16));
        knob.setShape(GradientDrawable.OVAL);knob.setColor(Color.WHITE);knob.setSize(dp(16),dp(16));
        android.graphics.drawable.LayerDrawable thumb=new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{shadow,knob});
        int lift=Math.max(1,dp(.6f));
        thumb.setLayerInset(0,0,dp(3)+lift,0,dp(3)-lift);
        thumb.setLayerInset(1,0,dp(3),0,dp(3));
        toggle.setThumbDrawable(thumb);
        toggle.setTrackDrawable(trackFrame);
        toggle.setSwitchMinWidth(dp(38));
        toggle.refreshDrawableState();
        return toggle;
    }
    private void configureInput(EditText input) {
        input.setLongClickable(true);
        ActionMode.Callback actions=new ActionMode.Callback() {
            public boolean onCreateActionMode(ActionMode mode,Menu menu) {
                trackSelection(input,mode);
                prepare(menu);
                return true;
            }
            public boolean onPrepareActionMode(ActionMode mode,Menu menu) { prepare(menu); return true; }
            private void prepare(Menu menu) {
                int[] ids={android.R.id.cut,android.R.id.copy,android.R.id.paste,android.R.id.selectAll};
                String[] names={"剪切","复制","粘贴","全选"};
                boolean selection=input.getSelectionStart()>=0&&input.getSelectionEnd()!=input.getSelectionStart();
                ClipboardManager clipboard=getSystemService(ClipboardManager.class);
                for(int i=0;i<ids.length;i++) {
                    MenuItem item=menu.findItem(ids[i]);
                    if(item==null) item=menu.add(Menu.NONE,ids[i],i,names[i]);
                    item.setEnabled(i<2?selection:i==2?clipboard.hasPrimaryClip():input.length()>0);
                }
                if(input==editor&&menu.findItem(1043)==null)menu.add(Menu.NONE,1043,5,"仅推送到对方剪贴板（不发消息）");
            }
            public boolean onActionItemClicked(ActionMode mode,MenuItem item) {
                int id=item.getItemId();
                if(id==1043&&input==editor) {
                    ChatStore.Conversation target=conversation(selected);
                    if(target!=null&&service!=null){int start=Math.min(input.getSelectionStart(),input.getSelectionEnd()),end=Math.max(input.getSelectionStart(),input.getSelectionEnd());
                        service.pushClipboard(target.peer,start>=0&&end>start?input.getText().subSequence(start,end).toString():input.getText().toString());}
                    mode.finish();return true;
                }
                if(id==android.R.id.cut||id==android.R.id.copy||id==android.R.id.paste||id==android.R.id.selectAll) {
                    boolean handled=input.onTextContextMenuItem(id==android.R.id.paste?android.R.id.pasteAsPlainText:id);
                    if(id!=android.R.id.selectAll) mode.finish(); return handled;
                }
                return false;
            }
            public void onDestroyActionMode(ActionMode mode) { releaseSelection(mode); }
        };
        input.setCustomSelectionActionModeCallback(actions); input.setCustomInsertionActionModeCallback(actions);
    }
    private EditText formField(LinearLayout parent,String label,String value) {
        TextView title=text(label,12,MUTED); title.setPadding(dp(4),dp(10),0,dp(7)); parent.addView(title);
        EditText field=new EditText(this);
        configureInput(field);
        field.setSingleLine();
        field.setTextSize(16);
        field.setTextColor(INK);
        field.setText(value);
        field.setPadding(dp(15),dp(10),dp(15),dp(10));
        field.setBackground(shape(PALE,CONTROL_RADIUS));
        field.setMinHeight(dp(48));
        field.setContentDescription(label);
        parent.addView(field,new LinearLayout.LayoutParams(-1,-2));
        return field;
    }
    private void settingsError(Dialog dialog,EditText field,String message) {
        View page=field;
        while(page.getParent() instanceof View&&!(page.getTag() instanceof String&&((String)page.getTag()).startsWith("settings-page:")))page=(View)page.getParent();
        if(page.getTag() instanceof String&&((String)page.getTag()).startsWith("settings-page:")) {
            String index=((String)page.getTag()).substring("settings-page:".length());
            View tab=dialog.getWindow().getDecorView().findViewWithTag("settings-tab:"+index);
            if(tab!=null)tab.performClick();
        }
        field.setError(message);
        field.requestFocus();
        // 切回所属页后再定位输入框，避免隐藏页的错误气泡贴到另一页控件上。
        field.post(()->field.requestRectangleOnScreen(new Rect(0,0,field.getWidth(),field.getHeight()),true));
    }
    private Dialog settingsPanel(View content,java.util.function.Consumer<Dialog> handler) {
        finishSelection();
        Dialog dialog=new Dialog(this,R.style.AppTheme){@Override public boolean dispatchTouchEvent(MotionEvent event){
            dismissSelectionOutside(event);
            return super.dispatchTouchEvent(event);
        }
        };
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setOnDismissListener(d->{
            if(selectionOwner!=null&&selectionOwner.getRootView()==dialog.getWindow().getDecorView())finishSelection();
            wallpaperChoices=null;
            folderRequest++;wallpaperRequest++;
        });
        LinearLayout frame=column();frame.setTag("settings-full-page");frame.setBackgroundColor(SURFACE);
        LinearLayout heading=row();
        heading.setPadding(dp(22),dp(8),dp(10),0);
        TextView caption=text("设置",20,INK);
        caption.setContentDescription("设置");
        caption.setTypeface(null,Typeface.BOLD);
        heading.addView(caption,weight());
        IconButton close=new IconButton(this,"close","关闭设置",MUTED);
        heading.addView(close,new LinearLayout.LayoutParams(dp(48),dp(48)));
        close.setOnClickListener(v->dialog.dismiss());
        frame.addView(heading);
        String[] names={"通用","外观","文件","诊断"};LinearLayout[] pages=new LinearLayout[4];Button[] tabs=new Button[4];
        LinearLayout original=(LinearLayout)content;
        List<View> fields=new ArrayList<>();
        for(int i=0;i<original.getChildCount();i++)fields.add(original.getChildAt(i));
        original.removeAllViews();
        for(int i=0;i<pages.length;i++){
            pages[i]=column();
            pages[i].setTag("settings-page:"+i);
            pages[i].setVisibility(i==0?View.VISIBLE:View.GONE);
            original.addView(pages[i],new LinearLayout.LayoutParams(-1,-2));
        }
        int page=0;
        for(View field:fields){
            Object tag=field.getTag();if("settings-divider".equals(tag))continue;
            if("section:外观".equals(tag))page=1;
            else if("section:文件接收".equals(tag)||"section:存储管理".equals(tag))page=2;
            else if("section:故障诊断".equals(tag))page=3;
            if(tag instanceof String&&((String)tag).startsWith("section:")&&
                    pages[page].getChildCount()>0)((LinearLayout.LayoutParams)field.getLayoutParams()).topMargin=dp(24);
            pages[page].addView(field);
        }
        ScrollView scroller=new ScrollView(this);
        scroller.setFillViewport(false);themeScrollbar(scroller);
        LinearLayout inset=column();
        inset.setPadding(dp(22),dp(16),dp(22),dp(24));
        inset.addView(content,new LinearLayout.LayoutParams(-1,-2));
        scroller.addView(inset);
        LinearLayout navigation=row();navigation.setTag("settings-navigation");navigation.setPadding(dp(14),0,dp(14),0);
        java.util.function.IntConsumer select=index->{
            finishSelection();
            List<View> lazy=new ArrayList<>();for(int i=0;i<pages[index].getChildCount();i++)if(pages[index].getChildAt(i).getTag() instanceof Runnable)lazy.add(pages[index].getChildAt(i));
            for(View field:lazy){Runnable create=(Runnable)field.getTag();field.setTag(null);create.run();}
            for(int i=0;i<pages.length;i++){
                pages[i].setVisibility(i==index?View.VISIBLE:View.GONE);
                tabs[i].setSelected(i==index);
                tabs[i].setTextColor(i==index?BLUE:MUTED);
                tabs[i].setContentDescription("设置标签："+names[i]+(i==index?"，已选择":""));
            }
            scroller.scrollTo(0,0);scroller.requestLayout();
            android.view.inputmethod.InputMethodManager keyboard=getSystemService(android.view.inputmethod.InputMethodManager.class);
            if(keyboard!=null)keyboard.hideSoftInputFromWindow(frame.getWindowToken(),0);
            View focused=dialog.getCurrentFocus();if(focused instanceof EditText)focused.clearFocus();
        };
        for(int i=0;i<names.length;i++){
            final int index=i;
            Button tab=new Button(this){
                private final Paint ink=new Paint(Paint.ANTI_ALIAS_FLAG);
                @Override protected void onDraw(Canvas canvas){
                    super.onDraw(canvas);
                    ink.setColor(blend(INK,SURFACE,.09f));
                    canvas.drawRect(0,getHeight()-dp(1),getWidth(),getHeight(),ink);
                    if(isSelected()){
                        ink.setColor(BLUE);
                        canvas.drawRoundRect(getWidth()/2f-dp(16),getHeight()-dp(3),getWidth()/2f+dp(16),getHeight(),
                                dp(1),dp(1),ink);
                    }
                }
            };
            tab.setText(names[i]);
            tab.setTextSize(15);
            tab.setAllCaps(false);
            tab.setGravity(Gravity.CENTER);
            tab.setMinHeight(dp(48));
            tab.setMinimumWidth(0);
            tab.setPadding(dp(2),dp(10),dp(2),dp(10));
            tab.setStateListAnimator(null);
            tab.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                    shape(SURFACE,0),null));
            tab.setTag("settings-tab:"+i);
            tabs[i]=tab;
            navigation.addView(tab,new LinearLayout.LayoutParams(0,-2,1));
            tab.setOnClickListener(v->select.accept(index));
        }
        frame.addView(navigation);frame.addView(scroller,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout footer=row();
        footer.setPadding(dp(20),dp(10),dp(20),dp(14));
        footer.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        Button done=button("保存",true);
        footer.addView(done,new LinearLayout.LayoutParams(-1,-2));
        done.setOnClickListener(v->handler.accept(dialog));
        frame.addView(footer);
        select.accept(0);
        showFullPage(dialog,frame,false);
        return dialog;
    }
    private void showFullPage(Dialog dialog,View page,boolean fromLeft) {
        dialog.setContentView(page);
        Window window=dialog.getWindow();
        if(fromLeft)window.setWindowAnimations(R.style.SidePageAnimation);
        else window.setWindowAnimations(0);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        SystemBars.apply(window,SURFACE,DARK);
        page.setOnApplyWindowInsetsListener((view,insets)->{
            if(Build.VERSION.SDK_INT>=30){
                Insets padding=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
                view.setPadding(padding.left,padding.top,padding.right,padding.bottom);
            }else view.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets;
        });
        dialog.show();window.setLayout(-1,-1);page.requestApplyInsets();
    }
    Dialog sheet(String name,View content,String action,java.util.function.Consumer<Dialog> handler) {
        fileClick++;
        if(name.equals("设置"))return settingsPanel(content,handler);
        finishSelection();
        Dialog dialog=new Dialog(this) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                dismissSelectionOutside(event);
                return super.dispatchTouchEvent(event);
            }
        }; dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setOnDismissListener(d->{
            if(selectionOwner!=null&&selectionOwner.getRootView()==dialog.getWindow().getDecorView()) finishSelection();
        });
        LinearLayout box=column(); box.setPadding(dp(18),dp(8),dp(18),dp(18)); box.setBackground(shape(SURFACE,20));
        View handle=new View(this); handle.setBackground(shape(blend(INK,SURFACE,DARK?.22f:.14f),99));
        LinearLayout.LayoutParams handleParams=new LinearLayout.LayoutParams(dp(36),dp(4));
        handleParams.gravity=Gravity.CENTER_HORIZONTAL;
        handleParams.bottomMargin=dp(6);
        box.addView(handle,handleParams);
        LinearLayout heading=row();
        heading.setPadding(dp(2),0,0,dp(8));
        TextView caption=text(name,18,INK);
        caption.setTypeface(null,Typeface.BOLD);
        caption.setMaxLines(2);
        caption.setEllipsize(TextUtils.TruncateAt.END);
        caption.setContentDescription(name);
        heading.addView(caption,weight());
        IconButton close=new IconButton(this,"close","关闭",MUTED);
        heading.addView(close,new LinearLayout.LayoutParams(dp(42),dp(42)));
        close.setOnClickListener(v->dialog.dismiss());
        box.addView(heading);
        box.addView(content,new LinearLayout.LayoutParams(-1,-2));
        if(action!=null) {
            boolean danger=action.contains("删除")||action.contains("清空")||action.contains("取消发送")||
                    action.contains("清除")||action.contains("撤销")||action.contains("拒绝")||action.contains("结束");
            Button done=button(action,true); done.setTag("sheet-primary");
            if(danger){
                int tone=DARK?0xffe06066:0xffd24e54;
                done.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33ffffff),
                        shape(tone,CONTROL_RADIUS),null));
                done.setTextColor(Color.WHITE);
            }
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);
            p.topMargin=dp(14);
            box.addView(done,p);
            done.setOnClickListener(v->{ if(handler!=null) handler.accept(dialog); });
        }
        // 整张操作面板可滚动；遵守父窗口实际给出的高度，避免键盘、横屏或长标题把底部按钮挤到屏外。
        ScrollView scroller=new ScrollView(this) { @Override protected void onMeasure(int width,int height) {
            int visible=root!=null&&
                    root.getHeight()>0?root.getHeight()-root.getPaddingTop()-root.getPaddingBottom():getResources().getDisplayMetrics().heightPixels;
            int cap=Math.max(1,(int)(visible*.9f));
            if(View.MeasureSpec.getMode(height)!=View.MeasureSpec.UNSPECIFIED) cap=Math.min(cap,
                    View.MeasureSpec.getSize(height));
            super.onMeasure(width,View.MeasureSpec.makeMeasureSpec(cap,View.MeasureSpec.AT_MOST));
        } }; scroller.setFillViewport(false); themeScrollbar(scroller); scroller.addView(box);
        dialog.setContentView(scroller);
        Window window=dialog.getWindow();
        if(window!=null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(.32f);
            window.setGravity(Gravity.BOTTOM);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            SystemBars.applyOverlay(window,DARK);
        }
        dialog.show();
        if(window!=null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
            SystemBars.applyOverlay(window,DARK);
        }
        return dialog;
    }
    private void confirm(String title,String body,String action,Runnable confirm) {
        LinearLayout panel=column();
        TextView content=text(body,15,blend(INK,MUTED,.82f));
        content.setLineSpacing(dp(5),1f);
        content.setPadding(dp(2),dp(2),dp(2),dp(16));
        panel.addView(content);
        LinearLayout actions=row();
        Button cancel=button("取消",false);
        GradientDrawable cancelBg=shape(PALE,CONTROL_RADIUS); cancelBg.setStroke(dp(1),LINE);
        cancel.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                cancelBg,null));
        Button done=button(action,true); done.setTag("sheet-primary");
        boolean danger=action.contains("删除")||action.contains("清空")||action.contains("取消发送")||action.contains("清除")||
                action.contains("撤销")||action.contains("拒绝");
        if(danger){
            int tone=DARK?0xffe06066:0xffd24e54;
            done.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33ffffff),
                    shape(tone,CONTROL_RADIUS),null));
            done.setTextColor(Color.WHITE);
        }
        LinearLayout.LayoutParams left=weight(); left.rightMargin=dp(10); actions.addView(cancel,left);
        actions.addView(done,weight());
        panel.addView(actions);
        Dialog dialog=sheet(title,panel,null,null);
        cancel.setOnClickListener(v->dialog.dismiss());
        done.setOnClickListener(v->{ dialog.dismiss(); confirm.run(); });
    }
    private void copyText(String label,String value) {
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(label,value));
        error("已复制"+label);
    }
    private void fileAction(LinearLayout options,Dialog dialog,String label,Runnable action) {
        boolean danger=label.equals("断开")||label.equals("取消发送")||label.startsWith("拒绝")||label.startsWith("删除")||
                label.startsWith("清空")||label.startsWith("结束");
        if(danger&&options.getChildCount()>0) {
            View line=new View(this);
            line.setBackgroundColor(blend(INK,SURFACE,.09f));
            LinearLayout.LayoutParams separator=new LinearLayout.LayoutParams(-1,dp(1));
            separator.setMargins(dp(10),dp(6),dp(10),dp(6));
            options.addView(line,separator);
        }
        int color=danger?0xffd24e54:INK;
        Button item=button(label,false);
        item.setTextColor(color);
        item.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        item.setMinHeight(dp(52));
        item.setPadding(dp(12),dp(10),dp(12),dp(10));
        item.setCompoundDrawablesWithIntrinsicBounds(new MenuIcon(this,label,danger?color:MUTED),null,null,null);
        item.setCompoundDrawablePadding(dp(14));
        item.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),
                shape(SURFACE,CONTROL_RADIUS),shape(Color.WHITE,CONTROL_RADIUS)));
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);
        p.topMargin=dp(2);
        options.addView(item,p);
        item.setOnClickListener(v->{ dialog.dismiss(); action.run(); });
    }
    private void sentFileActions(Uri uri,String name,LanNode.Message message,LanNode.Peer peer,int fileId) {
        int generation=editorGeneration;
        LinearLayout options=column();Dialog dialog=sheet(name,options,null,null);
        if(message!=null&&peer!=null&&message.outgoing&&service!=null&&service.canCancelOutgoingFile(peer.id(),
                message.number,fileId))fileAction(options,dialog,"取消此文件",()->{
            if(selected.equals(peer.id())&&generation==editorGeneration)requestCancelOutgoingFile(peer.id(),message,fileId,this::changed);
        });
        if(uri!=null){
            fileAction(options,dialog,"打开文件",()->openFile(uri,name,false));
            fileAction(options,dialog,"打开方式…",()->openFileWith(uri,name,false,true));
            fileAction(options,dialog,"分享文件",()->openFile(uri,name,true));
        }
        else options.addView(text("文件已删除或读取授权已失效，消息记录仍可删除。",14,MUTED));
        fileAction(options,dialog,"复制文件名",()->copyText("文件名",name));
    }
    // 先说明删什么、留什么再确认；没有可清理的文件直接提示，完成后报告实际结果，不让按钮“点了没反应”。
    private void clearReceivedFiles(Button button) {
        ChatService source=service;
        if(source==null) { error("连接服务尚未就绪，请稍后重试"); return; }
        if(!button.isEnabled())return;
        button.setEnabled(false);button.setText("正在统计…");
        Runnable restore=()->{button.setEnabled(true);button.setText("清理已接收文件");};
        source.reviewReceivedFiles(review->{
            restore.run();if(service!=source||isFinishing()||isDestroyed()||!button.isShown())return;
            if(review.files==0) { error("没有可清理的已接收文件"); return; }
            String detail="检查并清理本机已接收的 "+review.files+" 个文件，共 "+size(review.bytes)+"。已修改、无法核实原内容或新收到的文件保留。聊天与传输记录保留，删除后文件不再保留；聊天附件在对方在线且邀请有效时可重新接收。";
            if(review.guestFiles>0)detail+="\n注意：其中 "+review.guestFiles+" 个来自临时浏览器传输，清理后无法重新接收。";
            confirm("清理已接收文件",detail,"清理",()->{
                if(service!=source) { error("连接服务已变化，请重新清理"); return; }
                source.clearFiles(review,result->{
                    if(!isFinishing()&&!isDestroyed()&&
                            service==source)error("已清理 "+result.files+" 个已接收文件，释放 "+size(result.bytes)+(result.skipped>0?"；保留 "+result.skipped+" 个已修改或无法核实的文件":""));
                });
            });
        },message->{
            restore.run();if(service==source&&!isFinishing()&&!isDestroyed()&&button.isShown())error(message);
        });
    }
    private void fileActions(LanNode.Peer peer,long packet,Protocol.Attachment file) {
        inspectIncoming(peer,packet,file,false);
    }
    private String receiveAction(LanNode.Peer peer,long packet,Protocol.Attachment file) {
        ChatService.FileProgress progress=service.progress(peer.id(),packet,file.id,false);
        String key=ChatService.fileKey(peer.id(),packet,file.id,false);
        if(progress==null)progress=chatFileProgress.get(key);
        String state=progress==null?"":progress.state;
        if(state.equals("已拒绝")||state.equals("对方已取消发送")||state.equals("已导入记录")||taskActive(state))return null;
        if(state.equals("本机文件已删除")||state.equals("已保存"))return "重新接收";
        return state.equals("已暂停")||state.contains("续传")||state.contains("中断")?"继续接收":"接收";
    }
    private void inspectIncoming(LanNode.Peer peer,long packet,Protocol.Attachment file,boolean invite) {
        if(service==null) return;
        File cached=service.receivedFile(peer,packet,file);
        long click=++fileClick;
        readFile(()->receivedStorage.readableUri(cached,file.name),()->fileClick==click,uri->{
        String accept=receiveAction(peer,packet,file);boolean unavailable=uri==null&&receivedStorage.saved(cached)!=null;
        if(invite&&uri==null&&!unavailable&&accept!=null){showFileInvite(peer,packet,file,accept);return;}
        LinearLayout options=column(); Dialog dialog=sheet(file.name,options,null,null);
        if(uri!=null) {
            fileAction(options,dialog,"打开文件",()->openFile(uri,file.name,false));
            fileAction(options,dialog,"打开方式…",()->openFileWith(uri,file.name,false,true));
            fileAction(options,dialog,"分享文件",()->openFile(uri,file.name,true));
            fileAction(options,dialog,"查看保存位置",()->showFileLocation(cached,file));
            ChatService source=service;
            fileAction(options,dialog,"删除本机文件",()->confirm("删除这个文件？",file.name+"\n将删除本机保存的文件，聊天记录与对方文件保留。此操作无法撤销。",
                    "删除文件",()->{
                if(service==source)source.deleteReceivedFile(peer,packet,file);
            }));
        } else if(unavailable) {
            options.addView(text(ReceivedStorage.UNAVAILABLE+"。请在设置 → 文件中重新选择原保存目录。",14,MUTED));
            fileAction(options,dialog,"重新授权保存目录",this::chooseFolder);
        } else if(accept!=null) {
            ChatService source=service;
            fileAction(options,dialog,accept.equals("接收")?"接收文件":accept,()->{if(service==source&&receiveAction(peer,packet,file)!=null)source.receive(peer,packet,file);});
            if(!accept.equals("重新接收"))fileAction(options,dialog,"拒绝此文件",()->{if(service==source&&receiveAction(peer,packet,file)!=null)requestRejectFile(peer,packet,file);});
        } else {ChatService.FileProgress state=service.progress(peer.id(),packet,file.id,false);if(state==null)state=chatFileProgress.get(ChatService.fileKey(peer.id(),packet,file.id,false));options.addView(text(state==null?"文件邀请已结束":state.state,14,MUTED));}
        fileAction(options,dialog,"复制文件名",()->copyText("文件名",file.name));
        });
    }
    void openFile(Uri uri,String name,boolean share) { openFileWith(uri,name,share,false); }
    private void openFileWith(Uri uri,String name,boolean share,boolean chooser) {
        if(!share&&name.toLowerCase(Locale.ROOT).endsWith(".apk")&&!getPackageManager().canRequestPackageInstalls()){
            confirm("允许安装此来源的应用","系统尚未允许飞Q请求安装 APK。请在下一页允许此来源，返回后再次点击打开文件；安装仍需系统确认。只安装可信来源的文件。","前往系统设置",()->{try{
                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:"+getPackageName())));
            }catch(ActivityNotFoundException e){error("系统不提供安装授权页面，可使用分享文件交给支持安装的应用");}
            });
            return;
        }
        Intent intent=new Intent(share?Intent.ACTION_SEND:Intent.ACTION_VIEW).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if(share) { intent.setType(ReceivedStorage.mime(name)); intent.putExtra(Intent.EXTRA_STREAM,uri); }
        else intent.setDataAndType(uri,ReceivedStorage.mime(name));
        intent.setClipData(ClipData.newRawUri(name,uri));
        try { startActivity(share||chooser?Intent.createChooser(intent,share?"分享文件":"选择打开方式"):intent); }
        catch(ActivityNotFoundException e) {
            sheet("没有可用的打开方式",text("系统没有支持此文件格式的应用（"+ReceivedStorage.mime(name)+"）。请安装支持该格式的应用，或使用分享文件交给其他应用。",15,INK),
                    "确定",Dialog::dismiss);
        }
        catch(SecurityException e) { error("文件授权已失效，请在设置中重新选择保存文件夹后重试"); }
    }
    private void showFileLocation(File file,Protocol.Attachment attachment) {
        long click=++fileClick;
        readFile(()->{boolean internal=file.isFile();Uri saved=internal?null:receivedStorage.existingSaved(file);return new Object[]{internal,saved,saved==null?null:receivedStorage.savedTree(file)};},()->click==fileClick,result->{
        boolean internal=(Boolean)result[0];Uri saved=(Uri)result[1],tree=(Uri)result[2];
        LinearLayout content=column();
        String location=internal?"完整文件保存在应用内，可保存到当前文件夹。":tree!=null?DocumentsContract.getTreeDocumentId(tree):saved!=null?receivedStorage.savedPath(file):receivedStorage.saved(file)!=null?ReceivedStorage.UNAVAILABLE:"本机文件已删除";
        TextView path=text(location,15,INK); selectable(path); content.addView(path);
        Dialog dialog=sheet("保存位置",content,null,null);
        if(saved!=null)fileAction(content,dialog,"打开保存文件夹",()->openReceiveFolder(tree,receivedStorage.savedPath(file)));
        if(internal)fileAction(content,dialog,"保存到当前文件夹",()->{
            ChatService source=service;if(source==null){error("连接服务尚未就绪，请稍后重试");return;}
            if(ensureDownloadPermission())source.saveReceivedFiles(Collections.singletonMap(file,attachment),savedResult->{if(service==source)error(savedResult.files==1?"文件已保存到当前文件夹":"文件正在处理或已变动，请重新检查保存位置");});
        });
        if(saved!=null) fileAction(content,dialog,"复制文件位置",()->copyText("文件位置",saved.toString()));
        });
    }
    private void openReceiveFolder(Uri tree,String path) {
            Uri folder=tree!=null?DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree))
                    :DocumentsContract.buildDocumentUri("com.android.externalstorage.documents","primary:"+path.replaceAll("/+$",""));
            Intent intent=new Intent(Intent.ACTION_VIEW).setDataAndType(folder,DocumentsContract.Document.MIME_TYPE_DIR);
            if(tree!=null)intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try { startActivity(intent); }
            catch(ActivityNotFoundException e) {
                try {
                    startActivity(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE).putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                            folder));
                }
                catch(ActivityNotFoundException missing) { error("系统文件管理器不支持打开此位置"); }
            } catch(SecurityException e) { error("目录权限已失效，请在设置中重新选择目录"); }
    }
    private boolean ensureDownloadPermission() {
        if(Build.VERSION.SDK_INT>=29||receivedStorage.tree()!=null||checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)==PackageManager.PERMISSION_GRANTED)return true;
        requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,Manifest.permission.WRITE_EXTERNAL_STORAGE},72);
        error("授权后再次点击保存或迁移文件");return false;
    }
    private void fileInvite(LanNode.Peer peer,long packet,Protocol.Attachment file) {
        inspectIncoming(peer,packet,file,true);
    }
    private void showFileInvite(LanNode.Peer peer,long packet,Protocol.Attachment file,String action) {
        ChatService source=service;int page=editorGeneration;
        LinearLayout content=column();
        LinearLayout infoRow=row();infoRow.setPadding(dp(12),dp(12),dp(12),dp(12));infoRow.setBackground(shape(PALE,CONTROL_RADIUS));
        TextView label=text(file.name,15,INK);label.setTypeface(null,Typeface.BOLD);
        FileBadge.TileDrawable tile=new FileBadge.TileDrawable(dp(36));tile.setBounds(0,0,dp(36),dp(36));
        tile.bind(file.name,DARK,false,PALE,MUTED);
        label.setCompoundDrawables(tile,null,null,null);label.setCompoundDrawablePadding(dp(10));
        infoRow.addView(label,weight());
        TextView fileSize=text(size(file.size),12,MUTED);
        LinearLayout.LayoutParams sp=new LinearLayout.LayoutParams(-2,-2);sp.leftMargin=dp(8);
        infoRow.addView(fileSize,sp);
        LinearLayout.LayoutParams infoParams=new LinearLayout.LayoutParams(-1,-2);infoParams.bottomMargin=dp(14);
        content.addView(infoRow,infoParams);
        LinearLayout actions=row();
        Button reject=button("拒绝此文件",false);
        reject.setTextColor(0xffd24e54);
        GradientDrawable rejectBg=shape(PALE,CONTROL_RADIUS);rejectBg.setStroke(dp(1),LINE);
        reject.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(BUBBLE),rejectBg,null));
        Button accept=button(action,true);accept.setTag("sheet-primary");
        LinearLayout.LayoutParams left=weight();left.rightMargin=dp(10);
        if(!action.equals("重新接收"))actions.addView(reject,left);actions.addView(accept,weight());
        content.addView(actions);
        Dialog dialog=sheet("接收文件",content,null,null);
        reject.setOnClickListener(v->{dialog.dismiss();if(service!=null&&service==source&&page==editorGeneration&&action.equals(receiveAction(peer,packet,file)))service.reject(peer,packet,file.id);});
        accept.setOnClickListener(v->{dialog.dismiss();if(service!=null&&service==source&&page==editorGeneration&&action.equals(receiveAction(peer,packet,file)))service.receive(peer,packet,file);});
    }
    private void chooseFolder() {
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                |Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                |Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        if(receivedStorage.tree()!=null) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI,receivedStorage.tree());
        try { startActivityForResult(intent,22); } catch(ActivityNotFoundException e) { error("系统没有可用的目录选择器"); }
    }
    private void pickFile() {
        LinearLayout box=column();
        Dialog dialog=sheet("发送附件",box,null,null);
        fileAction(box,dialog,"选择文件（可多选）",this::pickDocuments);
        fileAction(box,dialog,"选择文件夹（保留目录）",()->{
            if(service==null||!service.online()){error("请先连接局域网");return;}
            pickerPeer=selected;
            try{
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        |Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION|Intent.FLAG_GRANT_PREFIX_URI_PERMISSION),
                        26);
            }catch(ActivityNotFoundException e){error("系统没有目录选择器");}
        });
    }
    private void pickDocuments() {
        if(service==null||!service.online()) { error("请先连接局域网"); return; }
        pickerPeer=selected;
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE,
                true).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { startActivityForResult(intent,20); } catch(ActivityNotFoundException e) { error("系统没有可用的文件选择器"); }
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(historyStorageUi.result(request,result,data))return;
        if(request==49){if(result==RESULT_OK&&data!=null&&service!=null)service.pairCode(data.getStringExtra(QrScanActivity.EXTRA_TEXT));return;}
        if(request==25&&(result!=RESULT_OK||data==null||data.getData()==null)){avatarImageRequest=null;return;}
        if(result!=RESULT_OK||data==null) return;
        if(request!=20&&request!=27&&data.getData()==null) return;
        if(request==28){try{
            Uri tree=data.getData();if(!DocumentsContract.isTreeUri(tree))throw new IllegalArgumentException("请选择系统授权的文件夹");
            getContentResolver().takePersistableUriPermission(tree,Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if(!guestFiles.contains(tree))guestFiles.add(tree);showGuest();
        }catch(RuntimeException e){error("文件夹授权失败："+e.getMessage());}return;}
        if(request==27) {
            try {
                List<Uri> chosen=selectedFiles(data);
                for(Uri uri:chosen)getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
                guestFiles.clear();
                guestFiles.addAll(chosen);
                showGuest();
            }
            catch(RuntimeException e){error("文件授权失败："+e.getMessage());}return;
        }
        if(request==25) {
            AvatarSelection expected=avatarImageRequest;
            int revision=avatarImageRevision;
            avatarImageRequest=null;
            if(expected==null||avatarSelection!=expected||expected.revision!=revision||
                    !expected.dialog.isShowing())return;
            Uri uri=data.getData();
            String identity="device:"+getSharedPreferences("settings",MODE_PRIVATE).getString("device_id","");
            expected.loading=true;updateAvatarPicker(expected,identity);
            avatarLoader.execute(()->{
                // 窗口实例和选择版本都要匹配；较慢的本地图不能覆盖后来选择的默认/内置头像。
                try{
                    String value=UserAvatar.read(this,uri);
                    runOnUiThread(()->{if(currentAvatarRequest(expected,revision)){
                        expected.loading=false;
                        expected.value=value;
                        updateAvatarPicker(expected,identity);
                    }
                    });
                }
                catch(Exception e){
                    runOnUiThread(()->{if(currentAvatarRequest(expected,revision)){
                        expected.loading=false;
                        updateAvatarPicker(expected,identity);
                        error("头像未更改："+e.getMessage());
                    }
                    });
                }
            });return;
        }
        if(request==24) {
            ChatService expected=service;
            if(expected==null){error("连接服务未就绪，请重新选择");return;}
            try{
                new SharedFolderSettings(this).acquire(data.getData(),data.getFlags());
            }catch(java.io.IOException e){error(e.getMessage());return;}
            expected.shareFolder(data.getData(),success->{
                if(success&&!isFinishing()&&!isDestroyed()&&service==expected)sharing();
            });
            return;
        }
        if(request==26){
            ChatStore.Conversation peer=conversation(pickerPeer);
            if(service==null||peer==null){error("联系人已失效");return;}
            try{
                Uri tree=data.getData();List<UriPermission> permissions=getContentResolver().getPersistedUriPermissions();
                boolean held=permissions.stream().anyMatch(permission->permission.isReadPermission()&&permission.getUri().equals(tree));
                if(!held&&permissions.size()<96)try{getContentResolver().takePersistableUriPermission(tree,Intent.FLAG_GRANT_READ_URI_PERMISSION);}catch(SecurityException unavailable){/* 临时读取授权仍可走受限暂存副本。 */}
                service.sendFolder(peer.peer,data.getData());
            }catch(RuntimeException e){error("目录授权失败："+e.getMessage());}
            return;
        }
        if(request==23) {
            Uri uri=data.getData();long requestId=++wallpaperRequest;RadioGroup owner=wallpaperChoices;
            readFile(()->{
                try(android.os.ParcelFileDescriptor fd=getContentResolver().openFileDescriptor(uri,"r")){
                    if(fd!=null&&fd.getStatSize()>20*1024*1024)throw new java.io.IOException("请选择不超过 20 MiB 的图片");
                }
                Bitmap validated=ChatWallpaper.load(this,uri);validated.recycle();
                getContentResolver().takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);
                return uri;
            },()->requestId==wallpaperRequest&&wallpaperChoices==owner,validatedUri->{
                getSharedPreferences("settings",MODE_PRIVATE).edit().putString("background_image",
                        validatedUri.toString()).putString("chat_background","image").apply();
                if(wallpaperChoices!=null&&
                        wallpaperChoices.getChildCount()>0)wallpaperChoices.check(wallpaperChoices.getChildAt(wallpaperChoices.getChildCount()-1).getId());
                error("背景图片已保存；请保存外观设置以应用");
            });return;
        }
        if(request==22) {
            Uri tree=data.getData();int flags=data.getFlags();long requestId=++folderRequest;
            readFile(()->{receivedStorage.validateTree(tree,flags);return tree;},()->requestId==folderRequest,resultTree->{
                receivedStorage.setTree(resultTree);
                if(folderLabel!=null) folderLabel.setText(receivedStorage.folderLabel());
                if(service!=null) service.receiveSettingsChanged();
                error("保存目录已更新，之后接收的文件会自动保存到此目录");
            });return;
        }
        if(request!=20) return;
        if(service==null) { error("连接服务尚未就绪，请重新选择文件"); return; }
        if(request==20) {
            ChatStore.Conversation peer=conversation(pickerPeer);
            try {
                List<Uri> files=selectedFiles(data);
                if((data.getFlags()&Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)!=0)for(Uri uri:files)try{
                    getContentResolver().takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);
                }catch(SecurityException ignored){/* 无持久权限的来源仍使用受限副本。 */}
                if(peer!=null) service.sendFiles(peer.peer,files);
                else error("联系人已失效，请重新选择");
            }
            catch(IllegalArgumentException e) { error(e.getMessage()); }
        }
    }
    private boolean currentAvatarRequest(AvatarSelection state,int revision) {
        return !isDestroyed()&&!isFinishing()&&avatarSelection==state&&state.revision==revision&&
                state.dialog.isShowing();
    }
    static List<Uri> selectedFiles(Intent data) {
        LinkedHashSet<Uri> files=new LinkedHashSet<>(); ClipData clip=data.getClipData();
        if(clip!=null) {
            if(clip.getItemCount()>LanNode.MAX_FILE_LIMIT) throw new IllegalArgumentException("每批最多选择 50000 个文件");
            for(int i=0;i<clip.getItemCount();i++) files.add(clip.getItemAt(i).getUri());
        } else if(data.getData()!=null) files.add(data.getData());
        if(files.isEmpty()||files.contains(null)) throw new IllegalArgumentException("未取得有效文件，请重新选择");
        for(Uri uri:files) if(!"content".equals(uri.getScheme())) throw new IllegalArgumentException("请选择系统文件选择器授权的文件");
        return new ArrayList<>(files);
    }
    // Android 13+ 已在 onCreate 注册原生 OnBackInvokedCallback，此覆盖仅兼容旧系统。
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() {
        if(tasksDialog!=null)tasksDialog.onBackPressed();
        else if(selectingMessages)endMessageSelection();
        else if(!selected.isEmpty()) open("");
        else super.onBackPressed();
    }
    @Override public void error(String text) { if(!isFinishing()) Toast.makeText(this,text,Toast.LENGTH_LONG).show(); }
    private boolean confirmSecurity(String name,String code) {
        boolean scanned=code.startsWith("QR\n");String pairingCode=scanned?code.substring(3):code;
        if(isFinishing()||isDestroyed()||!visible)return false;
        CountDownLatch done=new CountDownLatch(1);AtomicBoolean accepted=new AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<AlertDialog> prompt=new java.util.concurrent.atomic.AtomicReference<>();
        AtomicBoolean expired=new AtomicBoolean();
        mainHandler().post(()->{
            if(isFinishing()||isDestroyed()||!visible||expired.get()){done.countDown();return;}
            AlertDialog dialog=new AlertDialog.Builder(this).setTitle(scanned?"扫码配对请求":"核对设备安全身份").setMessage(scanned?"来自 "+name+" 的扫码配对请求，确认允许连接？\n\n配对码（可选复核）：\n"+pairingCode:"正在与「"+name+"」建立加密连接。\n\n请核对两台设备显示的配对码：\n"+pairingCode+"\n\n只有配对码一致才继续。").setNegativeButton("取消",
                    (d,w)->done.countDown()).setPositiveButton(scanned?"允许连接":"信任并继续",(d,w)->{
                if(!expired.get())accepted.set(true);
                done.countDown();
            }).setOnDismissListener(d->done.countDown()).create();
            prompt.set(dialog);
            dialog.show();
        });
        try {
            if(!done.await(30,java.util.concurrent.TimeUnit.SECONDS))expired.set(true);
        }catch(InterruptedException e){expired.set(true);Thread.currentThread().interrupt();}
        finally{mainHandler().post(()->{AlertDialog dialog=prompt.get();if(dialog!=null)dialog.dismiss();});}
        return !expired.get()&&accepted.get()&&!isFinishing()&&!isDestroyed();
    }
    private Handler mainHandler(){return new Handler(Looper.getMainLooper());}
    static String size(long value) {
        if(value>=1048576) return String.format(Locale.CHINA,"%.1f MB",value/1048576.0);
        if(value>=1024) return String.format(Locale.CHINA,"%.1f KB",value/1024.0);
        return value+" B";
    }
    void bindAvatar(TextView avatar,String id,String name,boolean online,String value) {
        String selectedAvatar=Protocol.normalizeAvatar(value);
        EmojiAvatars avatars=EmojiAvatars.get(this);
        int index=selectedAvatar!=null &&
                selectedAvatar.startsWith("builtin:")?Integer.parseInt(selectedAvatar.substring(8)):avatars.index(id);
        avatar.setText("");
        avatar.setContentDescription(name+"，"+(selectedAvatar!=null &&
                selectedAvatar.startsWith("image:")?"自选图片":avatars.description(index))+"，"+(online?"在线":"离线"));
        if(avatar.getBackground() instanceof AvatarDrawable &&
                ((AvatarDrawable)avatar.getBackground()).avatarIndex()==index &&
                java.util.Objects.equals(((AvatarDrawable)avatar.getBackground()).avatarValue(),
                selectedAvatar)) ((AvatarDrawable)avatar.getBackground()).setOnline(online);
        else avatar.setBackground(new AvatarDrawable(this,id,online,dp(6),SURFACE,ONLINE,selectedAvatar));
    }
}
