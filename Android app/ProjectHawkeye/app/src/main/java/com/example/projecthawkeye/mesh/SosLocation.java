package com.example.projecthawkeye.mesh;

import java.nio.ByteBuffer;

/** Optional, explicitly shared fix. A missing fix is represented by a single zero byte. */
public final class SosLocation {
    public static final long MAX_FIX_AGE_MS = 2 * 60_000L;
    private static final long MAX_SECONDS = 0xffff_ffffL;
    private static final int NO_ACCURACY = 0xffff;
    private static final int FIX_BYTES = 15;
    public final double latitude;
    public final double longitude;
    public final long timestamp;
    /** Whole meters, or -1 when the receiver provided no accuracy. */
    public final int accuracyMeters;

    public SosLocation(double latitude, double longitude, long timestamp, Integer accuracyMeters) {
        if (!Double.isFinite(latitude) || !Double.isFinite(longitude)
                || Math.abs(latitude) > 90 || Math.abs(longitude) > 180
                || timestamp < 1_000 || timestamp / 1_000 > MAX_SECONDS
                || (accuracyMeters != null && (accuracyMeters < 0 || accuracyMeters >= NO_ACCURACY))) {
            throw new IllegalArgumentException("Invalid SOS location");
        }
        this.latitude = latitude;
        this.longitude = longitude;
        this.timestamp = timestamp;
        this.accuracyMeters = accuracyMeters == null ? -1 : accuracyMeters;
    }

    public boolean isFresh(long now) {
        return timestamp <= now && now - timestamp <= MAX_FIX_AGE_MS;
    }

    static byte[] encode(SosLocation location) {
        if (location == null) return new byte[]{0};
        return ByteBuffer.allocate(FIX_BYTES).put((byte) 1)
                .putInt((int) Math.round(location.latitude * 1e7))
                .putInt((int) Math.round(location.longitude * 1e7))
                .putInt((int) (location.timestamp / 1_000))
                .putShort((short) (location.accuracyMeters < 0 ? NO_ACCURACY : location.accuracyMeters))
                .array();
    }

    public static SosLocation from(Packet packet) {
        if (packet.type != Packet.Type.SOS) throw new IllegalArgumentException("Expected SOS");
        return decode(packet.payload());
    }

    static SosLocation decode(byte[] payload) {
        if (payload.length == 1 && payload[0] == 0) return null;
        if (payload.length != FIX_BYTES || payload[0] != 1) {
            throw new IllegalArgumentException("Invalid SOS payload");
        }
        ByteBuffer data = ByteBuffer.wrap(payload);
        data.get();
        double latitude = data.getInt() / 1e7;
        double longitude = data.getInt() / 1e7;
        long timestamp = (data.getInt() & MAX_SECONDS) * 1_000;
        int accuracy = data.getShort() & 0xffff;
        return new SosLocation(latitude, longitude, timestamp, accuracy == NO_ACCURACY ? null : accuracy);
    }
}
