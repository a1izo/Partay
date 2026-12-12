package dk.via.partay.app.service;

import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.playback.NowPlayingStore;
import dk.via.partay.app.playlist.PartyPlaylist;
import dk.via.partay.app.playlist.PartyPlaylistService;
import dk.via.partay.app.ws.QueueLiveNotifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * US12 (UC8): the host ends the party. The party closes for joins, adds and votes, the guests get a live
 * update, the now-playing poller stops and the playlist is kept or removed from the host's Spotify account.
 */
@Service
public class EndPartyService {

    private static final Logger log = LoggerFactory.getLogger(EndPartyService.class);

    public record Result(PartyView party, boolean playlistKept, boolean playlistRemoved, String playlistUrl,
                         int songsPlayed) {
        public Instant endedAt() {
            return party.endedAt();
        }
    }

    private final PartyService parties;
    private final PartyPlaylistService playlists;
    private final DataClient data;
    private final NowPlayingStore nowPlaying;
    private final QueueLiveNotifier liveUpdates;

    public EndPartyService(PartyService parties, PartyPlaylistService playlists, DataClient data,
                           NowPlayingStore nowPlaying, QueueLiveNotifier liveUpdates) {
        this.parties = parties;
        this.playlists = playlists;
        this.data = data;
        this.nowPlaying = nowPlaying;
        this.liveUpdates = liveUpdates;
    }

    /**
     * @throws dk.via.partay.app.error.UnauthorizedException host session unknown
     * @throws dk.via.partay.app.error.ForbiddenException     the session is not the host of this party
     * @throws dk.via.partay.app.error.NotFoundException      no party with this join code
     */
    public Result end(String joinCode, String hostSessionId, boolean keepPlaylist) {
        PartyView party = parties.getParty(joinCode);
        playlists.requireHostOfParty(party.id(), hostSessionId);
        String playlistUrl = playlists.find(party.id()).map(PartyPlaylist::playlistUrl).orElse(null);

        PartyView ended = party.ended() ? party : data.endParty(party.id());
        boolean removed = playlists.endParty(party.id(), !keepPlaylist);
        nowPlaying.clear(party.id());
        int played = (int) data.listQueueItems(party.id()).stream()
                .filter(i -> QueueItemView.PLAYED.equals(i.status()) || QueueItemView.PLAYING.equals(i.status()))
                .count();
        try {
            liveUpdates.notifyQueueChanged(party.id(), party.joinCode(), "party_ended");
        } catch (RuntimeException e) {
            log.warn("[T2] could not tell the guests that party {} ended: {}", party.id(), e.getMessage());
        }
        log.info("[T2] party {} ended, playlist {}", party.id(), keepPlaylist ? "kept" : removed ? "removed" : "not removed");
        return new Result(ended, keepPlaylist && playlistUrl != null, removed, keepPlaylist ? playlistUrl : null, played);
    }
}
