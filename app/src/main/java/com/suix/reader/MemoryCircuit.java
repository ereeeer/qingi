package com.suix.reader;

/**
 * Online budget and cooldown for MyMemory.
 * Stability over speed: when MyMemory is the only online route (alternate == false),
 * never truncate lastResort (real-device p50 ~1.6s, p90 ~3.1s, max ~4.4s; cutting at
 * 700ms cancelled 28/30 requests). Only cap tightly when an alternate route exists.
 */
final class MemoryCircuit {
    /** Single-chunk MyMemory budget aligned with socket connect (2.4s) + read (3.3s). */
    static final long MYMEMORY_TIMEOUT_MS = 5_800;
    /** Failover budget when an alternate online provider (e.g. Apertium) is available. */
    static final long ALTERNATE_TIMEOUT_MS = 2_500;
    private long retryAt;
    private int consecutive;
    static long deadline(boolean alternate, long lastResort) {
        return alternate ? Math.min(ALTERNATE_TIMEOUT_MS, lastResort) : lastResort;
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
