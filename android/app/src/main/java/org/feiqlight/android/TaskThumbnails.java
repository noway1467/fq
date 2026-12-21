package org.feiqlight.android;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import java.io.IOException;
import java.io.InputStream;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** 只向共享解码线程提交一个请求，其余候选随 ListView 当前可见行重算。 */
final class TaskThumbnails {
    private static final int RECENT = 24;
    private static final long RETRY_MS = 10_000;
    private final MainActivity host;
    private final TaskAdapter adapter;
    private final int edge;
    private final Map<String, Entry> recent = new LinkedHashMap<>(RECENT, .75f, true);
    private final Runnable update = this::showVisible;
    private boolean scheduled;
    private Request running;

    TaskThumbnails(MainActivity host, TaskAdapter adapter) {
        this.host = host;
        this.adapter = adapter;
        edge = host.dp(38);
        adapter.rows.setRecyclerListener(row -> icon(row).clear());
    }

    private static final class Entry {
        final Bitmap bitmap;
        final long checked = SystemClock.uptimeMillis();

        Entry(Bitmap bitmap) { this.bitmap = bitmap; }
    }

    static String origin(MainActivity host, ChatStore.FileTask item) {
        if (!item.message.outgoing) {
            Uri uri = host.taskUri(item);
            return uri == null ? null : uri.toString();
        }
        if (item.sourceState == ReceivedStorage.SourceState.MISSING
                || item.sourceState == ReceivedStorage.SourceState.UNAVAILABLE) return null;
        // 索引的 ordinal 在删除同批附件后可能有空洞，按当前消息的文件顺序匹配来源。
        if (item.message.localPaths.size() != item.message.files.size()) return null;
        int index = item.message.files.indexOf(item.file);
        return index < 0 ? null : item.message.localPaths.get(index);
    }

    final class Icon extends MediaPreview.Picture {
        private final FileBadge.TileDrawable badge = new FileBadge.TileDrawable(edge);
        private String key;
        private Bitmap displayed;
        private ChatStore.FileTask task;
        private String source;
        private boolean video;

        Icon(MediaPreview.Look look) {
            super(host, look);
            setTag("task-icon");
            setImageDrawable(badge);
        }

        void bind(ChatStore.FileTask item, String state, int percent) {
            boolean dim = MainActivity.taskEnded(state) && !MainActivity.taskComplete(state);
            int progress = MainActivity.taskActive(state) ? Math.max(0, percent) : -1;
            badge.bind(item.file.name, host.isDarkTheme(), dim, host.PALE, host.MUTED, progress);
            progress(progress);
            if (!MediaPreview.supported(item.file.name) || !item.message.outgoing && !MainActivity.taskComplete(state)) {
                clear();
                return;
            }
            String origin = origin(host, item);
            if (origin == null) {
                clear();
                return;
            }
            source = origin;
            key = TaskPageQuery.taskKey(item) + '\0' + item.file.name + '\0' + item.file.size + '\0' + origin;
            task = item;
            video = MediaPreview.video(item.file.name);
            Entry entry = recent.get(key);
            show(entry == null ? null : entry.bitmap);
            schedule();
        }

        void clear() {
            task = null;
            source = null;
            key = null;
            show(null);
        }

        private void show(Bitmap bitmap) {
            if (displayed == bitmap) return;
            displayed = bitmap;
            setImageBitmap(bitmap);
            if (bitmap == null) setImageDrawable(badge);
            play(bitmap != null && video ? "" : null);
        }

        @Override protected void onDraw(Canvas canvas) {
            if (displayed != null) super.onDraw(canvas);
            else {
                badge.setBounds(0, 0, getWidth(), getHeight());
                badge.draw(canvas);
            }
        }
    }

    Icon createIcon() {
        float r = host.dp(6);
        return new Icon(new MediaPreview.Look(edge, edge, new float[]{r, r, r, r}, host.PALE, host.MUTED, host.LINE));
    }

    private Icon icon(View row) { return row.findViewWithTag("task-icon"); }

    void schedule() {
        if (scheduled || !host.resumed || host.taskAdapter != adapter || !adapter.dialog.isShowing()) return;
        scheduled = true;
        adapter.rows.post(update);
    }

    private void showVisible() {
        scheduled = false;
        if (!host.resumed || host.taskAdapter != adapter || !adapter.dialog.isShowing() || host.isDestroyed()) return;
        Set<String> visible = new LinkedHashSet<>();
        Icon next = null;
        long now = SystemClock.uptimeMillis();
        for (int i = 0; i < adapter.rows.getChildCount(); i++) {
            View row = adapter.rows.getChildAt(i);
            Icon icon = icon(row);
            if (icon.key == null || row.getBottom() <= 0 || row.getTop() >= adapter.rows.getHeight()) continue;
            visible.add(icon.key);
            Entry entry = recent.get(icon.key);
            if (entry != null) icon.show(entry.bitmap);
            if (next == null && (entry == null || now - entry.checked >= RETRY_MS)) next = icon;
        }
        // 同屏可能超过近期缓存预算。离屏才淘汰，滚回时随时可重载。
        Iterator<String> keys = recent.keySet().iterator();
        while (recent.size() > RECENT && keys.hasNext()) {
            if (!visible.contains(keys.next())) keys.remove();
        }
        if (running != null && !visible.contains(running.key) && host.media.cancelTaskPreview(running)) running = null;
        if (running != null || next == null || adapter.scrolling) return;
        Request request = new Request(next, recent.get(next.key));
        if (host.media.submitTaskPreview(request)) running = request;
        else {
            scheduled = true;
            adapter.rows.postDelayed(update, 100);
        }
    }

    void stop() {
        adapter.rows.removeCallbacks(update);
        scheduled = false;
        if (running != null) host.media.cancelTaskPreview(running);
        running = null;
        recent.clear();
        for (int i = 0; i < adapter.rows.getChildCount(); i++) icon(adapter.rows.getChildAt(i)).show(null);
    }

    private final class Request implements Runnable {
        final String key;
        final ChatStore.FileTask task;
        final String origin;
        final boolean video;
        final Bitmap cached;

        Request(Icon icon, Entry previous) {
            key = icon.key;
            task = icon.task;
            origin = icon.source;
            video = icon.video;
            cached = previous == null ? null : previous.bitmap;
        }

        @Override public void run() {
            Bitmap bitmap = null;
            try {
                Uri source = task.message.outgoing
                        ? host.receivedStorage.outgoingUri(task.message, task.message.files.indexOf(task.file))
                        : Uri.parse(origin);
                if (source != null) bitmap = cached == null ? decode(source) : checkReadable(source);
            } catch (IOException | RuntimeException | OutOfMemoryError unavailable) {
                // 授权、文件和系统编解码器都可能失效，保留格式图标并允许后续重试。
            }
            Entry entry = new Entry(bitmap);
            host.runOnUiThread(() -> {
                if (running != this) {
                    if (entry.bitmap != null && entry.bitmap != cached) entry.bitmap.recycle();
                    return;
                }
                running = null;
                recent.put(key, entry);
                schedule();
            });
        }

        // 已解码的附件仍可能被系统清理或撤销授权。复核只打开来源，避免反复提取视频帧。
        private Bitmap checkReadable(Uri source) throws IOException {
            try (InputStream input = host.getContentResolver().openInputStream(source)) {
                return input == null ? null : cached;
            }
        }

        private Bitmap decode(Uri source) throws IOException {
            if (!video) return MediaPreview.image(host, source, edge, edge);
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(host, source);
                return MediaPreview.videoThumbnail(retriever, edge, edge);
            } finally {
                retriever.release();
            }
        }
    }
}
