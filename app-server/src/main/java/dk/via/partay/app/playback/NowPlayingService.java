package dk.via.partay.app.playback;

import com.github.benmanes.caffeine.cache.Cache;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.spotify.SpotifyClient;
import dk.via.partay.app.spotify.TrackInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/**
 * Builds the view of the song that plays now. Title and artist come from the queue item when the song is in the
 * queue. Otherwise they come from Spotify through the track cache, so a GET does not call Spotify every time.
 */
@Service
public class NowPlayingService {

    private static final Logger log = LoggerFactory.getLogger(NowPlayingService.class);

    private final NowPlayingStore store;
    private final DataClient data;
    private final SpotifyClient spotify;
    private final Cache<String, TrackInfo> trackCache;

    public NowPlayingService(NowPlayingStore store, DataClient data, SpotifyClient spotify,
                             Cache<String, TrackInfo> trackCache) {
        this.store = store;
        this.data = data;
        this.spotify = spotify;
        this.trackCache = trackCache;
    }

    /** Empty when nothing plays from the party playlist. */
    public Optional<NowPlayingView> view(long partyId) {
        return store.get(partyId).isEmpty() ? Optional.empty() : view(partyId, data.listQueueItems(partyId));
    }

    /** Same, for a caller that has read the queue items of the party already (all statuses). */
    public Optional<NowPlayingView> view(long partyId, List<QueueItemView> items) {
        NowPlaying playing = store.get(partyId).orElse(null);
        if (playing == null) {
            return Optional.empty();
        }
        QueueItemView item = items.stream()
                .filter(i -> i.spotifyTrackId().equals(playing.spotifyTrackId()) && !QueueItemView.REMOVED.equals(i.status()))
                .findFirst()
                .orElse(null);
        if (item != null) {
            return Optional.of(new NowPlayingView(item.spotifyTrackId(), item.title(), item.artist(), item.album(),
                    item.durationMs(), playing.progressMs(), playing.isPlaying(), item.id(), item.addedByNickname(),
                    item.addedByGuestId(), item.addedByAnonymous()));
        }
        TrackInfo track = lookUp(playing.spotifyTrackId());
        return Optional.of(new NowPlayingView(playing.spotifyTrackId(),
                track == null ? null : track.title(), track == null ? null : track.artist(),
                track == null ? null : track.album(), track == null ? 0 : track.durationMs(),
                playing.progressMs(), playing.isPlaying(), null, null));
    }

    /** The track cache first, then Spotify. A Spotify failure gives null: the view then has no title. */
    private TrackInfo lookUp(String trackId) {
        TrackInfo cached = trackCache.getIfPresent(trackId);
        if (cached != null) {
            return cached;
        }
        try {
            TrackInfo track = spotify.getTrack(trackId);
            trackCache.put(trackId, track);
            return track;
        } catch (RuntimeException e) {
            log.warn("[T2] could not read track {} for now-playing: {}", trackId, e.getMessage());
            return null;
        }
    }
}
