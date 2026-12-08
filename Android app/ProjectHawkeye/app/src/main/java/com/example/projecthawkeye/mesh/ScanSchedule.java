package com.example.projecthawkeye.mesh;

/** BLE duty cycle and retry pacing, independent of Android radio callbacks. */
final class ScanSchedule {
    private static final long NORMAL_WINDOW_MS = 18_000;
    private static final long SAVER_WINDOW_MS = 14_000;
    private static final long NORMAL_PAUSE_MS = 8_000;
    private static final long SAVER_PAUSE_MS = 15_000;
    private static final long NORMAL_MAX_IDLE_MS = 60_000;
    private static final long SAVER_MAX_IDLE_MS = 120_000;
    private static final long FIRST_FAILURE_MS = 15_000;
    private static final long THROTTLED_FAILURE_MS = 30_000;
    private static final long MAX_FAILURE_MS = 120_000;
    private static final int MAX_DOUBLINGS = 4;
    private int emptyWindows;
    private int failures;

    long window(boolean saver) {
        return saver ? SAVER_WINDOW_MS : NORMAL_WINDOW_MS;
    }

    long afterWindow(boolean saver, boolean nearbyActivity) {
        failures = 0;
        long pause = saver ? SAVER_PAUSE_MS : NORMAL_PAUSE_MS;
        if (nearbyActivity) {
            emptyWindows = 0;
            return pause;
        }
        long limit = saver ? SAVER_MAX_IDLE_MS : NORMAL_MAX_IDLE_MS;
        long delay = Math.min(limit, pause << emptyWindows);
        emptyWindows = Math.min(MAX_DOUBLINGS, emptyWindows + 1);
        return delay;
    }

    long afterFailure(boolean throttled) {
        long first = throttled ? THROTTLED_FAILURE_MS : FIRST_FAILURE_MS;
        long delay = Math.min(MAX_FAILURE_MS, first << failures);
        failures = Math.min(MAX_DOUBLINGS, failures + 1);
        return delay;
    }

    void reset() {
        emptyWindows = 0;
        failures = 0;
    }
}
