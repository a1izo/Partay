package dk.via.partay.app.web;

import dk.via.partay.app.error.UnauthorizedException;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.GuestView;
import dk.via.partay.app.model.PartyRules;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.playlist.PartyPlaylist;
import dk.via.partay.app.playlist.PartyPlaylistService;
import dk.via.partay.app.service.PartyService;
import dk.via.partay.app.service.EndPartyService;
import dk.via.partay.app.web.dto.CreatePartyRequest;
import dk.via.partay.app.web.dto.EndPartyRequest;
import dk.via.partay.app.web.dto.EndPartyResponse;
import dk.via.partay.app.web.dto.GuestSummary;
import dk.via.partay.app.web.dto.JoinPartyRequest;
import dk.via.partay.app.web.dto.JoinPartyResponse;
import dk.via.partay.app.web.dto.PartyResponse;
import dk.via.partay.app.web.dto.PlaylistResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/parties")
@Tag(name = "Parties", description = "Create a party and join it")
public class PartyController {

    private static final Logger log = LoggerFactory.getLogger(PartyController.class);

    private final PartyService parties;
    private final PartyPlaylistService playlists;
    private final EndPartyService endings;

    public PartyController(PartyService parties, PartyPlaylistService playlists) {
        this(parties, playlists, null);
    }

    @Autowired
    public PartyController(PartyService parties, PartyPlaylistService playlists, EndPartyService endings) {
        this.parties = parties;
        this.playlists = playlists;
        this.endings = endings;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create a party",
            description = "The host gets a 6-character join code and a guestId. Optional rules: theme (one label), "
                    + "explicitFilter, songLimitPerGuest (1 to 10, default 3). With the X-Host-Session header "
                    + "the party stores the host's Spotify user and gets a private playlist on the host's "
                    + "Spotify account, and the response carries playlistId and playlistUrl. Without the header "
                    + "there is no playlist and the response has no playlist fields. If Spotify fails after the "
                    + "party exists, the party is kept and the playlist fields are missing. 401: unknown host session.")
    public PartyResponse create(
            @Valid @RequestBody CreatePartyRequest request,
            @Parameter(description = "Optional. hostSessionId from the Spotify login (/api/auth/login).")
            @RequestHeader(value = "X-Host-Session", required = false) String hostSessionId) {
        String hostSpotifyUserId = null;
        if (hostSessionId != null) {
            hostSpotifyUserId = playlists.requireHost(hostSessionId); // 401 before any party exists
        }
        PartyRules rules = new PartyRules(request.theme(),
                request.explicitFilter() != null && request.explicitFilter(),
                request.songLimitPerGuest() == null ? PartyRules.DEFAULT_SONG_LIMIT : request.songLimitPerGuest(),
                false);
        DataClient.CreatedParty created = parties.createParty(request.name(), request.hostNickname(), rules,
                hostSpotifyUserId);
        PartyView p = created.party();
        GuestView host = created.host();
        GuestSummary hostSummary = new GuestSummary(host.id(), host.nickname(), host.role());

        PartyPlaylist playlist = null;
        if (hostSessionId != null) {
            try {
                playlist = playlists.createFor(p.id(), p.name(), p.joinCode(), hostSessionId);
            } catch (RuntimeException e) {
                // The party is already stored. Keep it and let the host see that no playlist exists.
                log.warn("[T2] party {} created, but its Spotify playlist failed: {}", p.id(), e.getMessage());
            }
        }
        return new PartyResponse(p.id(), p.joinCode(), p.name(), p.createdAt(), hostSummary,
                playlist == null ? null : playlist.playlistId(), playlist == null ? null : playlist.playlistUrl(),
                p.rules());
    }

    @GetMapping("/{joinCode}")
    @Operation(summary = "Look up a party by join code", description = "Join codes are case-insensitive. "
            + "The response carries the party rules.")
    public PartyResponse get(@PathVariable String joinCode) {
        PartyView p = parties.getParty(joinCode);
        return new PartyResponse(p.id(), p.joinCode(), p.name(), p.createdAt(), null, null, null, p.rules(),
                p.endedAt());
    }

