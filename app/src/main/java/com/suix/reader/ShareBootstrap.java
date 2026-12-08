package com.suix.reader;

/** Small reference windows, no reuse across sessions or foreground windows. */
final class ShareBootstrap {
    static boolean due(long last, long now) {
        return last == 0 || now >= last && now - last >= 420;
    }
    static boolean sameTarget(long share, long currentShare, int epoch, int currentEpoch, int id, int currentId) {
        return share == currentShare && epoch == currentEpoch && id >= 0 && id == currentId;
    }
    static boolean bufferCompatible(long snapshotAt, long frameAt, long now) {
        return ScrollFollow.current(snapshotAt, now, 350)
                && ScrollFollow.current(frameAt, now, 350)
                && Math.abs(snapshotAt - frameAt) <= 230_000_000L;
    }
}
