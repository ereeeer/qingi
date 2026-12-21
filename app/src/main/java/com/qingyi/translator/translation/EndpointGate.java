package com.qingyi.translator.translation;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/** One gate per provider. Reserve one recovery probe after a failure, without sleeping a worker. */
final class EndpointGate {
    private int failures;
    private long until;
    private boolean probing;

    synchronized boolean acquire(long now) {
        if (failures == 0) return true;
        if (now < until || probing) return false;
        probing = true;
        return true;
    }

    synchronized void finish(int code, String retryAfter, long now, long wallTime) {
        if (code == 0 || code == 408 || code == 429 || code >= 500) {
            failures = Math.min(7, failures + 1);
            long delay = Math.max(1000L << (failures - 1), retryMillis(retryAfter, wallTime));
            until = Math.max(until, now + delay);
        } else if (probing || failures == 0) {
            failures = 0;
            until = 0;
        }
        probing = false;
    }

    private static long retryMillis(String header, long wallTime) {
        if (header == null) return 0;
        String s = header.trim();
        try {
            return 1000L * Math.min(86400L, Math.max(0L, Long.parseLong(s)));
        } catch (NumberFormatException notSeconds) {
            try {
                long date = ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli();
                return Math.min(86400000L, Math.max(0L, date - wallTime));
            } catch (DateTimeParseException | ArithmeticException invalid) {
                return 0;
            }
        }
    }
}
