package dk.via.partay.app.web;

import dk.via.partay.app.error.UnauthorizedException;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.model.RankedItem;
import dk.via.partay.app.service.AlbumArtService;
import dk.via.partay.app.playback.NowPlayingView;
import dk.via.partay.app.service.QueueService;
import dk.via.partay.app.web.dto.AddSongRequest;
import dk.via.partay.app.web.dto.NowPlayingResponse;
import dk.via.partay.app.web.dto.QueueEntryResponse;
import dk.via.partay.app.web.dto.QueueItemAddedResponse;
import dk.via.partay.app.web.dto.QueueResponse;
import dk.via.partay.app.web.dto.VoteRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import dk.via.partay.app.model.Anonymity;
import dk.via.partay.app.playlist.PartyPlaylistService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/parties/{joinCode}/queue")
@Tag(name = "Queue", description = "Add songs, vote, read the ranked queue")
public class QueueController {

    static final String GUEST_HEADER = "X-Guest-Id";
    static final String HOST_HEADER = "X-Host-Session";

    private final QueueService queue;
    private final AlbumArtService covers;
    private final PartyPlaylistService hosts;

    public QueueController(QueueService queue, AlbumArtService covers) {
        this(queue, covers, null);
    }

    /** @param hosts tells whether a request comes from the host, who sees anonymous guests' names (US9) */
    @Autowired
    public QueueController(QueueService queue, AlbumArtService covers, PartyPlaylistService hosts) {
        this.queue = queue;
        this.covers = covers;
        this.hosts = hosts;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add a song by Spotify track ID",
            description = "T2 fetches title, artist and duration from Spotify. The client sends only the ID. "
                    + "The party rules apply: a guest has at most songLimitPerGuest songs waiting at a time, and a "
                    + "party with the explicit filter refuses explicit songs.")
    @ApiResponse(responseCode = "400", description = "The song is explicit and the party has the explicit filter")
    @ApiResponse(responseCode = "409", description = "The guest has used all their songs, or the song is already queued")
    public QueueItemAddedResponse add(
            @PathVariable String joinCode,
            @Parameter(in = ParameterIn.HEADER, name = GUEST_HEADER, required = true, description = "guestId from join")
            @RequestHeader(GUEST_HEADER) String guestId,
            @Valid @RequestBody AddSongRequest request) {
        QueueItemView i = queue.addSong(joinCode, guestId, request.spotifyTrackId());
        return new QueueItemAddedResponse(i.id(), i.spotifyTrackId(), i.title(), i.artist(), i.album(),
                i.durationMs(), i.addedByNickname(), i.addedAt());
    }

    @GetMapping
    @Operation(summary = "Ranked queue",
            description = "Only songs that wait (status QUEUED), ordered by score, then time added. myVote is 0 without "
                    + "X-Guest-Id. With X-Guest-Id the answer also has songLimit and songsLeft for that guest. nowPlaying is the song that plays now from the party playlist, or null.")
    public QueueResponse get(
            @PathVariable String joinCode,
            @Parameter(in = ParameterIn.HEADER, name = GUEST_HEADER, description = "optional, fills myVote")
            @RequestHeader(value = GUEST_HEADER, required = false) String guestId,
            @Parameter(in = ParameterIn.HEADER, name = HOST_HEADER,
                    description = "optional, the host sees the names of anonymous guests (US9)")
            @RequestHeader(value = HOST_HEADER, required = false) String hostSessionId) {
        QueueService.Queue q = queue.getQueue(joinCode, guestId);
        return toResponse(q, guestId, isHost(q, hostSessionId));
    }

    /** The queue as a guest (or anyone without a header) sees it. */
    public QueueResponse get(String joinCode, String guestId) {
        return get(joinCode, guestId, null);
    }

