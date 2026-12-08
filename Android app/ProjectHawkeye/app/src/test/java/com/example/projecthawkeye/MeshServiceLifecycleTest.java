package com.example.projecthawkeye;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class MeshServiceLifecycleTest {
    @Test public void repeatedBindingInitializesOnlyOneInactiveSession() throws IOException {
        MeshService.SessionLifecycle<FakeSession> owner = new MeshService.SessionLifecycle<>();
        FakeSession first = owner.open(FakeSession::new);
        FakeSession rebound = owner.open(() -> {
            throw new AssertionError("Repeated binding must reuse the same session");
        });

        assertSame(first, rebound);
        assertSame(first, owner.session());
        assertFalse(owner.isRunning());
        assertEquals(0, first.starts);
    }

    @Test public void duplicateCommandsDoNotStartOrStopAnotherTransport() throws IOException {
        MeshService.SessionLifecycle<FakeSession> owner = new MeshService.SessionLifecycle<>();
        FakeSession session = owner.open(FakeSession::new);

        owner.start(FakeSession::start);
        owner.start(FakeSession::start);
        assertTrue(owner.isRunning());
        assertEquals(1, session.starts);

        owner.stop(FakeSession::stop);
        owner.stop(FakeSession::stop);
        assertFalse(owner.isRunning());
        assertSame(session, owner.session());
        assertEquals(1, session.stops);

        owner.start(FakeSession::start);
        assertEquals(2, session.starts);
        owner.stop(FakeSession::stop);
        owner.close(FakeSession::close);
        owner.close(FakeSession::close);
        assertFalse(owner.isRunning());
        assertNull(owner.session());
        assertEquals(1, session.closes);
    }

    @Test public void initializationFailureLeavesNoPartiallyOwnedSession() throws IOException {
        MeshService.SessionLifecycle<FakeSession> owner = new MeshService.SessionLifecycle<>();
        assertThrows(IOException.class, () -> owner.open(() -> {
            throw new IOException("Simulated store initialization failure");
        }));
        assertFalse(owner.isRunning());
        assertNull(owner.session());
        assertSame(owner.open(FakeSession::new), owner.session());
    }

    @Test public void failedOrReentrantActivationCanBeStoppedExactlyOnce() throws IOException {
        MeshService.SessionLifecycle<FakeSession> owner = new MeshService.SessionLifecycle<>();
        FakeSession session = owner.open(FakeSession::new);
        assertThrows(SecurityException.class, () -> owner.start(current -> {
            current.start();
            throw new SecurityException("Simulated partial activation");
        }));
        owner.stop(FakeSession::stop);
        assertEquals(1, session.stops);

        owner.start(current -> {
            current.start();
            owner.stop(FakeSession::stop);
        });
        owner.stop(FakeSession::stop);
        assertEquals(2, session.starts);
        assertEquals(2, session.stops);
        assertFalse(owner.isRunning());
    }

    private static final class FakeSession {
        int starts;
        int stops;
        int closes;

        void start() {
            starts++;
        }

        void stop() {
            stops++;
        }

        void close() {
            closes++;
        }
    }
}
