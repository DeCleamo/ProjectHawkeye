package com.example.projecthawkeye.mesh;

import org.junit.Test;

import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

public class FragmentsTest {
    private final byte[] packet = new byte[Protocol.MAX_PACKET_BYTES];

    @Test
    public void reassemblesAtDefaultMtuOutOfOrderWithDuplicate() {
        new Random(12).nextBytes(packet);
        List<byte[]> parts = Fragments.split(packet, 20, 0xabcd);
        assertEquals(17, parts.size());
        Fragments.Assembler assembler = new Fragments.Assembler();
        assertNull(assembler.accept(parts.get(1), 0));
        assertNull(assembler.accept(parts.get(1), 1));
        assertNull(assembler.accept(parts.get(0), 2));
        for (int i = 2; i < parts.size() - 1; i++) assertNull(assembler.accept(parts.get(i), 3));
        assertArrayEquals(packet, assembler.accept(parts.get(parts.size() - 1), 4));
    }

    @Test
    public void expiredTransferCannotCompleteAndFreesSlot() {
        List<byte[]> parts = Fragments.split(packet, 200, 9);
        Fragments.Assembler assembler = new Fragments.Assembler();
        assertNull(assembler.accept(parts.get(0), 0));
        assertNull(assembler.accept(parts.get(1), Fragments.TIMEOUT_MS));
        assertArrayEquals(packet, assembler.accept(parts.get(0), Fragments.TIMEOUT_MS + 1));
    }

    @Test
    public void malformedOrConflictingPartsAndOversizedTransfersAreRejected() {
        Fragments.Assembler assembler = new Fragments.Assembler();
        assertThrows(IllegalArgumentException.class, () -> assembler.accept(new byte[]{0, 0, 3, 1, 0}, 0));
        assertThrows(IllegalArgumentException.class, () -> assembler.accept(new byte[4], 0));
        List<byte[]> parts = Fragments.split(packet, 200, 9);
        assertNull(assembler.accept(parts.get(0), 0));
        byte[] conflicting = parts.get(0).clone();
        conflicting[4] = 1;
        assertThrows(IllegalArgumentException.class, () -> assembler.accept(conflicting, 1));
        assertNull(assembler.accept(parts.get(0), 2));
        byte[] oversized = parts.get(0).clone();
        oversized[2] = 1;
        assertThrows(IllegalArgumentException.class, () -> assembler.accept(oversized, 2));
        assertNull(assembler.accept(parts.get(1), 3));
    }

    @Test
    public void assemblyHasBoundedConcurrentTransfers() {
        Fragments.Assembler assembler = new Fragments.Assembler();
        for (int id = 0; id < 4; id++) {
            assertNull(assembler.accept(Fragments.split(packet, 20, id).get(0), 0));
        }
        byte[] extra = Fragments.split(packet, 20, 4).get(0);
        assertThrows(IllegalArgumentException.class, () -> assembler.accept(extra, 1));
        assembler.expire(Fragments.TIMEOUT_MS);
        assertNull(assembler.accept(extra, Fragments.TIMEOUT_MS));
        assertArrayEquals(packet, assembler.accept(Fragments.split(packet, 512, 5).get(0), Fragments.TIMEOUT_MS));
    }
}
