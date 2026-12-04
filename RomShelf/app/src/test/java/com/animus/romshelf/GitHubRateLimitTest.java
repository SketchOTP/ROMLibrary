package com.animus.romshelf;

import org.junit.Test;

import java.time.Instant;

import static org.junit.Assert.assertEquals;

public final class GitHubRateLimitTest {
    private static final long NOW = Instant.parse("2026-11-25T15:00:00Z").toEpochMilli();

    @Test public void primaryQuotaWaitsUntilReset() {
        String reset = Long.toString((NOW + 900_000) / 1000);
        assertEquals(NOW + 910_000, GitHubRateLimit.retryAt(403, "0", reset, null, NOW));
    }

    @Test public void honorsBothResetAndRetryAfter() {
        String reset = Long.toString((NOW + 900_000) / 1000);
        assertEquals(NOW + 1_210_000, GitHubRateLimit.retryAt(429, "0", reset, "1200", NOW));
        assertEquals(NOW + 910_000, GitHubRateLimit.retryAt(403, "0", reset, "120", NOW));
        assertEquals(NOW + 130_000,
            GitHubRateLimit.retryAt(403, "50", reset, "Wed, 25 Nov 2026 15:02:00 GMT", NOW));
    }

    @Test public void unrelatedErrorsDoNotQueue() {
        assertEquals(0, GitHubRateLimit.retryAt(403, "50", "1900000000", null, NOW));
        assertEquals(0, GitHubRateLimit.retryAt(403, null, null, "unknown", NOW));
        assertEquals(0, GitHubRateLimit.retryAt(404, "0", "1900000000", null, NOW));
    }

    @Test public void confirmedLimitsWithMissingOrStaleTimingAvoidImmediateRetries() {
        assertEquals(NOW + 60_000, GitHubRateLimit.retryAt(429, null, null, null, NOW));
        assertEquals(NOW + 60_000, GitHubRateLimit.retryAt(403, "0", "1", null, NOW));
    }
}
