package org.feiqlight.android;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Looper;
import android.widget.FrameLayout;
import java.io.File;
import java.io.FileOutputStream;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class MediaPreviewRegressionTest {
    @Test public void highDensityScreenshotKeepsPixelsNeededByChatPreview() throws Exception {
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup().visible()) {
            Activity activity = controller.get();
            File file = picture(activity, 1080, 2400);
            Bitmap preview = thumbnail(activity, file, 432, 960);
            try {
                assertTrue("宽度被固定 480 最大边过度采样", preview.getWidth() >= 432);
                assertTrue("截图又被放大填入高密度预览框", preview.getHeight() >= 960);
                assertTrue((long) preview.getWidth() * preview.getHeight() <= 1048576);
            } finally {
                preview.recycle();
            }
        }
    }

    @Test public void extremePortraitUsesReadableBoundedCenterCrop() throws Exception {
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup().visible()) {
            Activity activity = controller.get();
            Bitmap preview = thumbnail(activity, picture(activity, 120, 20000), 240, 400);
            try {
                assertEquals("长图不能为缩小整条长边而丢掉横向细节", 120, preview.getWidth());
                // Robolectric 区域解码只生成空白位图；真实像素由设备用例验证。
                assertEquals(200, preview.getHeight());
            } finally {
                preview.recycle();
            }
        }
    }

    @Test public void originalEdgeEntryKeepsItsExistingSizeContract() throws Exception {
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            Bitmap preview = MediaPreview.image(activity, Uri.fromFile(picture(activity, 1600, 1200)), 480);
            try {
                assertTrue(preview.getWidth() <= 480 && preview.getHeight() <= 480);
            } finally {
                preview.recycle();
            }
        }
    }

    @Test public void visiblePreviewsResumeWithoutScrollingAndSurviveRowMoves() throws Exception {
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup().visible()) {
            Activity activity = controller.get();
            FrameLayout root = new FrameLayout(activity);
            activity.setContentView(root);
            MediaPreview media = new MediaPreview(activity);
            ThreadPoolExecutor worker = (ThreadPoolExecutor) UiTestSupport.field(media, "worker");
            CountDownLatch release = new CountDownLatch(1);
            try {
                Uri source = Uri.fromFile(picture(activity, 32, 32));
                MediaPreview.Look look = new MediaPreview.Look(32, 32, new float[4], Color.BLACK, Color.WHITE, 0);
                Set<MediaPreview.Thumbnail> visible = new LinkedHashSet<>();
                for (int i = 0; i < 36; i++) {
                    MediaPreview.Thumbnail frame = media.chatThumbnail(source, i + ".png", look, () -> { }, () -> { });
                    frame.setPictureTag(i);
                    root.addView(frame);
                    visible.add(frame);
                }
                // 占住唯一的解码线程，使同屏请求稳定超过队列余量。
                worker.submit(() -> release.await(10, TimeUnit.SECONDS));
                worker.setRejectedExecutionHandler((task, executor) -> fail("聊天预览提交超过了队列余量"));
                media.showInChat(visible);
                MediaPreview.Thumbnail first = visible.iterator().next();
                visible.remove(first);
                media.showInChat(visible);
                release.countDown();
                for (int batch = 0; batch < 2; batch++) {
                    worker.submit(() -> { }).get(10, TimeUnit.SECONDS);
                    shadowOf(Looper.getMainLooper()).idle();
                }
                for (int i = 0; i < 36; i++) {
                    MediaPreview.Picture image = root.findViewWithTag(i);
                    if (i == 0) assertNull("离屏任务仍占用解码队列", displayedBitmap(image));
                    else assertNotNull("队列空闲后没有自动补派第 " + i + " 张图片", displayedBitmap(image));
                }

                MediaPreview.Picture picture = root.findViewWithTag(35);
                MediaPreview.Thumbnail moving = (MediaPreview.Thumbnail) picture.getParent();
                Bitmap decoded = displayedBitmap(picture);
                root.removeView(moving);
                root.addView(moving, 0);
                shadowOf(Looper.getMainLooper()).idle();
                assertSame("同步重挂清空了原预览", decoded, displayedBitmap(picture));
                root.removeView(moving);
                shadowOf(Looper.getMainLooper()).idle();
                assertNull("离页后仍持有图片", displayedBitmap(picture));
            } finally {
                release.countDown();
                media.close();
            }
            assertTrue(((Set<?>) UiTestSupport.field(media, "recent")).isEmpty());
            assertTrue(((Set<?>) UiTestSupport.field(media, "pending")).isEmpty());
        }
    }

    private static Bitmap displayedBitmap(MediaPreview.Picture picture) {
        // ImageView 会复用 BitmapDrawable，释放和重挂都要直接核对里面的位图。
        BitmapDrawable drawable = (BitmapDrawable) picture.getDrawable();
        return drawable == null ? null : drawable.getBitmap();
    }

    private static File picture(Activity activity, int width, int height) throws Exception {
        File file = new File(activity.getCacheDir(), "preview-" + width + "-" + height + ".png");
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Color.RED);
            Paint paint = new Paint();
            paint.setColor(Color.GREEN);
            canvas.drawRect(0, height / 4f, width, height * 3f / 4, paint);
            try (FileOutputStream output = new FileOutputStream(file)) {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output));
            }
        } finally {
            bitmap.recycle();
        }
        return file;
    }

    private static Bitmap thumbnail(Activity activity, File file, int width, int height) throws Exception {
        MediaPreview media = new MediaPreview(activity);
        FrameLayout frame = media.thumbnail(Uri.fromFile(file), "中文 English 长截图.png",
                new MediaPreview.Look(width, height, new float[4], Color.BLACK, Color.WHITE, 0),
                () -> { }, () -> { });
        activity.setContentView(frame);
        frame.layout(0, 0, width, height);
        try {
            ThreadPoolExecutor worker = (ThreadPoolExecutor) UiTestSupport.field(media, "worker");
            worker.submit(() -> { }).get(10, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
            MediaPreview.Picture picture = (MediaPreview.Picture) frame.getChildAt(0);
            Bitmap bitmap = displayedBitmap(picture);
            assertNotNull("实际缩略图没有解码完成", bitmap);
            Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, false);
            MediaPreview.releaseThumbnail(frame);
            return copy;
        } finally {
            media.close();
        }
    }
}
