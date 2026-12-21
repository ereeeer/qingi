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

    // Android's screenshot timestamp is uptime in ms. Convert it at callback
    // entry, before copying pixels, to the same elapsed clock as projection.
    static long screenshotTime(long capturedUptime, long uptimeNow, long elapsedNow) {
        if (capturedUptime <= 0 || capturedUptime > uptimeNow || uptimeNow - capturedUptime > 350) return 0;
        long mapped = elapsedNow - (uptimeNow - capturedUptime) * 1_000_000L;
        return mapped > 0 ? mapped : 0;
    }

    static final class FrameHistory {
        private record Frame(long when, long fence, byte[] pixels) {}
        private final Frame[] recent = new Frame[6];
        private int cursor;
        void clear() { java.util.Arrays.fill(recent, null); cursor = 0; }
        void add(long at, long fence, byte[] pixels) {
            if (at <= 0 || pixels == null) return;
            recent[cursor] = new Frame(at, fence, pixels);
            cursor = (cursor + 1) % recent.length;
        }
        byte[] nearestMatch(long at, long now, long fence, java.util.function.Predicate<byte[]> identity) {
            Frame[] candidates = new Frame[3];
            for (Frame frame : recent) {
                if (frame == null || frame.fence != fence || !bufferCompatible(at, frame.when, now)) continue;
                for (int i = 0; i < candidates.length; i++) {
                    if (candidates[i] == null || Math.abs(frame.when - at) < Math.abs(candidates[i].when - at)) {
                        for (int j = candidates.length - 1; j > i; j--) candidates[j] = candidates[j-1];
                        candidates[i] = frame;
                        break;
                    }
                }
            }
            for (Frame frame : candidates) if (frame != null && identity.test(frame.pixels)) return frame.pixels;
            return null;
        }
    }
}
