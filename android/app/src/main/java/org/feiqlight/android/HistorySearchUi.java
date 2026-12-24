package org.feiqlight.android;

import android.app.Dialog;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;

/** 负责会话聊天记录搜索、分类浏览（媒体/文件/链接）、高亮预览与分页跳转弹窗。 */
final class HistorySearchUi {
    private final MainActivity a;

    HistorySearchUi(MainActivity activity) {
        this.a = activity;
    }

    static Button pageButton(MainActivity host, String label, boolean active) {
        Button button = host.button(I18n.t(label), active);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setMaxLines(1);
        button.setPadding(host.dp(2), 0, host.dp(2), 0);
        button.setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        return button;
    }

    private CharSequence searchHighlight(String value, String query) {
        SpannableString spans = new SpannableString(value);
        if (query.isEmpty()) return spans;
        for (int i = 0; i + query.length() <= value.length(); ) {
            if (value.regionMatches(true, i, query, 0, query.length())) {
                spans.setSpan(
                        new BackgroundColorSpan(MainActivity.blendColor(0xfff4b92a, a.SURFACE, .48f)),
                        i, i + query.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i += query.length();
            } else {
                i++;
            }
        }
        return spans;
    }

    static String searchPreview(String value, String query) {
        value = MessageText.normalizeLineBreaks(value);
        query = MessageText.normalizeLineBreaks(query);
        String preview = MessageText.preview(value);
        if (ChatStore.contains(preview, query)) return preview;
        for (int i = 0; i + query.length() <= value.length(); i++) {
            if (value.regionMatches(true, i, query, 0, query.length())) {
                int start = Math.max(0, i - 60);
                int end = Math.min(value.length(), i + Math.max(query.length(), 180));
                if (start > 0 && Character.isLowSurrogate(value.charAt(start))) start--;
                if (end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))) end--;
                return (start > 0 ? "… " : "")
                        + value.substring(start, end)
                        + (end < value.length() ? " …" : "");
            }
        }
        return preview;
    }

    void showHistory(ChatStore.Conversation conversation, String initialQuery) {
        if (a.service == null) return;
        a.closeHistory();
        a.finishSelection();
        ChatService source = a.service;
        String page = a.selected;
        int generation = a.editorGeneration;
        Dialog dialog = new Dialog(a) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                a.dismissSelectionOutside(event);
                return super.dispatchTouchEvent(event);
            }
        };
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        a.historyDialog = dialog;

        LinearLayout frame = a.column();
        frame.setBackgroundColor(a.SURFACE);
        frame.setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(12));

        LinearLayout heading = a.row();
        TextView caption = a.text(I18n.t("聊天记录") + " · " + conversation.displayName(), 18, a.INK);
        caption.setTypeface(null, Typeface.BOLD);
        caption.setMaxLines(2);
        caption.setEllipsize(TextUtils.TruncateAt.END);
        heading.addView(caption, a.weight());
        IconButton close = new IconButton(a, "close", "关闭聊天记录", a.MUTED);
        heading.addView(close, new LinearLayout.LayoutParams(a.dp(44), a.dp(44)));
        close.setOnClickListener(v -> dialog.dismiss());
        frame.addView(heading);

        LinearLayout categories = a.row();
        List<IconButton> filters = new ArrayList<>();
        String[] categoryNames = {"全部记录", "图片 / 视频", "文件", "链接"};
        String[] categoryIcons = {"history", "image", "folder", "link"};
        for (int index = 0; index < categoryNames.length; index++) {
            IconButton filter = new IconButton(a, categoryIcons[index], categoryNames[index], a.INK);
            filter.setTooltipText(I18n.t(categoryNames[index]));
            LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(a.dp(44), a.dp(40));
            slot.rightMargin = a.dp(8);
            categories.addView(filter, slot);
            filters.add(filter);
        }
        frame.addView(categories, a.settingsUi.settingSpacing(4, 6));

        EditText input = buildSearchInput(initialQuery);
        frame.addView(input, new LinearLayout.LayoutParams(-1, -2));

        TextView count = a.text(I18n.t("正在读取聊天记录…"), 12, a.MUTED);
        count.setContentDescription(I18n.t("聊天记录搜索结果"));
        count.setPadding(0, a.dp(10), 0, a.dp(10));
        frame.addView(count);

        ListView results = new ListView(a);
        results.setContentDescription(I18n.t("聊天记录搜索列表"));
        results.setDivider(null);
        results.setBackgroundColor(a.wallColor());
        FrameLayout historyContent = new FrameLayout(a);
        frame.addView(historyContent, new LinearLayout.LayoutParams(-1, 0, 1));
        FrameLayout resultsWrap = new FrameLayout(a);
        resultsWrap.addView(results, new FrameLayout.LayoutParams(-1, -1));
        FastScrollRail.attachList(a, resultsWrap, results, null, null);
        historyContent.addView(resultsWrap, new FrameLayout.LayoutParams(-1, -1));

        ConversationBrowser browser = new ConversationBrowser(a, conversation, message -> {
            dialog.dismiss();
            a.messageListUi.locateHistoryMessage(conversation.peer.id(), message);
        }, true);
        View browserContent = browser.content();
        browserContent.setVisibility(View.GONE);
        historyContent.addView(browserContent, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout navigation = a.row();
        navigation.setGravity(Gravity.CENTER_VERTICAL);
        navigation.setPadding(0, a.dp(8), 0, 0);
        frame.addView(navigation);
        navigation.setVisibility(View.GONE);
        LinearLayout numbers = a.row();
        navigation.addView(numbers, new LinearLayout.LayoutParams(0, -2, 1));

        Button last = pageButton(a, "末页", false);
        navigation.addView(last, new LinearLayout.LayoutParams(a.dp(46), a.dp(38)));
        EditText destination = buildPageJumpInput();
        LinearLayout.LayoutParams destParams = new LinearLayout.LayoutParams(a.dp(52), a.dp(38));
        destParams.leftMargin = a.dp(4);
        destParams.rightMargin = a.dp(4);
        navigation.addView(destination, destParams);
        Button jump = pageButton(a, "跳转", false);
        navigation.addView(jump, new LinearLayout.LayoutParams(a.dp(46), a.dp(38)));

        List<LanNode.Message> matches = new ArrayList<>();
        class Presentation {
            final CharSequence stamp;
            final CharSequence content;
            final List<CharSequence> files = new ArrayList<>();

            Presentation(LanNode.Message message, String query, SimpleDateFormat date) {
                String sender = message.outgoing ? I18n.t("我") : conversation.displayName();
                String prefix = message.time > 0
                        ? date.format(new Date(message.time)) + " · " + sender
                        : sender;
                stamp = a.messageMeta(prefix, message, false);
                content = searchHighlight(searchPreview(message.text, query), query);
                for (Protocol.Attachment file : message.files) {
                    files.add(searchHighlight(file.name, query));
                }
            }
        }
        List<Presentation> presentations = new ArrayList<>();
        AtomicLong revision = new AtomicLong();

        class ResultRow extends LinearLayout {
            final LinearLayout bubble = a.column();
            final TextView stamp = a.text("", 12, a.MUTED);
            final TextView content = a.text("", a.messageSize(), a.INK);
            final List<TextView> files = new ArrayList<>();
            Presentation bound;
            Boolean outgoing;

            ResultRow() {
                super(a);
                setOrientation(LinearLayout.VERTICAL);
                setPadding(a.dp(10), a.dp(8), a.dp(10), a.dp(8));
                setFocusable(true);
                setContentDescription(I18n.t("定位到聊天消息"));
                bubble.setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10));
                addView(bubble);
                bubble.addView(stamp);
                content.setLineSpacing(a.dp(3), 1);
                content.setPadding(0, a.dp(6), 0, a.dp(4));
                bubble.addView(content);
            }
        }

        BaseAdapter adapter = new BaseAdapter() {
            public int getCount() { return matches.size(); }
            public Object getItem(int position) { return matches.get(position); }
            public long getItemId(int position) { return position; }

            public View getView(int position, View recycled, ViewGroup parent) {
                LanNode.Message message = matches.get(position);
                Presentation display = presentations.get(position);
                ResultRow item = recycled instanceof ResultRow ? (ResultRow) recycled : new ResultRow();
                long shown = revision.get();
                item.setOnClickListener(v -> {
                    if (shown != revision.get()
                            || a.historyDialog != dialog
                            || !dialog.isShowing()
                            || !a.visible
                            || a.isDestroyed()
                            || a.service != source
                            || generation != a.editorGeneration
                            || !page.equals(a.selected)) {
                        return;
                    }
                    dialog.dismiss();
                    a.messageListUi.locateHistoryMessage(conversation.peer.id(), message);
                });
                if (item.bound != display) {
                    item.bound = display;
                    item.stamp.setText(display.stamp);
                    item.content.setText(display.content);
                    item.content.setVisibility(message.text.isEmpty() ? View.GONE : View.VISIBLE);
                    if (item.outgoing == null || item.outgoing != message.outgoing) {
                        item.outgoing = message.outgoing;
                        item.bubble.setBackground(a.shape(
                                message.outgoing ? a.outgoingColor() : a.SURFACE,
                                MainActivity.CONTROL_RADIUS));
                    }
                    while (item.files.size() < display.files.size()) {
                        TextView name = a.text("", 14, a.INK);
                        name.setPadding(0, a.dp(6), 0, a.dp(4));
                        item.files.add(name);
                        item.bubble.addView(name);
                    }
                    for (int i = 0; i < item.files.size(); i++) {
                        TextView name = item.files.get(i);
                        boolean used = i < display.files.size();
                        name.setVisibility(used ? View.VISIBLE : View.GONE);
                        if (used) name.setText(display.files.get(i));
                    }
                }
                return item;
            }
        };
        results.setAdapter(adapter);

        class Pages {
            ChatStore.HistoryIndex index;
            int category;
            final Handler handler = new Handler(Looper.getMainLooper());
            final Runnable search = () -> load(1);

            void searchChanged() {
                revision.incrementAndGet();
                browser.deactivate();
                navigation.setVisibility(View.GONE);
                index = null;
                handler.removeCallbacks(search);
                handler.postDelayed(search, 150);
            }

            void load(int wanted) {
                handler.removeCallbacks(search);
                long request = revision.incrementAndGet();
                String query = input.getText().toString();
                matches.clear();
                presentations.clear();
                adapter.notifyDataSetChanged();
                count.setText(I18n.t("正在读取聊天记录…"));
                navigation.setVisibility(View.GONE);
                results.setVisibility(category == 0 ? View.VISIBLE : View.GONE);
                resultsWrap.setVisibility(category == 0 ? View.VISIBLE : View.GONE);
                browserContent.setVisibility(category == 0 ? View.GONE : View.VISIBLE);
                count.setVisibility(category == 0 ? View.VISIBLE : View.GONE);
                for (int i = 0; i < filters.size(); i++) {
                    filters.get(i).setSelected(i == category);
                    filters.get(i).setBackground(a.shape(
                            i == category ? a.accentSoftColor() : a.SURFACE, MainActivity.CONTROL_RADIUS));
                }
                if (category != 0) {
                    browser.select(category, query);
                    return;
                }
                browser.deactivate();
                source.searchHistory(
                        conversation.peer.id(), query, wanted, index, () -> revision.get() == request,
                        found -> {
                            if (a.historyDialog != dialog
                                    || !dialog.isShowing()
                                    || !a.visible
                                    || a.service != source
                                    || generation != a.editorGeneration
                                    || !page.equals(a.selected)) {
                                return;
                            }
                            matches.addAll(found.rows);
                            SimpleDateFormat date = new SimpleDateFormat(
                                    I18n.isEnglish() ? "MMM d HH:mm" : "M月d日 HH:mm",
                                    I18n.isEnglish() ? Locale.ENGLISH : Locale.CHINA);
                            for (LanNode.Message message : found.rows) {
                                presentations.add(new Presentation(message, query, date));
                            }
                            index = found.index;
                            adapter.notifyDataSetChanged();
                            results.setSelection(0);
                            int total = index.pageCount();
                            count.setText((query.isEmpty()
                                    ? I18n.tf("{0} 条记录", index.total)
                                    : I18n.tf("{0} 条匹配记录", index.total))
                                    + (total == 0 ? "" : " · " + I18n.tf("第 {0} / {1} 页", found.number, total)));
                            numbers.removeAllViews();
                            destination.setText("");
                            destination.setError(null);
                            int first = Math.max(1, Math.min(found.number - 1, total - 2));
                            for (int number = first; number <= Math.min(total, first + 2); number++) {
                                final int chosen = number;
                                boolean active = number == found.number;
                                Button pick = pageButton(a, Integer.toString(number), active);
                                pick.setContentDescription(I18n.tf("第 {0} 页", number));
                                pick.setSelected(active);
                                pick.setOnClickListener(view -> {
                                    if (!active) load(chosen);
                                });
                                LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(0, a.dp(38), 1);
                                slot.rightMargin = a.dp(4);
                                numbers.addView(pick, slot);
                            }
                            last.setEnabled(found.number < total);
                            last.setAlpha(last.isEnabled() ? 1f : .4f);
                            navigation.setVisibility(total > 1 ? View.VISIBLE : View.GONE);
                        },
                        error -> count.setText(I18n.dynamic(error)));
            }

            void jump() {
                if (index == null) return;
                int wanted;
                try {
                    wanted = Integer.parseInt(destination.getText().toString().trim());
                } catch (NumberFormatException invalid) {
                    wanted = 0;
                }
                if (wanted < 1 || wanted > index.pageCount()) {
                    destination.setError(I18n.tf("请输入 1 至 {0} 的页码", index.pageCount()));
                    destination.requestFocus();
                    return;
                }
                goTo(wanted);
            }

            void goTo(int wanted) {
                a.getSystemService(InputMethodManager.class)
                        .hideSoftInputFromWindow(destination.getWindowToken(), 0);
                load(wanted);
            }
        }

        Pages pages = new Pages();
        last.setOnClickListener(view -> {
            if (pages.index != null && last.isEnabled()) pages.goTo(pages.index.pageCount());
        });
        jump.setOnClickListener(view -> pages.jump());
        for (int index = 0; index < filters.size(); index++) {
            int category = index;
            filters.get(index).setOnClickListener(view -> {
                pages.category = category;
                pages.index = null;
                pages.load(1);
            });
        }
        destination.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_GO) return false;
            pages.jump();
            return true;
        });
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int c, int after) { }
            public void onTextChanged(CharSequence s, int start, int before, int c) { pages.searchChanged(); }
            public void afterTextChanged(Editable value) { }
        });
        dialog.setOnDismissListener(d -> {
            revision.incrementAndGet();
            pages.handler.removeCallbacks(pages.search);
            browser.closeContent();
            a.finishSelection();
            if (a.historyDialog == dialog) {
                a.historyDialog = null;
                if (a.visible && !a.isDestroyed()) a.changed();
            }
        });

        LinearLayout pageContent = a.column();
        pageContent.setBackgroundColor(a.SURFACE);
        pageContent.setFocusableInTouchMode(true);
        pageContent.addView(frame, new LinearLayout.LayoutParams(-1, -1));
        a.fileActionsUi.showFullPage(dialog, pageContent, false);
        pageContent.requestFocus();
        pages.load(1);
    }

    private EditText buildSearchInput(String initialQuery) {
        EditText input = new EditText(a);
        a.fileActionsUi.configureInput(input);
        input.setSingleLine();
        input.setTextSize(15);
        input.setTextColor(a.INK);
        input.setHintTextColor(a.MUTED);
        input.setHint(I18n.t("搜索消息或文件名"));
        input.setContentDescription(I18n.t("搜索聊天记录"));
        input.setText(initialQuery);
        input.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        input.setPadding(a.dp(12), a.dp(10), a.dp(14), a.dp(10));
        MenuIcon historySearchIcon = new MenuIcon(a, "搜索", a.MUTED);
        historySearchIcon.setBounds(0, 0, a.dp(17), a.dp(17));
        input.setCompoundDrawables(historySearchIcon, null, null, null);
        input.setCompoundDrawablePadding(a.dp(7));
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(200)});
        return input;
    }

    private EditText buildPageJumpInput() {
        EditText destination = new EditText(a);
        a.fileActionsUi.configureInput(destination);
        destination.setSingleLine();
        destination.setInputType(InputType.TYPE_CLASS_NUMBER);
        destination.setContentDescription(I18n.t("跳转页码"));
        destination.setHint(I18n.t("页码"));
        destination.setTextColor(a.INK);
        destination.setHintTextColor(a.MUTED);
        destination.setSelectAllOnFocus(true);
        destination.setTextSize(14);
        destination.setGravity(Gravity.CENTER);
        destination.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        destination.setPadding(a.dp(6), a.dp(4), a.dp(6), a.dp(4));
        destination.setImeOptions(EditorInfo.IME_ACTION_GO);
        return destination;
    }
}
