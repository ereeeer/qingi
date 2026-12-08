package com.suix.reader;

import java.util.Set;

final class TranslationQueue {
    // One worker can own an Azure batch with several keys. Leave in-flight
    // batches alone on a viewport update, but prune requests not dispatched yet.
    static void reconcileVisibleQueue(Set<String> queued, Set<String> visible, Set<String> next) {
        queued.retainAll(next);
        visible.clear();
        visible.addAll(next);
    }

}
