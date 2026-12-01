package dk.via.partay.app.service;

import com.github.benmanes.caffeine.cache.Cache;
import dk.via.partay.app.error.BadRequestException;
import dk.via.partay.app.error.ConflictException;
import dk.via.partay.app.error.NotFoundException;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.model.RankedItem;
import dk.via.partay.app.playlist.PartyPlaylistService;
import dk.via.partay.app.playlist.PlaylistSyncService;
import dk.via.partay.app.spotify.SpotifyClient;
import dk.via.partay.app.spotify.TrackInfo;
import dk.via.partay.app.trace.TraceRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.regex.Pattern;

/** Queue and vote rules. */
@Service
public class QueueService {

    private static final Logger log = LoggerFactory.getLogger(QueueService.class);
    private static final Pattern TRACK_ID = Pattern.compile("^[0-9A-Za-z]{22}$");

    private final DataClient data;
    private final SpotifyClient spotify;
    private final PartyService parties;
    private final Cache<String, TrackInfo> trackCache;
    private final TraceRecorder traces;
    private final PartyPlaylistService playlists;
    private final PlaylistSyncService playlistSync;

    public QueueService(DataClient data, SpotifyClient spotify, PartyService parties,
                        Cache<String, TrackInfo> trackCache, TraceRecorder traces, PartyPlaylistService playlists,
                        PlaylistSyncService playlistSync) {
        this.data = data;
        this.spotify = spotify;
        this.parties = parties;
        this.trackCache = trackCache;
        this.traces = traces;
        this.playlists = playlists;
        this.playlistSync = playlistSync;
    }

    public record Queue(PartyView party, List<RankedItem> items) {
    }

    /** The client sends only the track ID. Title, artist and duration always come from Spotify. */
    public QueueItemView addSong(String joinCode, String guestId, String rawTrackId) {
        String trackId = rawTrackId == null ? "" : rawTrackId.trim();
        if (!TRACK_ID.matcher(trackId).matches()) {
            throw new BadRequestException("spotifyTrackId must be 22 letters or digits");
        }
        PartyService.Member member = parties.requireMember(joinCode, guestId);

        TrackInfo track = trackCache.getIfPresent(trackId);
        if (track != null) {
            log.info("[T2] cache hit track {}", trackId);
            traces.hop("CACHE", "track " + trackId, "HIT", 0);
        } else {
            track = spotify.getTrack(trackId);
            trackCache.put(trackId, track);
        }

        QueueItemView item;
        try {
            item = data.addQueueItem(member.party().id(), track.spotifyTrackId(), track.title(), track.artist(),
                    track.album(), track.durationMs(), member.guest().id());
        } catch (ConflictException e) {
            item = requeueRemoved(member.party().id(), trackId);
        }
        addToPlaylist(member.party().id(), trackId);
        requestPlaylistSync(member.party().id());
        return item;
    }

    /** The queue in Partay is the source of truth: a Spotify failure is logged and the queue item stays. */
    private void addToPlaylist(long partyId, String trackId) {
        long start = System.nanoTime();
        try {
            playlists.addTrack(partyId, trackId);
        } catch (RuntimeException e) {
            log.warn("[T2] could not add track {} to the Spotify playlist of party {}: {}", trackId, partyId,
                    e.getMessage());
            traces.hop("SPOTIFY", "playlist add " + trackId, "FAILED", (System.nanoTime() - start) / 1_000_000);
        }
    }

    /** value 1 or -1 replaces any earlier vote by this guest; 0 clears it. Returns the ranked queue. */
    public Queue vote(String joinCode, String guestId, long itemId, Integer value) {
        if (value == null || value < -1 || value > 1) {
            throw new BadRequestException("Vote value must be -1, 0 or 1");
        }
        PartyService.Member member = parties.requireMember(joinCode, guestId);
        List<QueueItemView> items = visible(data.listQueueItems(member.party().id()));
        if (items.stream().noneMatch(i -> i.id() == itemId)) {
            throw new NotFoundException("Queue item " + itemId + " not found in party " + member.party().joinCode());
        }
        if (value == 0) {
            data.deleteVote(itemId, member.guest().id()); // clearing a vote that does not exist is fine
        } else {
            data.upsertVote(itemId, member.guest().id(), value);
        }
        requestPlaylistSync(member.party().id());
        return new Queue(member.party(),
                QueueRanker.rank(items, data.listVotes(member.party().id()), member.guest().id()));
    }

