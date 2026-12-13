package com.suix.reader;

import java.util.Set;

final class TranslationQueue {
    static long waitForQuota(long now, long retryAt, String source, String target,
                             boolean otherProvider, boolean installedModel) {
        if (otherProvider || installedModel || !"en".equals(source) || !"zh".equals(target)) return 0;
        return retryAt > now ? retryAt : 0;
    }

    // One worker can own an Azure batch with several keys. Leave in-flight
    // batches alone on a viewport update, but prune requests not dispatched yet.
    static void reconcileVisibleQueue(Set<String> queued, Set<String> visible, Set<String> next) {
        queued.retainAll(next);
        visible.clear();
        visible.addAll(next);
    }

}
