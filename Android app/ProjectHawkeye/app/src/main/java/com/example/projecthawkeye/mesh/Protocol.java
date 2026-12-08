package com.example.projecthawkeye.mesh;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

public final class Protocol {
    public static final int VERSION = 1;
    public static final int SECURE_VERSION = 2;
    public static final int CHAT_BYTES = 200;
    public static final int NAME_BYTES = 24;
    public static final int DEFAULT_HOPS = 4;
    public static final int HEADER_BYTES = 62;
    public static final int MAX_PACKET_BYTES = HEADER_BYTES + CHAT_BYTES;
    public static final int MAX_WIRE_BYTES = HEADER_BYTES + MeshSecurity.MAX_ENVELOPE_BYTES;
    public static final long MAX_LIFETIME_MS = 24 * 60 * 60_000L;
    public static final long CLOCK_TOLERANCE_MS = 5 * 60_000L;
    public static final int MAX_ROUTE_HINTS = 8;
    private static final int CUSTODY_BYTES = 33;
    private static final UUID ZERO = new UUID(0, 0);

    private Protocol() {}

    public static Packet hello(UUID sender, String name) {
        return checked(new Packet(Packet.Type.HELLO, ZERO, sender, ZERO, 0, 0, 0, utf8(name)));
    }

    public static Packet chat(UUID id, UUID sender, UUID recipient, long expiresAt, String text) {
        return checked(new Packet(Packet.Type.CHAT, id, sender, recipient, expiresAt,
                DEFAULT_HOPS, 0, utf8(text)));
    }

    public static Packet sos(UUID id, UUID sender, UUID recipient, long expiresAt, SosLocation location) {
        return checked(new Packet(Packet.Type.SOS, id, sender, recipient, expiresAt,
                DEFAULT_HOPS, 0, SosLocation.encode(location)));
    }

    public static Packet ack(Packet message) {
        if (!message.type.isMessage()) throw new IllegalArgumentException("Expected chat or SOS");
        return checked(new Packet(Packet.Type.ACK, message.id, message.recipient, message.sender,
                message.expiresAt, DEFAULT_HOPS, 0, new byte[0]));
    }

    public static Packet routes(UUID sender, UUID peer, Collection<UUID> destinations) {
        if (destinations.size() > MAX_ROUTE_HINTS) throw new IllegalArgumentException("Too many route hints");
        ByteBuffer payload = ByteBuffer.allocate(destinations.size() * 16);
        for (UUID destination : destinations) putId(payload, destination);
        return checked(new Packet(Packet.Type.ROUTE, ZERO, sender, peer, 0, 0, 0, payload.array()));
    }

    public static Packet key(UUID sender, UUID peer, byte[] offer) {
        return checked(new Packet(Packet.Type.KEY, ZERO, sender, peer, 0, 0, 0, offer));
    }

    public static Packet.Type sealedType(Packet.Type logical) {
        switch (logical) {
            case CHAT: return Packet.Type.SEALED_CHAT;
            case SOS: return Packet.Type.SEALED_SOS;
            case ACK: return Packet.Type.SEALED_ACK;
            default: throw new IllegalArgumentException("Expected endpoint packet");
        }
    }

    public static byte[] authenticationData(Packet packet) {
        Packet.Type type = packet.type.isSealed() ? packet.type : sealedType(packet.type);
        ByteBuffer bytes = ByteBuffer.allocate(58).put((byte) SECURE_VERSION).put((byte) type.code);
        putId(bytes, packet.id);
        putId(bytes, packet.sender);
        putId(bytes, packet.recipient);
        return bytes.putLong(packet.expiresAt).array();
    }

    public static Packet packProtected(Packet plain, byte[] envelope) {
        return checked(new Packet(sealedType(plain.type), plain.id, plain.sender, plain.recipient,
                plain.expiresAt, plain.hopsRemaining, plain.hopCount, envelope));
    }

    public static Packet unpackProtected(Packet wire, byte[] content) {
        if (!wire.type.isSealed()) throw new IllegalArgumentException("Expected protected packet");
        return checked(new Packet(wire.type.logical(), wire.id, wire.sender, wire.recipient,
                wire.expiresAt, wire.hopsRemaining, wire.hopCount, content));
    }

    public static boolean protectedTraffic(Packet packet) {
        return packet.type.isSealed();
    }

