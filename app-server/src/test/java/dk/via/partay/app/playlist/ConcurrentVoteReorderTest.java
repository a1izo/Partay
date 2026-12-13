package dk.via.partay.app.playlist;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dk.via.partay.app.auth.UserTokenService;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.GuestView;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.model.VoteView;
import dk.via.partay.app.playback.NowPlaying;
import dk.via.partay.app.playback.NowPlayingService;
import dk.via.partay.app.playback.NowPlayingStore;
import dk.via.partay.app.service.JoinCodeGenerator;
import dk.via.partay.app.service.PartyService;
import dk.via.partay.app.service.QueueRanker;
import dk.via.partay.app.service.QueueService;
import dk.via.partay.app.spotify.SpotifyClient;
import dk.via.partay.app.spotify.SpotifyUserClient;
import dk.via.partay.app.spotify.TrackInfo;
import dk.via.partay.app.trace.TraceRecorder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S3-09, risk 11: many guests vote at the same time while a song of the party playlist plays. The real
 * QueueService, QueueRanker and PlaylistSyncService run. Spotify is a fake playlist that moves items the way
 * the Spotify API does (range_start, insert_before). Checks that:
 * <ul>
 *   <li>the playlist ends in the ranked order of the queue within 3 s of the last vote (definition of done),</li>
 *   <li>the song that plays now and the songs before it never move,</li>
 *   <li>no vote is lost: the like count of every song equals the likes that were sent.</li>
 * </ul>
 * The numbers it prints are the result for the report.
 */
class ConcurrentVoteReorderTest {

    private static final long PARTY_ID = 1;
    private static final String CODE = "K7QX2M";
    private static final String SESSION = "host-session-1";
    private static final String TOKEN = "tok";
    private static final Instant T0 = Instant.parse("2026-12-12T20:00:00Z");
    private static final int SONGS = 20;
    private static final int GUESTS = 40;
    private static final int PLAYING_INDEX = 3; // songs 0-2 played, song 3 plays now

    private final List<QueueItemView> items = new CopyOnWriteArrayList<>();
    private final Map<Long, Map<String, Integer>> votes = new ConcurrentHashMap<>();
    private final Map<String, GuestView> guests = new ConcurrentHashMap<>();
    /** The Spotify playlist. Only the sync thread changes it, reads take a copy. */
    private final List<String> playlist = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger moveCalls = new AtomicInteger();

    private PlaylistSyncService sync;
    private QueueService queue;
    private NowPlayingStore nowPlaying;
    private String playingTrack;
    private List<String> lockedPrefix;

    private static String track(int n) {
        return String.format("track%017d", n);
    }

    private static String guestId(int n) {
        return String.format("9a7e0000-0000-0000-0000-%012d", n);
    }

    @BeforeEach
    void setUp() {
        DataClient data = mock(DataClient.class);
        when(data.getPartyByJoinCode(CODE)).thenReturn(new PartyView(PARTY_ID, CODE, "Risk 11 check", T0));
        when(data.getGuest(anyString())).thenAnswer(i -> guests.get((String) i.getArgument(0)));
        when(data.listQueueItems(PARTY_ID)).thenAnswer(i -> List.copyOf(items));
        when(data.listVotes(PARTY_ID)).thenAnswer(i -> allVotes());
        when(data.upsertVote(anyLong(), anyString(), anyInt())).thenAnswer(i -> {
            votes.computeIfAbsent(i.getArgument(0), k -> new ConcurrentHashMap<>()).put(i.getArgument(1), i.getArgument(2));
            return new VoteView(i.getArgument(0), i.getArgument(1), i.getArgument(2), T0);
        });
        when(data.deleteVote(anyLong(), anyString())).thenAnswer(i -> {
            Map<String, Integer> forItem = votes.get((Long) i.getArgument(0));
            return forItem != null && forItem.remove((String) i.getArgument(1)) != null;
        });

        for (int n = 0; n < SONGS; n++) {
            String status = n < PLAYING_INDEX ? QueueItemView.PLAYED
                    : n == PLAYING_INDEX ? QueueItemView.PLAYING : QueueItemView.QUEUED;
            items.add(new QueueItemView(n + 1, PARTY_ID, track(n), "Song " + n, "Artist", "Album", 200000,
                    guestId(1), "Guest1", T0.plusSeconds(n), status));
            playlist.add(track(n));
        }
        for (int g = 1; g <= GUESTS; g++) {
            guests.put(guestId(g), new GuestView(guestId(g), PARTY_ID, "Guest" + g, "GUEST", T0));
        }
        playingTrack = track(PLAYING_INDEX);
        lockedPrefix = List.copyOf(playlist.subList(0, PLAYING_INDEX + 1));

        SpotifyUserClient spotify = mock(SpotifyUserClient.class);
        when(spotify.playlistTrackIds(TOKEN, "pl1")).thenAnswer(i -> {
            synchronized (playlist) {
                return List.copyOf(playlist);
            }
        });
        when(spotify.moveItems(eq(TOKEN), eq("pl1"), anyInt(), anyInt(), any())).thenAnswer(i -> {
            moveOne(i.getArgument(2), i.getArgument(3));
            return "snap-" + moveCalls.incrementAndGet();
        });
        doAnswer(i -> {
            playlist.addAll(i.getArgument(2));
            return null;
        }).when(spotify).addTracks(eq(TOKEN), eq("pl1"), anyList());

        UserTokenService tokens = mock(UserTokenService.class);
        when(tokens.accessToken(SESSION)).thenReturn(TOKEN);
        InMemoryPartyPlaylistStore store = new InMemoryPartyPlaylistStore();
        store.save(PARTY_ID, new PartyPlaylist("pl1", "url", SESSION));
        nowPlaying = new NowPlayingStore();
        nowPlaying.put(PARTY_ID, new NowPlaying(playingTrack, 60_000, true, Instant.now()));

        sync = new PlaylistSyncService(store, tokens, spotify, data, nowPlaying, new TraceRecorder(), 750);
        SpotifyClient search = mock(SpotifyClient.class);
        Cache<String, TrackInfo> trackCache = Caffeine.newBuilder().build();
        queue = new QueueService(data, search, new PartyService(data, new JoinCodeGenerator()), trackCache,
                new TraceRecorder(), mock(PartyPlaylistService.class), sync,
                new NowPlayingService(nowPlaying, data, search, trackCache));
    }

