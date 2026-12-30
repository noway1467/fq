package org.feiqlight.android;

import android.Manifest;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;

/** 负责通用弹窗/输入控件（sheet/confirm/fullPage/formField）以及文件接收/打开/位置/选择操作。 */
final class FileActionsUi {
    private final MainActivity a;

    FileActionsUi(MainActivity activity) {
        this.a = activity;
    }

    void configureInput(EditText input) {
        input.setLongClickable(true);
        ActionMode.Callback actions = new ActionMode.Callback() {
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                a.trackSelection(input, mode);
                prepare(menu);
                return true;
            }

            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                prepare(menu);
                return true;
            }

            private void prepare(Menu menu) {
                int[] ids = {android.R.id.cut, android.R.id.copy, android.R.id.paste, android.R.id.selectAll};
                String[] names = {I18n.t("剪切"), I18n.t("复制"), I18n.t("粘贴"), I18n.t("全选")};
                boolean selection = input.getSelectionStart() >= 0
                        && input.getSelectionEnd() != input.getSelectionStart();
                ClipboardManager clipboard = a.getSystemService(ClipboardManager.class);
                for (int i = 0; i < ids.length; i++) {
                    MenuItem item = menu.findItem(ids[i]);
                    if (item == null) item = menu.add(Menu.NONE, ids[i], i, names[i]);
                    item.setEnabled(i < 2 ? selection : i == 2 ? clipboard.hasPrimaryClip() : input.length() > 0);
                }
                if (input == a.editor && menu.findItem(1043) == null) {
                    menu.add(Menu.NONE, 1043, 5, I18n.t("推送到对方剪贴板"));
                }
            }

            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                int id = item.getItemId();
                if (id == 1043 && input == a.editor) {
                    ChatStore.Conversation target = a.conversation(a.selected);
                    if (target != null && a.service != null) {
                        int start = Math.min(input.getSelectionStart(), input.getSelectionEnd());
                        int end = Math.max(input.getSelectionStart(), input.getSelectionEnd());
                        String text = start >= 0 && end > start
                                ? input.getText().subSequence(start, end).toString()
                                : input.getText().toString();
                        a.service.pushClipboard(target.peer, text);
                    }
                    mode.finish();
                    return true;
                }
                if (id == android.R.id.cut
                        || id == android.R.id.copy
                        || id == android.R.id.paste
                        || id == android.R.id.selectAll) {
                    // 聊天框先识别图片，其他输入框只接收纯文本。
                    if (id == android.R.id.paste && !(input instanceof ChatInput)) {
                        id = android.R.id.pasteAsPlainText;
                    }
                    boolean handled = input.onTextContextMenuItem(id);
                    if (id != android.R.id.selectAll) mode.finish();
                    return handled;
                }
                return false;
            }

            public void onDestroyActionMode(ActionMode mode) {
                a.releaseSelection(mode);
            }
        };
        input.setCustomSelectionActionModeCallback(actions);
        input.setCustomInsertionActionModeCallback(actions);
    }

    EditText formField(LinearLayout parent, String label, String value) {
        return formField(parent, label, value, null);
    }

    EditText formField(LinearLayout parent, String label, String value, View suffix) {
        String display = I18n.t(label);
        TextView title = a.text(display, 14, a.INK);
        title.setPadding(a.dp(2), a.dp(10), 0, a.dp(6));
        parent.addView(title);
        EditText field = new EditText(a);
        configureInput(field);
        field.setSingleLine();
        field.setTextSize(16);
        field.setTextColor(a.INK);
        field.setText(value);
        field.setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10));
        field.setMinHeight(a.dp(46));
        field.setContentDescription(display);
        int fill = a.isDarkTheme() ? MainActivity.blendColor(Color.BLACK, a.SURFACE, .28f) : a.SURFACE;
        int rest = MainActivity.blendColor(a.MUTED, a.LINE, a.isDarkTheme() ? .40f : .24f);
        GradientDrawable background = a.shape(fill, 8);
        background.setStroke(Math.max(1, a.dp(1)), new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_focused}, new int[]{}},
                new int[]{a.BLUE, rest}));
        if (suffix == null) {
            field.setBackground(background);
            parent.addView(field, new LinearLayout.LayoutParams(-1, -2));
        } else {
            LinearLayout row = a.row();
            row.setAddStatesFromChildren(true);
            row.setBackground(background);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, 0, a.dp(2), 0);
            field.setBackground(null);
            row.addView(field, new LinearLayout.LayoutParams(0, -2, 1));
            View divider = new View(a);
            divider.setBackgroundColor(a.LINE);
            LinearLayout.LayoutParams line = new LinearLayout.LayoutParams(Math.max(1, a.dp(1)), a.dp(26));
            row.addView(divider, line);
            row.addView(suffix, new LinearLayout.LayoutParams(-2, -2));
            parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        return field;
    }

    void showFullPage(Dialog dialog, View page, boolean fromLeft) {
        dialog.setContentView(page);
        Window window = dialog.getWindow();
        if (fromLeft) window.setWindowAnimations(R.style.SidePageAnimation);
        else window.setWindowAnimations(0);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        SystemBars.apply(window, a.SURFACE, a.isDarkTheme());
        page.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets padding = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(padding.left, padding.top, padding.right, padding.bottom);
            } else {
                view.setPadding(
                        insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        dialog.show();
        window.setLayout(-1, -1);
        page.requestApplyInsets();
    }

    Dialog sheet(String name, View content, String action, Consumer<Dialog> handler) {
        return showSheet(I18n.dynamic(name), content, action, handler);
    }

    // 文件名和联系人名称是用户内容，可能与命令或系统文案完全同名。
    Dialog itemSheet(String title, View content) {
        return showSheet(title, content, null, null);
    }

    private Dialog showSheet(String displayTitle, View content, String action, Consumer<Dialog> handler) {
        a.fileClick++;
        a.finishSelection();
        Dialog dialog = new Dialog(a) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                a.dismissSelectionOutside(event);
                return super.dispatchTouchEvent(event);
            }
        };
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setOnDismissListener(d -> {
            if (a.selectionOwner != null && a.selectionOwner.getRootView() == dialog.getWindow().getDecorView()) {
                a.finishSelection();
            }
        });
        LinearLayout box = a.column();
        box.setPadding(a.dp(18), a.dp(8), a.dp(18), a.dp(18));
        box.setBackground(a.shape(a.SURFACE, 20));
        View handle = new View(a);
        handle.setBackground(a.shape(
                MainActivity.blendColor(a.INK, a.SURFACE, a.isDarkTheme() ? .22f : .14f), 99));
        LinearLayout.LayoutParams handleParams = new LinearLayout.LayoutParams(a.dp(36), a.dp(4));
        handleParams.gravity = Gravity.CENTER_HORIZONTAL;
        handleParams.bottomMargin = a.dp(6);
        box.addView(handle, handleParams);

        LinearLayout heading = a.row();
        heading.setPadding(a.dp(2), 0, 0, a.dp(8));
        TextView caption = a.text(displayTitle, 18, a.INK);
        caption.setTypeface(null, Typeface.BOLD);
        caption.setMaxLines(2);
        caption.setEllipsize(TextUtils.TruncateAt.END);
        caption.setContentDescription(displayTitle);
        heading.addView(caption, a.weight());
        IconButton close = new IconButton(a, "close", "关闭", a.MUTED);
        heading.addView(close, new LinearLayout.LayoutParams(a.dp(42), a.dp(42)));
        close.setOnClickListener(v -> dialog.dismiss());
        box.addView(heading);
        box.addView(content, new LinearLayout.LayoutParams(-1, -2));

        if (action != null) {
            boolean danger = action.contains("删除") || action.contains("清空") || action.contains("取消发送")
                    || action.contains("清除") || action.contains("撤销") || action.contains("拒绝")
                    || action.contains("结束");
            Button done = a.button(I18n.t(action), true);
            done.setTag("sheet-primary");
            if (danger) {
                int tone = a.isDarkTheme() ? 0xffe06066 : 0xffd24e54;
                done.setBackground(new RippleDrawable(
                        ColorStateList.valueOf(0x33ffffff),
                        a.shape(tone, MainActivity.CONTROL_RADIUS), null));
                done.setTextColor(Color.WHITE);
            }
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
            p.topMargin = a.dp(14);
            box.addView(done, p);
            done.setOnClickListener(v -> {
                if (handler != null) handler.accept(dialog);
            });
        }
        // 整张操作面板可滚动；遵守父窗口实际给出的高度，避免键盘、横屏或长标题把底部按钮挤到屏外。
        ScrollView scroller = new ScrollView(a) {
            @Override protected void onMeasure(int width, int height) {
                int visible = a.root != null && a.root.getHeight() > 0
                        ? a.root.getHeight() - a.root.getPaddingTop() - a.root.getPaddingBottom()
                        : a.getResources().getDisplayMetrics().heightPixels;
                int cap = Math.max(1, (int) (visible * .9f));
                if (View.MeasureSpec.getMode(height) != View.MeasureSpec.UNSPECIFIED) {
                    cap = Math.min(cap, View.MeasureSpec.getSize(height));
                }
                super.onMeasure(width, View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST));
            }
        };
        scroller.setFillViewport(false);
        a.themeScrollbar(scroller);
        scroller.addView(box);
        dialog.setContentView(scroller);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(.32f);
            window.setGravity(Gravity.BOTTOM);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            SystemBars.applyOverlay(window, a.isDarkTheme());
        }
        dialog.show();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            SystemBars.applyOverlay(window, a.isDarkTheme());
        }
        return dialog;
    }

    Dialog confirm(String title, CharSequence body, String action, Runnable confirm) {
        CharSequence message = body instanceof String ? I18n.dynamic((String) body) : body;
        return showConfirmation(title, message, action, confirm);
    }

    Dialog confirmFile(String title, String name, String detail, String action, Runnable confirm) {
        return showConfirmation(title, name + "\n" + I18n.t(detail), action, confirm);
    }

    Dialog showConfirmation(String title, CharSequence body, String action, Runnable confirm) {
        LinearLayout panel = a.column();
        TextView content = a.text("", 15, MainActivity.blendColor(a.INK, a.MUTED, .82f));
        content.setText(body);
        content.setLineSpacing(a.dp(5), 1f);
        content.setPadding(a.dp(2), a.dp(2), a.dp(2), a.dp(16));
        panel.addView(content);
        LinearLayout actions = a.row();
        Button cancel = a.button(I18n.t("取消"), false);
        GradientDrawable cancelBg = a.shape(a.PALE, MainActivity.CONTROL_RADIUS);
        cancelBg.setStroke(a.dp(1), a.LINE);
        cancel.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), cancelBg, null));
        Button done = a.button(I18n.t(action), true);
        done.setTag("sheet-primary");
        boolean danger = action.contains("删除") || action.contains("清空") || action.contains("取消发送")
                || action.contains("清除") || action.contains("撤销") || action.contains("拒绝");
        if (danger) {
            int tone = a.isDarkTheme() ? 0xffe06066 : 0xffd24e54;
            done.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(0x33ffffff),
                    a.shape(tone, MainActivity.CONTROL_RADIUS), null));
            done.setTextColor(Color.WHITE);
        }
        LinearLayout.LayoutParams left = a.weight();
        left.rightMargin = a.dp(10);
        actions.addView(cancel, left);
        actions.addView(done, a.weight());
        panel.addView(actions);
        Dialog dialog = sheet(title, panel, null, null);
        cancel.setOnClickListener(v -> dialog.dismiss());
        done.setOnClickListener(v -> {
            dialog.dismiss();
            confirm.run();
        });
        return dialog;
    }

    void copyText(String label, String value) {
        a.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(label, value));
        a.error(I18n.tf("已复制{0}", I18n.t(label)));
    }

    void fileAction(LinearLayout options, Dialog dialog, String label, Runnable action) {
        fileAction(options, dialog, label, I18n.t(label), action);
    }

    void fileAction(LinearLayout options, Dialog dialog, String label, String display, Runnable action) {
        boolean cancel = switch (label) {
            case "取消未完成任务", "取消当前列表中的未完成任务", "取消排队发送任务", "取消接收并清理断点",
                    "取消此文件", "取消发送" -> true;
            default -> false;
        };
        boolean danger = label.equals("断开") || cancel || label.startsWith("拒绝")
                || label.startsWith("删除") || label.startsWith("清空") || label.startsWith("结束");
        addAction(options, dialog, label, display, danger, action);
    }

    void contactAction(LinearLayout options, Dialog dialog, String name, Runnable action) {
        addAction(options, dialog, "联系人资料", name, false, action);
    }

    private void addAction(LinearLayout options, Dialog dialog, String label, String display,
                           boolean danger, Runnable action) {
        if (danger && options.getChildCount() > 0) {
            View line = new View(a);
            line.setBackgroundColor(MainActivity.blendColor(a.INK, a.SURFACE, .09f));
            LinearLayout.LayoutParams separator = new LinearLayout.LayoutParams(-1, a.dp(1));
            separator.setMargins(a.dp(10), a.dp(6), a.dp(10), a.dp(6));
            options.addView(line, separator);
        }
        int color = danger ? 0xffd24e54 : a.INK;
        Button item = a.button(display, false);
        item.setTag(label);
        item.setTextColor(color);
        item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        item.setMinHeight(a.dp(52));
        item.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
        item.setCompoundDrawablesWithIntrinsicBounds(
                new MenuIcon(a, label, danger ? color : a.MUTED), null, null, null);
        item.setCompoundDrawablePadding(a.dp(14));
        item.setBackground(new RippleDrawable(
                ColorStateList.valueOf(a.accentSoftColor()),
                a.shape(a.SURFACE, MainActivity.CONTROL_RADIUS),
                a.shape(Color.WHITE, MainActivity.CONTROL_RADIUS)));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = a.dp(2);
        options.addView(item, p);
        item.setOnClickListener(v -> {
            dialog.dismiss();
            action.run();
        });
    }

    void sentFileActions(Uri uri, String name, LanNode.Message message, LanNode.Peer peer, int fileId) {
        int generation = a.editorGeneration;
        LinearLayout options = a.column();
        Dialog dialog = itemSheet(name, options);
        if (message != null
                && peer != null
                && message.outgoing
                && a.service != null
                && a.service.canCancelOutgoingFile(peer.id(), message.number, fileId)) {
            fileAction(options, dialog, "取消此文件", () -> {
                if (a.selected.equals(peer.id()) && generation == a.editorGeneration) {
                    a.messageActionsUi.requestCancelOutgoingFile(peer.id(), message, fileId, a::changed);
                }
            });
        }
        if (uri != null) {
            fileAction(options, dialog, "打开文件", () -> openFile(uri, name, false));
            fileAction(options, dialog, "打开方式", () -> openFileWith(uri, name, false, true));
            fileAction(options, dialog, "分享文件", () -> openFile(uri, name, true));
        } else {
            options.addView(a.text(I18n.t("原文件已删除或读取授权已失效"), 14, a.MUTED));
        }
        fileAction(options, dialog, "复制文件名", () -> copyText("文件名", name));
        ChatService current = a.service;
        if (message != null && message.outgoing && peer != null && current != null) {
            ChatService.FileProgress progress = a.cardUi.chatProgress(peer.id(), message.number, fileId, true);
            if (progress != null && TransferTasksUi.taskActive(progress.state)
                    || current.hasActiveOutgoingFile(peer.id(), message.number, fileId)) return;
            fileAction(options, dialog, "删除记录", () -> {
                if (current == a.service && generation == a.editorGeneration && a.selected.equals(peer.id())) {
                    confirmRecordDeletion(peer, message, fileId, name);
                }
            });
        }
    }

    void confirmRecordDeletion(LanNode.Peer peer, LanNode.Message message, int fileId, String name) {
        ChatService current = a.service;
        int generation = a.editorGeneration;
        confirmFile("删除此附件记录？", name, "将停止此附件尚未完成的传输并移除记录。同批其他附件、正文和本机文件保留。",
                "删除记录", () -> {
                    if (a.service == current && a.selected.equals(peer.id()) && generation == a.editorGeneration) {
                        current.deleteAttachmentRecord(peer, message, fileId);
                    }
                });
    }

    // 先说明删什么、留什么再确认；没有可清理的文件直接提示，完成后报告实际结果，不让按钮“点了没反应”。
    void clearReceivedFiles(Button button) {
        ChatService source = a.service;
        if (source == null) {
            a.error("连接服务尚未就绪，请稍后重试");
            return;
        }
        if (!button.isEnabled()) return;
        button.setEnabled(false);
        button.setText(I18n.t("正在统计…"));
        Runnable restore = () -> {
            button.setEnabled(true);
            button.setText(I18n.t("清理已接收文件"));
        };
        source.reviewReceivedFiles(review -> {
            restore.run();
            if (a.service != source || a.isFinishing() || a.isDestroyed() || !button.isShown()) return;
            if (review.files == 0) {
                a.error("没有可清理的已接收文件");
                return;
            }
            String detail = I18n.tf(
                    "检查并清理本机已接收的 {0} 个文件，共 {1}。已修改、无法核实原内容或新收到的文件保留。"
                            + "聊天与传输记录保留，删除后文件不再保留；聊天附件在对方在线且邀请有效时可重新接收。",
                    review.files, MainActivity.size(review.bytes));
            if (review.guestFiles > 0) {
                detail += "\n" + I18n.tf("注意：其中 {0} 个来自临时浏览器传输，清理后无法重新接收。", review.guestFiles);
            }
            confirm("清理已接收文件", detail, "清理", () -> {
                if (a.service != source) {
                    a.error(I18n.t("连接服务已变化，请重新清理"));
                    return;
                }
                source.clearFiles(review, result -> {
                    if (!a.isFinishing() && !a.isDestroyed() && a.service == source) {
                        String size = MainActivity.size(result.bytes);
                        a.error(result.skipped > 0
                                ? I18n.tf("已清理 {0} 个已接收文件，释放 {1}；保留 {2} 个已修改或无法核实的文件",
                                    result.files, size, result.skipped)
                                : I18n.tf("已清理 {0} 个已接收文件，释放 {1}", result.files, size));
                    }
                });
            });
        }, message -> {
            restore.run();
            if (a.service == source && !a.isFinishing() && !a.isDestroyed() && button.isShown()) {
                a.error(message);
            }
        });
    }

    void fileActions(LanNode.Peer peer, long packet, Protocol.Attachment file) {
        inspectIncoming(peer, packet, file, false);
    }

    void fileInvite(LanNode.Peer peer, long packet, Protocol.Attachment file) {
        inspectIncoming(peer, packet, file, true);
    }

    private String receiveAction(LanNode.Peer peer, long packet, Protocol.Attachment file) {
        ChatService.FileProgress progress = a.cardUi.chatProgress(peer.id(), packet, file.id, false);
        String state = progress == null ? "" : progress.state;
        if (state.equals("已拒绝")
                || state.equals("对方已取消发送")
                || state.equals("已导入记录")
                || MainActivity.taskActive(state)) {
            return null;
        }
        if (state.equals("本机文件已删除") || state.equals("已保存")) return "重新接收";
        return state.equals("已暂停") || state.contains("续传") || state.contains("中断") ? "继续接收" : "接收";
    }

    private void inspectIncoming(LanNode.Peer peer, long packet, Protocol.Attachment file, boolean invite) {
        if (a.service == null) return;
        File cached = a.service.receivedFile(peer, packet, file);
        long click = ++a.fileClick;
        a.readFile(() -> a.receivedStorage.readableUri(cached, file.name), () -> a.fileClick == click, uri -> {
            String accept = receiveAction(peer, packet, file);
            boolean unavailable = uri == null && a.receivedStorage.saved(cached) != null;
            if (invite && uri == null && !unavailable && accept != null) {
                showFileInvite(peer, packet, file, accept);
                return;
            }
            LinearLayout options = a.column();
            Dialog dialog = itemSheet(file.name, options);
            if (uri != null) {
                fileAction(options, dialog, "打开文件", () -> openFile(uri, file.name, false));
                fileAction(options, dialog, "打开方式", () -> openFileWith(uri, file.name, false, true));
                fileAction(options, dialog, "分享文件", () -> openFile(uri, file.name, true));
                fileAction(options, dialog, "查看保存位置", () -> showFileLocation(cached, file));
                ChatService source = a.service;
                fileAction(options, dialog, "删除本机文件", () -> confirmFile(
                        "删除这个文件？", file.name,
                        "将删除本机保存的文件，聊天记录与对方文件保留。此操作无法撤销。",
                        "删除文件",
                        () -> {
                            if (a.service == source) source.deleteReceivedFile(peer, packet, file);
                        }));
            } else if (unavailable) {
                String unavailableText = I18n.isEnglish()
                        ? I18n.t(ReceivedStorage.UNAVAILABLE) + ". " + I18n.t("请在设置 → 文件中重新选择原保存目录。")
                        : ReceivedStorage.UNAVAILABLE + "。请在设置 → 文件中重新选择原保存目录。";
                options.addView(a.text(unavailableText, 14, a.MUTED));
                fileAction(options, dialog, "重新授权保存目录", this::chooseFolder);
            } else if (accept != null) {
                ChatService source = a.service;
                fileAction(options, dialog, accept.equals("接收") ? "接收文件" : accept, () -> {
                    if (a.service == source && receiveAction(peer, packet, file) != null) {
                        source.receive(peer, packet, file);
                    }
                });
                if (!accept.equals("重新接收")) {
                    fileAction(options, dialog, "拒绝此文件", () -> {
                        if (a.service == source && receiveAction(peer, packet, file) != null) {
                            a.requestRejectFile(peer, packet, file);
                        }
                    });
                }
            } else {
                ChatService.FileProgress state = a.cardUi.chatProgress(peer.id(), packet, file.id, false);
                options.addView(a.text(I18n.dynamic(state == null ? "文件邀请已结束" : state.state), 14, a.MUTED));
            }
            fileAction(options, dialog, "复制文件名", () -> copyText("文件名", file.name));
        });
    }

    void openFile(Uri uri, String name, boolean share) {
        openFileWith(uri, name, share, false);
    }

    void openFileWith(Uri uri, String name, boolean share, boolean chooser) {
        if (!share
                && name.toLowerCase(Locale.ROOT).endsWith(".apk")
                && !a.getPackageManager().canRequestPackageInstalls()) {
            confirm(
                    "允许安装此来源的应用",
                    "系统尚未允许飞Q请求安装 APK。请在下一页允许此来源，返回后再次点击打开文件；安装仍需系统确认。只安装可信来源的文件。",
                    "前往系统设置",
                    () -> a.settingsUi.openSystemSettings("无法打开安装授权页面，可使用分享文件交给支持安装的应用",
                            new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + a.getPackageName()))));
            return;
        }
        Intent intent = new Intent(share ? Intent.ACTION_SEND : Intent.ACTION_VIEW)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (share) {
            intent.setType(ReceivedStorage.mime(name));
            intent.putExtra(Intent.EXTRA_STREAM, uri);
        } else {
            intent.setDataAndType(uri, ReceivedStorage.mime(name));
        }
        intent.setClipData(ClipData.newRawUri(name, uri));
        try {
            a.startActivity(share || chooser
                    ? Intent.createChooser(intent, I18n.t(share ? "分享文件" : "选择打开方式"))
                    : intent);
        } catch (ActivityNotFoundException e) {
            sheet("没有可用的打开方式",
                    a.text(I18n.tf(
                            "系统没有支持此文件格式的应用（{0}）。请安装支持该格式的应用，或使用分享文件交给其他应用。",
                            ReceivedStorage.mime(name)), 15, a.INK),
                    "确定", Dialog::dismiss);
        } catch (SecurityException e) {
            a.error("文件授权已失效，请在设置中重新选择保存文件夹后重试");
        }
    }

    void showFileLocation(File file, Protocol.Attachment attachment) {
        long click = ++a.fileClick;
        a.readFile(() -> {
            boolean internal = file.isFile();
            Uri saved = internal ? null : a.receivedStorage.existingSaved(file);
            return new Object[]{internal, saved, saved == null ? null : a.receivedStorage.savedTree(file)};
        }, () -> click == a.fileClick, result -> {
            boolean internal = (Boolean) result[0];
            Uri saved = (Uri) result[1];
            Uri tree = (Uri) result[2];
            LinearLayout content = a.column();
            String location = internal ? I18n.t("完整文件保存在应用内，可保存到当前文件夹。")
                    : tree != null ? DocumentsContract.getTreeDocumentId(tree)
                            : saved != null ? a.receivedStorage.savedPath(file)
                                    : a.receivedStorage.saved(file) != null
                                            ? I18n.dynamic(ReceivedStorage.UNAVAILABLE) : I18n.t("本机文件已删除");
            TextView path = a.text(location, 15, a.INK);
            a.selectable(path);
            content.addView(path);
            Dialog dialog = sheet("保存位置", content, null, null);
            if (saved != null) {
                fileAction(content, dialog, "打开保存文件夹",
                        () -> openReceiveFolder(tree, a.receivedStorage.savedPath(file)));
            }
            if (internal) {
                fileAction(content, dialog, "保存到当前文件夹", () -> {
                    ChatService source = a.service;
                    if (source == null) {
                        a.error("连接服务尚未就绪，请稍后重试");
                        return;
                    }
                    if (ensureDownloadPermission()) {
                        source.saveReceivedFiles(Collections.singletonMap(file, attachment), savedResult -> {
                            if (a.service == source) {
                                a.error(savedResult.files == 1
                                        ? "文件已保存到当前文件夹"
                                        : "文件正在处理或已变动，请重新检查保存位置");
                            }
                        });
                    }
                });
            }
            if (saved != null) {
                fileAction(content, dialog, "复制文件位置", () -> copyText("文件位置", saved.toString()));
            }
        });
    }

    void openReceiveFolder(Uri tree, String path) {
        Uri folder = tree != null
                ? DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                : DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents", "primary:" + path.replaceAll("/+$", ""));
        Intent intent = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(folder, DocumentsContract.Document.MIME_TYPE_DIR);
        if (tree != null) intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            a.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            try {
                a.startActivity(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .setType("*/*")
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .putExtra(DocumentsContract.EXTRA_INITIAL_URI, folder));
            } catch (ActivityNotFoundException | SecurityException missing) {
                a.error("系统文件管理器不支持打开此位置");
            }
        } catch (SecurityException e) {
            a.error("目录权限已失效，请在设置中重新选择目录");
        }
    }

    boolean ensureDownloadPermission() {
        if (Build.VERSION.SDK_INT >= 29
                || a.receivedStorage.tree() != null
                || a.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        == PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        a.requestPermissions(new String[]{
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        }, 72);
        a.error("授权后再次点击保存或迁移文件");
        return false;
    }

    private void showFileInvite(LanNode.Peer peer, long packet, Protocol.Attachment file, String action) {
        ChatService source = a.service;
        int page = a.editorGeneration;
        LinearLayout content = a.column();
        LinearLayout infoRow = a.row();
        infoRow.setPadding(a.dp(12), a.dp(12), a.dp(12), a.dp(12));
        infoRow.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        TextView label = a.text(file.name, 15, a.INK);
        label.setTypeface(null, Typeface.BOLD);
        FileBadge.TileDrawable tile = new FileBadge.TileDrawable(a.dp(36));
        tile.setBounds(0, 0, a.dp(36), a.dp(36));
        tile.bind(file.name, a.isDarkTheme(), false, a.PALE, a.MUTED);
        label.setCompoundDrawables(tile, null, null, null);
        label.setCompoundDrawablePadding(a.dp(10));
        infoRow.addView(label, a.weight());
        TextView fileSize = a.text(MainActivity.size(file.size), 12, a.MUTED);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-2, -2);
        sp.leftMargin = a.dp(8);
        infoRow.addView(fileSize, sp);
        LinearLayout.LayoutParams infoParams = new LinearLayout.LayoutParams(-1, -2);
        infoParams.bottomMargin = a.dp(14);
        content.addView(infoRow, infoParams);

        LinearLayout actions = a.row();
        Button reject = a.button(I18n.t("拒绝此文件"), false);
        reject.setTextColor(0xffd24e54);
        GradientDrawable rejectBg = a.shape(a.PALE, MainActivity.CONTROL_RADIUS);
        rejectBg.setStroke(a.dp(1), a.LINE);
        reject.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), rejectBg, null));
        Button accept = a.button(I18n.t(action), true);
        accept.setTag("sheet-primary");
        LinearLayout.LayoutParams left = a.weight();
        left.rightMargin = a.dp(10);
        if (!action.equals("重新接收")) actions.addView(reject, left);
        actions.addView(accept, a.weight());
        content.addView(actions);
        Dialog dialog = sheet("接收文件", content, null, null);
        reject.setOnClickListener(v -> {
            dialog.dismiss();
            if (a.service != null
                    && a.service == source
                    && page == a.editorGeneration
                    && action.equals(receiveAction(peer, packet, file))) {
                a.service.reject(peer, packet, file.id);
            }
        });
        accept.setOnClickListener(v -> {
            dialog.dismiss();
            if (a.service != null
                    && a.service == source
                    && page == a.editorGeneration
                    && action.equals(receiveAction(peer, packet, file))) {
                a.service.receive(peer, packet, file);
            }
        });
    }

    void chooseFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        if (a.receivedStorage.tree() != null) {
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, a.receivedStorage.tree());
        }
        DocumentPicker.open(a, intent, 22, a::error);
    }

    void pickFile() {
        LinearLayout box = a.column();
        Dialog dialog = sheet("发送附件", box, null, null);
        fileAction(box, dialog, "选择文件（可多选）", this::pickDocuments);
        fileAction(box, dialog, "选择文件夹（保留目录）", () -> {
            if (a.service == null || !a.service.online()) {
                a.error("请先连接局域网");
                return;
            }
            a.pickerPeer = a.selected;
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            DocumentPicker.open(a, pick, 26, a::error);
        });
    }

    void pickDocuments() {
        if (a.service == null || !a.service.online()) {
            a.error("请先连接局域网");
            return;
        }
        a.pickerPeer = a.selected;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        DocumentPicker.open(a, intent, 20, a::error);
    }

    static List<Uri> selectedFiles(Intent data) {
        LinkedHashSet<Uri> files = new LinkedHashSet<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            if (clip.getItemCount() > LanNode.MAX_FILE_LIMIT) {
                throw new IllegalArgumentException("每批最多选择 50000 个文件");
            }
            for (int i = 0; i < clip.getItemCount(); i++) files.add(clip.getItemAt(i).getUri());
        } else if (data.getData() != null) {
            files.add(data.getData());
        }
        if (files.isEmpty() || files.contains(null)) {
            throw new IllegalArgumentException("未取得有效文件，请重新选择");
        }
        for (Uri uri : files) {
            if (!"content".equals(uri.getScheme())) {
                throw new IllegalArgumentException("请选择系统文件选择器授权的文件");
            }
        }
        return new ArrayList<>(files);
    }
}
