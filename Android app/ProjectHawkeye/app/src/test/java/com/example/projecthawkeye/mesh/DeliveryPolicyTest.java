package com.example.projecthawkeye.mesh;

import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class DeliveryPolicyTest {
    @Test
    public void retryDelayGrowsAndRemainsCappedWithJitter() {
        DeliveryPolicy policy = new DeliveryPolicy(5, 2_000, 9_000, new Random(1));
        long now = 100_000;
        assertEquals(5, policy.maxAttempts());
        assertDelayBetween(policy.retryAt(1, now) - now, 1_500, 2_000);
        assertDelayBetween(policy.retryAt(2, now) - now, 3_000, 4_000);
        assertDelayBetween(policy.retryAt(3, now) - now, 6_000, 8_000);
        long capSample = policy.retryAt(4, now) - now;
        assertDelayBetween(capSample, 6_750, 9_000);
        long nextSample = policy.retryAt(Integer.MAX_VALUE, now) - now;
        assertDelayBetween(nextSample, 6_750, 9_000);
        assertTrue(capSample != nextSample);
    }

    @Test
    public void retryDeadlineSaturatesInsteadOfWrapping() {
        DeliveryPolicy policy = new DeliveryPolicy();
        assertEquals(Long.MAX_VALUE, policy.retryAt(1, Long.MAX_VALUE - 10));
    }

    private static void assertDelayBetween(long actual, long min, long max) {
        assertTrue(actual >= min && actual <= max);
    }
}
