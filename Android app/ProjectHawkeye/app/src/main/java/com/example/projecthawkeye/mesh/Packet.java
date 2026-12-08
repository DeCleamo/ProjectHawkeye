package com.example.projecthawkeye.mesh;

import java.util.UUID;

public final class Packet {
    public enum Type {
        HELLO(1), CHAT(2), ACK(3), SOS(4), ROUTE(6), CUSTODY(7),
        KEY(8), SEALED_CHAT(9), SEALED_SOS(10), SEALED_ACK(11);

        final int code;

        Type(int code) {
            this.code = code;
        }

        static Type fromCode(int code) {
            for (Type type : values()) {
                if (type.code == code) return type;
            }
            throw new IllegalArgumentException("Unsupported packet type");
        }

        public boolean isMessage() {
            return this == CHAT || this == SOS;
        }

        public boolean isRoutable() {
            return isMessage() || this == ACK || isSealed();
        }

        public boolean isSealed() {
            return this == SEALED_CHAT || this == SEALED_SOS || this == SEALED_ACK;
        }

        public Type logical() {
            switch (this) {
                case SEALED_CHAT: return CHAT;
                case SEALED_SOS: return SOS;
                case SEALED_ACK: return ACK;
                default: return this;
            }
        }
    }

    public final Type type;
    public final UUID id;
    public final UUID sender;
    public final UUID recipient;
    public final long expiresAt;
    public final int hopsRemaining;
    public final int hopCount;
    private final byte[] payload;

    Packet(Type type, UUID id, UUID sender, UUID recipient, long expiresAt,
           int hopsRemaining, int hopCount, byte[] payload) {
        this.type = type;
        this.id = id;
        this.sender = sender;
        this.recipient = recipient;
        this.expiresAt = expiresAt;
        this.hopsRemaining = hopsRemaining;
        this.hopCount = hopCount;
        this.payload = payload.clone();
    }

    public byte[] payload() {
        return payload.clone();
    }
}
