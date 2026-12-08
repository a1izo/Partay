package dk.via.partay.app.playback;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dk.via.partay.app.auth.UserTokenService;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.GuestView;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.model.RankedItem;
import dk.via.partay.app.model.VoteView;
import dk.via.partay.app.playlist.InMemoryPartyPlaylistStore;
import dk.via.partay.app.playlist.PartyPlaylist;
import dk.via.partay.app.playlist.PartyPlaylistService;
import dk.via.partay.app.playlist.PlaylistSyncService;
import dk.via.partay.app.service.JoinCodeGenerator;
import dk.via.partay.app.service.PartyService;
import dk.via.partay.app.service.QueueService;
import dk.via.partay.app.spotify.SpotifyClient;
import dk.via.partay.app.spotify.SpotifyUserClient;
import dk.via.partay.app.spotify.SpotifyUserClient.CurrentlyPlaying;
import dk.via.partay.app.spotify.TrackInfo;
import dk.via.partay.app.trace.TraceRecorder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * S3-12: the queue flow from add to vote, reorder, live update and remove, with the real QueueService, ranking,
 * PartyService, NowPlayingService and NowPlayingPoller. Only the edges are fakes: the Data Server (an in-memory
 * stand-in), Spotify and the playlist sync. Covers US4 (vote), US5 (live queue and now playing), US6 (order) and
 * US7 (remove).
 */
class QueueFlowTest {

    private static final long PARTY_ID = 1;
    private static final String CODE = "K7QX2M";
    private static final String HOST_SESSION = "host-session-1";
    private static final String TOKEN = "tok";
    private static final String PLAYLIST_URI = "spotify:playlist:pl1";
    private static final Instant T0 = Instant.parse("2026-12-08T09:00:00Z");
    private static final PartyView PARTY = new PartyView(PARTY_ID, CODE, "Sprint 3 review", T0);

    private static final String A = track(1);
    private static final String B = track(2);
    private static final String C = track(3);

    private final Map<String, GuestView> guests = new ConcurrentHashMap<>();
    private final List<QueueItemView> items = new CopyOnWriteArrayList<>();
    private final Map<Long, Map<String, Integer>> votes = new ConcurrentHashMap<>();
    private final AtomicLong itemIds = new AtomicLong();

    private DataClient data;
    private SpotifyClient spotify;
    private SpotifyUserClient userSpotify;
    private PartyPlaylistService playlists;
    private PlaylistSyncService sync;
    private NowPlayingStore store;
    private QueueService queue;
    private NowPlayingPoller poller;

    private static String track(int n) {
        return String.format("track%017d", n);
    }

    private static String guestId(int n) {
        return String.format("9a7e0000-0000-0000-0000-%012d", n);
    }

