package com.suix.reader;

/**
 * Gemini failedToApply 原因码与宽容窗口（reply 5）。
 * 宽容窗口取 40ms（「几十毫秒」中值附近）。
 */
final class ApplyFailure {
    static final long GRACE_MS = 40;

    enum Reason {
        NONE,
        LAYOUT_PENDING,
        POSITION_UNCERTAIN,
        ORIGINAL_NOT_VISIBLE,
        STALE_GEOMETRY_DISCARDED,
        CLIP_OBSTRUCTION,
        CLIP_LAYOUT_HEIGHT,
        MOUNTED_BUT_CLIPPED,
        NODE_SCROLLED_AWAY,
        NO_ANCHOR,
        OTHER
    }

    static boolean withinGrace(long firstUnusableAtMs, long nowMs) {
        return firstUnusableAtMs > 0 && nowMs >= firstUnusableAtMs
                && nowMs - firstUnusableAtMs < GRACE_MS;
    }

    /** LAYOUT_PENDING / POSITION_UNCERTAIN：延迟重试，不立刻记失败。 */
    static boolean shouldDefer(Reason reason) {
        return reason == Reason.LAYOUT_PENDING || reason == Reason.POSITION_UNCERTAIN;
    }

    /** 短暂不可见 / 几何过期：宽容期内保留待应用译文。 */
    static boolean keepPending(Reason reason, long firstUnusableAtMs, long nowMs) {
        if (reason == Reason.ORIGINAL_NOT_VISIBLE || reason == Reason.STALE_GEOMETRY_DISCARDED) {
            return withinGrace(firstUnusableAtMs, nowMs);
        }
        return shouldDefer(reason);
    }

    /** 「成功挂载但受裁剪」不算真正的 failedToApply。 */
    static boolean isTrueFailure(Reason reason) {
        return reason != Reason.NONE && reason != Reason.MOUNTED_BUT_CLIPPED;
    }
}
