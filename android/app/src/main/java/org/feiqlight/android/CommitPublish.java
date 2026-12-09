package org.feiqlight.android;

import android.database.sqlite.SQLiteException;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 统一 Android「先串行持久化提交，再发布内存/界面与收尾」执行器，杜绝写失败提前发布。 */
final class CommitPublish {
    interface ThrowingAction {
        void run(long epoch) throws IOException;
    }

    private CommitPublish() { }

    static <T> void commitBlocking(
            ChatService service, long epoch, Supplier<T> persist, Consumer<T> afterCommit) {
        CompletableFuture<Void> committed = new CompletableFuture<>();
        boolean queued = service.queue(() -> {
            T result;
            try {
                if (!service.currentConnection(epoch)) {
                    throw new IllegalStateException("消息所属连接已结束");
                }
                result = persist.get();
            } catch (RuntimeException error) {
                committed.completeExceptionally(error);
                throw error;
            } catch (Error fatal) {
                // 由等待回执的调用线程接管原始错误，避免 IO 线程退出后无人完成 future。
                committed.completeExceptionally(fatal);
                return;
            }
            committed.complete(null);
            if (afterCommit != null) afterCommit.accept(result);
        });
        if (!queued) throw new IllegalStateException("消息接收服务已停止");
        try {
            committed.get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("消息保存被中断", error);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof Error) throw (Error)error.getCause();
            throw new IllegalStateException("消息保存未完成", error.getCause());
        }
    }

    static void commitAsync(
            ChatService service,
            ThrowingAction persist,
            Runnable onMainCommitted,
            Runnable onFinallyMain) {
        long epoch = service.receiveEpoch();
        boolean queued = service.queue(() -> {
            boolean committed = false;
            try {
                if (!service.receiveCurrent(epoch)) return;
                persist.run(epoch);
                committed = true;
            } catch (IOException | SQLiteException error) {
                service.fail(error);
            } finally {
                boolean publish = committed;
                service.main.post(() -> {
                    try {
                        if (publish && service.receiveCurrent(epoch) && onMainCommitted != null) {
                            onMainCommitted.run();
                        }
                    } finally {
                        if (onFinallyMain != null) onFinallyMain.run();
                    }
                });
            }
        });
        if (!queued && onFinallyMain != null) {
            service.main.post(onFinallyMain);
        }
    }
}
