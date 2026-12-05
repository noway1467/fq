package org.feiqlight.android;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.Selection;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.SecureIdentity;

/** 原生 View 界面：借鉴 Telegram 的信息层级，不加载 WebView 或第三方 UI 运行时。 */
public final class MainActivity extends Activity implements ChatService.Observer {
    static final int CONTROL_RADIUS = 10;

    // 十二套配色与 Windows Theme.Configure 同表：强调、表面、正文、次要文字、输入底、分隔线、壁纸四色；派生色按同一公式换算。
    private static final int[][] PALETTES = {
        {0xff3390ec, 0xffffffff, 0xff17212b, 0xff64727f, 0xfff1f4f7, 0xffe7ecf0,
                0xffd6e9fa, 0xffc6d6f6, 0xffcbe5ee, 0xffdbd6f5},
        {0xff3390ec, 0xff17212b, 0xffe9eef3, 0xff8a9aab, 0xff22303d, 0xff2b3a48,
                0xff0e1a28, 0xff16294a, 0xff0c1f2b, 0xff1c2141},
        {0xff229974, 0xfff7fbf8, 0xff1d3328, 0xff5e7368, 0xffeaf2ec, 0xffdce8df,
                0xffdaecce, 0xffbedebe, 0xffe2eac8, 0xffc8e2cd},
        {0xff2cb385, 0xff14221d, 0xffe2f1e8, 0xff8fae9f, 0xff1e3129, 0xff29423a,
                0xff0f241c, 0xff16382b, 0xff0e2a21, 0xff1b3a31},
        {0xff8b67d7, 0xfffcf9fd, 0xff33263d, 0xff6e6478, 0xfff2ebf6, 0xffe7ddec,
                0xffecdef6, 0xffd7ccf2, 0xfff2e0ec, 0xffded6f4},
        {0xff9a78e6, 0xff211b2e, 0xffeee7f6, 0xffa897ba, 0xff2d253d, 0xff3a3050,
                0xff1c1330, 0xff2d1e47, 0xff25162f, 0xff2a2045},
        {0xffd97706, 0xfffffdf9, 0xff2d2216, 0xff786958, 0xfff8f1e6, 0xffede1cf,
                0xfffcecd2, 0xfff6dbb8, 0xfffbe8dc, 0xfff3dfc1},
        {0xffdd8014, 0xff221b15, 0xfff5ede3, 0xffb3a18e, 0xff2e241c, 0xff3d3025,
                0xff24180f, 0xff362313, 0xff2b1b15, 0xff322418},
        {0xffe0537c, 0xfffff9fb, 0xff341f27, 0xff7d616b, 0xfffaecf1, 0xfff0dce3,
                0xfffce0ea, 0xfff3d3e6, 0xfffde4df, 0xffeed5eb},
        {0xffe25b84, 0xff24181e, 0xfff6eaef, 0xffb393a0, 0xff312129, 0xff422c37,
                0xff24111b, 0xff38192a, 0xff2b1522, 0xff351e30},
        {0xff4b647d, 0xfffafbfd, 0xff1e252d, 0xff64707d, 0xffedf1f5, 0xffdfe5ec,
                0xffdfe6ee, 0xffd2dce7, 0xffe5eaef, 0xffd8dfe8},
        {0xff5f7e9e, 0xff181c21, 0xffeaeef2, 0xff939fab, 0xff222830, 0xff2f3742,
                0xff12161b, 0xff1b222c, 0xff161b22, 0xff1f2530}
    };

    int BLUE = 0xff3390ec, INK = 0xff17212b, MUTED = 0xff64727f, PALE = 0xfff1f4f7, LINE = 0xffe7ecf0;
    int SURFACE = Color.WHITE, ONLINE = 0xff3cb34f;
    private int WALL = 0xffd1dff5, BUBBLE = 0xffd6e9fb, OUTGOING = 0xffe0eefc;
    private int[] WALLS = {0xffd6e9fa, 0xffc6d6f6, 0xffcbe5ee, 0xffdbd6f5};
    private boolean DARK;

    ChatService service;
    DraftStore drafts;
    ReceivedStorage receivedStorage;
    MediaPreview media;
    TextView folderLabel;
    RadioGroup wallpaperChoices;
    String editorSavedText = "";
    boolean visible, resumed, sending;
    private boolean bound, rendering, restoreAttempted;
    String sendingPeer = "";
    TextView sendStatus, replyLabel;
    LinearLayout replyBar;
    private Bitmap backgroundBitmap;
    private String loadedBackground = "";

