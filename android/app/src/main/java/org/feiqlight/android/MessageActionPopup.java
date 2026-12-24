package org.feiqlight.android;

import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.util.List;

/** 消息旁的图标菜单；保持正文焦点，原生文字选区和手柄可以继续调整。 */
final class MessageActionPopup extends PopupWindow {
    static final class ActionItem {
        final String label;
        final Runnable action;
        final boolean enabled,danger;
        ActionItem(String label,boolean enabled,boolean danger,Runnable action){this.label=label;this.enabled=enabled;this.danger=danger;this.action=action;}
    }
    private final MainActivity host;
    private final FrameLayout surface;
    private final GridLayout grid;
    private final MenuBackground background;
    private View anchor;

    MessageActionPopup(MainActivity host,List<ActionItem> actions) {
        super(host);
        this.host=host;
        int columns=actions.size()>6?4:3;
        int available=host.getResources().getDisplayMetrics().widthPixels-host.dp(24);
        int width=Math.min(host.dp(columns*94+16),available);
        float fontScale=host.getResources().getDisplayMetrics().scaledDensity/host.getResources().getDisplayMetrics().density;
        int cellHeight=host.dp(58+Math.round(Math.max(0,fontScale-1)*40));
        int rows=(actions.size()+columns-1)/columns;
        surface=new FrameLayout(host);surface.setContentDescription(I18n.t("消息悬浮菜单"));
        background=new MenuBackground(0xff383a3d);
        surface.setBackground(background);
        grid=new GridLayout(host);grid.setColumnCount(columns);grid.setRowCount(rows);
        FrameLayout.LayoutParams box=new FrameLayout.LayoutParams(-1,-1);
        box.setMargins(host.dp(8),host.dp(16),host.dp(8),host.dp(8));surface.addView(grid,box);
        for(int index=0;index<actions.size();index++) {
            ActionItem action=actions.get(index);
            String display = popupLabel(action.label);
            Button button=new Button(host);button.setText(display);button.setAllCaps(false);
            button.setTextSize(I18n.isEnglish() ? 12 : 13);
            button.setContentDescription(display);button.setGravity(Gravity.CENTER);
            button.setSingleLine(true);button.setEllipsize(TextUtils.TruncateAt.END);
            button.setMinWidth(0);button.setMinimumWidth(0);button.setMinHeight(0);button.setMinimumHeight(0);
            button.setPadding(host.dp(4),host.dp(3),host.dp(4),host.dp(3));button.setEnabled(action.enabled);
            int color=action.enabled?action.danger?0xffff999e:0xfff5f5f5:0xffa6a9ae;
            button.setTextColor(color);button.setCompoundDrawablesWithIntrinsicBounds(null,new MenuIcon(host,action.label,color),null,null);
            button.setCompoundDrawablePadding(host.dp(3));
            GradientDrawable mask=new GradientDrawable();mask.setColor(Color.WHITE);mask.setCornerRadius(host.dp(8));
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff),null,mask));
            GridLayout.LayoutParams layout=new GridLayout.LayoutParams(GridLayout.spec(index/columns),GridLayout.spec(index%columns,1,1f));
            layout.width=(width-host.dp(16))/columns;layout.height=cellHeight;grid.addView(button,layout);
            button.setOnClickListener(view->{action.action.run();dismiss();});
        }
        setContentView(surface);setWidth(width);setHeight(rows*cellHeight+host.dp(24));
        setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));setElevation(host.dp(6));
        setFocusable(false);setOutsideTouchable(true);setInputMethodMode(INPUT_METHOD_NOT_NEEDED);
        setClippingEnabled(true);
    }
    static String popupLabel(String zhLabel) {
        if (!I18n.isEnglish() || zhLabel == null) return zhLabel;
        switch (zhLabel) {
            case "复制": return "Copy";
            case "转发": return "Forward";
            case "引用": return "Reply";
            case "删除消息": return "Delete";
            case "删除记录": return "Del Log";
            case "删除文件": return "Del File";
            case "多选": return "Select";
            case "拒绝这批":
            case "拒绝此文件": return "Decline";
            case "取消发送": return "Cancel";
            case "全文": return "Full";
            case "文件操作": return "Files";
            default: return I18n.t(zhLabel);
        }
    }

    void showNear(View target) {anchor=target;place(false);}
    void reposition() {if(isShowing())place(true);}
    private void place(boolean update) {
        Rect frame=new Rect();anchor.getWindowVisibleDisplayFrame(frame);
        if(frame.isEmpty())frame.set(0,0,host.getResources().getDisplayMetrics().widthPixels,host.getResources().getDisplayMetrics().heightPixels);
        Rect bubble=new Rect();anchor.getGlobalVisibleRect(bubble);
        if(bubble.isEmpty()){int[] location=new int[2];anchor.getLocationOnScreen(location);bubble.set(location[0],location[1],location[0]+anchor.getWidth(),location[1]+anchor.getHeight());}
        int below=bubble.bottom+host.dp(4),above=bubble.top-getHeight()-host.dp(4),inset=host.dp(8);
        boolean arrowAbove=below+getHeight()<=frame.bottom-inset||above<frame.top+inset;
        int y=Math.max(frame.top+inset,Math.min(frame.bottom-getHeight()-inset,arrowAbove?below:above));
        int x=Math.max(frame.left+inset,Math.min(frame.right-getWidth()-inset,bubble.centerX()-getWidth()/2));
        background.above=arrowAbove;background.arrow=Math.max(host.dp(22),Math.min(getWidth()-host.dp(22),bubble.centerX()-x));
        FrameLayout.LayoutParams layout=(FrameLayout.LayoutParams)grid.getLayoutParams();
        layout.topMargin=host.dp(arrowAbove?16:8);layout.bottomMargin=host.dp(arrowAbove?8:16);grid.setLayoutParams(layout);surface.invalidate();
        int[] origin=new int[2];anchor.getRootView().getLocationOnScreen(origin);
        if(update)update(x-origin[0],y-origin[1],getWidth(),getHeight());
        else showAtLocation(anchor.getRootView(),Gravity.TOP|Gravity.LEFT,x-origin[0],y-origin[1]);
    }
    private final class MenuBackground extends Drawable {
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int color;
        boolean above=true;
        int arrow;
        MenuBackground(int color){this.color=color;}
        @Override public void draw(Canvas canvas) {
            Rect bounds=getBounds();int size=host.dp(8);
            RectF box=new RectF(bounds.left,above?bounds.top+size:bounds.top,bounds.right,above?bounds.bottom:bounds.bottom-size);
            paint.setColor(color);paint.setStyle(Paint.Style.FILL);canvas.drawRoundRect(box,host.dp(14),host.dp(14),paint);
            Path point=new Path();float base=above?box.top:box.bottom;
            point.moveTo(arrow-size,base);point.lineTo(arrow,above?bounds.top:bounds.bottom);point.lineTo(arrow+size,base);point.close();canvas.drawPath(point,paint);
        }
        @Override public void setAlpha(int value){paint.setAlpha(value);}
        @Override public void setColorFilter(ColorFilter value){paint.setColorFilter(value);}
        @Override public int getOpacity(){return PixelFormat.TRANSLUCENT;}
    }
}
