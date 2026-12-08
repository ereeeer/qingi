package com.suix.reader;

final class ScanTuning {
    static final int GEOMETRY_DEBOUNCE_MS = 260;
    static int anchorInterval(int normal, boolean independentTracking, boolean urgent) {
        return independentTracking && !urgent ? Math.max(normal,34) : normal;
    }
    static boolean scanObsolete(boolean structuralChange, boolean scrollChanged, boolean startedMoving, long ageNanos) {
        return structuralChange || scrollChanged && (!startedMoving || ageNanos >= 30_000_000L);
    }
    static int safetyScanMs(boolean moving, boolean imageActive) {
        return moving ? 190 : imageActive ? 320 : 480;
    }
    static int cancelledRetryMs(boolean moving) { return moving ? 24 : 0; }
}
