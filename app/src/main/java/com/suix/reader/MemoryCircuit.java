package com.suix.reader;

/** Short cutoff for MyMemory; Gemini reply 1 item 3 suggests 600–800ms (chosen 700). */
final class MemoryCircuit {
    /** Gemini mid-range for high-latency online engines. */
    static final long MYMEMORY_TIMEOUT_MS = 700;
    private long retryAt;
    private int consecutive;
    static long deadline(boolean alternate, long lastResort) {
        // Always prefer the Gemini MyMemory budget; keep alternate even tighter.
        long capped = Math.min(MYMEMORY_TIMEOUT_MS, lastResort);
        return alternate ? Math.min(450, capped) : capped;
    }
    synchronized boolean allow(long now, boolean alternate) { return !alternate || now >= retryAt; }
    synchronized boolean failed(long now, boolean alternate) {
        if (!alternate || now < retryAt || ++consecutive < 2) return false;
        retryAt = now + 15_000;
        consecutive = 0;
        return true;
    }
    synchronized void success() { consecutive = 0; retryAt = 0; }
}