    @AfterEach
    void tearDown() {
        sync.shutdown();
    }

    /** Spotify's reorder of one item: take it out at rangeStart, put it in before insertBefore (old positions). */
    private void moveOne(int rangeStart, int insertBefore) {
        synchronized (playlist) {
            String item = playlist.remove(rangeStart);
            playlist.add(insertBefore > rangeStart ? insertBefore - 1 : insertBefore, item);
        }
    }

    private List<VoteView> allVotes() {
        List<VoteView> all = new ArrayList<>();
        votes.forEach((itemId, byGuest) -> byGuest.forEach((g, v) -> all.add(new VoteView(itemId, g, v, T0))));
        return all;
    }

    private List<String> wantedOrder() {
        return QueueRanker.rank(QueueItemView.queued(List.copyOf(items)), allVotes(), null).stream()
                .map(r -> r.item().spotifyTrackId()).toList();
    }

    @Test
    void manyGuestsVotingAtOnceEndInTheRankedOrderWithinThreeSecondsAndThePlayingSongStays() throws Exception {
        Random random = new Random(42);
        int[][] plan = new int[GUESTS][];
        int sentLikes = 0;
        for (int g = 0; g < GUESTS; g++) {
            // Each guest likes 3 to 6 songs. Songs early in the queue get more likes, so the order really changes.
            int count = 3 + random.nextInt(4);
            plan[g] = random.ints(count * 3L, PLAYING_INDEX + 1, SONGS).distinct().limit(count).toArray();
            sentLikes += plan[g].length;
        }

        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> done = new ArrayList<>();
        for (int g = 0; g < GUESTS; g++) {
            String guest = guestId(g + 1);
            int[] songs = plan[g];
            done.add(pool.submit(() -> {
                start.await();
                for (int s : songs) {
                    queue.vote(CODE, guest, s + 1L, 1);
                }
                return null;
            }));
        }
        long votingStarted = System.nanoTime();
        start.countDown();
        for (Future<?> f : done) {
            f.get(10, TimeUnit.SECONDS);
        }
        long lastVote = System.nanoTime();
        pool.shutdown();

        // Wait for the playlist to match, at most 3 s after the last vote.
        List<String> wanted = wantedOrder();
        long deadline = lastVote + TimeUnit.SECONDS.toNanos(3);
        List<String> tail;
        do {
            Thread.sleep(25);
            synchronized (playlist) {
                tail = List.copyOf(playlist.subList(PLAYING_INDEX + 1, playlist.size()));
            }
        } while (!tail.equals(wanted) && System.nanoTime() < deadline);
        long followedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastVote);

        int storedLikes = allVotes().size();
        System.out.printf("[S3-09] %d guests sent %d likes in %d ms. Playlist matched the queue %d ms after the last "
                        + "vote with %d move calls. Playing song at position %d.%n",
                GUESTS, sentLikes, TimeUnit.NANOSECONDS.toMillis(lastVote - votingStarted), followedMs,
                moveCalls.get(), playlist.indexOf(playingTrack));

        assertEquals(sentLikes, storedLikes, "every like is stored once");
        assertEquals(wanted, tail, "the songs after the playing song are in queue order");
        assertTrue(followedMs <= 3000, "the playlist follows within 3 s, took " + followedMs + " ms");
        synchronized (playlist) {
            assertEquals(lockedPrefix, List.copyOf(playlist.subList(0, PLAYING_INDEX + 1)),
                    "the playing song and the songs before it did not move");
        }
    }

    @Test
    void aVoteThatComesWhileASyncRunsIsInTheNextSync() throws Exception {
        String sam = guestId(1);
        queue.vote(CODE, sam, SONGS, 1); // the last song jumps to the top
        Thread.sleep(1200);
        queue.vote(CODE, guestId(2), SONGS - 1L, 1);
        queue.vote(CODE, guestId(3), SONGS - 1L, 1); // the second last song now beats it

        List<String> wanted = wantedOrder();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        List<String> tail;
        do {
            Thread.sleep(25);
            synchronized (playlist) {
                tail = List.copyOf(playlist.subList(PLAYING_INDEX + 1, playlist.size()));
            }
        } while (!tail.equals(wanted) && System.nanoTime() < deadline);

        assertEquals(wanted, tail);
        assertEquals(track(SONGS - 2), tail.get(0));
        assertEquals(track(SONGS - 1), tail.get(1));
        assertEquals(playingTrack, playlist.get(PLAYING_INDEX));
    }
}
