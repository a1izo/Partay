package dk.via.partay.app.auth;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoginTicketStoreTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-30T10:00:00Z"));
    private final LoginTicketStore store = new LoginTicketStore(clock);

    @Test
    void aTicketWorksOnce() {
        String ticket = store.issue("session-1");
        assertEquals(Optional.of("session-1"), store.redeem(ticket));
        assertTrue(store.redeem(ticket).isEmpty());
    }

    @Test
    void anExpiredTicketDoesNotWork() {
        String ticket = store.issue("session-1");
        clock.advance(LoginTicketStore.TTL);
        assertTrue(store.redeem(ticket).isEmpty());
    }

    @Test
    void unknownAndMissingTicketsDoNotWork() {
        assertTrue(store.redeem("made-up").isEmpty());
        assertTrue(store.redeem(null).isEmpty());
    }

    @Test
    void ticketsAreUniqueAndNotTheSessionId() {
        String a = store.issue("session-1");
        String b = store.issue("session-1");
        assertNotEquals(a, b);
        assertNotEquals("session-1", a);
        assertTrue(a.length() >= 32);
    }
}
