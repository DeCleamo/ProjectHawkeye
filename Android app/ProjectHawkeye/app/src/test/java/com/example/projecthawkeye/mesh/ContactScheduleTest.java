package com.example.projecthawkeye.mesh;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ContactScheduleTest {
    @Test
    public void peripheralCanPreferAnUnvisitedLowerTokenNeighbor() {
        ContactSchedule<String> schedule = new ContactSchedule<>();
        long current = -10L;
        schedule.observe(current, "current", 0);
        schedule.turn(current, 0);
        schedule.observe(-8, "can dial us", 2);
        schedule.observe(12, "we can dial", 2);

        assertEquals(-8, schedule.preferablyContact(2, peer -> peer.token != current).token);
        schedule.turn(-8, 3);
        assertEquals(12, schedule.preferablyContact(3, peer -> peer.token != current).token);
    }

    @Test
    public void plannedHandoffHoldsTheOldPeerAcrossAddressChanges() {
        ContactSchedule<String> schedule = new ContactSchedule<>();
        schedule.observe(5, "old advertiser address", 0);
        schedule.hold(5, 1);
        schedule.observe(9, "relay destination", 2);
        schedule.observe(5, "new advertiser address", 3);

        assertTrue(schedule.isHeld(5, ContactSchedule.HANDOFF_MS));
        assertEquals(9, schedule.preferablyContact(4, peer -> true).token);
        assertFalse(schedule.isHeld(5, ContactSchedule.HANDOFF_MS + 1));
        assertEquals("new advertiser address",
                schedule.preferablyContact(ContactSchedule.HANDOFF_MS + 1, peer -> peer.token == 5).target);
    }

    @Test
    public void ignoresStaleAndIneligibleDiscovery() {
        ContactSchedule<String> schedule = new ContactSchedule<>();
        schedule.observe(1, "stale", 0);
        schedule.observe(2, "dial backoff", 5);
        schedule.turn(3, 9);

        assertNull(schedule.preferablyContact(ContactSchedule.FRESH_MS, peer -> peer.token != 2));
        schedule.observe(1, "fresh again", ContactSchedule.FRESH_MS);
        assertEquals(1, schedule.preferablyContact(ContactSchedule.FRESH_MS, peer -> peer.token != 2).token);
    }

    @Test
    public void limitsNeighborMemoryAndRetainsRecentlyObservedTurns() {
        ContactSchedule<Long> schedule = new ContactSchedule<>();
        for (long token = 0; token < ContactSchedule.CAPACITY; token++) {
            schedule.observe(token, token, token);
        }
        schedule.observe(0, 0L, 100);
        schedule.observe(100, 100L, 100);

        assertEquals(0, schedule.preferablyContact(100, peer -> true).token);
        assertNull(schedule.preferablyContact(100, peer -> peer.token == 1));
    }

    @Test
    public void schedulesRetryWithinFreshnessWindowOnly() {
        ContactSchedule<String> schedule = new ContactSchedule<>();
        schedule.observe(5, "held", 100);
        schedule.hold(5, 100);
        schedule.observe(9, "long backoff", 100);

        long handoffEnds = 100 + ContactSchedule.HANDOFF_MS;
        assertEquals(handoffEnds, schedule.nextOpening(100, peer -> peer.token == 9 ? 100_000 : 0));
        assertEquals(Long.MAX_VALUE,
                schedule.nextOpening(handoffEnds, peer -> peer.token == 9 ? 100_000 : 0));
    }
}