    long historyRequestVersion, historyAppliedVersion, scrollPositionVersion;
    ActionMode selectionMode, messagePopupSelectionMode;
    TextView selectionOwner;
    MessageActionPopup messageActionPopup;
    String selected = "", pickerPeer = "", historySignature = "";
    String pendingMessageLocation, locatedMessage;
    LanNode.Message archiveAnchor;
    Button returnToLatest;
    boolean shareHandled;
    Dialog systemSharePicker, updateDialog;
    private final SecureIdentity.Confirmation securityPrompt = this::confirmSecurity;
    final Set<Long> displayedOutgoing = new HashSet<>();
    final List<Runnable> fileProgressViews = new ArrayList<>();
    final Map<String, Uri> chatFiles = new HashMap<>();
    final Set<String> unavailableChatFiles = new HashSet<>();
    final Map<String, int[]> chatMedia = new HashMap<>();
    final Map<String, ChatService.FileProgress> chatFileProgress = new HashMap<>();
    final Map<String, ChatRow> chatRows = new HashMap<>();
    final Handler chatUpdates = new Handler(Looper.getMainLooper());
    boolean chatLoading, chatReloadPending, chatProgressPending;
    volatile long chatLoadGeneration;
    List<LanNode.Message> deferredChatRows;
    String progressPeer = "";
    boolean forceLatest;
    LinearLayout root, body, toolbar, messages, connectionBar;
    TextView title, subtitle, transferStatus, empty, chatAvatar, ownAvatar;
    AvatarDrawable incomingMessageAvatar, outgoingMessageAvatar;
    String messageAvatarSignature = "";
    final List<View> messageAvatarViews = new ArrayList<>();
    EditText search, editor;
    ListView list;
    ScrollView scroll;
    Button connect;
    IconButton sendButton;
    Dialog historyDialog, tasksDialog, guestTextDialog;
    TaskAdapter taskAdapter;
    boolean loadingTasks, reloadTasksPending;
    final List<Uri> guestFiles = new ArrayList<>();
    boolean guestUpload, guestText;
    private OnBackInvokedCallback backCallback;
    ConversationAdapter adapter;
    final ExecutorService avatarLoader = Executors.newSingleThreadExecutor();
    private final ExecutorService fileQueries = Executors.newSingleThreadExecutor();
    long fileClick, folderRequest, wallpaperRequest;
    AvatarSelection avatarSelection, avatarImageRequest;
    int avatarImageRevision, editorGeneration;
    boolean selectingMessages;
    final Set<String> messageMarks = new LinkedHashSet<>();
    final Map<String, View> messageViews = new HashMap<>();
    List<LanNode.Message> messageRows = new ArrayList<>();
    final Map<String, LinearLayout> preparationRows = new HashMap<>();
    LinearLayout messageSelectionBar;
    TextView messageSelectionCount;
    Button deleteSelectedMessages, deleteSelectedFiles;
    Integer themeScrollPosition;

    final MainPagesUi pagesUi = new MainPagesUi(this);
    final AppearanceSettingsUi appearanceUi = new AppearanceSettingsUi(this);
    final ChatCardUi cardUi = new ChatCardUi(this);
    final HistoryStorageUi historyStorageUi = new HistoryStorageUi(this);
    final ChatMessageListUi messageListUi = new ChatMessageListUi(this);
    final ChatMessageActionsUi messageActionsUi = new ChatMessageActionsUi(this);
    final NavigationMenusUi navigationMenusUi = new NavigationMenusUi(this);
    final TransferTasksUi transferTasksUi = new TransferTasksUi(this);
    final GuestSharingUi guestSharingUi = new GuestSharingUi(this);
    final HistorySearchUi historySearchUi = new HistorySearchUi(this);
    final SettingsUi settingsUi = new SettingsUi(this);
    final ClipboardSettingsUi clipboardSettingsUi = new ClipboardSettingsUi(this);
    final BackgroundSettingsUi backgroundSettingsUi = new BackgroundSettingsUi(this);
    final FileActionsUi fileActionsUi = new FileActionsUi(this);

