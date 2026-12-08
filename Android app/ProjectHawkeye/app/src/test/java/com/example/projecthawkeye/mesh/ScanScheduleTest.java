package com.example.projecthawkeye.mesh;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class ScanScheduleTest {
    @Test public void emptyWindowsBackOffAndCap() {
        ScanSchedule schedule = new ScanSchedule();

        assertEquals(8_000, schedule.afterWindow(false, false));
        assertEquals(16_000, schedule.afterWindow(false, false));
        assertEquals(32_000, schedule.afterWindow(false, false));
        assertEquals(60_000, schedule.afterWindow(false, false));
        assertEquals(60_000, schedule.afterWindow(false, false));
    }

    @Test public void nearbyActivityResetsDiscoveryBackoff() {
        ScanSchedule schedule = new ScanSchedule();
        schedule.afterWindow(false, false);
        schedule.afterWindow(false, false);

        assertEquals(8_000, schedule.afterWindow(false, true));
        assertEquals(8_000, schedule.afterWindow(false, false));
    }

    @Test public void saverShortensWindowsAndContinuesDiscovery() {
        ScanSchedule schedule = new ScanSchedule();

        assertTrue(schedule.window(true) > 0 && schedule.window(true) < schedule.window(false));
        assertEquals(15_000, schedule.afterWindow(true, true));
        assertEquals(15_000, schedule.afterWindow(true, false));
        assertEquals(30_000, schedule.afterWindow(true, false));
        assertEquals(60_000, schedule.afterWindow(true, false));
        assertEquals(120_000, schedule.afterWindow(true, false));
        assertEquals(120_000, schedule.afterWindow(true, false));
    }

    @Test public void failedScansBackOffAndSuccessRestartsFailurePacing() {
        ScanSchedule schedule = new ScanSchedule();

        assertEquals(15_000, schedule.afterFailure(false));
        assertEquals(30_000, schedule.afterFailure(false));
        assertEquals(120_000, schedule.afterFailure(true));
        assertEquals(120_000, schedule.afterFailure(true));
        schedule.afterWindow(false, true);
        assertEquals(30_000, schedule.afterFailure(true));
    }

    @Test public void stoppingDiscardsPastBackoff() {
        ScanSchedule schedule = new ScanSchedule();
        schedule.afterWindow(false, false);
        schedule.afterFailure(false);
        schedule.reset();

        assertEquals(15_000, schedule.afterFailure(false));
        assertEquals(8_000, schedule.afterWindow(false, false));
    }
}
