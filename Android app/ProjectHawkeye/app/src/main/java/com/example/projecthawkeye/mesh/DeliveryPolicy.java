package com.example.projecthawkeye.mesh;

import java.util.Random;

/** Retry timing shared by normal delivery and restart recovery. */
public final class DeliveryPolicy {
    private final int maxAttempts;
    private final long initialDelayMs;
    private final long maxDelayMs;
    private final Random random;

    public DeliveryPolicy() {
        this(6, 2_000, 30_000);
    }

    public DeliveryPolicy(int maxAttempts, long initialDelayMs, long maxDelayMs) {
        this(maxAttempts, initialDelayMs, maxDelayMs, new Random());
    }

    DeliveryPolicy(int maxAttempts, long initialDelayMs, long maxDelayMs, Random random) {
        if (maxAttempts < 1 || initialDelayMs < 1 || maxDelayMs < initialDelayMs) {
            throw new IllegalArgumentException("Invalid delivery limits");
        }
        this.maxAttempts = maxAttempts;
        this.initialDelayMs = initialDelayMs;
        this.maxDelayMs = maxDelayMs;
        this.random = random;
    }

    public int maxAttempts() {
        return maxAttempts;
    }

    public long retryAt(int attempts, long now) {
        if (attempts < 1) {
            throw new IllegalArgumentException("An attempt is required");
        }
        long delay = initialDelayMs;
        for (int i = 1; i < attempts && delay < maxDelayMs; i++) {
            delay = delay > maxDelayMs / 2 ? maxDelayMs : delay * 2;
        }
        // Sample in the upper quarter of the backoff window, including at the cap.
        delay -= (long) (random.nextDouble() * (delay / 4));
        return now > Long.MAX_VALUE - delay ? Long.MAX_VALUE : now + delay;
    }
}
