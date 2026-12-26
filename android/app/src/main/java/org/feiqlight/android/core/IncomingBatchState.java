package org.feiqlight.android.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** 双端共用的入站附件批次状态与传输终态迁移纯函数，零平台依赖。 */
public final class IncomingBatchState {
    public static final String CANCELED = "对方已取消发送";
    public static final String REFUSED = "已拒绝";
    public static final String SAVED = "已保存";
    public static final String DELETED = "本机文件已删除";
    public static final String IMPORTED = "已导入记录";
    public static final String CANCELED_MARKER = "[对方已取消发送]";
    public static final String REFUSED_MARKER = "[附件已拒绝]";
    private static final Pattern COMPLETE_SUMMARY = Pattern.compile("已接收 ([1-9][0-9]*) / \\1(?: · 本机已删除 [0-9]+)?");

    private IncomingBatchState() { }

    public static final class ItemInput {
        public final int id;
        public final String priorState;
        public final boolean savedOnDisk;
        public final boolean savedBefore;
        public final boolean receiving;
        public final boolean derived;

        public ItemInput(
                int id,
                String priorState,
                boolean savedOnDisk,
                boolean savedBefore,
                boolean receiving,
                boolean derived) {
            this.id = id;
            this.priorState = priorState;
            this.savedOnDisk = savedOnDisk;
            this.savedBefore = savedBefore;
            this.receiving = receiving;
            this.derived = derived;
        }
    }

    public static final class ItemOutcome {
        public final int id;
        public final String nextState;
        public final boolean changed;
        public final boolean newlyEnded;
        public final boolean restoredFromDeleted;
        public final boolean shouldDiscardPartial;
        public final boolean shouldWrite;

        ItemOutcome(
                int id,
                String nextState,
                boolean changed,
                boolean newlyEnded,
                boolean restoredFromDeleted,
                boolean shouldDiscardPartial,
                boolean shouldWrite) {
            this.id = id;
            this.nextState = nextState;
            this.changed = changed;
            this.newlyEnded = newlyEnded;
            this.restoredFromDeleted = restoredFromDeleted;
            this.shouldDiscardPartial = shouldDiscardPartial;
            this.shouldWrite = shouldWrite;
        }
    }

    public static final class BatchOutcome {
        public final List<ItemOutcome> items;
        public final String summaryState;
        public final boolean clearFiles;
        public final String clearMarker;
        public final boolean expiredNotice;
        public final int savedCount;
        public final int deletedCount;
        public final int refusedCount;
        public final int canceledCount;
        public final int pendingCount;

        BatchOutcome(
                List<ItemOutcome> items,
                String summaryState,
                boolean clearFiles,
                String clearMarker,
                boolean expiredNotice,
                int savedCount,
                int deletedCount,
                int refusedCount,
                int canceledCount,
                int pendingCount) {
            this.items = items;
            this.summaryState = summaryState;
            this.clearFiles = clearFiles;
            this.clearMarker = clearMarker;
            this.expiredNotice = expiredNotice;
            this.savedCount = savedCount;
            this.deletedCount = deletedCount;
            this.refusedCount = refusedCount;
            this.canceledCount = canceledCount;
            this.pendingCount = pendingCount;
        }
    }

    public static boolean wasStored(String state) {
        return SAVED.equals(state) || DELETED.equals(state) || "已接收".equals(state)
                || (state != null && COMPLETE_SUMMARY.matcher(state).matches());
    }

    public static boolean ended(String state) {
        return wasStored(state) || CANCELED.equals(state) || REFUSED.equals(state);
    }

    public static boolean blockedReceive(String state) {
        return REFUSED.equals(state) || CANCELED.equals(state) || IMPORTED.equals(state);
    }

    public static boolean outgoingTerminal(String state) {
        return "对方已校验保存".equals(state)
                || "已取消发送".equals(state)
                || "对方已拒绝".equals(state)
                || "原附件已改变".equals(state);
    }

    public static boolean canTransitionTransfer(boolean outgoing, String prior, String next) {
        if (prior == null || Objects.equals(prior, next)) return true;
        if (IMPORTED.equals(prior)) return false;
        if (outgoing) return !outgoingTerminal(prior);
        if (CANCELED.equals(prior) || REFUSED.equals(prior)) return wasStored(next);
        if (wasStored(prior)) {
            return wasStored(next)
                    || "排队中".equals(next)
                    || TransferStage.connecting(next);
        }
        return true;
    }

