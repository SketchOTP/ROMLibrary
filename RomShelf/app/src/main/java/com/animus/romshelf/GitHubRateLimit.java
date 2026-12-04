package com.animus.romshelf;

import java.io.IOException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.concurrent.TimeUnit;

final class GitHubRateLimit extends IOException {
    final long retryAt;

    GitHubRateLimit(int status, long retryAt) {
        super("Release server returned HTTP " + status);
        this.retryAt = retryAt;
    }

    static long retryAt(int status, String remaining, String reset, String retryAfter, long now) {
        if (status != 403 && status != 429) return 0;
        long resetAt = "0".equals(remaining) ? secondsToMillis(reset) : 0;
        long after = secondsToMillis(retryAfter);
        long afterAt = 0;
        if (after > 0 && after < Long.MAX_VALUE - now) {
            afterAt = now + after;
        } else if (retryAfter != null) {
            try {
                afterAt = ZonedDateTime.parse(retryAfter, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli();
            } catch (DateTimeParseException ignored) {
                // Only an explicit retry time or exhausted primary quota identifies this response.
            }
        }
        if (!"0".equals(remaining) && status != 429 && afterAt <= 0) return 0;
        long due = Math.max(resetAt, afterAt);
        if (due <= now) return now + TimeUnit.MINUTES.toMillis(1);
        return Math.min(due, Long.MAX_VALUE - 10_000) + 10_000;
    }

    private static long secondsToMillis(String header) {
        if (header == null) return 0;
        try {
            return Math.max(0, Math.multiplyExact(Long.parseLong(header.trim()), 1000));
        } catch (NumberFormatException | ArithmeticException ignored) {
            return 0;
        }
    }
}
