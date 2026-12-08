package com.example.projecthawkeye.mesh;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;

import static org.junit.Assert.*;

public class ProtocolTest {
    private final UUID sender = UUID.fromString("00000000-1111-2222-3333-444444444444");
    private final UUID recipient = UUID.fromString("ffffffff-eeee-dddd-cccc-bbbbbbbbbbbb");
    private final UUID id = UUID.randomUUID();

    @Test
    public void maximumLengthAndUnicodeRoundTrip() {
        String body = String.join("", Collections.nCopies(50, "🌄"));
        Packet chat = Protocol.chat(id, sender, recipient, 123_000, body);
        byte[] bytes = Protocol.encode(chat);
        assertEquals(1, bytes[0]);
        assertEquals(2, bytes[1]);
        assertEquals(262, bytes.length);
        Packet decoded = Protocol.decode(bytes);
        assertEquals(body, Protocol.text(decoded));
        assertEquals(id, decoded.id);
        assertEquals(sender, decoded.sender);
        assertEquals(recipient, decoded.recipient);
        assertEquals(123_000, decoded.expiresAt);
        assertEquals(200, Protocol.byteCount(body));
        String hindi = "नमस्ते दुनिया";
        assertEquals("नमस्ते", Protocol.text(Protocol.decode(Protocol.encode(Protocol.hello(sender, "नमस्ते")))));
        assertEquals(hindi, Protocol.text(Protocol.decode(Protocol.encode(
                Protocol.chat(id, sender, recipient, 123_000, hindi)))));
    }

    @Test
    public void emptyOversizeAndInvalidUnicodeAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> Protocol.chat(id, sender, recipient, 1, ""));
        assertThrows(IllegalArgumentException.class, () -> Protocol.chat(id, sender, recipient, 1, " \u00a0"));
        assertThrows(IllegalArgumentException.class,
                () -> Protocol.chat(id, sender, recipient, 1, String.join("", Collections.nCopies(51, "🌄"))));
        assertThrows(IllegalArgumentException.class, () -> Protocol.hello(sender, "🌄🌄🌄🌄🌄🌄🌄"));
        assertThrows(IllegalArgumentException.class, () -> Protocol.hello(sender, "Hawkeye\nHi"));
        assertEquals(86, Protocol.encode(Protocol.hello(sender, "🌄🌄🌄🌄🌄🌄")).length);
        assertThrows(IllegalArgumentException.class, () -> Protocol.byteCount("\ud800"));
    }

    @Test
    public void rejectsIncompatibleVersionAndMalformedWireFields() {
        Packet chat = Protocol.chat(id, sender, recipient, 2, "x");
        byte[] valid = Protocol.encode(chat);
        assertThrows(IllegalArgumentException.class, () -> Protocol.decode(Arrays.copyOf(valid, 61)));
        assertThrows(IllegalArgumentException.class, () -> Protocol.decode(Arrays.copyOf(valid, 263)));
        assertInvalid(valid, 0, 2);
        assertInvalid(valid, 1, 4);
        assertInvalid(valid, 58, 255);
        assertInvalid(valid, 59, 1);
        assertInvalid(valid, 61, 2);
        assertInvalid(valid, 62, 255);
    }

    @Test
    public void acknowledgementReversesEndpointsAndCarriesNoContent() {
        Packet chat = Protocol.chat(id, sender, recipient, 20, "hello");
        Packet ack = Protocol.decode(Protocol.encode(Protocol.ack(chat)));
        assertEquals(Packet.Type.ACK, ack.type);
        assertEquals(id, ack.id);
        assertEquals(sender, ack.recipient);
        assertEquals(recipient, ack.sender);
        assertEquals(chat.expiresAt, ack.expiresAt);
        assertEquals(62, Protocol.encode(ack).length);
        assertTrue(Protocol.isCurrent(chat, 19));
        assertFalse(Protocol.isCurrent(chat, 20));
        assertFalse(Protocol.isCurrent(Protocol.chat(id, sender, recipient, Long.MAX_VALUE, "x"), 1));
    }

    private static void assertInvalid(byte[] bytes, int offset, int value) {
        byte[] corrupt = bytes.clone();
        corrupt[offset] = (byte) value;
        assertThrows(IllegalArgumentException.class, () -> Protocol.decode(corrupt));
    }
}
