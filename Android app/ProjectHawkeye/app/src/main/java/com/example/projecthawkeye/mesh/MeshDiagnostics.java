package com.example.projecthawkeye.mesh;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

/** Process-local instrumentation. Only fixed labels and numeric readings can enter a report. */
public final class MeshDiagnostics {
    static final int EVENT_LIMIT = 64;
    private static final int LATENCY_LIMIT = 128;
    private static final MeshDiagnostics PROCESS = new MeshDiagnostics();

    public enum Counter {
        PACKETS_SENT("Packets sent"),
        PACKETS_RECEIVED("Reassembled packets received"),
        MESSAGES_SENT("Origin message transmissions"),
        MESSAGES_DELIVERED("Authenticated deliveries"),
        MESSAGES_FAILED("Messages failed"),
        MESSAGES_EXPIRED("Messages expired"),
        FORWARDED("Forwarded message transmissions"),
        DUPLICATES("Recognized duplicate packets"),
        RETRIES("Repeat queue attempts");

        final String label;
        Counter(String label) { this.label = label; }
    }

    public enum Event {
        STARTED("Mesh started"), STOPPED("Mesh stopped"), CONNECTED("GATT ready"),
        DISCONNECTED("GATT disconnected"), PACKET_REJECTED("Packet format rejected"),
        SECURITY_REJECTED("Packet authentication rejected"), DELIVERY("Authenticated recipient ACK"),
        PERMISSION_ERROR("Bluetooth permission unavailable"), PLATFORM_ERROR("Foreground service unavailable"),
        RADIO_ERROR("Bluetooth discovery or radio error"), STORAGE_ERROR("Mesh identity or storage error"),
        RESET("Diagnostic counters reset");

        final String label;
        Event(String label) { this.label = label; }
    }

    public enum Reading {
        PERMISSION("Bluetooth permission"), BLE("BLE hardware"), ADVERTISING("BLE adapter advertising capability"),
        BLUETOOTH("Bluetooth radio"), SERVICE("Mesh service"), BACKGROUND("Foreground service for background operation"),
        LINK("GATT connection"), NEARBY("Recently observed advertisers"), RSSI("Latest scan RSSI (dBm)"),
        ACTIVE_RSSI("Active contact scan RSSI (dBm)"), OUTBOX("Pending outgoing messages"),
        RELAY("Pending relay queue entries"), VERIFIED("Verified known contacts"),
        UNVERIFIED("Known contacts unverified or without key"), KEY_CHANGED("Known contacts with changed keys"),
        ENCRYPTION("Endpoint encryption policy"), WIRE("Protected wire version"),
        BATTERY("Battery (%)"), CHARGING("Battery charge state");

        final String label;
        Reading(String label) { this.label = label; }
    }

    public enum State {
        GRANTED("granted"), MISSING("missing"), SUPPORTED("supported"), UNSUPPORTED("unsupported"),
        ON("on"), OFF("off"), ACTIVE("active"), INACTIVE("inactive"), READY("ready"), CONNECTING("connecting"),
        DISCONNECTED("disconnected"), VERIFIED_ONLY("verified contacts only"),
        CHARGING("charging"), FULL("full"), NOT_CHARGING("not charging");

        final String label;
        State(String label) { this.label = label; }
    }

    public static final class Overview {
        private final EnumMap<Reading, String> readings = new EnumMap<>(Reading.class);

        public void set(Reading reading, Integer value) {
            if (value != null) readings.put(reading, "[Measured] " + value);
        }

        public void set(Reading reading, State value) {
            readings.put(reading, "[Observed] " + value.label);
        }

        public void protocolVersion(int version) {
            readings.put(Reading.WIRE, "[Configured] " + version);
        }

        public void encryptionPolicy() {
            readings.put(Reading.ENCRYPTION, "[Configured] " + State.VERIFIED_ONLY.label);
        }
    }

    private static final class Record {
        final Event event;
        final long time;
        Record(Event event, long time) { this.event = event; this.time = time; }
    }

    private final long[] counters = new long[Counter.values().length];
    private final ArrayDeque<Record> events = new ArrayDeque<>();
    private final LinkedHashMap<UUID, Long> attempts = new LinkedHashMap<>();
    private Long latency;
    private Integer hops;
    private Event lastError;

    public static MeshDiagnostics process() { return PROCESS; }

    public void increment(Counter counter) { add(counter, 1); }

    public void add(Counter counter, int amount) {
        if (amount < 0) throw new IllegalArgumentException("Negative diagnostic amount");
        int slot = counter.ordinal();
        counters[slot] += Math.min(amount, Long.MAX_VALUE - counters[slot]);
    }

    public void event(Event event, long wallTime) {
        if (events.size() == EVENT_LIMIT) events.removeFirst();
        events.addLast(new Record(event, wallTime));
    }

    public void error(Event event, long wallTime) {
        lastError = event;
        event(event, wallTime);
    }

    public void beginAttempt(UUID id, long elapsed) {
        if (attempts.containsKey(id)) return;
        if (attempts.size() == LATENCY_LIMIT) attempts.remove(attempts.keySet().iterator().next());
        attempts.put(id, elapsed);
    }

    public void delivered(UUID id, long elapsed, long wallTime) {
        increment(Counter.MESSAGES_DELIVERED);
        Long first = attempts.remove(id);
        if (first != null && first >= 0 && elapsed >= first) latency = elapsed - first;
        else latency = null;
        event(Event.DELIVERY, wallTime);
    }

    public void observedHop(int value) {
        if (value >= 0 && value <= Protocol.DEFAULT_HOPS) hops = value;
    }

    public void reset(long wallTime) {
        java.util.Arrays.fill(counters, 0);
        attempts.clear();
        events.clear();
        latency = null;
        hops = null;
        lastError = null;
        event(Event.RESET, wallTime);
    }

    public String report(Overview overview, long wallTime) {
        SimpleDateFormat time = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT);
        time.setTimeZone(TimeZone.getTimeZone("UTC"));
        StringBuilder out = new StringBuilder("HAWKEYE developer diagnostics\n");
        out.append("Captured ").append(time.format(new Date(wallTime))).append("\n");
        out.append("Process-local counters. Simulated values are excluded.\n\n");
        for (Reading reading : Reading.values()) {
            line(out, reading.label, overview.readings.get(reading));
        }
        out.append('\n');
        for (Counter counter : Counter.values()) {
            line(out, counter.label, "[Measured] " + counters[counter.ordinal()]);
        }
        line(out, "Last delivery latency (first tracked attempt to authenticated ACK)",
                latency == null ? null : "[Measured] " + latency + " ms");
        line(out, "Last accepted protected packet hop field", hops == null ? null : "[Observed] " + hops);
        line(out, "Last diagnostic error", lastError == null ? null : "[Observed] " + lastError.label);
        out.append("\nRecent events (UTC)\n");
        if (events.isEmpty()) out.append("[Unavailable]\n");
        for (Record record : events) {
            out.append(time.format(new Date(record.time))).append(" · ").append(record.event.label).append('\n');
        }
        return out.toString();
    }

    private static void line(StringBuilder out, String label, String value) {
        out.append(label).append(" — ").append(value == null ? "[Unavailable]" : value).append('\n');
    }
}
