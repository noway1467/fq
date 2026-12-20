package org.feiqlight.android;

import android.app.Dialog;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.SendPreparationQueue.Preparation;

/** 暂存副本只用于本次预览，重启后仍按原 URI 的授权读取。 */
final class SendPreparationPreview {
    static final int LIMIT = 4;
    private final Uri uri;
    private String name;
    private long size = -1;
    private int[] bounds;
    private boolean unavailable;

    private SendPreparationPreview(Preparation item, int index) {
        Uri original = item.tree == null ? item.uris.get(index) : item.tree;
        uri = item.previews.getOrDefault(original, original);
        name = index < item.names.size() ? item.names.get(index) : null;
        if (TextUtils.isEmpty(name)) name = original.getLastPathSegment();
        if (TextUtils.isEmpty(name)) name = item.tree == null ? "文件" : "文件夹";
        name = name.substring(name.lastIndexOf('/') + 1);
    }

    private SendPreparationPreview read(MainActivity a, boolean directory, boolean media) {
        try {
            Uri document = directory ? DocumentsContract.buildDocumentUriUsingTree(uri,
                    DocumentsContract.getTreeDocumentId(uri)) : uri;
            String[] columns = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
            boolean metadata = false;
            try (Cursor cursor = a.getContentResolver().query(document, columns, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    metadata = true;
                    int label = cursor.getColumnIndex(columns[0]);
                    int bytes = cursor.getColumnIndex(columns[1]);
                    if (label >= 0 && !TextUtils.isEmpty(cursor.getString(label))) name = cursor.getString(label);
                    if (bytes >= 0 && !cursor.isNull(bytes)) size = cursor.getLong(bytes);
                }
            }
            if (!directory && !metadata) {
                try (AssetFileDescriptor file = a.getContentResolver().openAssetFileDescriptor(uri, "r")) {
                    if (file == null) throw new IOException("来源不可用");
                }
            }
            if (media && !directory && MediaPreview.supported(name) && !MediaPreview.video(name)) {
                bounds = MediaPreview.bounds(a, uri);
            }
        } catch (IOException | RuntimeException denied) {
            unavailable = true;
        }
        return this;
    }

    static int slots(Preparation item, int budget) {
        if (item.tree != null) return 0;
        int remaining = Math.max(0, item.uris.size() - item.submitted);
        return Math.min(remaining, Math.min(LIMIT, budget));
    }

    static int bind(MainActivity a, Preparation item, LinearLayout card, int width, int budget,
            Runnable actions, BooleanSupplier current) {
        boolean directory = item.tree != null;
        int start = directory ? 0 : item.submitted;
        int total = directory ? 1 : item.uris.size();
        int count = Math.max(0, Math.min(LIMIT, total - start));
        for (int i = 0; i < count; i++) {
            SendPreparationPreview file = new SendPreparationPreview(item, start + i);
            LinearLayout slot = a.column();
            card.addView(slot, new LinearLayout.LayoutParams(width, -2));
            file.label(a, slot, directory, null, false);
            boolean allowMedia = !directory && i < budget;
            a.readFile(() -> file.read(a, directory, allowMedia),
                    () -> current.getAsBoolean() && slot.getParent() == card, result -> {
                boolean bottom = a.scroll.getChildAt(0).getHeight() - a.scroll.getScrollY() - a.scroll.getHeight() < a.dp(80);
                slot.removeAllViews();
                boolean show = allowMedia && !file.unavailable && MediaPreview.supported(file.name);
                boolean compact = total - start > 1;
                View preview = show ? file.picture(a, width, compact, actions) : null;
                file.label(a, slot, directory, preview, compact);
                if (show && !compact && bottom) a.messageListUi.scrollToLatest();
            });
        }
        if (total - start > count) {
            TextView all = a.text("查看全部 " + (total - start) + " 个文件", 14, a.outgoingMeta());
            all.setMinHeight(a.dp(42));
            all.setGravity(Gravity.CENTER_VERTICAL);
            all.setOnClickListener(view -> showNames(a, item, start));
            card.addView(all);
        }
        return slots(item, budget);
    }

    private static void showNames(MainActivity a, Preparation item, int start) {
        LinearLayout list = a.column();
        Dialog dialog = a.sheet("本批文件", list, null, null);
        TextView next = a.text("显示更多文件", 14, a.BLUE);
        next.setGravity(Gravity.CENTER);
        next.setMinHeight(a.dp(48));
        list.addView(next);
        int[] offset = {start};
        next.setOnClickListener(v -> {
            next.setEnabled(false);
            int end = Math.min(offset[0] + 50, item.uris.size());
            a.readFile(() -> {
                StringBuilder text = new StringBuilder();
                for (int i = offset[0]; i < end; i++) {
                    SendPreparationPreview file = new SendPreparationPreview(item, i).read(a, false, false);
                    text.append(file.name).append('\n');
                }
                return text.toString();
            }, dialog::isShowing, text -> {
                list.addView(a.text(text, 15, a.INK), list.getChildCount() - 1);
                offset[0] = end;
                next.setEnabled(true);
                if (end == item.uris.size()) next.setVisibility(View.GONE);
            });
        });
        next.performClick();
    }

    private void label(MainActivity a, LinearLayout slot, boolean directory, View preview, boolean compact) {
        boolean media = preview != null && !compact;
        LinearLayout row = a.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(a.dp(media ? 30 : 54));
        if (media) slot.addView(preview);
        else if (preview != null) row.addView(preview);
        else {
            FileBadge badge = new FileBadge(a, name);
            int[] colors = FileBadge.kindColors(name, a.isDarkTheme());
            badge.bind(FileBadge.FILE, 0, colors[0], colors[1]);
            row.addView(badge, new LinearLayout.LayoutParams(a.dp(44), a.dp(44)));
        }
        LinearLayout info = media ? row : a.column();
        if (!media) {
            info.setPadding(a.dp(8), 0, 0, 0);
            row.addView(info, a.weight());
        }
        TextView title = a.text(name, media ? 12 : 15, a.INK);
        title.setTag("preparation-name");
        if (!media) title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        title.setOnClickListener(v -> a.sheet("文件名", a.text(name, 15, a.INK), null, null));
        if (media) info.addView(title, a.weight());
        else info.addView(title);
        String detail = directory ? "文件夹" : size >= 0 ? MainActivity.size(size) : "";
        if (unavailable) detail = "来源不可用，请重新选择";
        if (!detail.isEmpty()) info.addView(a.text(detail, 12, a.outgoingMeta()));
        slot.addView(row);
    }

    private View picture(MainActivity a, int width, boolean compact, Runnable actions) {
        int[] original = bounds == null ? new int[]{1600, 900} : bounds;
        int[] box = compact ? new int[]{a.dp(46), a.dp(46)}
                : ChatCardUi.mediaBox(original[0], original[1], width, a.dp(300), a.dp(148), a.dp(100),
                a.getResources().getDisplayMetrics().density);
        float r = a.dp(10);
        MediaPreview.Look look = new MediaPreview.Look(box[0], box[1], new float[]{r, r, r, r},
                a.PALE, a.MUTED, a.isDarkTheme() ? 0x24ffffff : 0x14000000);
        android.widget.FrameLayout frame = a.media.thumbnail(uri, name, look, () -> a.media.open(uri, name), actions);
        frame.getChildAt(0).setTag("preparation-image");
        return frame;
    }
}
