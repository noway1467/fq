package org.feiqlight.android;

import java.io.File;
import java.util.*;

/** 文件任务的来源、筛选和页边界。后台查询和前台刷新使用同一匹配规则。 */
final class TaskPageQuery {
    static final int SIZE = 50;

    static String taskKey(ChatStore.FileTask item) {
        if (item.guestFile != null) return guestKey(item.guestFile);
        return ChatService.fileKey(item.peer, item.message.number, item.file.id, item.message.outgoing);
    }

    static String guestKey(File file) { return "guest:" + file.getAbsolutePath(); }

    static final class Key implements Comparable<Key> {
        final long time, packet, messageId;
        final int ordinal;
        final String peer, guest;
        Key(ChatStore.FileTask task) {
            time = task.message.time; packet = task.message.number; messageId = task.messageId;
            peer = task.peer; ordinal = task.ordinal; guest = task.guestFile == null ? "" : task.guestFile.getName();
        }
        public int compareTo(Key other) {
            int order = Long.compare(other.time, time);
            if (order == 0) order = Long.compare(other.packet, packet);
            if (order == 0) order = peer.compareTo(other.peer);
            if (order == 0) order = Long.compare(other.messageId, messageId);
            if (order == 0) order = Integer.compare(ordinal, other.ordinal);
            return order == 0 ? guest.compareTo(other.guest) : order;
        }
    }
    static final Comparator<ChatStore.FileTask> ORDER = Comparator.comparing(Key::new);
    final String source, search;
    final int filter, page;
    final Key after;
    final Set<String> chosen;
    private final boolean checkOriginals;

    TaskPageQuery(String source, String search, int filter, int page) {
        this(source, search, filter, page, null);
    }
    TaskPageQuery(String source, String search, int filter, int page, Key after) {
        this(source, search, filter, page, after, Collections.emptySet());
    }

    TaskPageQuery(String source, String search, int filter, int page, Key after, Set<String> chosen) {
        this(source, search, filter, page, after, chosen, false);
    }

    TaskPageQuery(TaskPageQuery scope, Set<String> records) {
        this(scope.source, scope.search, scope.filter, 0, null, records, true);
    }

    private TaskPageQuery(String source, String search, int filter, int page, Key after, Set<String> chosen,
            boolean checkOriginals) {
        this.source = source;
        this.checkOriginals = checkOriginals;
        this.search = search.trim().toLowerCase(Locale.ROOT);
        this.filter = filter;
        this.page = page;
        this.after = after;
        this.chosen = chosen;
    }

    boolean same(TaskPageQuery other) {
        return sameFilter(other) && page == other.page && after == other.after;
    }

    boolean sameFilter(TaskPageQuery other) {
        return filter == other.filter && source.equals(other.source) && search.equals(other.search);
    }

    boolean matchesText(ChatStore.FileTask task, String displayName) {
        return search.isEmpty() || (task.file.name + " " + displayName).toLowerCase(Locale.ROOT).contains(search);
    }

    boolean matchesState(String state) {
        switch (filter) {
            case 1: return TransferTasksUi.taskActive(state);
            case 2: return !TransferTasksUi.taskActive(state) && !TransferTasksUi.taskEnded(state);
            case 3: return TransferTasksUi.taskComplete(state);
            default: return true;
        }
    }

    static final class Page {
        final List<ChatStore.FileTask> rows = new ArrayList<>();
        final List<ChatStore.FileTask> storageChanges = new ArrayList<>();
        final Set<String> otherPageFailures = new HashSet<>();
        final Map<String, Long> sources;
        List<TaskSource> orderedSources;
        int number;
        boolean more;
        Page(Map<String, Long> sources, int number) { this.sources = sources; this.number = number; }
    }