    @PostMapping("/{joinCode}/end")
    @Operation(summary = "End the party (host only)",
            description = "US12, Figma Host 5. Closes the party: nobody can join, add or vote after this (409), "
                    + "the queue can still be read and has ended true. keepPlaylist false removes the playlist "
                    + "from the host's Spotify account. A Spotify failure does not stop the end: playlistRemoved "
                    + "is then false. Ending a party that has ended already answers 200 again.")
    @ApiResponse(responseCode = "401", description = "Missing or unknown host session")
    @ApiResponse(responseCode = "403", description = "The session is not the host of this party")
    @ApiResponse(responseCode = "404", description = "No party with this join code")
    public EndPartyResponse end(
            @PathVariable String joinCode,
            @RequestBody(required = false) EndPartyRequest request,
            @Parameter(description = "hostSessionId from the Spotify login")
            @RequestHeader(value = "X-Host-Session", required = false) String hostSessionId) {
        if (hostSessionId == null || hostSessionId.isBlank()) {
            throw new UnauthorizedException("Header X-Host-Session is required");
        }
        boolean keep = request == null || request.keepPlaylist();
        EndPartyService.Result r = endings.end(joinCode, hostSessionId.trim(), keep);
        return new EndPartyResponse(r.party().joinCode(), r.endedAt(), r.playlistKept(), r.playlistRemoved(),
                r.playlistUrl(), r.songsPlayed());
    }

    @GetMapping("/{joinCode}/playlist")
    @Operation(summary = "The Spotify playlist of a party (host only)",
            description = "Send the hostSessionId of the host who created the party as X-Host-Session.")
    @ApiResponse(responseCode = "401", description = "Missing or unknown host session")
    @ApiResponse(responseCode = "403", description = "The session is not the host of this party")
    @ApiResponse(responseCode = "404", description = "No party with this join code, or the party has no playlist")
    public PlaylistResponse playlist(
            @PathVariable String joinCode,
            @Parameter(description = "hostSessionId from the Spotify login")
            @RequestHeader(value = "X-Host-Session", required = false) String hostSessionId) {
        if (hostSessionId == null) {
            throw new UnauthorizedException("Header X-Host-Session is required");
        }
        playlists.requireHost(hostSessionId); // 401 before the party lookup
        PartyView p = parties.getParty(joinCode);
        PartyPlaylist playlist = playlists.requireForHost(p.id(), hostSessionId);
        return new PlaylistResponse(playlist.playlistId(), playlist.playlistUrl());
    }

    @PostMapping("/{joinCode}/playlist")
    @Operation(summary = "Try the Spotify playlist again (host only)",
            description = "For a party whose playlist failed when it was created (UC1 6a). Answers the existing "
                    + "playlist when there already is one. Send the hostSessionId of the host who created the party.")
    @ApiResponse(responseCode = "401", description = "Missing or unknown host session")
    @ApiResponse(responseCode = "403", description = "The session did not create this party")
    @ApiResponse(responseCode = "502", description = "Spotify failed again")
    public PlaylistResponse retryPlaylist(
            @PathVariable String joinCode,
            @Parameter(description = "hostSessionId from the Spotify login")
            @RequestHeader(value = "X-Host-Session", required = false) String hostSessionId) {
        if (hostSessionId == null) {
            throw new UnauthorizedException("Header X-Host-Session is required");
        }
        playlists.requireHost(hostSessionId);
        PartyView p = parties.getParty(joinCode);
        PartyPlaylist playlist = playlists.retryFor(p.id(), p.name(), p.joinCode(), hostSessionId);
        return new PlaylistResponse(playlist.playlistId(), playlist.playlistUrl());
    }

    @PostMapping("/{joinCode}/guests")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Join a party with a nickname", description = "Returns the guestId to send as X-Guest-Id. "
            + "With anonymous true, other guests see \"Anonymous guest\" on this guest's songs (US9). The host still "
            + "sees the nickname.")
    public JoinPartyResponse join(@PathVariable String joinCode, @Valid @RequestBody JoinPartyRequest request) {
        PartyService.Member m = request.isAnonymous() ? parties.join(joinCode, request.nickname(), true)
                : parties.join(joinCode, request.nickname());
        return new JoinPartyResponse(m.guest().id(), m.guest().nickname(), m.guest().role(), m.party().id(),
                m.party().joinCode(), m.guest().anonymous());
    }
}
