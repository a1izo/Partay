package dk.via.partay.app.service;

import com.github.benmanes.caffeine.cache.Cache;
import dk.via.partay.app.error.BadRequestException;
import dk.via.partay.app.error.UpstreamException;
import dk.via.partay.app.spotify.SpotifyClient;
import dk.via.partay.app.spotify.TrackInfo;
import dk.via.partay.app.trace.TraceRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Search rules and the search cache in front of Spotify.
 * <p>
 * S4-09 (found by the 50-guest load test): guests who search the same words at the same moment share one
 * Spotify call, so a party does not send a burst of identical searches before the cache fills. A Spotify 5xx is
 * tried once more after {@link #RETRY_DELAY_MS}.
 */
@Service
public class SearchService {

    private static final Logger log = LoggerFactory.getLogger(SearchService.class);
    public static final int DEFAULT_LIMIT = 5;
    static final long RETRY_DELAY_MS = 300;

    private final ConcurrentMap<String, CompletableFuture<List<TrackInfo>>> inFlight = new ConcurrentHashMap<>();

    private final SpotifyClient spotify;
    private final Cache<String, List<TrackInfo>> searchCache;
    private final Cache<String, TrackInfo> trackCache;
    private final TraceRecorder traces;

    public SearchService(SpotifyClient spotify, Cache<String, List<TrackInfo>> searchCache,
                         Cache<String, TrackInfo> trackCache, TraceRecorder traces) {
        this.spotify = spotify;
        this.searchCache = searchCache;
        this.trackCache = trackCache;
        this.traces = traces;
    }

    public record Result(String query, boolean cached, long tookMs, List<TrackInfo> tracks) {
    }

    public Result search(String rawQuery, Integer rawLimit) {
        long start = System.nanoTime();
        String query = rawQuery == null ? "" : rawQuery.trim().replaceAll("\\s+", " ");
        if (query.length() < 2 || query.length() > 100) {
            throw new BadRequestException("Search query must be 2 to 100 characters");
        }
        int limit = rawLimit == null ? DEFAULT_LIMIT : rawLimit;
        if (limit < 1 || limit > 10) {
            throw new BadRequestException("limit must be 1 to 10");
        }

        String key = query.toLowerCase(Locale.ROOT) + "|" + limit;
        List<TrackInfo> tracks = searchCache.getIfPresent(key);
        boolean cached = tracks != null;
        if (cached) {
            long ms = (System.nanoTime() - start) / 1_000_000;
            log.info("[T2] cache hit search \"{}\"", query);
            traces.hop("CACHE", "search \"" + query + "\"", "HIT", ms);
        } else {
            tracks = searchOnce(key, query, limit);
        }
        return new Result(query, cached, (System.nanoTime() - start) / 1_000_000, tracks);
    }

    /** One Spotify call per key at a time. Callers that come while it runs wait for its answer. */
    private List<TrackInfo> searchOnce(String key, String query, int limit) {
        CompletableFuture<List<TrackInfo>> mine = new CompletableFuture<>();
        CompletableFuture<List<TrackInfo>> running = inFlight.putIfAbsent(key, mine);
        if (running != null) {
            try {
                return running.join();
            } catch (CompletionException e) {
                throw e.getCause() instanceof RuntimeException r ? r : e;
            }
        }
        try {
            List<TrackInfo> tracks = searchWithRetry(query, limit);
            searchCache.put(key, tracks);
            tracks.forEach(t -> trackCache.put(t.spotifyTrackId(), t));
            mine.complete(tracks);
            return tracks;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(key, mine);
        }
    }

    private List<TrackInfo> searchWithRetry(String query, int limit) {
        try {
            return spotify.search(query, limit);
        } catch (UpstreamException e) {
            if (e.getStatus() != 502) {
                throw e; // 503: Spotify is down or rate limited, asking again at once does not help
            }
            log.warn("[T2] search \"{}\" failed ({}), trying once more", query, e.getMessage());
            try {
                Thread.sleep(RETRY_DELAY_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw e;
            }
            return spotify.search(query, limit);
        }
    }
}
