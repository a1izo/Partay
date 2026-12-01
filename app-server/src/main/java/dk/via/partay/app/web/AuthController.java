package dk.via.partay.app.web;

import dk.via.partay.app.auth.AuthService;
import dk.via.partay.app.auth.HostSession;
import dk.via.partay.app.auth.LoginTicketStore;
import dk.via.partay.app.error.BadRequestException;
import dk.via.partay.app.error.ForbiddenException;
import dk.via.partay.app.error.NotPremiumException;
import dk.via.partay.app.web.dto.HostProfileResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;

@RestController
@RequestMapping("/api/auth")
@Tag(name = "Auth", description = "Host login with Spotify (Authorization Code with PKCE)")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final AuthService auth;
    private final LoginTicketStore tickets;
    private final String clientUrl;

    public AuthController(AuthService auth, LoginTicketStore tickets,
                          @Value("${partay.client-url:}") String clientUrl) {
        this.auth = auth;
        this.tickets = tickets;
        this.clientUrl = clientUrl == null ? "" : clientUrl.strip();
    }

    @GetMapping("/login")
    @Operation(summary = "Start the Spotify login",
            description = "Open this URL in a browser, not in Swagger. Use 127.0.0.1, not localhost, so the redirect "
                    + "URI matches the one in the Spotify dashboard. Answers 302 to the Spotify consent page.")
    @ApiResponse(responseCode = "302", description = "Redirect to accounts.spotify.com/authorize")
    public ResponseEntity<Void> login() {
        return ResponseEntity.status(HttpStatus.FOUND).location(auth.loginUri()).build();
    }

    @GetMapping("/callback")
    @Operation(summary = "Spotify redirects here after the login",
            description = "When partay.client-url is set (the Blazor Web App), answers 302 to "
                    + "{client-url}/host/signed-in with ?ticket=... on success or ?error=denied|expired|not_premium|"
                    + "not_allowed|failed. The client swaps the ticket at POST /api/auth/tickets/{ticket}. "
                    + "When partay.client-url is empty, returns the host profile as JSON instead, as before: "
                    + "400 for an unknown, expired or used state or a denied login, 403 when not Premium.")
    public ResponseEntity<?> callback(@RequestParam(required = false) String code,
                                      @RequestParam(required = false) String state,
                                      @RequestParam(required = false) String error) {
        if (clientUrl.isEmpty()) {
            return ResponseEntity.ok(toResponse(auth.completeLogin(code, state, error)));
        }
        UriComponentsBuilder target = UriComponentsBuilder.fromUriString(clientUrl).path("/host/signed-in");
        try {
            HostSession session = auth.completeLogin(code, state, error);
            target.queryParam("ticket", tickets.issue(session.id()));
        } catch (RuntimeException e) {
            String reason = reasonFor(e, error);
            log.warn("[T2] Host login failed ({}): {}", reason, e.getMessage());
            target.queryParam("error", reason);
        }
        URI location = target.build().encode().toUri();
        return ResponseEntity.status(HttpStatus.FOUND).location(location).build();
    }

    @PostMapping("/tickets/{ticket}")
    @Operation(summary = "Swap a login ticket for the host session",
            description = "Called by the Blazor Web App server after the redirect from /callback. A ticket works "
                    + "once and lives 2 minutes. Returns the host profile with the hostSessionId to send as "
                    + "X-Host-Session.")
    @ApiResponse(responseCode = "400", description = "Unknown, expired or used ticket")
    public HostProfileResponse redeem(@PathVariable String ticket) {
        String hostSessionId = tickets.redeem(ticket)
                .orElseThrow(() -> new BadRequestException("Unknown, expired or used login ticket"));
        return toResponse(auth.session(hostSessionId));
    }

    @GetMapping("/me")
    @Operation(summary = "The logged-in host", description = "401 when the host session is missing or unknown.")
    public HostProfileResponse me(@Parameter(description = "hostSessionId from the login callback")
                                  @RequestHeader(value = "X-Host-Session", required = false) String hostSessionId) {
        return toResponse(auth.session(hostSessionId));
    }

    /** The UC1 alternate the client shows: 3a denied, 3b expired, 4a not_premium, 4b not_allowed, else failed. */
    static String reasonFor(RuntimeException e, String spotifyError) {
        if (spotifyError != null && !spotifyError.isBlank()) {
            return "denied";
        }
        if (e instanceof NotPremiumException) {
            return "not_premium";
        }
        if (e instanceof ForbiddenException) {
            return "not_allowed";
        }
        if (e instanceof BadRequestException) {
            return "expired";
        }
        return "failed";
    }

    private static HostProfileResponse toResponse(HostSession s) {
        return new HostProfileResponse(s.id(), s.spotifyUserId(), s.displayName(), s.product());
    }
}
