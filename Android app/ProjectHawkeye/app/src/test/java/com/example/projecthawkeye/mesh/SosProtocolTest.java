package com.example.projecthawkeye.mesh;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;

import static org.junit.Assert.*;

public class SosProtocolTest {
    private static final long FIX_TIME = 1_700_000_000_000L;
    private final UUID sender = UUID.randomUUID();
    private final UUID recipient = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();

    @Test
    public void compactLocationIncludesCoordinatesTimestampAndOptionalAccuracy() {
        SosLocation fix = new SosLocation(-33.865143, 151.209900, FIX_TIME, 18);
        byte[] wire = Protocol.encode(sos(fix));
        assertEquals(Protocol.HEADER_BYTES + 15, wire.length);
        SosLocation decoded = SosLocation.from(Protocol.decode(wire));
        assertEquals(fix.latitude, decoded.latitude, 0.0000001);
        assertEquals(fix.longitude, decoded.longitude, 0.0000001);
        assertEquals(FIX_TIME, decoded.timestamp);
        assertEquals(18, decoded.accuracyMeters);
        assertEquals(-1, SosLocation.from(Protocol.decode(Protocol.encode(
                sos(new SosLocation(0, 0, FIX_TIME, null))))).accuracyMeters);
    }

    @Test
    public void noFixIsExplicitAndFreshnessRejectsStaleOrFutureFixes() {
        byte[] wire = Protocol.encode(sos(null));
        assertEquals(Protocol.HEADER_BYTES + 1, wire.length);
        assertNull(SosLocation.from(Protocol.decode(wire)));
        SosLocation fix = new SosLocation(51.5, -0.1, FIX_TIME, 12);
        assertTrue(fix.isFresh(FIX_TIME + SosLocation.MAX_FIX_AGE_MS));
        assertFalse(fix.isFresh(FIX_TIME + SosLocation.MAX_FIX_AGE_MS + 1));
        assertFalse(fix.isFresh(FIX_TIME - 1));
    }

    @Test
    public void malformedEmergencyFlagAndCoordinatesAreRejected() {
        byte[] noFix = Protocol.encode(sos(null));
        noFix[Protocol.HEADER_BYTES] = 1;
        assertThrows(IllegalArgumentException.class, () -> Protocol.decode(noFix));
        byte[] invalidFix = Protocol.encode(sos(new SosLocation(0, 0, FIX_TIME, 1)));
        invalidFix[Protocol.HEADER_BYTES + 1] = 0x7f;
        assertThrows(IllegalArgumentException.class, () -> Protocol.decode(invalidFix));
        assertThrows(IllegalArgumentException.class, () -> new SosLocation(Double.NaN, 0, FIX_TIME, null));
        assertThrows(IllegalArgumentException.class, () -> new SosLocation(0, -181, FIX_TIME, null));
    }

    @Test
    public void hintsAndCustodyAreValidatedLinkLocalFrames() {
        UUID next = UUID.randomUUID();
        Packet hint = Protocol.routes(sender, recipient, Collections.singleton(next));
        assertEquals(Collections.singleton(next), Protocol.routeHints(Protocol.decode(Protocol.encode(hint))));
        assertThrows(IllegalArgumentException.class, () -> Protocol.routes(sender, recipient, Arrays.asList(next, next)));
        Packet original = sos(null);
        Packet control = Protocol.custody(next, sender, original);
        Protocol.Custody receipt = Protocol.custody(Protocol.decode(Protocol.encode(control)));
        assertEquals(Packet.Type.SOS, receipt.type);
        assertEquals(original.id, receipt.id);
        assertEquals(original.sender, receipt.sender);
        assertEquals(original.recipient, receipt.recipient);
        assertEquals(original.expiresAt, receipt.expiresAt);
        assertThrows(IllegalArgumentException.class, () -> Protocol.nextHop(control));
    }

    private Packet sos(SosLocation fix) {
        return Protocol.sos(id, sender, recipient, FIX_TIME + 60_000, fix);
    }
}
