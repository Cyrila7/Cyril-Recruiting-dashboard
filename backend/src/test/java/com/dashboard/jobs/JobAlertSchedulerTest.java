package com.dashboard.jobs;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;

class JobAlertSchedulerTest {
    private final Instant now = Instant.parse("2026-12-03T12:00:00Z");

    @Test
    void acceptsFreshJobsIncludingExactBoundary() {
        assertTrue(JobAlertScheduler.isFresh(now, now));
        assertTrue(JobAlertScheduler.isFresh(now.minus(Duration.ofHours(24)), now));
        assertTrue(JobAlertScheduler.isFresh(now.minus(Duration.ofHours(48)), now));
    }

    @Test
    void rejectsStaleAndFutureJobs() {
        assertFalse(JobAlertScheduler.isFresh(now.minus(Duration.ofHours(48)).minusNanos(1), now));
        assertFalse(JobAlertScheduler.isFresh(now.plusNanos(1), now));
    }
}
