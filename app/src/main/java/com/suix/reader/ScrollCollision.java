package com.suix.reader;

final class ScrollCollision {
    static boolean withhold(int al, int at, int ar, int ab, int bl, int bt, int br, int bb,
                            long placementAt, long verifiedNeighborAt, long now) {
        if (!ScrollFollow.current(verifiedNeighborAt, now, DirectPlacement.LIVE_MS)
                || placementAt == Long.MAX_VALUE || verifiedNeighborAt - placementAt < 8_000_000L)
            return false;
        long width = (long)Math.min(ar,br) - Math.max(al,bl);
        long height = (long)Math.min(ab,bb) - Math.max(at,bt);
        long minWidth = Math.min((long)ar-al,(long)br-bl);
        long minHeight = Math.min((long)ab-at,(long)bb-bt);
        // Neighboring text with slight glyph overhang is fine. A big collision
        // between two distinct same-column rows usually means one is stale.
        return minWidth > 0 && minHeight > 0 && width * 4 >= minWidth * 3
                && height >= 24 && height * 4 >= minHeight;
    }
}
