package dk.via.partay.app.service;

import com.github.benmanes.caffeine.cache.Cache;
import dk.via.partay.app.error.BadRequestException;
import dk.via.partay.app.error.ConflictException;
import dk.via.partay.app.error.NotFoundException;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.model.RankedItem;
import dk.via.partay.app.playback.NowPlayingService;
import dk.via.partay.app.playback.NowPlayingView;
import dk.via.partay.app.playlist.PartyPlaylistService;
import dk.via.partay.app.playlist.PlaylistSyncService;
import dk.via.partay.app.spotify.SpotifyClient;
import dk.via.partay.app.spotify.TrackInfo;
import dk.via.partay.app.trace.TraceRecorder;
import dk.via.partay.app.ws.QueueLiveNotifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
    private final NowPlayingService nowPlaying;
    private final QueueLiveNotifier liveUpdates;

    public QueueService(DataClient data, SpotifyClient spotify, PartyService parties,
                        Cache<String, TrackInfo> trackCache, TraceRecorder traces, PartyPlaylistService playlists,
                        PlaylistSyncService playlistSync, NowPlayingService nowPlaying) {
        this(data, spotify, parties, trackCache, traces, playlists, playlistSync, nowPlaying, QueueLiveNotifier.NOOP);
    }

    @Autowired
    public QueueService(DataClient data, SpotifyClient spotify, PartyService parties,
                        Cache<String, TrackInfo> trackCache, TraceRecorder traces, PartyPlaylistService playlists,
                        PlaylistSyncService playlistSync, NowPlayingService nowPlaying,
                        QueueLiveNotifier liveUpdates) {
        this.data = data;
        this.spotify = spotify;
        this.parties = parties;
        this.trackCache = trackCache;
        this.traces = traces;
        this.playlists = playlists;
        this.playlistSync = playlistSync;
        this.nowPlaying = nowPlaying;
        this.liveUpdates = liveUpdates;
    }

    /** @param items only the QUEUED songs, ranked. The song that plays now is not in the list. */
    public record Queue(PartyView party, List<RankedItem> items, NowPlayingView nowPlaying) {

        public Queue(PartyView party, List<RankedItem> items) {
            this(party, items, null);
        }
    }

    /** The client sends only the track ID. Title, artist and duration always come from Spotify. */
    public QueueItemView addSong(String joinCode, String guestId, String rawTrackId) {
        String trackId = rawTrackId == null ? "" : rawTrackId.trim();
        if (!TRACK_ID.matcher(trackId).matches()) {
            throw new BadRequestException("spotifyTrackId must be 22 letters or digits");
        }
        PartyService.Member member = parties.requireMember(joinCode, guestId);
        requireSongsLeft(member);

        TrackInfo track = trackCache.getIfPresent(trackId);
        if (track != null) {
            log.info("[T2] cache hit track {}", trackId);
            traces.hop("CACHE", "track " + trackId, "HIT", 0);
        } else {
            track = spotify.getTrack(trackId);
            trackCache.put(trackId, track);
        }
        if (member.party().rules().explicitFilter() && track.explicit()) {
            throw new BadRequestException("This party does not allow explicit songs");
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
        notifyLiveUpdate(member.party().id(), member.party().joinCode(), "song_added");
        return item;
    }

    /**
     * US8: a guest has at most {@code songLimitPerGuest} songs waiting in the queue at a time. A song that plays,
     * has played or was removed does not count, so the guest can add another one then.
     *
     * @throws ConflictException the guest has used all their songs
     */
    private void requireSongsLeft(PartyService.Member member) {
        int limit = member.party().rules().songLimitPerGuest();
        long waiting = QueueItemView.queued(data.listQueueItems(member.party().id())).stream()
                .filter(i -> member.guest().id().equalsIgnoreCase(i.addedByGuestId()))
                .count();
        if (waiting >= limit) {
            throw new ConflictException("You already have " + limit + (limit == 1 ? " song" : " songs")
                    + " in the queue. Add another one when one of them has played.");
        }
    }

    /**
     * How many songs this guest can still add: the party limit minus their songs that wait in {@code queue}.
     * Never below 0.
     */
    public static int songsLeft(Queue queue, String guestId) {
        long waiting = queue.items().stream()
                .filter(r -> guestId.equalsIgnoreCase(r.item().addedByGuestId()))
                .count();
        return (int) Math.max(0, queue.party().rules().songLimitPerGuest() - waiting);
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
        List<QueueItemView> items = data.listQueueItems(member.party().id());
        QueueItemView item = findItem(items, itemId);
        if (item == null || QueueItemView.REMOVED.equals(item.status()) || QueueItemView.PLAYED.equals(item.status())) {
            throw new NotFoundException("Queue item " + itemId + " not found in party " + member.party().joinCode());
        }
        if (QueueItemView.PLAYING.equals(item.status())) {
            throw new ConflictException("This song is already playing");
        }
        if (value == 0) {
            data.deleteVote(itemId, member.guest().id()); // clearing a vote that does not exist is fine
        } else {
            data.upsertVote(itemId, member.guest().id(), value);
        }
        requestPlaylistSync(member.party().id());
        notifyLiveUpdate(member.party().id(), member.party().joinCode(), "vote");
        return new Queue(member.party(),
                QueueRanker.rank(QueueItemView.queued(items), data.listVotes(member.party().id()), member.guest().id()),
                nowPlaying.view(member.party().id(), items).orElse(null));
    }

    /**
     * The ranked queue: only QUEUED songs. The song that plays now is in {@code nowPlaying}, not in the list.
     *
     * @param guestId optional, only used for myVote
     */
    public Queue getQueue(String joinCode, String guestId) {
        PartyView party = parties.getParty(joinCode);
        liveUpdates.rememberParty(party.id(), party.joinCode());
        String me = guestId == null || guestId.isBlank() ? null : guestId.trim();
        List<QueueItemView> items = data.listQueueItems(party.id());
        return new Queue(party,
                QueueRanker.rank(QueueItemView.queued(items), data.listVotes(party.id()), me),
                nowPlaying.view(party.id(), items).orElse(null));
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
        // The unfiltered list: a PLAYING song is not in the ranked queue, but removing it is a 409, not a 404.
        QueueItemView item = findItem(data.listQueueItems(party.id()), itemId);
        if (item == null || QueueItemView.REMOVED.equals(item.status()) || QueueItemView.PLAYED.equals(item.status())) {
            throw new NotFoundException("Queue item " + itemId + " not found in party " + party.joinCode());
        }
        if (QueueItemView.PLAYING.equals(item.status())) {
            throw new ConflictException("This song is playing now. Skip it in the Spotify app.");
        }
        data.updateQueueItemStatus(party.id(), itemId, QueueItemView.REMOVED);
        removeFromPlaylist(party.id(), item.spotifyTrackId());
        notifyLiveUpdate(party.id(), party.joinCode(), "song_removed");
        List<QueueItemView> items = data.listQueueItems(party.id());
        return new Queue(party,
                QueueRanker.rank(QueueItemView.queued(items), data.listVotes(party.id()), null),
                nowPlaying.view(party.id(), items).orElse(null));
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

    /** The item with this id, or null. Looks at every status. */
    private static QueueItemView findItem(List<QueueItemView> items, long itemId) {
        return items.stream().filter(i -> i.id() == itemId).findFirst().orElse(null);
    }

    /** Plans the reorder of the Spotify playlist. It must never break the queue operation. */
    private void requestPlaylistSync(long partyId) {
        try {
            playlistSync.requestSync(partyId);
        } catch (RuntimeException e) {
            log.warn("[T2] could not plan the playlist sync of party {}: {}", partyId, e.getMessage());
        }
    }

    /** Broadcasts a queue change over WebSocket. Never breaks the queue operation. */
    private void notifyLiveUpdate(long partyId, String joinCode, String reason) {
        try {
            liveUpdates.notifyQueueChanged(partyId, joinCode, reason);
        } catch (RuntimeException e) {
            log.warn("[T2] could not notify live queue update for party {}: {}", partyId, e.getMessage());
        }
    }
}
