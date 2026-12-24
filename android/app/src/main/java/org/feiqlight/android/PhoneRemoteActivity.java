package org.feiqlight.android;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.projection.*;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;

public final class PhoneRemoteActivity extends Activity {
    private final Handler main=new Handler(Looper.getMainLooper());
    private TextView badge,state;
    private Button enable,stop,copyCode;
    private static final java.util.regex.Pattern CODE=java.util.regex.Pattern.compile("[0-9]{6}");
    private Dialog confirmation;
    private String shownRequest="",lastCode="";
    private boolean dark;
    private int blue,surface,ink,muted,pale,line,online,danger;
    private final Runnable refresh=new Runnable(){@Override public void run(){update();main.postDelayed(this,500);}};

    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        I18n.load(this);
        dark=SystemBars.isDark(this);
        int[] palette=MainActivity.themePalette(this,dark);
        blue=palette[0];surface=palette[1];ink=palette[2];muted=palette[3];pale=palette[4];line=palette[5];
        online=dark?0xff58c468:0xff3cb34f;danger=dark?0xffe06066:0xffd24e54;

        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(surface);
        LinearLayout topbar=new LinearLayout(this);topbar.setOrientation(LinearLayout.HORIZONTAL);topbar.setGravity(Gravity.CENTER_VERTICAL);
        topbar.setPadding(dp(8),dp(6),dp(16),dp(6));topbar.setMinimumHeight(dp(56));
        Button back=new Button(this);
        back.setText("←");back.setContentDescription(I18n.t("返回"));back.setTextSize(19);back.setTextColor(muted);
        back.setAllCaps(false);back.setStateListAnimator(null);back.setMinimumWidth(0);back.setMinWidth(0);back.setMinimumHeight(0);back.setMinHeight(dp(44));
        back.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(blend(blue,surface,.16f)),null,shape(Color.WHITE,22)));
        back.setOnClickListener(v->finish());
        topbar.addView(back,new LinearLayout.LayoutParams(dp(44),dp(44)));
        TextView title=new TextView(this);title.setText(I18n.t("允许控制本机"));title.setTextSize(19);title.setTypeface(null,Typeface.BOLD);title.setTextColor(ink);
        title.setPadding(dp(6),0,0,0);
        topbar.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        root.addView(topbar,new LinearLayout.LayoutParams(-1,-2));
        View divider=new View(this);divider.setBackgroundColor(line);root.addView(divider,new LinearLayout.LayoutParams(-1,dp(1)));

        LinearLayout box=new LinearLayout(this);box.setOrientation(LinearLayout.VERTICAL);box.setPadding(dp(18),dp(18),dp(18),dp(24));

        LinearLayout card=new LinearLayout(this);card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg=shape(pale,14);cardBg.setStroke(dp(1),line);
        card.setBackground(cardBg);card.setPadding(dp(16),dp(14),dp(16),dp(16));
        badge=new TextView(this);badge.setTextSize(12);badge.setTypeface(null,Typeface.BOLD);
        badge.setPadding(dp(10),dp(4),dp(10),dp(4));
        card.addView(badge,new LinearLayout.LayoutParams(-2,-2));

        LinearLayout codeRow=new LinearLayout(this);codeRow.setOrientation(LinearLayout.HORIZONTAL);codeRow.setGravity(Gravity.CENTER_VERTICAL);
        codeRow.setPadding(0,dp(14),0,0);
        state=new TextView(this);state.setTextColor(ink);state.setTextSize(22);state.setTextIsSelectable(true);
        codeRow.addView(state,new LinearLayout.LayoutParams(0,-2,1));
        copyCode=styledButton("复制连接码",false,false);
        copyCode.setMinimumWidth(0);copyCode.setMinWidth(0);copyCode.setMinimumHeight(0);copyCode.setMinHeight(dp(36));
        copyCode.setPadding(dp(12),dp(6),dp(12),dp(6));copyCode.setTextSize(13);
        copyCode.setVisibility(View.GONE);
        copyCode.setOnClickListener(v->{
            if(lastCode.isEmpty())return;
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("远控连接码",lastCode));
            Toast.makeText(this,I18n.t("已复制连接码"),Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams copyParams=new LinearLayout.LayoutParams(-2,-2);copyParams.leftMargin=dp(10);
        codeRow.addView(copyCode,copyParams);
        card.addView(codeRow,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout.LayoutParams cardParams=new LinearLayout.LayoutParams(-1,-2);cardParams.bottomMargin=dp(16);
        box.addView(card,cardParams);

        enable=styledButton("开启手机远控",true,false);enable.setOnClickListener(v->enable());
        LinearLayout.LayoutParams btnParams=new LinearLayout.LayoutParams(-1,dp(46));btnParams.bottomMargin=dp(10);
        box.addView(enable,btnParams);

        stop=styledButton("停止远控",false,true);stop.setOnClickListener(v->{PhoneRemoteService.stopActive();update();});
        LinearLayout.LayoutParams stopParams=new LinearLayout.LayoutParams(-1,dp(44));stopParams.bottomMargin=dp(10);
        box.addView(stop,stopParams);

        Button forget=styledButton("清除已配对设备",false,false);
        forget.setOnClickListener(v->{try{PhoneRemoteService current=PhoneRemoteService.active();if(current!=null)current.forget();else new ToolsPairings(this).clearScope(true);Toast.makeText(this,I18n.t("已清除手机远控配对"),Toast.LENGTH_SHORT).show();}catch(java.io.IOException e){Toast.makeText(this,I18n.dynamic(e.getMessage()),Toast.LENGTH_LONG).show();}});
        box.addView(forget,new LinearLayout.LayoutParams(-1,dp(44)));

        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.addView(box);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        setContentView(root);SystemBars.apply(getWindow(),surface,dark);
        if(Build.VERSION.SDK_INT>=30){getWindow().setDecorFitsSystemWindows(false);root.setOnApplyWindowInsetsListener((v,insets)->{android.graphics.Insets b=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());v.setPadding(b.left,b.top,b.right,b.bottom);return insets;});}else root.setFitsSystemWindows(true);
    }

    private Button styledButton(String label,boolean primary,boolean dangerTone) {
        Button button=new Button(this);button.setText(I18n.t(label));button.setAllCaps(false);button.setStateListAnimator(null);button.setTextSize(14.5f);
        int textColor=primary?Color.WHITE:dangerTone?danger:ink;
        int disabledColor=blend(textColor,surface,.42f);
        button.setTextColor(new android.content.res.ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[]{}},new int[]{disabledColor,textColor}));
        GradientDrawable bg=shape(primary?blue:dangerTone?blend(danger,surface,dark?.20f:.09f):pale,12);
        if(!primary&&!dangerTone)bg.setStroke(dp(1),line);
        button.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(primary?0x33ffffff:blend(blue,surface,.20f)),bg,null));
        return button;
    }

    private GradientDrawable shape(int color,int radius) {
        GradientDrawable drawable=new GradientDrawable();drawable.setColor(color);drawable.setCornerRadius(dp(radius));return drawable;
    }

    private static int blend(int front,int back,float amount) {
        return Color.rgb((int)(Color.red(front)*amount+Color.red(back)*(1-amount)),
                (int)(Color.green(front)*amount+Color.green(back)*(1-amount)),
                (int)(Color.blue(front)*amount+Color.blue(back)*(1-amount)));
    }

    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}

    private void enable(){
        if(PhoneRemoteService.active()!=null)return;
        try{ChatService.phoneRemotePort();}
        catch(java.io.IOException error){Toast.makeText(this,I18n.dynamic(error.getMessage()),Toast.LENGTH_LONG).show();return;}
        if(!RemoteInputService.available()){
            boolean night=SystemBars.isDark(this);
            AlertDialog dialog=new AlertDialog.Builder(this,night?android.R.style.Theme_Material_Dialog_Alert:android.R.style.Theme_Material_Light_Dialog_Alert).setTitle(I18n.t("开启远控辅助")).setMessage(R.string.remote_accessibility_description).setNegativeButton(I18n.t("取消"),null).setPositiveButton(I18n.t("打开系统设置"),(d,w)->startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))).create();
            dialog.show();SystemBars.applyOverlay(dialog.getWindow(),night);return;
        }
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED){requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},45);return;}
        MediaProjectionManager manager=getSystemService(MediaProjectionManager.class);
        Intent intent=Build.VERSION.SDK_INT>=34?manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()):manager.createScreenCaptureIntent();
        startActivityForResult(intent,44);
    }

    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] results){super.onRequestPermissionsResult(request,permissions,results);if(request==45&&results.length>0&&results[0]==android.content.pm.PackageManager.PERMISSION_GRANTED)enable();}
    @Override protected void onActivityResult(int request,int result,Intent data){super.onActivityResult(request,result,data);if(request==44&&result==RESULT_OK&&data!=null)startForegroundService(new Intent(this,PhoneRemoteService.class).putExtra("result",result).putExtra("projection",data));}

    private void showStatus(boolean enabled,String address,String code){
        boolean connected=enabled&&!address.isEmpty(),hasCode=enabled&&!connected&&CODE.matcher(code).matches();
        String phase=I18n.t(!enabled?"未开启":connected?"已连接":"等待连接");
        boolean phaseChanged=!phase.contentEquals(badge.getText());
        if(phaseChanged){
            int tone=!enabled?muted:connected?online:blue;
            badge.setText(phase);badge.setTextColor(tone);badge.setBackground(shape(blend(tone,surface,dark?(enabled?.28f:.26f):.14f),99));
        }
        boolean hadCode=!lastCode.isEmpty();
        if(phaseChanged||hasCode!=hadCode){
            state.setTextSize(hasCode?22:connected?17:18);state.setTypeface(hasCode?Typeface.MONOSPACE:Typeface.DEFAULT,hasCode||connected?Typeface.BOLD:Typeface.NORMAL);
            state.setLetterSpacing(hasCode?.08f:0f);copyCode.setVisibility(hasCode?View.VISIBLE:View.GONE);
        }
        lastCode=hasCode?code:"";
        String text=!enabled?phase:connected?phase+"  "+address:hasCode?I18n.t("连接码")+"  "+code:code.isEmpty()?phase:I18n.dynamic(code);
        if(!text.contentEquals(state.getText()))state.setText(text);
    }
    private void update(){
        PhoneRemoteService service=PhoneRemoteService.active();
        showStatus(service!=null,service==null?"":service.connectedAddress(),service==null?"":service.code());
        enable.setEnabled(service==null);enable.setAlpha(service==null?1f:0.55f);
        stop.setEnabled(service!=null);stop.setAlpha(service!=null?1f:0.55f);
        String pending=service==null?"":service.pendingAddress();
        if(pending.isEmpty()){shownRequest="";if(confirmation!=null){confirmation.dismiss();confirmation=null;}return;}
        if (pending.equals(shownRequest)) return;
        shownRequest = pending;
        if (confirmation != null) confirmation.dismiss();
        confirmation = remotePrompt(pending, service);
        confirmation.show();
        SystemBars.applyOverlay(confirmation.getWindow(), dark);
    }

    private Dialog remotePrompt(String address, PhoneRemoteService service) {
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(20), dp(20), dp(18));
        TextView title = new TextView(this);
        title.setText(I18n.t("允许远程控制？"));
        title.setTextColor(ink);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setTextSize(18);
        title.setPadding(0, 0, 0, dp(14));
        body.addView(title);
        TextView device = new TextView(this);
        device.setText(address);
        device.setTextSize(16);
        device.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        device.setTextColor(ink);
        device.setBackground(shape(pale, 12));
        device.setPadding(dp(14), dp(12), dp(14), dp(12));
        body.addView(device);
        TextView scope = new TextView(this);
        scope.setText(I18n.t("对方可以查看屏幕并操作这台手机。可在本机随时停止控制。"));
        scope.setTextColor(ink);
        scope.setTextSize(14);
        scope.setLineSpacing(dp(4), 1);
        scope.setPadding(0, dp(14), 0, dp(8));
        body.addView(scope);
        CheckBox always = new CheckBox(this);
        always.setText(I18n.t("始终允许此设备"));
        always.setTextColor(ink);
        always.setMinHeight(dp(48));
        always.setButtonTintList(android.content.res.ColorStateList.valueOf(blue));
        body.addView(always);
        LinearLayout actions = new LinearLayout(this);
        actions.setPadding(0, dp(12), 0, 0);
        Button deny = styledButton("拒绝", false, false);
        Button allow = styledButton("允许", true, false);
        LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(0, -2, 1);
        first.rightMargin = dp(10);
        actions.addView(deny, first);
        actions.addView(allow, new LinearLayout.LayoutParams(0, -2, 1));
        body.addView(actions);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);
        scroll.setVerticalScrollBarEnabled(false);
        dialog.setContentView(scroll);
        dialog.getWindow().setBackgroundDrawable(shape(surface, 20));
        dialog.setOnShowListener(d -> {
            int width = Math.min(dp(420), getResources().getDisplayMetrics().widthPixels - dp(32));
            dialog.getWindow().setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        });
        deny.setOnClickListener(v -> dialog.cancel());
        dialog.setOnCancelListener(d -> {
            if (address.equals(service.pendingAddress())) service.answer(false);
        });
        allow.setOnClickListener(v -> {
            if (address.equals(service.pendingAddress())) service.answer(true, always.isChecked());
            dialog.dismiss();
        });
        return dialog;
    }

    @Override public void onWindowFocusChanged(boolean hasFocus){super.onWindowFocusChanged(hasFocus);if(hasFocus)SystemBars.appearance(getWindow(),SystemBars.isDark(this));}
    @Override protected void onResume(){super.onResume();if(SystemBars.isDark(this)!=dark){recreate();return;}main.post(refresh);}
    @Override protected void onPause(){main.removeCallbacks(refresh);super.onPause();}
    @Override protected void onDestroy(){main.removeCallbacksAndMessages(null);if(confirmation!=null)confirmation.dismiss();super.onDestroy();}
}
