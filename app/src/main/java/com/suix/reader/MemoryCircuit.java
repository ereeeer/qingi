package com.suix.reader;

/** Short cutoff only while another provider can still translate this language pair. */
final class MemoryCircuit {
    private long retryAt;
    private int consecutive;
    static long deadline(boolean alternate, long lastResort) {
        return alternate ? Math.min(450, lastResort) : lastResort;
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
