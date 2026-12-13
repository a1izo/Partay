package dk.via.partay.app.service;

import com.github.benmanes.caffeine.cache.Caffeine;
import dk.via.partay.app.error.BadRequestException;
import dk.via.partay.app.error.UpstreamException;
import dk.via.partay.app.spotify.SpotifyClient;
import dk.via.partay.app.spotify.TrackInfo;
import dk.via.partay.app.trace.TraceRecorder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** S4-09: found by the 50-guest load test, identical searches at the same moment overloaded Spotify. */
class SearchServiceTest {

    private static final TrackInfo TRACK = new TrackInfo("0VjIjW4GlUZAMYd2vXMi3b", "Blinding Lights", "The Weeknd",
            "After Hours", 200040, null);

    private SpotifyClient spotify;
    private SearchService service;

    @BeforeEach
    void setUp() {
        spotify = mock(SpotifyClient.class);
        service = new SearchService(spotify, Caffeine.newBuilder().build(), Caffeine.newBuilder().build(),
                new TraceRecorder());
    }

    @Test
    void thirtyGuestsSearchingTheSameWordsAtOnceMakeOneSpotifyCall() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        when(spotify.search("love", 10)).thenAnswer(i -> {
            calls.incrementAndGet();
            release.await(5, TimeUnit.SECONDS); // Spotify is slow: everyone else arrives meanwhile
            return List.of(TRACK);
        });

        ExecutorService pool = Executors.newFixedThreadPool(30);
        List<Future<SearchService.Result>> results = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            results.add(pool.submit(() -> service.search("Love", 10)));
        }
        Thread.sleep(300);
        release.countDown();
        for (Future<SearchService.Result> r : results) {
            assertEquals(List.of(TRACK), r.get(5, TimeUnit.SECONDS).tracks());
        }
        pool.shutdown();

        assertEquals(1, calls.get());
        assertTrue(service.search("love", 10).cached());
    }

    @Test
    void aSpotifyServerErrorIsTriedOnceMore() {
        when(spotify.search("night", 5))
                .thenThrow(new UpstreamException(502, "Spotify returned 503"))
                .thenReturn(List.of(TRACK));

        assertEquals(List.of(TRACK), service.search("night", null).tracks());
        verify(spotify, times(2)).search("night", 5);
    }

    @Test
    void aRateLimitIsNotTriedAgainAtOnce() {
        when(spotify.search("night", 5)).thenThrow(new UpstreamException(503, "Spotify rate limit, retry in 3 s"));

        UpstreamException e = assertThrows(UpstreamException.class, () -> service.search("night", null));
        assertEquals(503, e.getStatus());
        verify(spotify, times(1)).search("night", 5);
    }

    @Test
    void aFailedSearchIsNotCachedAndTheNextSearchAsksAgain() {
        when(spotify.search("dance", 5))
                .thenThrow(new UpstreamException(503, "down"))
                .thenReturn(List.of(TRACK));

        assertThrows(UpstreamException.class, () -> service.search("dance", null));
        assertEquals(List.of(TRACK), service.search("dance", null).tracks());
    }

    @Test
    void aOneLetterSearchIsRejected() {
        assertThrows(BadRequestException.class, () -> service.search("a", 5));
    }
}