    public static Set<UUID> routeHints(Packet packet) {
        if (packet.type != Packet.Type.ROUTE) throw new IllegalArgumentException("Expected route hint");
        ByteBuffer payload = ByteBuffer.wrap(packet.payload());
        if (payload.remaining() % 16 != 0 || payload.remaining() / 16 > MAX_ROUTE_HINTS) {
            throw new IllegalArgumentException("Invalid route hint size");
        }
        Set<UUID> hints = new LinkedHashSet<>();
        while (payload.hasRemaining()) {
            UUID id = getId(payload);
            if (id.equals(ZERO) || id.equals(packet.sender) || id.equals(packet.recipient) || !hints.add(id)) {
                throw new IllegalArgumentException("Invalid route destination");
            }
        }
        return hints;
    }

    public static Packet custody(UUID local, UUID peer, Packet original) {
        if (!original.type.isRoutable()) throw new IllegalArgumentException("Expected routable packet");
        ByteBuffer payload = ByteBuffer.allocate(CUSTODY_BYTES).put((byte) original.type.code);
        putId(payload, original.sender);
        putId(payload, original.recipient);
        return checked(new Packet(Packet.Type.CUSTODY, original.id, local, peer,
                original.expiresAt, 0, 0, payload.array()));
    }

    public static Custody custody(Packet packet) {
        if (packet.type != Packet.Type.CUSTODY || packet.payload().length != CUSTODY_BYTES) {
            throw new IllegalArgumentException("Invalid custody receipt");
        }
        ByteBuffer payload = ByteBuffer.wrap(packet.payload());
        Packet.Type type = Packet.Type.fromCode(payload.get() & 0xff);
        UUID sender = getId(payload);
        UUID recipient = getId(payload);
        if (!type.isRoutable() || sender.equals(ZERO) || recipient.equals(ZERO) || sender.equals(recipient)) {
            throw new IllegalArgumentException("Invalid original packet address");
        }
        return new Custody(type, packet.id, sender, recipient, packet.expiresAt);
    }

    public static final class Custody {
        public final Packet.Type type;
        public final UUID id;
        public final UUID sender;
        public final UUID recipient;
        public final long expiresAt;

        private Custody(Packet.Type type, UUID id, UUID sender, UUID recipient, long expiresAt) {
            this.type = type;
            this.id = id;
            this.sender = sender;
            this.recipient = recipient;
            this.expiresAt = expiresAt;
        }
    }

    static Packet nextHop(Packet packet) {
        if (!packet.type.isRoutable() || packet.hopsRemaining == 0) {
            throw new IllegalArgumentException("Packet cannot be forwarded");
        }
        return checked(new Packet(packet.type, packet.id, packet.sender, packet.recipient,
                packet.expiresAt, packet.hopsRemaining - 1, packet.hopCount + 1, packet.payload()));
    }

    public static boolean isCurrent(Packet packet, long now) {
        return packet.type == Packet.Type.HELLO || packet.type == Packet.Type.ROUTE
                || packet.type == Packet.Type.KEY || (packet.expiresAt > now
                && packet.expiresAt - now <= MAX_LIFETIME_MS + CLOCK_TOLERANCE_MS);
    }

    public static int byteCount(String value) {
        return utf8(value).length;
    }

    public static boolean hasText(String value) {
        return value.codePoints().anyMatch(cp -> !Character.isWhitespace(cp) && !Character.isSpaceChar(cp));
    }

