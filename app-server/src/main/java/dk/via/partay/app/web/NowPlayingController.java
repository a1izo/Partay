package dk.via.partay.app.web;

import dk.via.partay.app.model.Anonymity;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.playback.NowPlayingService;
import dk.via.partay.app.playlist.PartyPlaylistService;
import dk.via.partay.app.service.AlbumArtService;
import dk.via.partay.app.service.PartyService;
import dk.via.partay.app.web.dto.NowPlayingResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/parties/{joinCode}/now-playing")
@Tag(name = "Now playing", description = "The song the host plays in the Spotify app")
public class NowPlayingController {

    private final PartyService parties;
    private final NowPlayingService nowPlaying;
    private final AlbumArtService covers;

    private final PartyPlaylistService hosts;

    public NowPlayingController(PartyService parties, NowPlayingService nowPlaying, AlbumArtService covers) {
        this(parties, nowPlaying, covers, null);
    }

    @Autowired
    public NowPlayingController(PartyService parties, NowPlayingService nowPlaying, AlbumArtService covers,
                                PartyPlaylistService hosts) {
        this.parties = parties;
        this.nowPlaying = nowPlaying;
        this.covers = covers;
        this.hosts = hosts;
    }

    @GetMapping
    @Operation(summary = "The song that plays now",
            description = "T2 reads the playback state of the host's Spotify account every few seconds. The answer "
                    + "is the song that plays from the party playlist, with its progress. 204 when nothing plays "
                    + "from the party playlist (other playlist, nothing playing, party without playlist). "
                    + "queueItemId and addedByNickname are null for a song that is not in the queue. "
                    + "No header is needed, like GET queue.")
    @ApiResponse(responseCode = "200", description = "A song of the party playlist plays or is paused")
    @ApiResponse(responseCode = "204", description = "Nothing plays from the party playlist")
    @ApiResponse(responseCode = "404", description = "No party with this join code")
    public ResponseEntity<NowPlayingResponse> get(
            @PathVariable String joinCode,
            @Parameter(in = ParameterIn.HEADER, name = "X-Guest-Id", description = "optional")
            @RequestHeader(value = "X-Guest-Id", required = false) String guestId,
            @Parameter(in = ParameterIn.HEADER, name = "X-Host-Session",
                    description = "optional, the host sees the names of anonymous guests (US9)")
            @RequestHeader(value = "X-Host-Session", required = false) String hostSessionId) {
        PartyView party = parties.getParty(joinCode);
        boolean host = hosts != null && hosts.isHostOfParty(party.id(), hostSessionId);
        return nowPlaying.view(party.id())
                .map(v -> ResponseEntity.ok(new NowPlayingResponse(v.spotifyTrackId(), v.title(), v.artist(), v.album(),
                        v.durationMs(), v.progressMs(), v.isPlaying(), v.queueItemId(),
                        Anonymity.nameFor(v.addedByNickname(), v.addedByAnonymous(), v.addedByGuestId(), guestId, host),
                        covers.coverFor(v.spotifyTrackId()))))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    /** Now playing as a guest sees it. */
    public ResponseEntity<NowPlayingResponse> get(String joinCode) {
        return get(joinCode, null, null);
    }
}