    @PutMapping("/{itemId}/vote")
    @Operation(summary = "Vote up (1), down (-1) or clear (0)",
            description = "A new vote replaces the old one. Returns the full ranked queue.")
    public QueueResponse vote(
            @PathVariable String joinCode,
            @PathVariable long itemId,
            @Parameter(in = ParameterIn.HEADER, name = GUEST_HEADER, required = true, description = "guestId from join")
            @RequestHeader(GUEST_HEADER) String guestId,
            @Valid @RequestBody VoteRequest request) {
        return toResponse(queue.vote(joinCode, guestId, itemId, request.value()), guestId, false);
    }

    @DeleteMapping("/{itemId}")
    @Operation(summary = "Remove a song (host only)",
            description = "The song gets status REMOVED, leaves the ranked queue and is removed from the Spotify "
                    + "playlist. A Spotify failure does not undo the removal. Send the hostSessionId of the host "
                    + "who created the party as X-Host-Session. Returns the full ranked queue, like GET.")
    @ApiResponse(responseCode = "401", description = "Missing or unknown host session")
    @ApiResponse(responseCode = "403", description = "The session is not the host of this party")
    @ApiResponse(responseCode = "404", description = "Unknown party, or the song is not in the queue (also when already removed)")
    @ApiResponse(responseCode = "409", description = "The song plays now. Skip it in the Spotify app")
    public QueueResponse remove(
            @PathVariable String joinCode,
            @PathVariable long itemId,
            @Parameter(in = ParameterIn.HEADER, name = HOST_HEADER, required = true,
                    description = "hostSessionId from the Spotify login")
            @RequestHeader(value = HOST_HEADER, required = false) String hostSessionId) {
        if (hostSessionId == null || hostSessionId.isBlank()) {
            throw new UnauthorizedException("Header X-Host-Session is required");
        }
        return toResponse(queue.removeSong(joinCode, hostSessionId, itemId), null, true); // removeSong checked the host
    }

    /** @param guestId when given and a member of the party, the answer says how many songs this guest has left */
    private boolean isHost(QueueService.Queue q, String hostSessionId) {
        return hosts != null && hosts.isHostOfParty(q.party().id(), hostSessionId);
    }

    /**
     * @param guestId when given and a member of the party, the answer says how many songs this guest has left
     * @param host    the viewer is the host and sees the names of anonymous guests
     */
    private QueueResponse toResponse(QueueService.Queue q, String guestId, boolean host) {
        Integer songLimit = null;
        Integer songsLeft = null;
        if (guestId != null && !guestId.isBlank()) {
            songLimit = q.party().rules().songLimitPerGuest();
            songsLeft = QueueService.songsLeft(q, guestId.trim());
        }
        NowPlayingView n = q.nowPlaying();
        NowPlayingResponse nowPlaying = n == null ? null : new NowPlayingResponse(n.spotifyTrackId(), n.title(),
                n.artist(), n.album(), n.durationMs(), n.progressMs(), n.isPlaying(), n.queueItemId(),
                Anonymity.nameFor(n.addedByNickname(), n.addedByAnonymous(), n.addedByGuestId(), guestId, host),
                covers.coverFor(n.spotifyTrackId()));
        return new QueueResponse(q.party().joinCode(), q.party().name(),
                q.items().stream().map(r -> toEntry(r, guestId, host)).toList(), nowPlaying, songLimit, songsLeft,
                q.party().ended() ? Boolean.TRUE : null);
    }

    private QueueEntryResponse toEntry(RankedItem r, String viewerGuestId, boolean host) {
        QueueItemView i = r.item();
        return new QueueEntryResponse(r.position(), i.id(), i.spotifyTrackId(), i.title(), i.artist(), i.album(),
                Anonymity.nameFor(i.addedByNickname(), i.addedByAnonymous(), i.addedByGuestId(), viewerGuestId, host), r.score(), r.upvotes(), r.downvotes(), r.myVote(), i.durationMs(), i.addedAt(),
                i.status(), covers.coverFor(i.spotifyTrackId()));
    }
}
