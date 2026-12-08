package com.example.projecthawkeye.mesh;

import org.junit.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.Assert.*;

public class MeshDiagnosticsTest {
    private final MeshDiagnostics diagnostics = new MeshDiagnostics();
    private final MeshDiagnostics.Overview readings = new MeshDiagnostics.Overview();

    @Test
    public void countsAndResetAreIndependentOfCurrentReadings() {
        readings.set(MeshDiagnostics.Reading.OUTBOX, 3);
        diagnostics.add(MeshDiagnostics.Counter.PACKETS_SENT, 2);
        diagnostics.increment(MeshDiagnostics.Counter.RETRIES);
        diagnostics.observedHop(3);
        diagnostics.error(MeshDiagnostics.Event.RADIO_ERROR, 10);
        assertTrue(report().contains("Packets sent — [Measured] 2"));
        assertTrue(report().contains("Repeat queue attempts — [Measured] 1"));
        assertTrue(report().contains("hop field — [Observed] 3"));
        diagnostics.reset(20);
        String reset = report();
        assertTrue(reset.contains("Packets sent — [Measured] 0"));
        assertTrue(reset.contains("Repeat queue attempts — [Measured] 0"));
        assertTrue(reset.contains("Pending outgoing messages — [Measured] 3"));
        assertTrue(reset.contains("hop field — [Unavailable]"));
        assertFalse(reset.contains("Bluetooth discovery or radio error"));
        assertTrue(reset.contains("Diagnostic counters reset"));
    }

    @Test
    public void eventBufferKeepsOnlyNewestTimestamped64Events() {
        diagnostics.event(MeshDiagnostics.Event.PACKET_REJECTED, 0);
        for (int i = 1; i <= 64; i++) diagnostics.event(MeshDiagnostics.Event.CONNECTED, i);
        String report = report();
        assertFalse(report.contains("Packet format rejected"));
        assertEquals(64, Arrays.stream(report.split("\n")).filter(line -> line.endsWith("GATT ready")).count());
        assertTrue(report.contains("1970-01-01T00:00:00.064Z · GATT ready"));
    }

    @Test
    public void measuredLatencyUsesFirstAttemptAndRequiresAnInProcessMatch() {
        UUID packet = UUID.randomUUID();
        diagnostics.beginAttempt(packet, 1_000);
        diagnostics.beginAttempt(packet, 1_700);
        diagnostics.delivered(packet, 2_725, 50);
        assertTrue(report().contains("[Measured] 1725 ms"));
        diagnostics.delivered(UUID.randomUUID(), 3_000, 51);
        assertTrue(report().contains("to authenticated ACK) — [Unavailable]"));
        diagnostics.beginAttempt(packet, 4_000);
        diagnostics.delivered(packet, 3_999, 52);
        assertTrue(report().contains("to authenticated ACK) — [Unavailable]"));
    }

    @Test
    public void latencyTrackingCannotGrowBeyondItsBound() {
        UUID oldest = UUID.randomUUID();
        diagnostics.beginAttempt(oldest, 500);
        for (int i = 0; i < 128; i++) diagnostics.beginAttempt(UUID.randomUUID(), 501 + i);
        diagnostics.delivered(oldest, 800, 60);
        assertTrue(report().contains("to authenticated ACK) — [Unavailable]"));
    }

    @Test
    public void reportAllowsOnlyTypedValuesAndDoesNotEmitTrackedIdentifiers() {
        UUID internal = UUID.fromString("5ed2961e-8fad-463f-8ab8-36bbc6c133d4");
        diagnostics.beginAttempt(internal, 1);
        diagnostics.delivered(internal, 2, 3);
        diagnostics.error(MeshDiagnostics.Event.STORAGE_ERROR, 4);
        readings.encryptionPolicy();
        readings.protocolVersion(2);
        readings.set(MeshDiagnostics.Reading.PERMISSION, MeshDiagnostics.State.GRANTED);
        String report = report();
        assertFalse(report.contains(internal.toString()));
        assertTrue(report.contains("Mesh identity or storage error"));
        assertTrue(report.contains("Simulated values are excluded"));
        assertTrue(report.contains("Protected wire version — [Configured] 2"));
        assertTrue(report.contains("Bluetooth permission — [Observed] granted"));
        assertTrue(report.contains("Battery (%) — [Unavailable]"));
        for (Class<?> type : new Class<?>[]{MeshDiagnostics.class, MeshDiagnostics.Overview.class}) {
            for (Method method : type.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
                    assertFalse(Arrays.asList(method.getParameterTypes()).contains(String.class));
                    assertFalse(Arrays.asList(method.getParameterTypes()).contains(byte[].class));
                }
            }
        }
    }

    @Test
    public void recentRssiComesFromStoredScanSamplesAndExpires() {
        ContactSchedule<String> schedule = new ContactSchedule<>();
        schedule.observe(1, "private device address", 30, -72);
        schedule.observe(2, "another private address", 32, 127);
        schedule.addDiagnostics(readings, 1L, 35);
        String report = report();
        assertTrue(report.contains("Recently observed advertisers — [Measured] 2"));
        assertTrue(report.contains("Active contact scan RSSI (dBm) — [Measured] -72"));
        assertTrue(report.contains("Latest scan RSSI (dBm) — [Measured] -72"));
        assertFalse(report.contains("private device address"));
        MeshDiagnostics.Overview stale = new MeshDiagnostics.Overview();
        schedule.addDiagnostics(stale, 1L, 32 + ContactSchedule.FRESH_MS);
        assertTrue(diagnostics.report(stale, 0).contains("Latest scan RSSI (dBm) — [Unavailable]"));
    }

    private String report() { return diagnostics.report(readings, 0); }
}
