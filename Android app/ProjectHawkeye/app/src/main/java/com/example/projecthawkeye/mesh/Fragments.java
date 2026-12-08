package com.example.projecthawkeye.mesh;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Fragments {
    public static final int HEADER_BYTES = 4;
    public static final int MAX_VALUE_BYTES = 512;
    public static final long TIMEOUT_MS = 15_000;
    private static final int MAX_PARTS = 32;
    private static final int MAX_TRANSFERS = 4;
    private static final int EXTENDED = 0x80;

    private Fragments() {}

    public static List<byte[]> split(byte[] packet, int valueCapacity, int transferId) {
        boolean extended = packet.length > Protocol.MAX_PACKET_BYTES;
        if (packet.length < Protocol.HEADER_BYTES || packet.length > Protocol.MAX_WIRE_BYTES
                || (extended && packet[0] != Protocol.SECURE_VERSION)
                || valueCapacity <= HEADER_BYTES || valueCapacity > MAX_VALUE_BYTES) {
            throw new IllegalArgumentException("Invalid fragment capacity or packet size");
        }
        int capacity = valueCapacity - HEADER_BYTES;
        int count = (packet.length + capacity - 1) / capacity;
        if (count > MAX_PARTS) throw new IllegalArgumentException("Too many fragments");
        List<byte[]> values = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            int offset = capacity * index;
            int length = Math.min(capacity, packet.length - offset);
            values.add(ByteBuffer.allocate(HEADER_BYTES + length)
                    .putShort((short) transferId).put((byte) index)
                    .put((byte) (count | (extended ? EXTENDED : 0)))
                    .put(packet, offset, length).array());
        }
        return values;
    }

    public static final class Assembler {
        private final Map<Integer, Transfer> pending = new LinkedHashMap<>();

        public void expire(long monotonicMs) {
            pending.values().removeIf(transfer -> monotonicMs - transfer.startedAt >= TIMEOUT_MS);
        }

        public byte[] accept(byte[] value, long monotonicMs) {
            expire(monotonicMs);
            if (value.length <= HEADER_BYTES || value.length > MAX_VALUE_BYTES) {
                throw new IllegalArgumentException("Invalid fragment size");
            }
            ByteBuffer header = ByteBuffer.wrap(value);
            int id = header.getShort() & 0xffff;
            int index = header.get() & 0xff;
            int rawCount = header.get() & 0xff;
            int count = rawCount & ~EXTENDED;
            boolean extended = (rawCount & EXTENDED) != 0;
            int limit = extended ? Protocol.MAX_WIRE_BYTES : Protocol.MAX_PACKET_BYTES;
            if (count == 0 || count > MAX_PARTS || index >= count
                    || value.length - HEADER_BYTES > limit
                    || (extended && index == 0 && value[HEADER_BYTES] != Protocol.SECURE_VERSION)) {
                throw new IllegalArgumentException("Invalid fragment index or count");
            }
            Transfer transfer = pending.get(id);
            if (transfer == null) {
                if (pending.size() >= MAX_TRANSFERS) throw new IllegalArgumentException("Too many transfers");
                transfer = new Transfer(count, extended, monotonicMs);
                pending.put(id, transfer);
            }
            byte[] part = Arrays.copyOfRange(value, HEADER_BYTES, value.length);
            if (count != transfer.parts.length || transfer.extended != extended
                    || (transfer.parts[index] != null && !Arrays.equals(transfer.parts[index], part))) {
                pending.remove(id);
                throw new IllegalArgumentException("Inconsistent fragment");
            }
            if (transfer.parts[index] != null) return null;
            transfer.size += part.length;
            if (transfer.size > limit) {
                pending.remove(id);
                throw new IllegalArgumentException("Reassembled packet would be too large");
            }
            transfer.parts[index] = part;
            if (++transfer.received < count) return null;
            pending.remove(id);
            if (transfer.size < Protocol.HEADER_BYTES || (extended && transfer.size <= Protocol.MAX_PACKET_BYTES)) {
                throw new IllegalArgumentException("Invalid reassembled size");
            }
            ByteBuffer packet = ByteBuffer.allocate(transfer.size);
            for (byte[] bytes : transfer.parts) packet.put(bytes);
            return packet.array();
        }
    }

    private static final class Transfer {
        final long startedAt;
        final byte[][] parts;
        final boolean extended;
        int size;
        int received;

        Transfer(int count, boolean extended, long startedAt) {
            this.startedAt = startedAt;
            this.extended = extended;
            parts = new byte[count][];
        }
    }
}