    public static String text(Packet packet) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(packet.payload())).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("Invalid UTF-8", e);
        }
    }

    public static byte[] encode(Packet packet) {
        checked(packet);
        byte[] payload = packet.payload();
        ByteBuffer buffer = ByteBuffer.allocate(HEADER_BYTES + payload.length);
        buffer.put((byte) version(packet.type)).put((byte) packet.type.code);
        putId(buffer, packet.id);
        putId(buffer, packet.sender);
        putId(buffer, packet.recipient);
        buffer.putLong(packet.expiresAt).put((byte) packet.hopsRemaining).put((byte) packet.hopCount);
        buffer.putShort((short) payload.length).put(payload);
        return buffer.array();
    }

    public static Packet decode(byte[] bytes) {
        if (bytes.length < HEADER_BYTES || bytes.length > MAX_WIRE_BYTES) {
            throw new IllegalArgumentException("Invalid packet size");
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        int version = buffer.get() & 0xff;
        Packet.Type type = Packet.Type.fromCode(buffer.get() & 0xff);
        if (version != version(type) || (version == VERSION && bytes.length > MAX_PACKET_BYTES)) {
            throw new IllegalArgumentException("Unsupported protocol version or size");
        }
        UUID id = getId(buffer);
        UUID sender = getId(buffer);
        UUID recipient = getId(buffer);
        long expiresAt = buffer.getLong();
        int hops = buffer.get() & 0xff;
        int count = buffer.get() & 0xff;
        int length = buffer.getShort() & 0xffff;
        if (length != buffer.remaining()) throw new IllegalArgumentException("Invalid payload length");
        byte[] payload = new byte[length];
        buffer.get(payload);
        return checked(new Packet(type, id, sender, recipient,
                expiresAt, hops, count, payload));
    }

    private static Packet checked(Packet packet) {
        if (packet.sender.equals(ZERO) || packet.hopsRemaining < 0 || packet.hopCount < 0
                || packet.hopsRemaining > DEFAULT_HOPS || packet.hopCount > DEFAULT_HOPS
                || packet.hopsRemaining + packet.hopCount > DEFAULT_HOPS) {
            throw new IllegalArgumentException("Invalid source or hop budget");
        }
        int size = packet.payload().length;
        if (packet.type == Packet.Type.HELLO) {
            String name = text(packet);
            if (!packet.id.equals(ZERO) || !packet.recipient.equals(ZERO) || packet.expiresAt != 0
                    || packet.hopsRemaining != 0 || packet.hopCount != 0
                    || size > NAME_BYTES || !hasText(name) || name.codePoints().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Invalid HELLO");
            }
        } else if (packet.type == Packet.Type.ROUTE || packet.type == Packet.Type.KEY) {
            if (!packet.id.equals(ZERO) || packet.recipient.equals(ZERO) || packet.sender.equals(packet.recipient)
                    || packet.expiresAt != 0 || packet.hopsRemaining != 0 || packet.hopCount != 0) {
                throw new IllegalArgumentException("Invalid control header");
            }
            if (packet.type == Packet.Type.ROUTE) routeHints(packet);
            else if (size != MeshSecurity.IDENTITY_OFFER_BYTES) throw new IllegalArgumentException("Invalid key offer size");
        } else {
            if (packet.id.equals(ZERO) || packet.recipient.equals(ZERO)
                    || packet.sender.equals(packet.recipient) || packet.expiresAt <= 0) {
                throw new IllegalArgumentException("Invalid message addresses or expiry");
            }
            switch (packet.type) {
                case CHAT:
                    if (size > CHAT_BYTES || !hasText(text(packet))) {
                        throw new IllegalArgumentException("Invalid chat payload");
                    }
                    break;
                case SOS:
                    SosLocation.decode(packet.payload());
                    break;
                case ACK:
                    if (size != 0) throw new IllegalArgumentException("Invalid ACK payload");
                    break;
                case CUSTODY:
                    if (packet.hopsRemaining != 0 || packet.hopCount != 0) {
                        throw new IllegalArgumentException("Custody receipt must stay on one link");
                    }
                    custody(packet);
                    break;
                case SEALED_CHAT:
                case SEALED_SOS:
                case SEALED_ACK:
                    int contentSize = size - MeshSecurity.ENVELOPE_OVERHEAD;
                    boolean valid = packet.type == Packet.Type.SEALED_CHAT ? contentSize >= 1 && contentSize <= CHAT_BYTES
                            : packet.type == Packet.Type.SEALED_ACK ? contentSize == 0
                            : contentSize == 1 || contentSize == 15;
                    if (!valid) throw new IllegalArgumentException("Invalid envelope size");
                    break;
                default:
                    throw new IllegalArgumentException("Invalid packet type");
            }
        }
        return packet;
    }

    private static int version(Packet.Type type) {
        return type == Packet.Type.KEY || type.isSealed() ? SECURE_VERSION : VERSION;
    }

    private static byte[] utf8(String value) {
        try {
            ByteBuffer bytes = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(value));
            byte[] result = new byte[bytes.remaining()];
            bytes.get(result);
            return result;
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("Invalid Unicode text", e);
        }
    }

    private static void putId(ByteBuffer buffer, UUID id) {
        buffer.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
    }

    private static UUID getId(ByteBuffer buffer) {
        return new UUID(buffer.getLong(), buffer.getLong());
    }
}