    @BeforeEach
    void setUp() {
        data = mock(DataClient.class);
        spotify = mock(SpotifyClient.class);
        userSpotify = mock(SpotifyUserClient.class);
        playlists = mock(PartyPlaylistService.class);
        sync = mock(PlaylistSyncService.class);
        store = new NowPlayingStore();
        Cache<String, TrackInfo> trackCache = Caffeine.newBuilder().build();

        when(data.getPartyByJoinCode(CODE)).thenReturn(PARTY);
        when(data.getGuest(anyString())).thenAnswer(i -> guests.get((String) i.getArgument(0)));
        when(data.listQueueItems(PARTY_ID)).thenAnswer(i -> List.copyOf(items));
        when(data.listVotes(PARTY_ID)).thenAnswer(i -> allVotes());
        when(data.addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenAnswer(i -> {
                    // The Data Server has a unique key on (party, track): a second add is a conflict.
                    if (items.stream().anyMatch(x -> x.spotifyTrackId().equals(i.getArgument(1)))) {
                        throw new dk.via.partay.app.error.ConflictException("duplicate");
                    }
                    GuestView g = guests.get((String) i.getArgument(6));
                    QueueItemView item = new QueueItemView(itemIds.incrementAndGet(), PARTY_ID, i.getArgument(1),
                            i.getArgument(2), i.getArgument(3), i.getArgument(4), i.getArgument(5), g.id(),
                            g.nickname(), T0.plusSeconds(items.size()), "QUEUED");
                    items.add(item);
                    return item;
                });
        when(data.updateQueueItemStatus(anyLong(), anyLong(), anyString())).thenAnswer(i -> setStatus(
                i.getArgument(1), i.getArgument(2)));
        when(data.upsertVote(anyLong(), anyString(), anyInt())).thenAnswer(i -> {
            votes.computeIfAbsent(i.getArgument(0), k -> new ConcurrentHashMap<>()).put(i.getArgument(1), i.getArgument(2));
            return new VoteView(i.getArgument(0), i.getArgument(1), i.getArgument(2), T0);
        });
        when(data.deleteVote(anyLong(), anyString())).thenAnswer(i -> {
            Map<String, Integer> forItem = votes.get((Long) i.getArgument(0));
            return forItem != null && forItem.remove((String) i.getArgument(1)) != null;
        });
        when(spotify.getTrack(anyString())).thenAnswer(i -> new TrackInfo(i.getArgument(0), "Song " + i.getArgument(0),
                "Artist", "Album", 200000, null));

        PartyService parties = new PartyService(data, new JoinCodeGenerator());
        queue = new QueueService(data, spotify, parties, trackCache, new TraceRecorder(), playlists, sync,
                new NowPlayingService(store, data, spotify, trackCache));

        InMemoryPartyPlaylistStore playlistStore = new InMemoryPartyPlaylistStore();
        playlistStore.save(PARTY_ID, new PartyPlaylist("pl1", "url", HOST_SESSION));
        UserTokenService tokens = mock(UserTokenService.class);
        when(tokens.accessToken(HOST_SESSION)).thenReturn(TOKEN);
        poller = new NowPlayingPoller(playlistStore, tokens, userSpotify, data, store, sync, Clock.systemUTC(), 3000,
                Duration.ofMinutes(360));

        for (int n = 1; n <= 60; n++) {
            guests.put(guestId(n), new GuestView(guestId(n), PARTY_ID, "Guest" + n, "GUEST", T0));
        }
    }

    private List<VoteView> allVotes() {
        List<VoteView> all = new ArrayList<>();
        votes.forEach((itemId, byGuest) -> byGuest.forEach((g, v) -> all.add(new VoteView(itemId, g, v, T0))));
        return all;
    }

    private QueueItemView setStatus(long itemId, String status) {
        for (int i = 0; i < items.size(); i++) {
            QueueItemView old = items.get(i);
            if (old.id() == itemId) {
                QueueItemView changed = new QueueItemView(old.id(), old.partyId(), old.spotifyTrackId(), old.title(),
                        old.artist(), old.album(), old.durationMs(), old.addedByGuestId(), old.addedByNickname(),
                        old.addedAt(), status);
                items.set(i, changed);
                return changed;
            }
        }
        throw new IllegalStateException("no item " + itemId);
    }

    private void spotifyPlays(String trackId) {
        when(userSpotify.currentlyPlaying(TOKEN))
                .thenReturn(Optional.of(new CurrentlyPlaying(trackId, 1000, true, PLAYLIST_URI)));
    }

    private static List<String> titles(QueueService.Queue q) {
        return q.items().stream().map(r -> r.item().spotifyTrackId()).toList();
    }

    // ---- US4 and US6: vote and order ---------------------------------------------------------------------

    @Test
    void songsAreRankedByVotesAndThenByTimeAdded() {
        queue.addSong(CODE, guestId(1), A);
        queue.addSong(CODE, guestId(2), B);
        queue.addSong(CODE, guestId(3), C);

        assertEquals(List.of(A, B, C), titles(queue.getQueue(CODE, null)));

        queue.vote(CODE, guestId(4), 3, 1);
        queue.vote(CODE, guestId(5), 3, 1);
        QueueService.Queue afterVotes = queue.vote(CODE, guestId(6), 2, 1);

        assertEquals(List.of(C, B, A), titles(afterVotes));
        assertEquals(List.of(1, 2, 3), afterVotes.items().stream().map(RankedItem::position).toList());
        assertEquals(2, afterVotes.items().get(0).score());
    }

    @Test
    void aLaterVoteOfTheSameGuestReplacesTheEarlierOneAndZeroTakesItBack() {
        queue.addSong(CODE, guestId(1), A);
        queue.addSong(CODE, guestId(2), B);

        queue.vote(CODE, guestId(3), 2, 1);
        QueueService.Queue replaced = queue.vote(CODE, guestId(3), 2, -1);
        assertEquals(List.of(A, B), titles(replaced));
        assertEquals(-1, replaced.items().get(1).score());
        assertEquals(1, replaced.items().get(1).downvotes());
        assertEquals(0, replaced.items().get(1).upvotes());

        QueueService.Queue cleared = queue.vote(CODE, guestId(3), 2, 0);
        assertEquals(0, cleared.items().get(1).score());
    }

    @Test
    void everyAddAndEveryVotePlansAPlaylistSync() {
        queue.addSong(CODE, guestId(1), A);
        queue.vote(CODE, guestId(2), 1, 1);
        queue.vote(CODE, guestId(2), 1, 0);

        verify(sync, times(3)).requestSync(PARTY_ID);
    }

    // ---- US7: remove -------------------------------------------------------------------------------------

    @Test
    void aRemovedSongLeavesTheRankAndThePlaylistAndItsVotesDoNotBringItBack() {
        queue.addSong(CODE, guestId(1), A);
        queue.addSong(CODE, guestId(2), B);
        queue.vote(CODE, guestId(3), 1, 1);

        QueueService.Queue afterRemove = queue.removeSong(CODE, HOST_SESSION, 1);

        assertEquals(List.of(B), titles(afterRemove));
        verify(playlists).removeTrack(PARTY_ID, A);
        assertEquals(List.of(B), titles(queue.getQueue(CODE, null)));
    }

    @Test
    void aRemovedSongCanBeAddedAgainAndKeepsItsTimeAdded() {
        queue.addSong(CODE, guestId(1), A);
        queue.addSong(CODE, guestId(2), B);
        queue.removeSong(CODE, HOST_SESSION, 1);

        queue.addSong(CODE, guestId(3), A);

        assertEquals(List.of(A, B), titles(queue.getQueue(CODE, null)));
        verify(playlists, times(2)).addTrack(PARTY_ID, A);
    }

    // ---- US5: live updates (what the poller changes shows in the next queue read) --------------------------

    @Test
    void aSongThatStartsPlayingLeavesTheRankedQueueAndShowsAsNowPlaying() {
        queue.addSong(CODE, guestId(1), A);
        queue.addSong(CODE, guestId(2), B);
        assertNull(queue.getQueue(CODE, null).nowPlaying());

        spotifyPlays(A);
        poller.pollParty(PARTY_ID);

        QueueService.Queue q = queue.getQueue(CODE, null);
        assertEquals(List.of(B), titles(q));
        assertEquals(A, q.nowPlaying().spotifyTrackId());
        assertEquals("Guest1", q.nowPlaying().addedByNickname());
        assertEquals(1000, q.nowPlaying().progressMs());
        assertTrue(q.nowPlaying().isPlaying());
    }

    @Test
    void whenTheNextSongStartsThePlayedSongIsGoneForGoodAndVotingOnItIsRefused() {
        queue.addSong(CODE, guestId(1), A);
        queue.addSong(CODE, guestId(2), B);
        spotifyPlays(A);
        poller.pollParty(PARTY_ID);
        spotifyPlays(B);
        poller.pollParty(PARTY_ID);

        QueueService.Queue q = queue.getQueue(CODE, null);
        assertEquals(List.of(), titles(q));
        assertEquals(B, q.nowPlaying().spotifyTrackId());
        org.junit.jupiter.api.Assertions.assertThrows(dk.via.partay.app.error.NotFoundException.class,
                () -> queue.vote(CODE, guestId(3), 1, 1));
        verify(sync, atLeast(2)).requestSync(PARTY_ID);
    }

    @Test
    void aVoteOnAWaitingSongDuringPlaybackReordersOnlyTheWaitingSongs() {
        queue.addSong(CODE, guestId(1), A);
        queue.addSong(CODE, guestId(2), B);
        queue.addSong(CODE, guestId(3), C);
        spotifyPlays(A);
        poller.pollParty(PARTY_ID);

        QueueService.Queue q = queue.vote(CODE, guestId(4), 3, 1);

        assertEquals(List.of(C, B), titles(q));
        assertEquals(A, q.nowPlaying().spotifyTrackId());
    }

    // ---- T5 in small: many guests at the same time ----------------------------------------------------------

    @Test
    void fiftyGuestsVoteAtTheSameTimeAndEveryVoteCountsAndTheQueueAnswersFast() throws Exception {
        queue.addSong(CODE, guestId(1), A);
        queue.addSong(CODE, guestId(2), B);
        queue.addSong(CODE, guestId(3), C);

        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        List<java.util.concurrent.Future<?>> done = new ArrayList<>();
        for (int g = 1; g <= 50; g++) {
            int guest = g;
            done.add(pool.submit(() -> {
                start.await();
                // 30 guests like song C (id 3), 20 like song B (id 2)
                queue.vote(CODE, guestId(guest), guest <= 30 ? 3 : 2, 1);
                return null;
            }));
        }
        long begin = System.nanoTime();
        start.countDown();
        for (java.util.concurrent.Future<?> f : done) {
            f.get(5, TimeUnit.SECONDS);
        }
        QueueService.Queue q = queue.getQueue(CODE, guestId(1));
        long ms = (System.nanoTime() - begin) / 1_000_000;
        pool.shutdownNow();

        assertEquals(List.of(C, B, A), titles(q));
        assertEquals(30, q.items().get(0).score());
        assertEquals(20, q.items().get(1).score());
        assertEquals(0, q.items().get(2).score());
        assertEquals(1, q.items().get(0).myVote());
        assertTrue(ms < 1000, "50 votes and one queue read took " + ms + " ms, the requirement is under 1 s");
    }
}
