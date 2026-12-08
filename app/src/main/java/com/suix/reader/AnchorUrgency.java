package com.suix.reader;

import java.util.LinkedHashMap;

final class AnchorUrgency<K> {
    private final LinkedHashMap<K, Long> waited = new LinkedHashMap<>();
    private static final long EXPIRES_MS = 120;
    private static final int CAPACITY = 8;
    void offer(K key, long at) {
        prune(at);
        if (waited.size() < CAPACITY) waited.putIfAbsent(key,at);
    }
    K take(long at) {
        prune(at);
        var it = waited.keySet().iterator();
        if (!it.hasNext()) return null;
        K first = it.next();
        it.remove();
        return first;
    }
    boolean hasWork(long at) { prune(at); return !waited.isEmpty(); }
    void clear() { waited.clear(); }
    private void prune(long at) { waited.values().removeIf(t -> at < t || at - t > EXPIRES_MS); }
}