    private final Runnable refreshChatProgress = () -> {
        chatProgressPending = false;
        if (!visible || service == null || !selected.equals(this.progressPeer)
                || this.historyDialog != null && this.historyDialog.isShowing()
                || this.tasksDialog != null && this.tasksDialog.isShowing()
                || this.scroll instanceof ChatScroll && ((ChatScroll) this.scroll).moving()) {
            return;
        }
        for (Runnable update : new ArrayList<>(fileProgressViews)) update.run();
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((ChatService.LocalBinder) binder).service();
            if (visible) service.observe(MainActivity.this);
            service.securityConfirmation = securityPrompt;
            service.active(visible ? selected : "");
            saveDraft();
            renderPage();
            restoreConnection();
            if (resumed) service.clipboardSync.readCurrent();
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            service = null;
            restoreAttempted = false;
            renderPage();
        }
    };

    // --- 主题与颜色工具 ---

    boolean isDarkTheme() { return DARK; }
    int accentSoftColor() { return BUBBLE; }
    int outgoingColor() { return OUTGOING; }
    int wallColor() { return WALL; }
    boolean systemDark() { return SystemBars.systemDark(this); }

    static int[] themePalette(Context context, boolean dark) {
        String accent = context.getSharedPreferences("settings", MODE_PRIVATE).getString("accent", "blue");
        return palette(accent, dark);
    }

    void applyTheme() {
        SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
        DARK = SystemBars.isDark(this);
        int[] p = palette(prefs.getString("accent", "blue"), DARK);
        BLUE = p[0];
        SURFACE = p[1];
        INK = p[2];
        MUTED = p[3];
        PALE = p[4];
        LINE = p[5];
        WALLS = new int[]{p[6], p[7], p[8], p[9]};
        WALL = wall(p);
        // BUBBLE 用于选中与按压底色（Windows Sky），OUTGOING 为发出气泡（Windows Outgoing）。
        BUBBLE = blend(BLUE, SURFACE, DARK ? .30f : .17f);
        OUTGOING = blend(BLUE, SURFACE, DARK ? .42f : .15f);
        ONLINE = DARK ? 0xff58c468 : 0xff3cb34f;
        SystemBars.apply(getWindow(), SURFACE, DARK);
    }

    static int[] paletteFor(String accent, boolean dark) { return palette(accent, dark); }
    static int wallFor(int[] p) { return wall(p); }
    static int blendColor(int front, int back, float amount) { return blend(front, back, amount); }

    private static int[] palette(String accent, boolean dark) {
        int group = "green".equals(accent) ? 2 : "purple".equals(accent) ? 4 : "amber".equals(accent) ? 6
                : "rose".equals(accent) ? 8 : "slate".equals(accent) ? 10 : 0;
        return PALETTES[group + (dark ? 1 : 0)];
    }

    // 纯色背景与日期胶囊取壁纸四色的平均值。
    private static int wall(int[] p) {
        return Color.rgb(
                (Color.red(p[6]) + Color.red(p[7]) + Color.red(p[8]) + Color.red(p[9])) / 4,
                (Color.green(p[6]) + Color.green(p[7]) + Color.green(p[8]) + Color.green(p[9])) / 4,
                (Color.blue(p[6]) + Color.blue(p[7]) + Color.blue(p[8]) + Color.blue(p[9])) / 4);
    }

    private static int blend(int front, int back, float amount) {
        return Color.rgb(
                (int) (Color.red(front) * amount + Color.red(back) * (1 - amount)),
                (int) (Color.green(front) * amount + Color.green(back) * (1 - amount)),
                (int) (Color.blue(front) * amount + Color.blue(back) * (1 - amount)));
    }

    // 气泡元信息、日期胶囊与气泡投影：与 Windows OutgoingMeta、ServiceFill 及气泡阴影同一换算。
    int outgoingMeta() { return DARK ? blend(BLUE, INK, .38f) : blend(BLUE, INK, .62f); }
    int serviceFill() { return (blend(Color.BLACK, WALL, DARK ? .45f : .42f) & 0xffffff) | ((DARK ? 150 : 165) << 24); }
    int bubbleShadow() { return DARK ? 0x46000000 : (blend(Color.BLACK, BLUE, .7f) & 0xffffff) | (26 << 24); }

    CharSequence messageMeta(String prefix, LanNode.Message message, boolean includeDelivery) {
        return messageMeta(prefix, message, includeDelivery, false);
    }

    CharSequence messageMeta(String prefix, LanNode.Message message, boolean includeDelivery, boolean onScrim) {
        boolean canceled = message.outgoing && message.state.contains("取消");
        if (!message.outgoing || (!includeDelivery && !canceled)) return prefix;
        if (!canceled) return prefix + "  " + message.state;
        SpannableStringBuilder value = new SpannableStringBuilder(prefix).append("  ");
        int start = value.length();
        value.append("● ").append(message.state);
        value.setSpan(new ForegroundColorSpan(DARK || onScrim ? 0xffff6e6e : 0xffd24e54),
                start, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return value;
    }

    int messageSize() {
        return Math.max(14, Math.min(24, getSharedPreferences("settings", MODE_PRIVATE).getInt("chat_font_size", 16)));
    }

    ChatWallpaper chatWallpaper() {
        SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
        String mode = prefs.getString("chat_background", "orbits");
        String uri = prefs.getString("background_image", "");
        if (!uri.equals(loadedBackground)) {
            Bitmap old = backgroundBitmap;
            backgroundBitmap = null;
            loadedBackground = uri;
            if (!uri.isEmpty()) {
                try {
                    backgroundBitmap = ChatWallpaper.load(this, Uri.parse(uri));
                } catch (Exception e) {
                    error("背景图片不可用，已使用内置背景");
                }
            }
            if (old != null) old.recycle();
        }
        return new ChatWallpaper(this, WALLS, WALL, BLUE, DARK, mode, backgroundBitmap);
    }

    // --- 生命周期 ---

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        historyStorageUi.restore(state);
        drafts = new DraftStore(this);
        receivedStorage = new ReceivedStorage(this);
        media = new MediaPreview(this);
        if (state != null) {
            selected = state.getString("peer", "");
            pickerPeer = state.getString("picker", "");
            shareHandled = state.getBoolean("share_handled", false);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = () -> {
                if (tasksDialog != null) tasksDialog.onBackPressed();
                else if (selectingMessages) messageActionsUi.endMessageSelection();
                else if (!selected.isEmpty()) open("");
                else finish();
            };
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
        renderPage();
        bound = bindService(new Intent(this, ChatService.class), connection, BIND_AUTO_CREATE);
    }

    // 熄屏期间对端可能已切网离开，亮屏回到页面时立即复核头像在线光晕。
    @Override protected void onStart() {
        super.onStart();
        visible = true;
        if (SystemBars.isDark(this) != DARK) rerenderPreservingState();
        if (service != null) {
            service.observe(this);
            service.active(selected);
            service.verifyPresence();
            changed();
        }
        restoreConnection();
    }

    @Override protected void onResume() {
        super.onResume();
        BackgroundRuntime.get(this).openedByUser();
        backgroundSettingsUi.handleIntent(getIntent());
        resumed = true;
        if (service != null) service.clipboardInbox.copyPending(getIntent());
        restoreConnection();
        if (taskAdapter != null) {
            taskAdapter.times.clear();
            taskAdapter.scheduleDayRefresh();
            loadTaskRows();
        }
    }

    @Override protected void onPause() {
        resumed = false;
        if (taskAdapter != null) taskAdapter.stop();
        super.onPause();
    }

    @Override public boolean foreground() { return resumed; }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            SystemBars.appearance(getWindow(), DARK);
            if (service != null) service.clipboardSync.readCurrent();
        }
    }

    @Override protected void onStop() {
        pendingMessageLocation = null;
        scrollPositionVersion++;
        historyAppliedVersion = ++historyRequestVersion;
        visible = false;
        closeHistory();
        finishSelection();
        saveDraft();
        chatUpdates.removeCallbacksAndMessages(null);
        deferredChatRows = null;
        chatProgressPending = false;
        if (service != null) {
            service.remove(this);
            service.active("");
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        historyStorageUi.close();
        if (systemSharePicker != null) systemSharePicker.dismiss();
        if (guestTextDialog != null) guestTextDialog.dismiss();
        if (tasksDialog != null) tasksDialog.dismiss();
        avatarLoader.shutdownNow();
        fileQueries.shutdownNow();
        avatarImageRequest = null;
        if (avatarSelection != null && avatarSelection.dialog != null) avatarSelection.dialog.dismiss();
        if (media != null) media.close();
        if (backgroundBitmap != null) {
            backgroundBitmap.recycle();
            backgroundBitmap = null;
        }
        if (service != null) {
            service.remove(this);
            if (service.securityConfirmation == securityPrompt) service.securityConfirmation = null;
        }
        if (bound) unbindService(connection);
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        }
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        historyStorageUi.save(state);
        saveDraft();
        state.putString("peer", selected);
        state.putString("picker", pickerPeer);
        state.putBoolean("share_handled",
                shareHandled || systemSharePicker != null && !systemSharePicker.isShowing());
        super.onSaveInstanceState(state);
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (!getSharedPreferences("settings", MODE_PRIVATE).getBoolean("follow_system_theme", false)) return;
        rerenderPreservingState();
    }

    void rerenderPreservingState() {
        saveDraft();
        themeScrollPosition = scroll == null ? null : scroll.getScrollY();
        boolean choosing = selectingMessages;
        Set<String> marks = new LinkedHashSet<>(messageMarks);
        renderPage();
        selectingMessages = choosing;
        messageMarks.addAll(marks);
        updateMessageSelection();
    }

    // --- 基础视图与文本选择 ---

    int dp(float n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    GradientDrawable shape(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    // 滚动条与 Windows 覆盖式细滚动条同一观感：5dp 半透明圆角拇指，离右缘 4dp，不占内容宽度。
    void themeScrollbar(View view) {
        view.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
        view.setScrollBarSize(dp(9));
        if (Build.VERSION.SDK_INT >= 29) {
            view.setVerticalScrollbarThumbDrawable(
                    new InsetDrawable(shape((INK & 0xffffff) | 0x5c000000, 99), 0, dp(2), dp(4), dp(2)));
        }
    }

    TextView text(String value, float size, int color) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(size);
        v.setTextColor(color);
        return v;
    }

    LinearLayout column() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    LinearLayout row() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        return box;
    }

    LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
    }

    Button button(String label, boolean primary) { return styleButton(new Button(this), label, primary); }

    Button styleButton(Button button, String label, boolean primary) {
        button.setText(label);
        button.setTextSize(15);
        button.setAllCaps(false);
        button.setTextColor(primary ? Color.WHITE : INK);
        button.setBackground(new RippleDrawable(
                ColorStateList.valueOf(blend(INK, primary ? BLUE : PALE, .08f)),
                shape(primary ? BLUE : PALE, CONTROL_RADIUS), null));
        button.setStateListAnimator(null);
        button.setMinHeight(dp(48));
        button.setPadding(dp(16), dp(10), dp(16), dp(10));
        return button;
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        dismissSelectionOutside(event);
        return super.dispatchTouchEvent(event);
    }

    void dismissSelectionOutside(MotionEvent event) {
        if (event.getActionMasked() != MotionEvent.ACTION_DOWN || selectionMode == null || selectionOwner == null) {
            return;
        }
        Rect bounds = new Rect();
        int[] location = new int[2];
        selectionOwner.getLocationOnScreen(location);
        boolean shown = selectionOwner.getLocalVisibleRect(bounds);
        bounds.offset(location[0], location[1]);
        // 不吞掉触摸；原生工具栏与选区手柄的独立窗口不经过这里。
        if (!shown || !bounds.contains((int) event.getRawX(), (int) event.getRawY())) finishSelection();
    }

    void finishSelection() {
        ActionMode mode = selectionMode;
        selectionMode = null;
        selectionOwner = null;
        closeMessagePopup();
        if (mode != null) mode.finish();
    }

    void closeMessagePopup() {
        MessageActionPopup popup = messageActionPopup;
        messageActionPopup = null;
        messagePopupSelectionMode = null;
        if (popup != null) popup.dismiss();
    }

    void trackSelection(TextView owner, ActionMode mode) {
        if (selectionMode != mode) finishSelection();
        selectionOwner = owner;
        selectionMode = mode;
    }

    void releaseSelection(ActionMode mode) {
        if (selectionMode == mode) {
            selectionMode = null;
            selectionOwner = null;
        }
    }

    void selectable(TextView view) {
        view.setTextIsSelectable(true);
        view.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                trackSelection(view, mode);
                return true;
            }
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) { return false; }
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) { return false; }
            public void onDestroyActionMode(ActionMode mode) { releaseSelection(mode); }
        });
    }

    void selectableMessage(
            TextView view, LanNode.Message message, LanNode.Peer source, View anchor, String peer, int generation) {
        view.setTextIsSelectable(true);
        view.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                if (selectingMessages || !selected.equals(peer) || generation != editorGeneration) return false;
                trackSelection(view, mode);
                menu.clear();
                if (view.getText() instanceof Spannable) {
                    Selection.setSelection((Spannable) view.getText(), 0, view.length());
                }
                messageActionsUi.showMessagePopup(message, source, anchor, view, null, mode);
                return true;
            }

            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                menu.clear();
                if (messageActionPopup != null && messagePopupSelectionMode == mode) {
                    messageActionPopup.reposition();
                }
                return true;
            }

            public boolean onActionItemClicked(ActionMode mode, MenuItem item) { return false; }

            public void onDestroyActionMode(ActionMode mode) {
                releaseSelection(mode);
                if (messagePopupSelectionMode == mode) closeMessagePopup();
            }
        });
    }

    <T> void readFile(Callable<T> read, BooleanSupplier relevant, Consumer<T> ready) {
        if (isDestroyed() || isFinishing() || fileQueries.isShutdown()) return;
        ChatService source = service;
        int page = editorGeneration;
        String peer = selected;
        Dialog owner = tasksDialog != null && tasksDialog.isShowing() ? tasksDialog
                : historyDialog != null && historyDialog.isShowing() ? historyDialog : null;
        BooleanSupplier current = () -> !isDestroyed() && !isFinishing() && service == source
                && page == editorGeneration && Objects.equals(selected, peer)
                && (owner == null || owner.isShowing()) && relevant.getAsBoolean();
        fileQueries.execute(() -> {
            try {
                T result = read.call();
                runOnUiThread(() -> {
                    if (current.getAsBoolean()) ready.accept(result);
                });
            } catch (Exception failure) {
                runOnUiThread(() -> {
                    if (current.getAsBoolean()) error("文件操作未完成：" + failure.getMessage());
                });
            }
        });
    }

    // --- 主页面骨架（列表页 / 聊天页） ---

    private void renderPage() { pagesUi.renderPage(); }

    boolean pullRefresh() {
        if (service == null || !service.connectionActive()) {
            error("请先点击“连接”，再下拉刷新联系人");
            return false;
        }
        service.refresh();
        return true;
    }

    // --- 状态刷新与服务回调 ---

    void open(String peer) {
        themeScrollPosition = null;
        saveDraft();
        selected = peer;
        if (service != null) service.active(peer);
        renderPage();
    }

    void saveDraft() {
        if (isDestroyed() || editor == null || selected.isEmpty()) return;
        String text = editor.getText().toString();
        // 每次编辑即时保存；onStop 不再把已被服务清除的旧输入重新写回。
        if (!text.equals(editorSavedText)) {
            drafts.save(selected, text);
            editorSavedText = text;
        }
    }

    @Override public void sent(String peer) {
        if (archiveAnchor != null && selected.equals(peer)) {
            forceLatest = true;
            changed();
        }
    }

    @Override public void preparationAdded(String peer) {
        if (selected.equals(peer)) {
            forceLatest = true;
            changed();
        }
    }

    @Override public void changed() {
        navigationMenusUi.acceptSystemShare();
        messageActionsUi.updateReplyBar();
        if (resumed && service != null) service.clipboardInbox.copyPending(getIntent());
        loadTaskRows();
        if (tasksDialog != null && tasksDialog.isShowing()
                || historyDialog != null && historyDialog.isShowing()) {
            return;
        }
        if (root == null || rendering) return;
        rendering = true;
        try {
            if (selected.isEmpty()) {
                SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
                long online = service == null ? 0
                        : service.conversations().stream().filter(item -> !item.hidden && item.peer.online).count();
                subtitle.setText(online + " 人在线");
                if (ownAvatar != null) {
                    bindAvatar(ownAvatar, "device:" + prefs.getString("device_id", ""),
                            "个人头像", false, prefs.getString("avatar", "default"));
                    ownAvatar.setContentDescription("个人头像，打开菜单");
                }
                if (adapter != null) adapter.refresh();
                if (connect != null) connect.setText(service != null && service.connectionActive() ? "重试" : "连接");
                if (connectionBar != null) {
                    connectionBar.setVisibility(service != null && service.online() ? View.GONE : View.VISIBLE);
                }
                if (empty != null) {
                    empty.setText(search != null && !search.getText().toString().isEmpty() ? "没有结果" : "暂无会话");
                }
            } else {
                renderChatHeaderAndLoad();
            }
        } finally {
            rendering = false;
        }
    }

    private void renderChatHeaderAndLoad() {
        String rawSaved = drafts.read(selected);
        String saved = MessageText.normalizeLineBreaks(rawSaved);
        if (!saved.equals(rawSaved)) drafts.save(selected, saved);
        if (editor != null && !editor.getText().toString().equals(saved)) {
            editorSavedText = saved;
            editor.setText(saved);
        }
        ChatStore.Conversation item = conversation(selected);
        title.setText(item == null ? "聊天" : item.displayName());
        if (chatAvatar != null) {
            bindAvatar(chatAvatar, selected, item == null ? "?" : item.displayName(),
                    item != null && item.peer.online, item == null ? null : item.peer.avatar);
        }
        subtitle.setText(item == null ? "正在读取会话…" : (item.peer.online ? "在线" : "离线"));
        if (item != null) title.setContentDescription(item.displayName() + " · " + item.peer.id());
        if (service == null) return;

        transferStatus.setText(service.transferStatus().isEmpty() ? ""
                : service.transferStatus() + (service.busy() ? " · 点击取消" : ""));
        transferStatus.setVisibility(
                service.transferStatus().isEmpty() || !service.preparing(selected).isEmpty()
                        ? View.GONE : View.VISIBLE);
        if (chatLoading) {
            chatReloadPending = true;
            return;
        }
        String request = selected;
        LinearLayout target = messages;
        ChatService source = service;
        long version = ++historyRequestVersion;
        long load = ++chatLoadGeneration;
        chatLoading = true;
        // 同一联系人也可能已切出再切回；同时校验页面实例和请求版本，不能只比较 ID。
        // 只拒绝已应用结果之前的回调，不因还有更新请求排队而让当前页面一直空白。
        if (forceLatest) {
            archiveAnchor = null;
            pendingMessageLocation = null;
        }
        LanNode.Message anchor = archiveAnchor;
        returnToLatest.setVisibility(anchor == null ? View.GONE : View.VISIBLE);
        source.chatPage(request, anchor, () -> load == chatLoadGeneration && !isDestroyed(), found -> {
            chatLoading = false;
            if (!visible || isDestroyed() || isFinishing()
                    || tasksDialog != null && tasksDialog.isShowing()
                    || historyDialog != null && historyDialog.isShowing()
                    || service != source || !selected.equals(request)
                    || messages != target || anchor != archiveAnchor
                    || version < historyAppliedVersion) {
                if (chatReloadPending) {
                    chatReloadPending = false;
                    changed();
                }
                return;
            }
            historyAppliedVersion = version;
            if (anchor != null && found.rows.isEmpty()) {
                archiveAnchor = null;
                pendingMessageLocation = null;
                error("这条消息已删除");
                changed();
                return;
            }
            messageListUi.renderChatPage(found);
            if (chatReloadPending) {
                chatReloadPending = false;
                changed();
            }
        }, failure -> {
            chatLoading = false;
            chatReloadPending = false;
            error(failure);
        });
    }

    @Override public void transfersChanged() {
        if (taskAdapter != null && tasksDialog != null && tasksDialog.isShowing()) {
            taskAdapter.requestRefresh();
            return;
        }
        if (historyDialog != null && historyDialog.isShowing()) return;
        // 进度只更新当前卡片，不重新查询历史/创建全部气泡，也不改变用户的阅读位置。
        if (!visible || service == null || !selected.equals(progressPeer)) return;
        if (scroll instanceof ChatScroll && ((ChatScroll) scroll).moving()) return;
        if (!chatProgressPending) {
            chatProgressPending = true;
            chatUpdates.postDelayed(refreshChatProgress, 120);
        }
    }

    void connectService() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 10);
        }
        try {
            startForegroundService(new Intent(this, ChatService.class));
        } catch (RuntimeException e) {
            error("无法启动连接：" + e.getMessage());
        }
    }

    private void restoreConnection() {
        if (!resumed || !visible || service == null || restoreAttempted) return;
        if (!ChatService.shouldRestoreConnection(this) || service.connectionActive()) return;
        // 安装器返回和服务绑定可能早于 onResume；页面真正回到前台后再启动前台服务。
        try {
            startForegroundService(new Intent(this, ChatService.class).setAction("restore"));
            restoreAttempted = true;
        } catch (RuntimeException e) {
            error("自动连接失败，可在菜单中重试：" + e.getMessage());
        }
    }

    // --- Activity 回调与公共辅助 ---

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        pagesUi.handleActivityResult(request, result, data);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        backgroundSettingsUi.handleIntent(intent);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == ScreenshotSync.REQUEST) clipboardSettingsUi.permissionResult();
    }

    // Android 13+ 已在 onCreate 注册原生 OnBackInvokedCallback，此覆盖仅兼容旧系统。
    @SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() {
        if (tasksDialog != null) tasksDialog.onBackPressed();
        else if (selectingMessages) messageActionsUi.endMessageSelection();
        else if (!selected.isEmpty()) open("");
        else super.onBackPressed();
    }

    @Override public void error(String text) {
        if (!isFinishing()) Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    Handler mainHandler() { return new Handler(Looper.getMainLooper()); }

    ChatStore.Conversation conversation(String id) {
        if (service != null) {
            for (ChatStore.Conversation item : service.conversations()) {
                if (item.peer.id().equals(id)) return item;
            }
        }
        return null;
    }

    LinearLayout conversationChoice(ChatStore.Conversation c, boolean online) {
        return pagesUi.conversationChoice(c, online);
    }

    void bindAvatar(TextView avatar, String id, String name, boolean online, String value) {
        pagesUi.bindAvatar(avatar, id, name, online, value);
    }

    void launchTool(Intent intent) {
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException missing) {
            error("share".equals(intent.getStringExtra("tool_mode"))
                    ? "设备没有可用的浏览器，无法打开共享文件夹" : "无法打开远程控制页面");
        }
    }

    void closeHistory() {
        if (historyDialog != null) {
            historyDialog.dismiss();
            historyDialog = null;
        }
    }

    static String messageKey(LanNode.Message message) { return message.number + ":" + message.outgoing; }
    static List<Uri> selectedFiles(Intent data) { return FileActionsUi.selectedFiles(data); }
    static boolean taskComplete(String state) { return TransferTasksUi.taskComplete(state); }
    static boolean taskEnded(String state) { return TransferTasksUi.taskEnded(state); }
    static boolean taskActive(String state) { return TransferTasksUi.taskActive(state); }
    static String taskTime(long time, long now) { return TransferTasksUi.taskTime(time, now); }
    private static String searchPreview(String value, String query) {
        return HistorySearchUi.searchPreview(value, query);
    }

    static boolean insertEmoji(EditText input, String emoji, int start, int end) {
        int length = input.length();
        start = Math.max(0, Math.min(start, length));
        end = Math.max(start, Math.min(end, length));
        if (length - (end - start) + emoji.length() > MessageText.INPUT_LIMIT) return false;
        input.getText().replace(start, end, emoji);
        input.setSelection(start + emoji.length());
        return true;
    }

    static String size(long value) {
        if (value >= 1048576) return String.format(Locale.CHINA, "%.1f MB", value / 1048576.0);
        if (value >= 1024) return String.format(Locale.CHINA, "%.1f KB", value / 1024.0);
        return value + " B";
    }

    // --- 协作者薄转发入口（保持包内类及既有测试反射兼容） ---

    void renderMessages(List<LanNode.Message> rows) { messageListUi.renderMessages(rows); }
    private void renderChatPage(ChatService.ChatPage page) { messageListUi.renderChatPage(page); }
    private void showGuest() { guestSharingUi.showGuest(); }
    private void showFullText(String value) { messageActionsUi.showFullText(value); }
    private void showEmoji() { messageActionsUi.showEmoji(); }
    private void send() { messageActionsUi.send(); }
    private void requestDeleteSelectedFiles() { messageActionsUi.requestDeleteSelectedFiles(); }
    private void connect() { connectService(); }
    void updateMessageSelection() { messageActionsUi.updateMessageSelection(); }
    private void endMessageSelection() { messageActionsUi.endMessageSelection(); }
    private void beginMessageSelection(LanNode.Message message) { messageActionsUi.beginMessageSelection(message); }
    private void forward(LanNode.Message message, LanNode.Peer source) { messageActionsUi.forward(message, source); }
    private void messageActions(LanNode.Message message, LanNode.Peer source) {
        messageActionsUi.messageActions(message, source);
    }
    private void showMenu(View anchor) { navigationMenusUi.showMenu(anchor); }
    private void showAbout() { navigationMenusUi.showAbout(); }
    private void conversationMenu(ChatStore.Conversation c) { navigationMenusUi.conversationMenu(c); }
    private void addPeer() { navigationMenusUi.addPeer(); }
    private boolean confirmSecurity(String name, String code) { return navigationMenusUi.confirmSecurity(name, code); }
    private void showShizukuClipboard() { settingsUi.showShizukuClipboard(); }
    private void settings() { settingsUi.settings(); }
    private void showTasks() { transferTasksUi.showTasks(""); }
    private void showTasks(String sourceKey) { transferTasksUi.showTasks(sourceKey); }
    void loadTaskRows() { transferTasksUi.loadTaskRows(); }
    ChatService.FileProgress taskProgress(ChatStore.FileTask item) { return transferTasksUi.taskProgress(item); }
    String taskState(ChatStore.FileTask item) { return transferTasksUi.taskState(item); }
    String taskLabel(ChatStore.FileTask item, String state, ChatService.FileProgress p) {
        return transferTasksUi.taskLabel(item, state, p);
    }
    Uri taskUri(ChatStore.FileTask item) { return transferTasksUi.taskUri(item); }
    void openTaskFile(ChatStore.FileTask item) { transferTasksUi.openTaskFile(item); }
    List<String> taskQuickActions(ChatStore.FileTask i, String s, ChatService.FileProgress p, ChatStore.Conversation c) {
        return transferTasksUi.taskQuickActions(i, s, p, c);
    }
    Drawable taskButtonBackground(boolean danger) { return transferTasksUi.taskButtonBackground(danger); }
    int taskButtonInk(boolean danger) { return transferTasksUi.taskButtonInk(danger); }
    Button taskButton(LinearLayout row) { return transferTasksUi.taskButton(row); }
    void requestCancelFile(ChatStore.FileTask item) { transferTasksUi.requestCancelFile(item); }
    void requestRejectFiles(LanNode.Peer peer, long packet) { transferTasksUi.requestRejectFiles(peer, packet); }
    void requestRejectFile(LanNode.Peer peer, long packet, Protocol.Attachment file) {
        transferTasksUi.requestRejectFile(peer, packet, file);
    }
    void requestCancelOutgoingTask(ChatStore.FileTask item) { transferTasksUi.requestCancelOutgoingTask(item); }
    private void taskActions(ChatStore.FileTask item) { transferTasksUi.taskActions(item); }
    void showHistory(ChatStore.Conversation c, String initialQuery) { historySearchUi.showHistory(c, initialQuery); }
    private void showHistory(ChatStore.Conversation c) { historySearchUi.showHistory(c, ""); }
    Dialog sheet(String name, View content, String action, Consumer<Dialog> handler) {
        return fileActionsUi.sheet(name, content, action, handler);
    }
    private void fileActions(LanNode.Peer peer, long packet, Protocol.Attachment file) {
        fileActionsUi.fileActions(peer, packet, file);
    }
    void openFile(Uri uri, String name, boolean share) { fileActionsUi.openFile(uri, name, share); }
    private void openFileWith(Uri uri, String name, boolean share, boolean chooser) {
        fileActionsUi.openFileWith(uri, name, share, chooser);
    }
}