    Page read(ChatService service, ChatStore reader, List<ChatStore.FileTask> guests, Map<String, String> names,
            Map<String, ChatService.FileProgress> progress, boolean all) {
        Page result = new Page(chosen.isEmpty() ? reader.taskIndex.sources() : new HashMap<>(), page);
        for (ChatStore.FileTask guest : guests) result.sources.merge("guest", guest.message.time, Math::max);
        String peer = source.startsWith("peer:") ? source.substring(5) : null;
        if (peer != null) guests.clear();
        guests.sort(ORDER);
        // 搜索允许跨越文件名与设备名之间的空格；先用首词缩小数据库范围，再精确匹配完整输入。
        String word = search.split(" ", 2)[0];
        List<String> matchingPeers = new ArrayList<>();
        if (!word.isEmpty()) for (String id : result.sources.keySet()) {
            if (!id.startsWith("peer:")) continue;
            String owner = id.substring(5);
            String rawOwner = names.getOrDefault(owner, "已移除的设备");
            String localOwner = names.containsKey(owner) ? rawOwner : I18n.t("已移除的设备");
            if ((peer == null || peer.equals(owner))
                    && (rawOwner.toLowerCase(Locale.ROOT).contains(word)
                        || localOwner.toLowerCase(Locale.ROOT).contains(word)))
                matchingPeers.add(owner);
        }
        Key cursor = all ? null : after;
        int next = 0, guest = 0;
        while (cursor != null && guest < guests.size() && new Key(guests.get(guest)).compareTo(cursor) <= 0) guest++;
        boolean dbDone = "guest".equals(source);
        List<ChatStore.FileTask> batch = Collections.emptyList();
        if (!dbDone && !chosen.isEmpty()) {
            batch = reader.taskIndex.selected(chosen);
            if (peer != null) batch.removeIf(item -> !peer.equals(item.peer));
            batch.sort(ORDER);
            dbDone = true;
        }
        while (!service.stopped) {
            if (next == batch.size() && !dbDone) {
                batch = reader.taskIndex.searchPage(peer, cursor, SIZE + 1, word, matchingPeers);
                if (!batch.isEmpty()) cursor = new Key(batch.get(batch.size() - 1));
                next = 0;
                dbDone = batch.size() < SIZE + 1;
            }
            ChatStore.FileTask task = next < batch.size() ? batch.get(next) : null;
            if (guest < guests.size() && (task == null || ORDER.compare(guests.get(guest), task) < 0)) task = guests.get(guest++);
            else if (task != null) next++;
            else break;
            String rawName = task.guestFile == null ? names.getOrDefault(task.peer, "已移除的设备") : "浏览器访客";
            String localName = task.guestFile != null ? I18n.t("浏览器访客")
                    : names.containsKey(task.peer) ? rawName : I18n.t("已移除的设备");
            if (!matchesText(task, localName) && !matchesText(task, rawName)) continue;
            if (filter != 0) {
                inspectStorage(service, task, result, progress);
                String key = ChatService.fileKey(task.peer, task.message.number, task.file.id, task.message.outgoing);
                if (!matchesState(TransferTasksUi.taskState(task, TransferTasksUi.taskProgress(task, progress.get(key))))) continue;
            }
            if (!all && result.rows.size() == SIZE) { result.more = true; break; }
            if (filter == 0) inspectStorage(service, task, result, progress);
            // 只为当前页和删除记录选中的附件查原件，暂停、继续等批量操作无需访问发送目录。
            if ((!all || checkOriginals) && task.message.outgoing
                    && task.message.localPaths.size() == task.message.files.size()) {
                int index = task.message.files.indexOf(task.file);
                String key = taskKey(task);
                ChatService.FileProgress current = TransferTasksUi.taskProgress(task, progress.get(key));
                if (index >= 0 && !task.message.localPaths.get(index).isEmpty()
                        && current != null && "对方已校验保存".equals(current.state)) {
                    task.sourceState = service.storage.outgoingState(task.message, index);
                }
            }
            result.rows.add(task);
        }
        if (result.rows.isEmpty()) result.number = Math.max(0, page - 1);
        if (!all && (page > 0 || result.more) && !"guest".equals(source) && (filter == 0 || filter == 2)) {
            Set<String> candidates = reader.taskIndex.retryCandidates(peer, progress);
            for (ChatStore.FileTask visible : result.rows) candidates.remove(taskKey(visible));
            if (!candidates.isEmpty()) {
                TaskPageQuery remaining = new TaskPageQuery(source, search, filter, 0, null, candidates);
                Page others = remaining.read(service, reader, new ArrayList<>(), names, progress, true);
                for (ChatStore.FileTask item : others.rows) {
                    ChatService.FileProgress sample = TransferTasksUi.taskProgress(item, progress.get(taskKey(item)));
                    String key = TransferBatchActions.failedKey(item, sample);
                    if (key != null) result.otherPageFailures.add(key);
                }
            }
        }
        return result;
    }

    private static void inspectStorage(ChatService service, ChatStore.FileTask task, Page page,
            Map<String, ChatService.FileProgress> progress) {
        if (task.message.outgoing) return;
        File local = task.guestFile != null ? task.guestFile : service.receivedFile(task.peer, task.message.number, task.file);
        task.openUri = service.storage.readableUri(local, task.file.name);
        task.stored = task.openUri != null;
        task.unavailable = !task.stored && service.storage.saved(local) != null;
        if (task.guestFile != null) return;
        ChatService.FileProgress live = progress.get(taskKey(task));
        if (live != null && "已保存".equals(live.state)) task.checkedSave = live;
        if (task.unavailable) return;
        ChatService.FileProgress previous = TransferTasksUi.taskProgress(task, live);
        String state = previous != null ? previous.state : task.message.state;
        // 即使这一项因磁盘变化离开筛选，也须把订正带回主线程；普通未变项不额外保留。
        if (ChatService.wasStored(state) && task.stored == "本机文件已删除".equals(state))
            page.storageChanges.add(task);
    }
}
