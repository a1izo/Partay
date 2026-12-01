package dk.via.partay.app.playlist;

import dk.via.partay.app.auth.UserTokenService;
import dk.via.partay.app.error.UnauthorizedException;
import dk.via.partay.app.error.UpstreamException;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.model.VoteView;
import dk.via.partay.app.playback.NowPlaying;
import dk.via.partay.app.playback.NowPlayingStore;
import dk.via.partay.app.spotify.SpotifyUserClient;
import dk.via.partay.app.trace.RequestTrace;
import dk.via.partay.app.trace.TraceRecorder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PlaylistSyncServiceTest {

    private static final long PARTY = 7;
    private static final String SESSION = "host-session-1";
    private static final String TOKEN = "tok";
    private static final Instant T0 = Instant.parse("2026-12-01T09:00:00Z");

    private UserTokenService tokens;
    private SpotifyUserClient spotify;
    private DataClient data;
    private InMemoryPartyPlaylistStore store;
    private NowPlayingStore nowPlaying;
    private TraceRecorder traces;
    private PlaylistSyncService service;
    /** What the fake Spotify playlist holds. The mocks read and change it. */
    private List<String> playlist;
    private final List<VoteView> votes = new ArrayList<>();

    @BeforeEach
    void setUp() {
        tokens = mock(UserTokenService.class);
        spotify = mock(SpotifyUserClient.class);
        data = mock(DataClient.class);
        store = new InMemoryPartyPlaylistStore();
        nowPlaying = new NowPlayingStore();
        traces = new TraceRecorder();
        service = new PlaylistSyncService(store, tokens, spotify, data, nowPlaying, traces, 50);
        store.save(PARTY, new PartyPlaylist("pl1", "url", SESSION));
        when(tokens.accessToken(SESSION)).thenReturn(TOKEN);
        when(data.listVotes(PARTY)).thenAnswer(call -> List.copyOf(votes));
        playlist = new ArrayList<>();
        when(spotify.playlistTrackIds(TOKEN, "pl1")).thenAnswer(call -> new ArrayList<>(playlist));
        AtomicInteger snapshots = new AtomicInteger();
        when(spotify.moveItems(eq(TOKEN), eq("pl1"), anyInt(), anyInt(), any())).thenAnswer(call -> {
            PlaylistMoves.apply(playlist, new PlaylistMoves.Move(call.getArgument(2), call.getArgument(3)));
            return "snap" + snapshots.incrementAndGet();
        });
        doAnswer(call -> {
            playlist.addAll(call.<List<String>>getArgument(2));
            return null;
        }).when(spotify).addTracks(eq(TOKEN), eq("pl1"), anyList());
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    /** The queue holds these tracks, added one second apart in this order. Ids are 1, 2, 3 and so on. */
    private void queueHolds(String... trackIds) {
        List<QueueItemView> items = new ArrayList<>();
        for (int i = 0; i < trackIds.length; i++) {
            items.add(new QueueItemView(i + 1, PARTY, trackIds[i], "Title " + trackIds[i], "Artist", "Album", 200000,
                    "guest-0", "Sofia", T0.plusSeconds(i), "QUEUED"));
        }
        when(data.listQueueItems(PARTY)).thenReturn(items);
    }

    /** One queue item per entry, id 1, 2, 3 and so on, with the given status. Entry format: "trackId:STATUS". */
    private void queueHoldsWithStatus(String... entries) {
        List<QueueItemView> items = new ArrayList<>();
        for (int i = 0; i < entries.length; i++) {
            String[] parts = entries[i].split(":");
            items.add(new QueueItemView(i + 1, PARTY, parts[0], "Title " + parts[0], "Artist", "Album", 200000,
                    "guest-0", "Sofia", T0.plusSeconds(i), parts[1]));
        }
        when(data.listQueueItems(PARTY)).thenReturn(items);
    }

    /** {@code count} different guests like the queue item with this id. */
    private void likes(long queueItemId, int count) {
        for (int i = 0; i < count; i++) {
            votes.add(new VoteView(queueItemId, "guest-" + queueItemId + "-" + i, 1, T0));
        }
    }

    private void playlistHolds(String... entries) {
        playlist.addAll(List.of(entries));
    }

    private void nothingMoved() {
        verify(spotify, never()).moveItems(anyString(), anyString(), anyInt(), anyInt(), any());
    }

    @Test
    void reordersTheWholePlaylistWhenNothingPlays() {
        queueHolds("A", "B", "C", "D");
        likes(4, 2);
        playlistHolds("A", "B", "C", "D");

        service.syncNow(PARTY);

        assertEquals(List.of("D", "A", "B", "C"), playlist);
        verify(spotify).moveItems(TOKEN, "pl1", 3, 0, null);
    }

    @Test
    void keepsTheSongThatPlaysAndEverythingBeforeIt() {
        queueHolds("A", "B", "C", "D");
        likes(4, 2);
        playlistHolds("A", "B", "C", "D");
        nowPlaying.put(PARTY, new NowPlaying("A", 5000, true, T0));

        service.syncNow(PARTY);

        assertEquals(List.of("A", "D", "B", "C"), playlist);
        verify(spotify).moveItems(TOKEN, "pl1", 3, 1, null);
    }

    @Test
    void keepsAllSongsUpToAPlayingSongInTheMiddle() {
        queueHolds("A", "B", "C", "D");
        likes(4, 2);
        playlistHolds("A", "B", "C", "D");
        nowPlaying.put(PARTY, new NowPlaying("B", 5000, true, T0));

        service.syncNow(PARTY);

        assertEquals(List.of("A", "B", "D", "C"), playlist);
        verify(spotify).moveItems(TOKEN, "pl1", 3, 2, null);
    }

    @Test
    void reordersEverythingWhenThePlayingSongIsNotInThePlaylist() {
        queueHolds("A", "B", "C", "D");
        likes(4, 2);
        playlistHolds("A", "B", "C", "D");
        nowPlaying.put(PARTY, new NowPlaying("SOMETHING_ELSE", 5000, true, T0));

        service.syncNow(PARTY);

        assertEquals(List.of("D", "A", "B", "C"), playlist);
    }

    @Test
    void doesNotCallSpotifyToChangeAnythingWhenTheOrderIsRight() {
        queueHolds("A", "B", "C");
        likes(1, 1);
        playlistHolds("A", "B", "C");

        service.syncNow(PARTY);

        nothingMoved();
        verify(spotify, never()).addTracks(anyString(), anyString(), anyList());
        assertEquals(List.of("A", "B", "C"), playlist);
    }

    @Test
    void addsASongThatIsInTheQueueButNotInThePlaylist() {
        queueHolds("A", "B", "C");
        playlistHolds("A", "B");

        service.syncNow(PARTY);

        verify(spotify).addTracks(TOKEN, "pl1", List.of("C"));
        nothingMoved();
        assertEquals(List.of("A", "B", "C"), playlist);
    }

    @Test
    void addsAMissingSongAndThenMovesItToItsPlace() {
        queueHolds("A", "B", "C");
        likes(3, 2);
        playlistHolds("A", "B");

        service.syncNow(PARTY);

        assertEquals(List.of("C", "A", "B"), playlist);
        verify(spotify).moveItems(TOKEN, "pl1", 2, 0, null);
    }

    @Test
    void songsThatAreNotInTheQueueStayAtTheEndInTheirOldOrder() {
        queueHolds("A", "B");
        likes(2, 1);
        playlistHolds("X", "A", "B", "Y"); // X and Y were added by the host in Spotify

        service.syncNow(PARTY);

        assertEquals(List.of("B", "A", "X", "Y"), playlist);
    }

    @Test
    void entriesThatAreNotTracksCountAsForeignAndKeepTheirPlace() {
        queueHolds("A", "B");
        likes(2, 1);
        playlistHolds("non-track:0", "A", "B"); // a local file at position 0

        service.syncNow(PARTY);

        assertEquals(List.of("B", "A", "non-track:0"), playlist);
    }

    @Test
    void aSongThatIsInThePlaylistTwiceKeepsItsSecondCopyAtTheEnd() {
        queueHolds("A", "B", "C");
        likes(3, 1);
        playlistHolds("A", "B", "C", "A");

        service.syncNow(PARTY);

        assertEquals(List.of("C", "A", "B", "A"), playlist);
    }

    @Test
    void passesTheSnapshotIdOfOneMoveToTheNext() {
        queueHolds("A", "B", "C", "D");
        likes(4, 3);
        likes(3, 2);
        likes(2, 1);
        playlistHolds("A", "B", "C", "D");

        service.syncNow(PARTY);

        assertEquals(List.of("D", "C", "B", "A"), playlist);
        InOrder order = inOrder(spotify);
        order.verify(spotify).moveItems(TOKEN, "pl1", 3, 0, null);
        order.verify(spotify).moveItems(TOKEN, "pl1", 3, 1, "snap1");
        order.verify(spotify).moveItems(TOKEN, "pl1", 3, 2, "snap2");
    }

    @Test
    void aRemovedSongIsNeitherAddedAgainNorMoved() {
        queueHoldsWithStatus("A:QUEUED", "B:REMOVED", "C:QUEUED");
        likes(2, 5); // the removed song has the most likes, it would rank first if it counted
        playlistHolds("A", "C");

        service.syncNow(PARTY);

        assertEquals(List.of("A", "C"), playlist);
        verify(spotify, never()).addTracks(anyString(), anyString(), anyList());
        nothingMoved();
    }

    @Test
    void aRemovedSongThatStillSitsInThePlaylistStaysBehindTheQueuedSongs() {
        queueHoldsWithStatus("A:QUEUED", "B:REMOVED", "C:QUEUED");
        likes(2, 5);
        playlistHolds("A", "B", "C");

        service.syncNow(PARTY);

        assertEquals(List.of("A", "C", "B"), playlist);
        verify(spotify, never()).addTracks(anyString(), anyString(), anyList());
    }

    @Test
    void playingAndPlayedSongsAreNotAddedAndOnlyQueuedSongsAreRanked() {
        queueHoldsWithStatus("A:PLAYED", "B:PLAYING", "C:QUEUED", "D:QUEUED");
        likes(1, 9);
        likes(2, 9);
        likes(4, 2);
        playlistHolds("A", "B", "C");
        nowPlaying.put(PARTY, new NowPlaying("B", 1000, true, T0));

        service.syncNow(PARTY);

        assertEquals(List.of("A", "B", "D", "C"), playlist);
        verify(spotify).addTracks(TOKEN, "pl1", List.of("D"));
    }

    @Test
    void aPlayedSongIsNotAddedAgainWhenItIsMissingFromThePlaylist() {
        queueHoldsWithStatus("A:PLAYED", "B:PLAYING", "C:QUEUED");
        playlistHolds("C");

        service.syncNow(PARTY);

        assertEquals(List.of("C"), playlist);
        verify(spotify, never()).addTracks(anyString(), anyString(), anyList());
        nothingMoved();
    }

    @Test
    void doesNothingWhenThePartyHasNoPlaylist() {
        store = new InMemoryPartyPlaylistStore();
        service.shutdown();
        service = new PlaylistSyncService(store, tokens, spotify, data, nowPlaying, traces, 50);

        service.syncNow(PARTY);

        verifyNoInteractions(spotify);
        verifyNoInteractions(tokens);
        verifyNoInteractions(data);
    }

    @Test
    void aSpotifyFailureWhileReadingThePlaylistDoesNotThrowAndLeavesATraceHop() {
        queueHolds("A", "B");
        doThrow(new UpstreamException(503, "Spotify rate limit, retry in 7 s")).when(spotify)
                .playlistTrackIds(TOKEN, "pl1");

        traces.start("PUT", "/api/parties/K7QX2M/queue/1/vote", null);
        assertDoesNotThrow(() -> service.syncNow(PARTY));
        RequestTrace trace = traces.finish(200);

        assertEquals("playlist sync party " + PARTY, trace.hops().get(0).name());
        assertEquals("FAILED", trace.hops().get(0).status());
        assertEquals("SPOTIFY", trace.hops().get(0).type());
        nothingMoved();
    }

    @Test
    void aSpotifyFailureInTheMiddleStopsTheSyncWithoutRetrying() {
        queueHolds("A", "B", "C", "D");
        likes(4, 3);
        likes(3, 2);
        playlistHolds("A", "B", "C", "D");
        doThrow(new UpstreamException(503, "Spotify rate limit, retry in 7 s")).when(spotify)
                .moveItems(eq(TOKEN), eq("pl1"), anyInt(), anyInt(), any());

        assertDoesNotThrow(() -> service.syncNow(PARTY));

        verify(spotify, times(1)).moveItems(anyString(), anyString(), anyInt(), anyInt(), any());
    }

    @Test
    void aFailureOfTheHostTokenDoesNotThrow() {
        doThrow(new UnauthorizedException("Unknown host session")).when(tokens).accessToken(SESSION);
        assertDoesNotThrow(() -> service.syncNow(PARTY));
        verifyNoInteractions(spotify);
    }

    @Test
    void severalRequestsInAShortTimeRunOneSync() throws InterruptedException {
        PartyPlaylistStore countingStore = mock(PartyPlaylistStore.class);
        PlaylistSyncService delayed = new PlaylistSyncService(countingStore, tokens, spotify, data, nowPlaying, traces, 50);
        try {
            delayed.requestSync(PARTY);
            delayed.requestSync(PARTY);
            delayed.requestSync(PARTY);

            // syncNow asks the store for the playlist once per run
            verify(countingStore, timeout(1000).times(1)).find(PARTY);
            Thread.sleep(200);
            verify(countingStore, times(1)).find(PARTY);
        } finally {
            delayed.shutdown();
        }
    }

    @Test
    void aRequestAfterASyncRanPlansANewSync() {
        PartyPlaylistStore countingStore = mock(PartyPlaylistStore.class);
        PlaylistSyncService delayed = new PlaylistSyncService(countingStore, tokens, spotify, data, nowPlaying, traces, 20);
        try {
            delayed.requestSync(PARTY);
            verify(countingStore, timeout(1000).times(1)).find(PARTY);
            delayed.requestSync(PARTY);
            verify(countingStore, timeout(1000).times(2)).find(PARTY);
        } finally {
            delayed.shutdown();
        }
    }
}