    /** @param guestId optional, only used for myVote */
    public Queue getQueue(String joinCode, String guestId) {
        PartyView party = parties.getParty(joinCode);
        String me = guestId == null || guestId.isBlank() ? null : guestId.trim();
        return new Queue(party,
                QueueRanker.rank(visible(data.listQueueItems(party.id())), data.listVotes(party.id()), me));
    }

    /**
     * The host removes a song: it gets status REMOVED and leaves the Spotify playlist. A Spotify failure is
     * logged and the removal in Partay stays. Returns the new ranked queue.
     *
     * @throws dk.via.partay.app.error.UnauthorizedException host session unknown
     * @throws dk.via.partay.app.error.ForbiddenException    the session is not the host of this party
     * @throws NotFoundException                              the item is not in this party, or is already removed or played
     * @throws ConflictException                              the song plays now
     */
    public Queue removeSong(String joinCode, String hostSessionId, long itemId) {
        PartyView party = parties.getParty(joinCode);
        playlists.requireHostOfParty(party.id(), hostSessionId);
        QueueItemView item = visible(data.listQueueItems(party.id())).stream()
                .filter(i -> i.id() == itemId)
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Queue item " + itemId + " not found in party " + party.joinCode()));
        if (QueueItemView.PLAYING.equals(item.status())) {
            throw new ConflictException("This song is playing now. Skip it in the Spotify app.");
        }
        data.updateQueueItemStatus(party.id(), itemId, QueueItemView.REMOVED);
        removeFromPlaylist(party.id(), item.spotifyTrackId());
        return new Queue(party,
                QueueRanker.rank(visible(data.listQueueItems(party.id())), data.listVotes(party.id()), null));
    }

    /** The queue in Partay is the source of truth: a Spotify failure is logged and the removal stays. */
    private void removeFromPlaylist(long partyId, String trackId) {
        long start = System.nanoTime();
        try {
            playlists.removeTrack(partyId, trackId);
        } catch (RuntimeException e) {
            log.warn("[T2] could not remove track {} from the Spotify playlist of party {}: {}", trackId, partyId,
                    e.getMessage());
            traces.hop("SPOTIFY", "playlist remove " + trackId, "FAILED", (System.nanoTime() - start) / 1_000_000);
        }
    }

    /** A song that was removed can be added again: it goes back to QUEUED. Any other duplicate stays a conflict. */
    private QueueItemView requeueRemoved(long partyId, String trackId) {
        QueueItemView removed = data.listQueueItems(partyId).stream()
                .filter(i -> i.spotifyTrackId().equalsIgnoreCase(trackId) && QueueItemView.REMOVED.equals(i.status()))
                .findFirst()
                .orElseThrow(() -> new ConflictException("This song is already in the queue"));
        return data.updateQueueItemStatus(partyId, removed.id(), QueueItemView.QUEUED);
    }

    /** Songs that were removed or already played are not in the ranked queue. */
    private static List<QueueItemView> visible(List<QueueItemView> items) {
        return items.stream()
                .filter(i -> !QueueItemView.REMOVED.equals(i.status()) && !QueueItemView.PLAYED.equals(i.status()))
                .toList();
    }

    /** Plans the reorder of the Spotify playlist. It must never break the queue operation. */
    private void requestPlaylistSync(long partyId) {
        try {
            playlistSync.requestSync(partyId);
        } catch (RuntimeException e) {
            log.warn("[T2] could not plan the playlist sync of party {}: {}", partyId, e.getMessage());
        }
    }
}
