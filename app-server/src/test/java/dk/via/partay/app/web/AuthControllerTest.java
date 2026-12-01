package dk.via.partay.app.web;

import dk.via.partay.app.auth.AuthService;
import dk.via.partay.app.auth.HostSession;
import dk.via.partay.app.auth.LoginTicketStore;
import dk.via.partay.app.error.BadRequestException;
import dk.via.partay.app.error.ForbiddenException;
import dk.via.partay.app.error.NotPremiumException;
import dk.via.partay.app.error.UpstreamException;
import dk.via.partay.app.web.dto.HostProfileResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The callback hands the login to the Blazor client (S2-25). */
class AuthControllerTest {

    private static final String CLIENT = "http://localhost:5247";

    private AuthService auth;
    private LoginTicketStore tickets;
    private HostSession session;

    @BeforeEach
    void setUp() {
        auth = mock(AuthService.class);
        tickets = mock(LoginTicketStore.class);
        session = mock(HostSession.class);
        when(session.id()).thenReturn("host-session-1");
        when(session.displayName()).thenReturn("Alex");
    }

    private static URI location(ResponseEntity<?> r) {
        assertEquals(HttpStatus.FOUND, r.getStatusCode());
        return r.getHeaders().getLocation();
    }

    private static String param(URI uri, String name) {
        return UriComponentsBuilder.fromUri(uri).build().getQueryParams().getFirst(name);
    }

    @Test
    void aGoodLoginRedirectsToTheClientWithATicketNotTheSessionId() {
        when(auth.completeLogin("code", "state", null)).thenReturn(session);
        when(tickets.issue("host-session-1")).thenReturn("ticket-1");

        URI uri = location(new AuthController(auth, tickets, CLIENT).callback("code", "state", null));

        assertEquals("/host/signed-in", uri.getPath());
        assertEquals("ticket-1", param(uri, "ticket"));
        assertEquals(-1, uri.toString().indexOf("host-session-1"));
    }

    @Test
    void eachFailureRedirectsWithTheMatchingReason() {
        AuthController controller = new AuthController(auth, tickets, CLIENT);

        doThrow(new BadRequestException("denied")).when(auth).completeLogin(any(), any(), any());
        assertEquals("denied", param(location(controller.callback(null, "s", "access_denied")), "error"));
        assertEquals("expired", param(location(controller.callback("c", "used", null)), "error"));

        doThrow(new NotPremiumException("free")).when(auth).completeLogin("c", "s", null);
        assertEquals("not_premium", param(location(controller.callback("c", "s", null)), "error"));

        doThrow(new ForbiddenException("not on the user list")).when(auth).completeLogin("c", "s2", null);
        assertEquals("not_allowed", param(location(controller.callback("c", "s2", null)), "error"));

        doThrow(new UpstreamException(503, "down")).when(auth).completeLogin("c", "s3", null);
        assertEquals("failed", param(location(controller.callback("c", "s3", null)), "error"));
    }

    @Test
    void withoutAClientUrlTheCallbackAnswersJsonAsBefore() {
        when(auth.completeLogin("code", "state", null)).thenReturn(session);

        ResponseEntity<?> r = new AuthController(auth, tickets, "").callback("code", "state", null);

        assertEquals(HttpStatus.OK, r.getStatusCode());
        HostProfileResponse body = assertInstanceOf(HostProfileResponse.class, r.getBody());
        assertEquals("host-session-1", body.hostSessionId());
        assertNull(r.getHeaders().getLocation());
    }

    @Test
    void aTicketSwapsForTheHostOnce() {
        when(tickets.redeem("ticket-1")).thenReturn(Optional.of("host-session-1"));
        when(auth.session("host-session-1")).thenReturn(session);
        AuthController controller = new AuthController(auth, tickets, CLIENT);

        assertEquals("Alex", controller.redeem("ticket-1").displayName());

        when(tickets.redeem("ticket-1")).thenReturn(Optional.empty());
        assertThrows(BadRequestException.class, () -> controller.redeem("ticket-1"));
    }
}
