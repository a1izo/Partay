package dk.via.partay.app.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One-time tickets that hand a finished login over to the Blazor client.
 * After the Spotify callback the browser goes to the client with a ticket in the URL, not the host session id.
 * The client server swaps the ticket for the session once. A ticket lives 2 minutes. In memory only.
 */
@Component
public class LoginTicketStore {

    public static final Duration TTL = Duration.ofMinutes(2);

    private record Ticket(String hostSessionId, Instant expiresAt) {
    }

    private final ConcurrentHashMap<String, Ticket> tickets = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final Clock clock;

    @Autowired
    public LoginTicketStore() {
        this(Clock.systemUTC());
    }

    LoginTicketStore(Clock clock) {
        this.clock = clock;
    }

    public String issue(String hostSessionId) {
        Instant now = clock.instant();
        tickets.values().removeIf(t -> !now.isBefore(t.expiresAt()));
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        tickets.put(ticket, new Ticket(hostSessionId, now.plus(TTL)));
        return ticket;
    }

    /** Returns the host session id and removes the ticket. Empty when the ticket is unknown, used or expired. */
    public Optional<String> redeem(String ticket) {
        if (ticket == null) {
            return Optional.empty();
        }
        Ticket t = tickets.remove(ticket);
        if (t == null || !clock.instant().isBefore(t.expiresAt())) {
            return Optional.empty();
        }
        return Optional.of(t.hostSessionId());
    }
}
