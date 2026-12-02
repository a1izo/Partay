package dk.via.partay.app.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dk.via.partay.app.spotify.SpotifyClient;
import dk.via.partay.app.spotify.TrackInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;

/**
 * Album cover URLs for the queue and the song that plays now (S3-14, US5).
 *
 * <p>Queue items do not store a cover. The cover comes from the Spotify track data: first from the shared
 * {@code trackCache} (every search result and every added song is in it), otherwise from one Spotify call.
 * The result is kept for 12 hours after the last use, because a track's cover does not change. A failed
 * Spotify call is not kept, so the next request tries again. A song without a cover gets null.
 */
@Service
public class AlbumArtService {

    private static final Logger log = LoggerFactory.getLogger(AlbumArtService.class);
    /** Stored for a track that has no cover, so it is not looked up again. */
    private static final String NONE = "";

    private final Cache<String, TrackInfo> trackCache;
    private final SpotifyClient spotify;
    private final Cache<String, String> covers = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofHours(12))
            .maximumSize(5000)
            .build();

    public AlbumArtService(Cache<String, TrackInfo> trackCache, SpotifyClient spotify) {
        this.trackCache = trackCache;
        this.spotify = spotify;
    }

    /** @return the cover URL of the track, or null when it has none or Spotify could not be reached */
    public String coverFor(String spotifyTrackId) {
        if (spotifyTrackId == null || spotifyTrackId.isBlank()) {
            return null;
        }
        String known = covers.getIfPresent(spotifyTrackId);
        if (known != null) {
            return known.isEmpty() ? null : known;
        }
        TrackInfo track = trackCache.getIfPresent(spotifyTrackId);
        if (track == null) {
            try {
                track = spotify.getTrack(spotifyTrackId);
                trackCache.put(spotifyTrackId, track);
            } catch (RuntimeException e) {
                log.warn("[T2] no album cover for track {}: {}", spotifyTrackId, e.getMessage());
                return null;
            }
        }
        String url = track.previewImageUrl();
        covers.put(spotifyTrackId, url == null || url.isBlank() ? NONE : url);
        return url == null || url.isBlank() ? null : url;
    }
}