    public static String resolveIncomingState(String savedState, boolean canceled, String messageState) {
        if (IMPORTED.equals(messageState)) return IMPORTED;
        if (savedState != null && (ended(savedState) || IMPORTED.equals(savedState))) return savedState;
        if (canceled) return CANCELED;
        if (CANCELED.equals(messageState) || REFUSED.equals(messageState)) return messageState;
        return savedState != null ? savedState : wasStored(messageState) ? messageState : null;
    }

    public static String formatBatchSummary(int total, int saved, int deleted, int refused, int canceled) {
        if (total > 0 && saved == total) return SAVED;
        return "已接收 " + (saved + deleted) + " / " + total
                + (deleted == 0 ? "" : " · 本机已删除 " + deleted)
                + (refused == 0 ? "" : " · 已拒绝 " + refused)
                + (canceled == 0 ? "" : " · 对方已取消发送 " + canceled);
    }

    public static BatchOutcome apply(
            String messageState, String actionState, Integer selectedFileId, List<ItemInput> rawItems) {
        List<ItemInput> unique = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (ItemInput item : rawItems) {
            if (seen.add(item.id)) unique.add(item);
        }
        if (IMPORTED.equals(messageState) || unique.isEmpty()) {
            List<ItemOutcome> unchanged = new ArrayList<>(unique.size());
            for (ItemInput item : unique) {
                unchanged.add(new ItemOutcome(item.id, item.priorState, false, false, false, false, false));
            }
            return new BatchOutcome(unchanged, messageState, false, null, false, 0, 0, 0, 0, unique.size());
        }
        boolean messageWasStored = wasStored(messageState);
        int saved = 0, deleted = 0, refused = 0, canceled = 0, pending = 0;
        boolean active = false, restoredAny = false, newlyEndedAny = false, selectedCanceled = false;
        List<ItemOutcome> outcomes = new ArrayList<>(unique.size());
        for (ItemInput item : unique) {
            boolean selected = selectedFileId == null || item.id == selectedFileId;
            active |= item.receiving;
            String prior = item.priorState;
            String next = prior;
            boolean itemRestored = false;
            boolean itemNewlyEnded = false;
            boolean canUpdate = !IMPORTED.equals(prior) && (selected || item.derived);
            if (!IMPORTED.equals(prior) && item.savedOnDisk) {
                next = SAVED;
            } else if (canUpdate && item.savedBefore) {
                next = DELETED;
                if (selected && !wasStored(prior)) itemRestored = true;
            } else if (canUpdate && messageWasStored && (!ended(prior) || (item.derived && wasStored(prior)))) {
                next = DELETED;
            } else if (canUpdate && selected && !ended(prior)) {
                next = actionState;
                itemNewlyEnded = true;
            }
            if (selected && item.derived && actionState.equals(next)) itemNewlyEnded = true;
            restoredAny |= itemRestored;
            newlyEndedAny |= itemNewlyEnded;
            selectedCanceled |= selected && CANCELED.equals(next);
            if (DELETED.equals(next)) deleted++;
            else if (wasStored(next)) saved++;
            else if (REFUSED.equals(next)) refused++;
            else if (CANCELED.equals(next)) canceled++;
            else pending++;
            boolean changed = !Objects.equals(next, prior);
            boolean shouldDiscard = selected && !item.receiving
                    && (actionState.equals(next) || (DELETED.equals(next) && item.savedBefore));
            boolean shouldWrite = canUpdate && next != null && (item.derived || changed);
            outcomes.add(new ItemOutcome(
                    item.id, next, changed, itemNewlyEnded, itemRestored, shouldDiscard, shouldWrite));
        }
        int total = unique.size();
        String summary = messageState;
        boolean clearFiles = false;
        String clearMarker = null;
        if (saved + deleted + refused + canceled == total && refused + canceled > 0) {
            if (refused == total || canceled == total) {
                summary = refused == total ? REFUSED : CANCELED;
                if (selectedFileId == null && !active && newlyEndedAny) {
                    clearFiles = true;
                    clearMarker = refused == total ? REFUSED_MARKER : CANCELED_MARKER;
                }
            } else {
                summary = formatBatchSummary(total, saved, deleted, refused, canceled);
            }
        }
        if (saved + deleted == total
                && (CANCELED.equals(messageState) || REFUSED.equals(messageState)
                        || (messageState != null && messageState.startsWith("已接收 ")))) {
            summary = formatBatchSummary(total, saved, deleted, 0, 0);
        }
        boolean expiredNotice = restoredAny && !REFUSED.equals(actionState) && !selectedCanceled;
        return new BatchOutcome(
                outcomes, summary, clearFiles, clearMarker, expiredNotice,
                saved, deleted, refused, canceled, pending);
    }
}
