package org.feiqlight.android;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.feiqlight.android.core.LanNode;

/** 负责会话分页、历史搜索、分类浏览与全局搜索的异步查询调度。 */
final class HistoryQueryCoordinator {
    private final ChatService service;

    HistoryQueryCoordinator(ChatService service) {
        this.service = service;
    }

    private Map<String, ChatService.FileProgress> progressSnapshot() {
        Map<String, ChatService.FileProgress> snapshot = new HashMap<>(service.fileProgress);
        snapshot.putAll(service.replayProgress);
        return snapshot;
    }

    void chatPage(
            String peer, LanNode.Message anchor, BooleanSupplier current,
            Consumer<ChatService.ChatPage> result, Consumer<String> error) {
        Map<String, ChatService.FileProgress> before = progressSnapshot();
        service.queue(() -> {
            if (!current.getAsBoolean()) return;
            try {
                List<LanNode.Message> rows = anchor == null
                        ? service.store.history(peer)
                        : service.store.historyAround(peer, anchor);
                ChatService.ChatPage page = service.resolveChatPage(peer, rows, before, current);
                service.main.post(() -> {
                    if (!service.stopped && current.getAsBoolean()) result.accept(page);
                });
            } catch (RuntimeException failure) {
                service.main.post(() -> {
                    if (!service.stopped && current.getAsBoolean()) {
                        error.accept("读取聊天记录失败：" + failure.getMessage());
                    }
                });
            }
        });
    }

    void searchHistory(
            String peer, String query, int number, ChatStore.HistoryIndex index,
            BooleanSupplier current, Consumer<ChatStore.HistoryPage> result,
            Consumer<String> error, int category) {
        if (service.stopped) return;
        service.archive.execute(() -> {
            if (!current.getAsBoolean() || service.stopped) return;
            try (ChatStore reader = new ChatStore(service)) {
                ChatStore.HistoryPage page = reader.search(
                        peer, query, number, index, () -> !service.stopped && current.getAsBoolean(), category);
                service.main.post(() -> {
                    if (!service.stopped && current.getAsBoolean()) result.accept(page);
                });
            } catch (RuntimeException failure) {
                service.main.post(() -> {
                    if (!service.stopped && current.getAsBoolean()) {
                        error.accept("读取聊天记录失败：" + failure.getMessage());
                    }
                });
            }
        });
    }

    void browseHistory(
            String peer, int category, int page, BooleanSupplier current,
            Consumer<ChatService.BrowsePage> ready, Consumer<String> error, String query) {
        Map<String, ChatService.FileProgress> progress = progressSnapshot();
        service.archive.execute(() -> {
            if (service.stopped || !current.getAsBoolean()) return;
            try (ChatStore reader = new ChatStore(service)) {
                ChatStore.HistoryPage found = reader.search(peer, query, page, null, current, category);
                if (service.stopped || !current.getAsBoolean()) return;
                ChatService.ChatPage snapshot = category == 3
                        ? new ChatService.ChatPage(found.rows, progress)
                        : service.chatPages.resolve(reader, service.storage, peer, found.rows, progress, current, false);
                service.main.post(() -> {
                    if (!service.stopped && current.getAsBoolean()) {
                        ready.accept(new ChatService.BrowsePage(found, snapshot));
                    }
                });
            } catch (RuntimeException failure) {
                service.main.post(() -> {
                    if (current.getAsBoolean()) error.accept("读取分类失败：" + failure.getMessage());
                });
            }
        });
    }

    void searchGlobal(
            String query, BooleanSupplier current,
            Consumer<List<ChatStore.GlobalMatch>> ready, Consumer<String> error) {
        if (service.stopped) return;
        service.archive.execute(() -> {
            try (ChatStore reader = new ChatStore(service)) {
                if (service.stopped || !current.getAsBoolean()) return;
                List<ChatStore.GlobalMatch> rows = reader.searchGlobal(query, current);
                service.main.post(() -> {
                    if (!service.stopped && current.getAsBoolean()) ready.accept(rows);
                });
            } catch (RuntimeException failure) {
                service.main.post(() -> {
                    if (current.getAsBoolean()) error.accept("搜索失败：" + failure.getMessage());
                });
            }
        });
    }
}
