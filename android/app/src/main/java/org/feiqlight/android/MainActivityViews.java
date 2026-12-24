package org.feiqlight.android;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.Selection;
import android.text.Spannable;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.feiqlight.android.core.LanNode;

/** 基础控件样式和选字交互；选区状态仍由 MainActivity 持有。 */
final class MainActivityViews {
    private final MainActivity a;

    MainActivityViews(MainActivity activity) { a = activity; }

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


    static int[] palette(String accent, boolean dark) {
        int group = "green".equals(accent) ? 2 : "purple".equals(accent) ? 4 : "amber".equals(accent) ? 6
                : "rose".equals(accent) ? 8 : "slate".equals(accent) ? 10 : 0;
        return PALETTES[group + (dark ? 1 : 0)];
    }

    // 纯色背景与日期胶囊取壁纸四色的平均值。
    static int wall(int[] p) {
        return Color.rgb(
                (Color.red(p[6]) + Color.red(p[7]) + Color.red(p[8]) + Color.red(p[9])) / 4,
                (Color.green(p[6]) + Color.green(p[7]) + Color.green(p[8]) + Color.green(p[9])) / 4,
                (Color.blue(p[6]) + Color.blue(p[7]) + Color.blue(p[8]) + Color.blue(p[9])) / 4);
    }

    static int blend(int front, int back, float amount) {
        return Color.rgb(
                (int) (Color.red(front) * amount + Color.red(back) * (1 - amount)),
                (int) (Color.green(front) * amount + Color.green(back) * (1 - amount)),
                (int) (Color.blue(front) * amount + Color.blue(back) * (1 - amount)));
    }

    static int outgoingFor(int[] p, boolean dark) {
        return dark ? blend(p[0], p[5], .29f) : blend(p[0], p[1], .15f);
    }

