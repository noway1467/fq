package org.feiqlight.android;

import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import java.util.function.Consumer;
import org.feiqlight.android.core.Protocol;

/** 负责外观设置页（主题色/预设/字号/壁纸预览）与头像选择器。 */
final class AppearanceSettingsUi {
    private final MainActivity a;

    AppearanceSettingsUi(MainActivity activity) {
        this.a = activity;
    }

    final class State {
        private final SharedPreferences prefs;
        private final String initialAccent;
        private final String initialBackground;
        Switch follow;
        Switch dark;
        RadioGroup accent;
        RadioGroup backgrounds;
        SeekBar fontSize;
        String pendingBackgroundImage;

        State(SharedPreferences prefs, String initialAccent, String initialBackground) {
            this.prefs = prefs;
            this.initialAccent = initialAccent;
            this.initialBackground = initialBackground;
            pendingBackgroundImage = prefs.getString("background_image", "");
        }

        void build(LinearLayout box) {
            follow = a.settingsUi.settingSwitch("跟随系统切换", prefs.getBoolean("follow_system_theme", false));
            box.addView(follow, a.settingsUi.settingSpacing(0, 8));
            dark = a.settingsUi.settingSwitch(
                    "夜间模式", follow.isChecked() ? a.systemDark() : prefs.getBoolean("dark_mode", false));
            dark.setEnabled(!follow.isChecked());
            box.addView(dark, new LinearLayout.LayoutParams(-1, -2));

            accent = settingChoices(6);
            accent.setContentDescription(I18n.t("主题颜色"));
            String[] keys = {"blue", "green", "purple", "amber", "rose", "slate"};
            String[] names = {"经典蓝", "青绿色", "紫罗兰", "琥珀金", "绯樱粉", "墨韵灰"};
            // 主题色选项在文字左侧画对应强调色圆点，选中项叠加白色勾选；圆点随夜间开关切到对应明暗色值。
            Swatch[] accentSwatches = new Swatch[keys.length];
            int swatchEdge = a.isDarkTheme() ? 0x38ffffff : 0x24000000;
            for (int i = 0; i < keys.length; i++) {
                Swatch swatch = new Swatch(a.dp(18), a.dp(8)).edge(swatchEdge);
                accentSwatches[i] = swatch;
                RadioButton choice = new RadioButton(a) {
                    @Override protected void onDraw(Canvas canvas) {
                        super.onDraw(canvas);
                        swatch.draw(canvas, this, isChecked());
                    }
                };
                choice.setId(View.generateViewId());
                choice.setTag(keys[i]);
                choice.setText(I18n.t(names[i]));
                choice.setTextSize(15);
                choice.setTextColor(a.INK);
                choice.setButtonTintList(new ColorStateList(
                        new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                        new int[]{a.BLUE, a.MUTED}));
                choice.setMinHeight(a.dp(48));
                choice.setButtonDrawable(null);
                choice.setGravity(Gravity.CENTER);
                choice.setPadding(a.dp(4) + swatch.reserve(), 0, a.dp(4), 0);
                accent.addView(choice, choiceSpacing(i, keys.length));
                if (keys[i].equals(initialAccent)) accent.check(choice.getId());
            }
            accent.setOnCheckedChangeListener((groupView, checked) -> {
                for (int i = 0; i < groupView.getChildCount(); i++) {
                    View choice = groupView.getChildAt(i);
                    choice.setBackground(choicePill(choice.getId() == checked));
                }
            });
            for (int i = 0; i < accent.getChildCount(); i++) {
                View choice = accent.getChildAt(i);
                choice.setBackground(choicePill(choice.getId() == accent.getCheckedRadioButtonId()));
            }
            box.addView(a.text(I18n.t("主题颜色"), 14, a.INK), a.settingsUi.settingSpacing(12, 0));
            box.addView(accent, a.settingsUi.settingSpacing(8, 20));

            LinearLayout preview = a.column();
            preview.setClipToOutline(true);
            preview.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), a.dp(MainActivity.CONTROL_RADIUS));
                }
            });
            preview.setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12));
            TextView sampleIn = a.text(I18n.t("今天也保持联系"), a.messageSize(), a.INK);
            TextView sampleOut = a.text(I18n.t("消息与输入字号预览"), a.messageSize(), a.INK);
            sampleIn.setPadding(a.dp(12), a.dp(8), a.dp(12), a.dp(8));
            sampleOut.setPadding(a.dp(12), a.dp(8), a.dp(12), a.dp(8));
            LinearLayout.LayoutParams inParams = new LinearLayout.LayoutParams(-2, -2);
            LinearLayout.LayoutParams outParams = new LinearLayout.LayoutParams(-2, -2);
            outParams.gravity = Gravity.END;
            outParams.topMargin = a.dp(8);
            preview.addView(sampleIn, inParams);
            preview.addView(sampleOut, outParams);
            box.addView(preview, box.indexOfChild(follow), a.settingsUi.settingSpacing(0, 16));

            // 预览与 applyTheme 同表取色：底色为聊天背景，收到/发出样例分别取表面色与发出气泡色。
            Runnable updatePreview = () -> {
                View selectedColor = accent.findViewById(accent.getCheckedRadioButtonId());
                int[] p = MainActivity.paletteFor(
                        selectedColor == null ? "blue" : selectedColor.getTag().toString(),
                        dark.isChecked());
                View background = backgrounds == null ? null : backgrounds.findViewById(backgrounds.getCheckedRadioButtonId());
                if (background != null && "aurora".equals(background.getTag())) {
                    preview.setBackground(new ChatWallpaper(a, new int[]{p[6], p[7], p[8], p[9]},
                            MainActivity.wallFor(p), p[0], dark.isChecked(), "aurora", null));
                } else {
                    preview.setBackground(a.shape(MainActivity.wallFor(p), MainActivity.CONTROL_RADIUS));
                }
                sampleIn.setBackground(a.shape(p[1], MainActivity.CONTROL_RADIUS));
                sampleOut.setBackground(a.shape(
                        MainActivity.outgoingFor(p, dark.isChecked()),
                        MainActivity.CONTROL_RADIUS));
                sampleIn.setTextColor(p[2]);
                sampleOut.setTextColor(p[2]);
                for (int i = 0; i < accentSwatches.length; i++) {
                    accentSwatches[i].accent(MainActivity.paletteFor(keys[i], dark.isChecked())[0]);
                    accent.getChildAt(i).invalidate();
                }
            };
            dark.setOnCheckedChangeListener((buttonView, checked) -> updatePreview.run());
            follow.setOnCheckedChangeListener((buttonView, checked) -> {
                dark.setEnabled(!checked);
                if (checked) dark.setChecked(a.systemDark());
                updatePreview.run();
            });
            for (int i = 0; i < accent.getChildCount(); i++) {
                accent.getChildAt(i).setOnClickListener(v -> updatePreview.run());
            }
            TextView sizeCaption = a.text(I18n.tf("聊天字号 · {0} sp", a.messageSize()), 14, a.INK);
            sizeCaption.setPadding(0, a.dp(14), 0, 0);
            box.addView(sizeCaption);
            fontSize = new SeekBar(a);
            fontSize.setContentDescription(I18n.t("聊天字号"));
            fontSize.setThumbTintList(ColorStateList.valueOf(a.BLUE));
            fontSize.setProgressTintList(ColorStateList.valueOf(a.BLUE));
            fontSize.setProgressBackgroundTintList(
                    ColorStateList.valueOf(MainActivity.blendColor(a.INK, a.SURFACE, .18f)));
            fontSize.setMax(10);
            fontSize.setProgress(a.messageSize() - 14);
            box.addView(fontSize, new LinearLayout.LayoutParams(-1, a.dp(48)));
            fontSize.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                public void onStartTrackingTouch(SeekBar bar) { }
                public void onStopTrackingTouch(SeekBar bar) { }

                public void onProgressChanged(SeekBar bar, int value, boolean user) {
                    sizeCaption.setText(I18n.tf("聊天字号 · {0} sp", value + 14));
                    sampleIn.setTextSize(value + 14);
                    sampleOut.setTextSize(value + 14);
                }
            });

            TextView wallpaperHeading = a.text(I18n.t("聊天背景"), 14, a.INK);
            wallpaperHeading.setPadding(0, a.dp(12), 0, a.dp(8));
            box.addView(wallpaperHeading);
            backgrounds = settingChoices(6);
            backgrounds.setTag(this);
            a.wallpaperChoices = backgrounds;
            String[] backgroundKeys = {"none", "orbits", "lines", "grid", "aurora", "image"};
            String[] backgroundNames = {"纯色", "星环", "流线", "网格", "极光", "我的图片"};
            for (int i = 0; i < backgroundKeys.length; i++) {
                RadioButton choice = new RadioButton(a);
                choice.setId(View.generateViewId());
                choice.setTag(backgroundKeys[i]);
                choice.setText(I18n.t(backgroundNames[i]));
                choice.setTextColor(a.INK);
                choice.setTextSize(14);
                choice.setMinHeight(a.dp(48));
                choice.setButtonDrawable(null);
                choice.setGravity(Gravity.CENTER);
                choice.setPadding(a.dp(2), 0, a.dp(2), 0);
                backgrounds.addView(choice, choiceSpacing(i, backgroundKeys.length));
                if (backgroundKeys[i].equals(initialBackground)) backgrounds.check(choice.getId());
            }
            box.addView(backgrounds, a.settingsUi.settingSpacing(0, 12));
            backgrounds.setOnCheckedChangeListener((groupView, checked) -> {
                a.wallpaperRequest++;
                updatePreview.run();
                for (int i = 0; i < groupView.getChildCount(); i++) {
                    View choice = groupView.getChildAt(i);
                    choice.setBackground(choicePill(choice.getId() == checked));
                }
            });
            for (int i = 0; i < backgrounds.getChildCount(); i++) {
                View choice = backgrounds.getChildAt(i);
                choice.setBackground(choicePill(choice.getId() == backgrounds.getCheckedRadioButtonId()));
            }

            updatePreview.run();
            addPresets(box, preview, keys, swatchEdge, updatePreview);

            Button chooseBackground = a.viewsUi.styleCardAction(a.button(I18n.t("选择背景图片…"), false), null);
            box.addView(chooseBackground, a.settingsUi.settingSpacing(0, 4));
            chooseBackground.setOnClickListener(v -> {
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                DocumentPicker.open(a, pick, 23, a::error);
            });
        }

        private void addPresets(
                LinearLayout box,
                LinearLayout preview,
                String[] keys,
                int swatchEdge,
                Runnable updatePreview) {
            String[] presetNames = {
                "晴空 · 经典", "薄荷 · 日间", "暖阳 · 日间", "绯樱 · 日间",
                "深海 · 夜间", "森幽 · 夜间", "暮紫 · 夜间", "石墨 · 夜间"
            };
            int[] presetAccentIndex = {0, 1, 3, 4, 0, 1, 2, 5};
            int[] presetBgIndex = {1, 2, 4, 1, 1, 2, 4, 3};
            boolean[] presetDark = {false, false, false, false, true, true, true, true};
            for (int lineIndex = 0; lineIndex < 4; lineIndex++) {
                LinearLayout presetRow = a.row();
                presetRow.setBaselineAligned(false);
                presetRow.setGravity(Gravity.TOP);
                box.addView(presetRow, box.indexOfChild(preview) + 1 + lineIndex,
                        new LinearLayout.LayoutParams(-1, -2));
                for (int columnIndex = 0; columnIndex < 2; columnIndex++) {
                    int preset = lineIndex * 2 + columnIndex;
                    // 预设按钮左侧为斜分色块：左上取该预设的聊天背景，右下取强调色，文字保持不变。
                    int[] presetPalette = MainActivity.paletteFor(
                            keys[presetAccentIndex[preset]], presetDark[preset]);
                    Swatch presetSwatch = new Swatch(a.dp(16), a.dp(8))
                            .split(MainActivity.wallFor(presetPalette), presetPalette[0])
                            .edge(swatchEdge);
                    Button pick = a.viewsUi.styleCardAction(a.styleButton(new Button(a) {
                        @Override protected void onDraw(Canvas canvas) {
                            super.onDraw(canvas);
                            presetSwatch.draw(canvas, this, false);
                        }
                    }, I18n.t(presetNames[preset]), false), null);
                    pick.setPadding(a.dp(12) + presetSwatch.reserve(), a.dp(10), a.dp(12), a.dp(10));
                    LinearLayout.LayoutParams pp = a.weight();
                    pp.setMargins(columnIndex == 0 ? 0 : a.dp(6), 0, columnIndex == 0 ? a.dp(6) : 0, a.dp(12));
                    presetRow.addView(pick, pp);
                    pick.setOnClickListener(v -> {
                        follow.setChecked(false);
                        dark.setChecked(presetDark[preset]);
                        accent.check(accent.getChildAt(presetAccentIndex[preset]).getId());
                        backgrounds.check(backgrounds.getChildAt(presetBgIndex[preset]).getId());
                        updatePreview.run();
                    });
                }
            }
        }
        private GradientDrawable choicePill(boolean selected) {
            GradientDrawable pill = a.shape(selected ? a.accentSoftColor() : a.PALE, 8);
            int stroke = selected
                    ? a.BLUE
                    : MainActivity.blendColor(a.MUTED, a.LINE, a.isDarkTheme() ? .34f : .21f);
            pill.setStroke(Math.max(1, a.dp(1)), stroke);
            return pill;
        }
    }

    State newState(SharedPreferences prefs, String initialAccent, String initialBackground) {
        return new State(prefs, initialAccent, initialBackground);
    }

    void showAvatarPicker(String value, Consumer<String> use) {
        AvatarSelection state = new AvatarSelection();
        state.value = Protocol.normalizeAvatar(value);
        if (state.value == null) state.value = "default";
        a.avatarSelection = state;
        LinearLayout box = a.column();
        String identity = "device:" + a.getSharedPreferences("settings", MainActivity.MODE_PRIVATE)
                .getString("device_id", "");

        LinearLayout topCard = a.row();
        GradientDrawable topBg = a.shape(a.PALE, MainActivity.CONTROL_RADIUS);
        topBg.setStroke(a.dp(1), a.LINE);
        topCard.setBackground(topBg);
        topCard.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
        state.preview = a.text("", 18, a.INK);
        state.preview.setContentDescription(I18n.t("所选头像预览"));
        topCard.addView(state.preview, new LinearLayout.LayoutParams(a.dp(56), a.dp(56)));

        Button local = a.button(I18n.t("本地图片"), false);
        Button reset = a.button(I18n.t("默认头像"), false);
        GradientDrawable btnBg1 = a.shape(a.SURFACE, MainActivity.CONTROL_RADIUS);
        btnBg1.setStroke(a.dp(1), a.LINE);
        local.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), btnBg1, null));
        GradientDrawable btnBg2 = a.shape(a.SURFACE, MainActivity.CONTROL_RADIUS);
        btnBg2.setStroke(a.dp(1), a.LINE);
        reset.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), btnBg2, null));
        local.setMinHeight(a.dp(42));
        reset.setMinHeight(a.dp(42));
        local.setPadding(a.dp(8), a.dp(6), a.dp(8), a.dp(6));
        reset.setPadding(a.dp(8), a.dp(6), a.dp(8), a.dp(6));
        LinearLayout.LayoutParams lp = a.weight();
        lp.leftMargin = a.dp(12);
        topCard.addView(local, lp);
        LinearLayout.LayoutParams rp = a.weight();
        rp.leftMargin = a.dp(8);
        topCard.addView(reset, rp);
        box.addView(topCard, a.settingsUi.settingSpacing(0, 10));

        GridLayout grid = new GridLayout(a);
        grid.setColumnCount(6);
        grid.setContentDescription(I18n.t("内置头像列表"));
        box.addView(grid, new LinearLayout.LayoutParams(-1, -2));
        EmojiAvatars avatars = EmojiAvatars.get(a);
        for (int i = 0; i < avatars.count(); i++) {
            String selected = "builtin:" + i;
            ImageButton choice = new ImageButton(a);
            choice.setTag(selected);
            choice.setContentDescription("内置头像：" + avatars.description(i));
            choice.setPadding(a.dp(4), a.dp(4), a.dp(4), a.dp(4));
            choice.setImageDrawable(new AvatarDrawable(a, "", false, a.dp(3), a.SURFACE, a.ONLINE, selected));
            GridLayout.LayoutParams spacing = new GridLayout.LayoutParams(
                    GridLayout.spec(i / 6), GridLayout.spec(i % 6, 1f));
            spacing.width = 0;
            spacing.height = a.dp(52);
            spacing.setMargins(a.dp(2), a.dp(2), a.dp(2), a.dp(2));
            grid.addView(choice, spacing);
            state.choices.add(choice);
            choice.setOnClickListener(v -> {
                state.revision++;
                state.loading = false;
                state.value = selected;
                updateAvatarPicker(state, identity);
            });
        }
        state.local = local;
        reset.setOnClickListener(v -> {
            state.revision++;
            state.loading = false;
            state.value = "default";
            updateAvatarPicker(state, identity);
        });
        local.setOnClickListener(v -> {
            a.avatarImageRequest = state;
            a.avatarImageRevision = ++state.revision;
            state.loading = false;
            updateAvatarPicker(state, identity);
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (!DocumentPicker.open(a, pick, 25, a::error)) a.avatarImageRequest = null;
        });
        state.dialog = a.sheet("更换头像", box, "使用此头像", dialog -> {
            if (!state.loading) {
                use.accept(state.value);
                dialog.dismiss();
            }
        });
        state.confirm = (Button) state.dialog.getWindow().getDecorView().findViewWithTag("sheet-primary");
        state.dialog.setOnDismissListener(d -> {
            if (a.avatarSelection == state) a.avatarSelection = null;
        });
        updateAvatarPicker(state, identity);
    }

    void updateAvatarPicker(AvatarSelection state, String identity) {
        state.confirm.setEnabled(!state.loading);
        state.local.setText(I18n.t(state.loading ? "读取图片中…" : "本地图片"));
        a.bindAvatar(state.preview, identity, "所选头像", false, state.value);
        for (ImageButton choice : state.choices) {
            boolean checked = choice.getTag().equals(state.value);
            choice.setSelected(checked);
            choice.setBackground(a.shape(
                    checked ? a.accentSoftColor() : a.PALE, MainActivity.CONTROL_RADIUS));
        }
    }

    private RadioGroup.LayoutParams choiceSpacing(int index, int count) {
        RadioGroup.LayoutParams p = new RadioGroup.LayoutParams(0, -2, 1);
        p.setMargins(index == 0 ? 0 : a.dp(5), 0, index == count - 1 ? 0 : a.dp(5), 0);
        return p;
    }

    private RadioGroup settingChoices(int count) {
        return new RadioGroup(a) {
            private int columns;
            private int cellHeight;

            @Override protected void onMeasure(int width, int height) {
                // 小屏用网格保留阅读顺序；大字号再减少列数，不压缩触摸区。
                float scale = getResources().getConfiguration().fontScale;
                int available = View.MeasureSpec.getSize(width);
                int gap = a.dp(10);
                columns = Math.max(1, Math.min(3, (available + gap) / (a.dp(88 * Math.max(1, scale)) + gap)));
                int cellWidth = Math.max(1, (available - gap * (columns - 1)) / columns);
                cellHeight = a.dp(48);
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    child.measure(
                            View.MeasureSpec.makeMeasureSpec(cellWidth, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                    cellHeight = Math.max(cellHeight, child.getMeasuredHeight());
                }
                for (int i = 0; i < getChildCount(); i++) {
                    getChildAt(i).measure(
                            View.MeasureSpec.makeMeasureSpec(cellWidth, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(cellHeight, View.MeasureSpec.EXACTLY));
                }
                int rows = (getChildCount() + columns - 1) / columns;
                setMeasuredDimension(available, rows * cellHeight + Math.max(0, rows - 1) * gap);
            }

            @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
                int gap = a.dp(10);
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    int x = (i % columns) * (child.getMeasuredWidth() + gap);
                    int y = (i / columns) * (cellHeight + gap);
                    child.layout(x, y, x + child.getMeasuredWidth(), y + cellHeight);
                }
            }
        };
    }
}