    int dp(float n) { return Math.round(n * a.getResources().getDisplayMetrics().density); }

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
                    new InsetDrawable(shape((a.INK & 0xffffff) | 0x5c000000, 99), 0, dp(2), dp(4), dp(2)));
        }
    }

    TextView text(String value, float size, int color) {
        TextView v = new TextView(a);
        v.setText(value);
        v.setTextSize(size);
        v.setTextColor(color);
        return v;
    }

    LinearLayout column() {
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    LinearLayout row() {
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        return box;
    }

    LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
    }

    Button button(String label, boolean primary) { return styleButton(new Button(a), label, primary); }

    Button styleButton(Button button, String label, boolean primary) {
        button.setText(label);
        button.setTextSize(15);
        button.setAllCaps(false);
        button.setTextColor(primary ? Color.WHITE : a.INK);
        button.setBackground(new RippleDrawable(
                ColorStateList.valueOf(MainActivity.blendColor(a.INK, primary ? a.BLUE : a.PALE, .08f)),
                shape(primary ? a.BLUE : a.PALE, MainActivity.CONTROL_RADIUS), null));
        button.setStateListAnimator(null);
        button.setMinHeight(dp(48));
        button.setPadding(dp(16), dp(10), dp(16), dp(10));
        return button;
    }

    Button unitSelector(String label, String description) {
        Button unit = button(label, false);
        unit.setContentDescription(description);
        unit.setTextSize(14);
        unit.setTypeface(Typeface.DEFAULT, Typeface.NORMAL);
        unit.setMaxLines(1);
        unit.setHorizontallyScrolling(false);
        unit.setGravity(Gravity.CENTER_VERTICAL);
        unit.setTextColor(a.INK);
        unit.setMinWidth(0);
        unit.setMinimumWidth(0);
        unit.setMinHeight(dp(40));
        unit.setMinimumHeight(dp(40));
        unit.setPadding(dp(12), dp(6), dp(10), dp(6));
        unit.setBackground(new RippleDrawable(
                ColorStateList.valueOf(a.accentSoftColor()), null, shape(Color.WHITE, 6)));
        MenuIcon arrow = new MenuIcon(a, "chevron-down", a.MUTED, 15);
        arrow.setBounds(0, 0, dp(15), dp(15));
        unit.setCompoundDrawables(null, null, arrow, null);
        unit.setCompoundDrawablePadding(dp(4));
        return unit;
    }

    LinearLayout languageSelector(String initialLanguage, java.util.function.Consumer<String> onSelected) {
        String[] codes = {I18n.ZH, I18n.EN};
        String[] labels = {"简体中文", "English"};
        final String[] current = {I18n.normalize(initialLanguage)};
        LinearLayout strip = row();
        strip.setTag("settings-language");
        strip.setContentDescription(I18n.t("界面语言"));
        strip.setPadding(dp(3), dp(3), dp(3), dp(3));
        strip.setBackground(shape(a.PALE, 12));
        Button[] buttons = new Button[codes.length];
        Runnable update = () -> {
            for (int i = 0; i < codes.length; i++) {
                boolean active = codes[i].equals(current[0]);
                buttons[i].setSelected(active);
                buttons[i].setText((active ? "✓ " : "") + labels[i]);
                buttons[i].setTextColor(active ? a.BLUE : a.MUTED);
                buttons[i].setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
                buttons[i].setContentDescription(labels[i] + (active ? "，" + I18n.t("已选中") : ""));
                buttons[i].setBackground(active
                        ? new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), shape(a.SURFACE, 9), null)
                        : new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), null, shape(Color.WHITE, 9)));
            }
        };
        for (int i = 0; i < codes.length; i++) {
            final String code = codes[i];
            Button choice = new Button(a);
            choice.setTag("language-" + code);
            choice.setTextSize(14);
            choice.setAllCaps(false);
            choice.setSingleLine(true);
            choice.setGravity(Gravity.CENTER);
            choice.setMinimumHeight(0);
            choice.setMinHeight(dp(40));
            choice.setPadding(dp(8), dp(6), dp(8), dp(6));
            choice.setStateListAnimator(null);
            choice.setOnClickListener(v -> {
                current[0] = code;
                onSelected.accept(code);
                update.run();
            });
            buttons[i] = choice;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (i > 0) lp.leftMargin = dp(4);
            strip.addView(choice, lp);
        }
        update.run();
        return strip;
    }

    int settingsCanvas() {
        return a.isDarkTheme()
                ? blend(Color.BLACK, a.SURFACE, .28f)
                : blend(a.BLUE, blend(a.PALE, a.SURFACE, .70f), .042f);
    }

    Button styleCardAction(Button button, String iconKind) {
        boolean dark = a.isDarkTheme();
        int fill = dark ? a.PALE : blend(a.PALE, a.SURFACE, .52f);
        int border = blend(a.MUTED, a.LINE, dark ? .34f : .21f);
        GradientDrawable face = shape(fill, 8);
        face.setStroke(Math.max(1, dp(1)), border);
        button.setTextColor(a.INK);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), face, null));
        if (iconKind != null) {
            int glyph = blend(a.MUTED, a.INK, .80f);
            MenuIcon icon = new MenuIcon(a, iconKind, glyph, 16);
            icon.setBounds(0, 0, dp(16), dp(16));
            button.setCompoundDrawables(icon, null, null, null);
            button.setCompoundDrawablePadding(dp(6));
        }
        return button;
    }

    LinearLayout settingsCardPage() {
        int pad = dp(14);
        float radius = dp(12);
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(Math.max(1f, dp(1)));
        Paint shade = new Paint(Paint.ANTI_ALIAS_FLAG);
        RectF rect = new RectF();
        LinearLayout page = new LinearLayout(a) {
            @Override protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                int count = getChildCount();
                int index = 0;
                boolean dark = a.isDarkTheme();
                fill.setColor(a.SURFACE);
                rim.setColor(dark ? 0x18ffffff : 0x14142030);
                while (index < count) {
                    View child = getChildAt(index);
                    if (child.getVisibility() == GONE || isSectionHeading(child)) {
                        index++;
                        continue;
                    }
                    View first = child;
                    View last = child;
                    index++;
                    while (index < count) {
                        View next = getChildAt(index);
                        if (next.getVisibility() == GONE) {
                            index++;
                            continue;
                        }
                        if (isSectionHeading(next)) break;
                        last = next;
                        index++;
                    }
                    float top = Math.max(dp(1), first.getTop() - pad);
                    float bottom = Math.min(getHeight() - dp(1), last.getBottom() + pad);
                    if (bottom - top < radius * 2 || getWidth() < radius * 2) continue;
                    rect.set(dp(1), top, getWidth() - dp(1), bottom);
                    if (!dark) {
                        shade.setColor(0x0c142030);
                        rect.offset(0, dp(1));
                        canvas.drawRoundRect(rect, radius, radius, shade);
                        rect.offset(0, -dp(1));
                    }
                    canvas.drawRoundRect(rect, radius, radius, fill);
                    canvas.drawRoundRect(rect, radius, radius, rim);
                }
            }
        };
        page.setOrientation(LinearLayout.VERTICAL);
        page.setWillNotDraw(false);
        return page;
    }

    void layoutSettingsCards(LinearLayout page) {
        int count = page.getChildCount();
        int pad = dp(14);
        int headingGap = dp(18);
        int headingBottom = dp(8);
        for (int i = 0; i < count; i++) {
            View child = page.getChildAt(i);
            LinearLayout.LayoutParams lp = child.getLayoutParams() instanceof LinearLayout.LayoutParams
                    ? (LinearLayout.LayoutParams) child.getLayoutParams()
                    : new LinearLayout.LayoutParams(-1, -2);
            if (isSectionHeading(child)) {
                lp.leftMargin = dp(4);
                lp.rightMargin = dp(4);
                lp.topMargin = i == 0 ? dp(2) : headingGap;
                lp.bottomMargin = headingBottom;
            } else {
                boolean first = i == 0 || isSectionHeading(page.getChildAt(i - 1));
                boolean last = i == count - 1 || isSectionHeading(page.getChildAt(i + 1));
                lp.leftMargin = pad;
                lp.rightMargin = pad;
                if (first && lp.topMargin < pad) lp.topMargin = pad;
                if (last && lp.bottomMargin < pad) lp.bottomMargin = pad;
            }
            child.setLayoutParams(lp);
        }
        page.invalidate();
    }

    private static boolean isSectionHeading(View view) {
        Object tag = view.getTag();
        return tag instanceof String && ((String) tag).startsWith("section:");
    }

    void dismissSelectionOutside(MotionEvent event) {
        if (event.getActionMasked() != MotionEvent.ACTION_DOWN || a.selectionMode == null || a.selectionOwner == null) {
            return;
        }
        Rect bounds = new Rect();
        int[] location = new int[2];
        a.selectionOwner.getLocationOnScreen(location);
        boolean shown = a.selectionOwner.getLocalVisibleRect(bounds);
        bounds.offset(location[0], location[1]);
        // 不吞掉触摸；原生工具栏与选区手柄的独立窗口不经过这里。
        if (!shown || !bounds.contains((int) event.getRawX(), (int) event.getRawY())) finishSelection();
    }

    void finishSelection() {
        ActionMode mode = a.selectionMode;
        a.selectionMode = null;
        a.selectionOwner = null;
        closeMessagePopup();
        if (mode != null) mode.finish();
    }

    void closeMessagePopup() {
        MessageActionPopup popup = a.messageActionPopup;
        a.messageActionPopup = null;
        a.messagePopupSelectionMode = null;
        if (popup != null) popup.dismiss();
    }

    void trackSelection(TextView owner, ActionMode mode) {
        if (a.selectionMode != mode) finishSelection();
        a.selectionOwner = owner;
        a.selectionMode = mode;
    }

    void releaseSelection(ActionMode mode) {
        if (a.selectionMode == mode) {
            a.selectionMode = null;
            a.selectionOwner = null;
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
                if (a.selectingMessages || !a.selected.equals(peer) || generation != a.editorGeneration) return false;
                trackSelection(view, mode);
                menu.clear();
                if (view.getText() instanceof Spannable) {
                    Selection.setSelection((Spannable) view.getText(), 0, view.length());
                }
                a.messageActionsUi.showMessagePopup(message, source, anchor, view, null, mode);
                return true;
            }

            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                menu.clear();
                if (a.messageActionPopup != null && a.messagePopupSelectionMode == mode) {
                    a.messageActionPopup.reposition();
                }
                return true;
            }

            public boolean onActionItemClicked(ActionMode mode, MenuItem item) { return false; }

            public void onDestroyActionMode(ActionMode mode) {
                releaseSelection(mode);
                if (a.messagePopupSelectionMode == mode) closeMessagePopup();
            }
        });
    }

}
