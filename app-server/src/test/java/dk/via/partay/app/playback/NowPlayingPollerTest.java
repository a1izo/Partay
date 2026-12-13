package dk.via.partay.app.playback;

import dk.via.partay.app.auth.UserTokenService;
import dk.via.partay.app.error.RateLimitedException;
import dk.via.partay.app.error.UnauthorizedException;
import dk.via.partay.app.error.UpstreamException;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.playlist.InMemoryPartyPlaylistStore;
import dk.via.partay.app.playlist.PartyPlaylist;
import dk.via.partay.app.playlist.PlaylistSyncService;
import dk.via.partay.app.spotify.SpotifyUserClient;
import dk.via.partay.app.spotify.SpotifyUserClient.CurrentlyPlaying;
import dk.via.partay.app.ws.QueueLiveNotifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NowPlayingPollerTest {

    private static final long PARTY = 7;
    private static final String SESSION = "host-session-1";
    private static final String TOKEN = "tok";
    private static final String PLAYLIST = "pl1";
    private static final String PLAYLIST_URI = "spotify:playlist:pl1";
    private static final Instant T0 = Instant.parse("2026-12-01T09:00:00Z");
    private static final String TRACK_A = "0VjIjW4GlUZAMYd2vXMi3b";
    private static final String TRACK_B = "11dFghVXANMlKmJXsNCbNl";
    private static final String TRACK_C = "7qiZfU4dY1lWllzX7mPBI3";

    /** A clock the test moves by hand. */
    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private UserTokenService tokens;
    private SpotifyUserClient spotify;
    private DataClient data;
    private InMemoryPartyPlaylistStore playlists;
    private NowPlayingStore store;
    private PlaylistSyncService sync;
    private MutableClock clock;
    private NowPlayingPoller poller;

    @BeforeEach
    void setUp() {
        tokens = mock(UserTokenService.class);
        spotify = mock(SpotifyUserClient.class);
        data = mock(DataClient.class);
        playlists = new InMemoryPartyPlaylistStore();
        store = new NowPlayingStore();
        sync = mock(PlaylistSyncService.class);
        clock = new MutableClock(T0);
        poller = new NowPlayingPoller(playlists, tokens, spotify, data, store, sync, clock, 3000, Duration.ofMinutes(360));
        playlists.save(PARTY, new PartyPlaylist(PLAYLIST, "url", SESSION));
        when(tokens.accessToken(SESSION)).thenReturn(TOKEN);
        when(data.listQueueItems(PARTY)).thenReturn(List.of());
    }

    private static QueueItemView item(long id, String trackId, String status) {
        return new QueueItemView(id, PARTY, trackId, "Title " + id, "Artist", "Album", 200000, "guest-0", "Sofia",
                T0.plusSeconds(id), status);
    }

    private void queueHolds(QueueItemView... items) {
        when(data.listQueueItems(PARTY)).thenReturn(List.of(items));
    }

    private void spotifyPlays(String trackId, boolean isPlaying, String contextUri) {
        when(spotify.currentlyPlaying(TOKEN)).thenReturn(Optional.of(new CurrentlyPlaying(trackId, 4000, isPlaying, contextUri)));
    }

    @Test
    void aTrackChangeMakesTheNewSongPlayingTheOldOnePlayedAndRequestsASync() {
        queueHolds(item(1, TRACK_A, "PLAYING"), item(2, TRACK_B, "QUEUED"), item(3, TRACK_C, "QUEUED"));
        spotifyPlays(TRACK_B, true, PLAYLIST_URI);

        poller.pollParty(PARTY);

        verify(data).updateQueueItemStatus(PARTY, 1, "PLAYED");
        verify(data).updateQueueItemStatus(PARTY, 2, "PLAYING");
        verify(data, never()).updateQueueItemStatus(PARTY, 3, "PLAYING");
        verify(sync).requestSync(PARTY);
        NowPlaying np = store.get(PARTY).orElseThrow();
        assertEquals(TRACK_B, np.spotifyTrackId());
        assertEquals(4000, np.progressMs());
        assertTrue(np.isPlaying());
        assertEquals(T0, np.updatedAt());
    }

    @Test
    void theFirstSongThatPlaysBecomesPlaying() {
        queueHolds(item(1, TRACK_A, "QUEUED"), item(2, TRACK_B, "QUEUED"));
        spotifyPlays(TRACK_A, true, PLAYLIST_URI);

        poller.pollParty(PARTY);

        verify(data).updateQueueItemStatus(PARTY, 1, "PLAYING");
        verify(data, times(1)).updateQueueItemStatus(anyLong(), anyLong(), anyString());
        verify(sync).requestSync(PARTY);
    }

    @Test
    void theSameTrackTwiceChangesNoStatusAndRequestsNoSecondSync() {
        queueHolds(item(1, TRACK_A, "QUEUED"));
        spotifyPlays(TRACK_A, true, PLAYLIST_URI);

        poller.pollParty(PARTY);
        clock.advance(Duration.ofSeconds(3));
        when(spotify.currentlyPlaying(TOKEN)).thenReturn(Optional.of(new CurrentlyPlaying(TRACK_A, 7000, true, PLAYLIST_URI)));
        poller.pollParty(PARTY);

        verify(data, times(1)).updateQueueItemStatus(anyLong(), anyLong(), anyString());
        verify(data, times(1)).listQueueItems(PARTY);
        verify(sync, times(1)).requestSync(PARTY);
        assertEquals(7000, store.get(PARTY).orElseThrow().progressMs()); // the store still follows the progress
    }

    @Test
    void aSongThatIsNotInTheQueueOnlyEndsThePlayingSong() {
        queueHolds(item(1, TRACK_A, "PLAYING"), item(2, TRACK_B, "QUEUED"));
        spotifyPlays(TRACK_C, true, PLAYLIST_URI);

        poller.pollParty(PARTY);

        verify(data).updateQueueItemStatus(PARTY, 1, "PLAYED");
        verify(data, times(1)).updateQueueItemStatus(anyLong(), anyLong(), anyString());
        verify(sync).requestSync(PARTY);
        assertEquals(TRACK_C, store.get(PARTY).orElseThrow().spotifyTrackId());
    }

    @Test
    void aRemovedOrPlayedSongThatPlaysAgainIsNotSetToPlaying() {
        queueHolds(item(1, TRACK_A, "REMOVED"), item(2, TRACK_B, "PLAYED"));
        spotifyPlays(TRACK_A, true, PLAYLIST_URI);
        poller.pollParty(PARTY);
        spotifyPlays(TRACK_B, true, PLAYLIST_URI);
        poller.pollParty(PARTY);

        verify(data, never()).updateQueueItemStatus(anyLong(), anyLong(), anyString());
    }

    @Test
    void aTrackFromAnotherContextClearsTheStoreAndChangesNoStatus() {
        store.put(PARTY, new NowPlaying(TRACK_A, 1000, true, T0));
        queueHolds(item(1, TRACK_A, "PLAYING"));
        spotifyPlays(TRACK_B, true, "spotify:playlist:other");

        poller.pollParty(PARTY);

        assertTrue(store.get(PARTY).isEmpty());
        verify(data, never()).updateQueueItemStatus(anyLong(), anyLong(), anyString());
        verifyNoInteractions(sync);
    }

    @Test
    void aTrackWithoutAContextClearsTheStore() {
        store.put(PARTY, new NowPlaying(TRACK_A, 1000, true, T0));
        spotifyPlays(TRACK_B, true, null);

        poller.pollParty(PARTY);

        assertTrue(store.get(PARTY).isEmpty());
    }

    @Test
    void anEpisodeClearsTheStore() {
        store.put(PARTY, new NowPlaying(TRACK_A, 1000, true, T0));
        spotifyPlays(null, true, PLAYLIST_URI);

        poller.pollParty(PARTY);

        assertTrue(store.get(PARTY).isEmpty());
        verify(data, never()).updateQueueItemStatus(anyLong(), anyLong(), anyString());
    }

    @Test
    void nothingPlayingClearsTheStore() {
        store.put(PARTY, new NowPlaying(TRACK_A, 1000, true, T0));
        when(spotify.currentlyPlaying(TOKEN)).thenReturn(Optional.empty());

        poller.pollParty(PARTY);

        assertTrue(store.get(PARTY).isEmpty());
    }

    @Test
    void pausedOnThePartyPlaylistKeepsTheEntryWithIsPlayingFalse() {
        queueHolds(item(1, TRACK_A, "PLAYING"));
        spotifyPlays(TRACK_A, true, PLAYLIST_URI);
        poller.pollParty(PARTY);

        spotifyPlays(TRACK_A, false, PLAYLIST_URI);
        poller.pollParty(PARTY);

        NowPlaying np = store.get(PARTY).orElseThrow();
        assertEquals(TRACK_A, np.spotifyTrackId());
        assertFalse(np.isPlaying());
    }

    @Test
    void comingBackToTheSameSongAfterAnotherContextChangesNoStatus() {
        queueHolds(item(1, TRACK_A, "QUEUED"));
        spotifyPlays(TRACK_A, true, PLAYLIST_URI);
        poller.pollParty(PARTY);
        spotifyPlays(TRACK_B, true, "spotify:playlist:other");
        poller.pollParty(PARTY);
        queueHolds(item(1, TRACK_A, "PLAYING"));
        spotifyPlays(TRACK_A, true, PLAYLIST_URI);
        poller.pollParty(PARTY);

        verify(data, times(1)).updateQueueItemStatus(anyLong(), anyLong(), anyString());
        assertEquals(TRACK_A, store.get(PARTY).orElseThrow().spotifyTrackId());
    }

    @Test
    void anUnknownHostSessionStopsThePollingOfThatParty() {
        when(tokens.accessToken(SESSION)).thenThrow(new UnauthorizedException("Unknown host session"));

        assertDoesNotThrow(() -> poller.pollParty(PARTY));
        clock.advance(Duration.ofSeconds(3));
        assertDoesNotThrow(() -> poller.pollParty(PARTY));

        verify(tokens, times(1)).accessToken(SESSION);
        verifyNoInteractions(spotify);
    }

    @Test
    void aSpotifyRejectionOfTheTokenAlsoStopsThePolling() {
        when(spotify.currentlyPlaying(TOKEN)).thenThrow(new UnauthorizedException("Spotify rejected the host token"));

        poller.pollParty(PARTY);
        poller.pollParty(PARTY);

        verify(spotify, times(1)).currentlyPlaying(TOKEN);
    }

    @Test
    void aRateLimitSkipsTheNextPollsUntilTheRetryAfterTimeHasPassed() {
        when(spotify.currentlyPlaying(TOKEN)).thenThrow(new RateLimitedException(10, "Spotify rate limit, retry in 10 s"));

        poller.pollParty(PARTY);
        clock.advance(Duration.ofSeconds(3));
        poller.pollParty(PARTY);
        clock.advance(Duration.ofSeconds(6));
        poller.pollParty(PARTY);
        verify(spotify, times(1)).currentlyPlaying(TOKEN);

        clock.advance(Duration.ofSeconds(1)); // 10 s after the 429
        poller.pollParty(PARTY);
        verify(spotify, times(2)).currentlyPlaying(TOKEN);
    }

    @Test
    void aRateLimitWithoutRetryAfterWaitsTheDefaultTime() {
        when(spotify.currentlyPlaying(TOKEN)).thenThrow(new RateLimitedException(0, "Spotify rate limit, retry in ? s"));

        poller.pollParty(PARTY);
        clock.advance(NowPlayingPoller.DEFAULT_RETRY_AFTER.minusSeconds(1));
        poller.pollParty(PARTY);
        verify(spotify, times(1)).currentlyPlaying(TOKEN);

        clock.advance(Duration.ofSeconds(1));
        poller.pollParty(PARTY);
        verify(spotify, times(2)).currentlyPlaying(TOKEN);
    }

    @Test
    void otherErrorsDoNotEscapeAndThePartyIsPolledAgain() {
        when(spotify.currentlyPlaying(TOKEN)).thenThrow(new UpstreamException(502, "Spotify returned 500"));

        assertDoesNotThrow(() -> poller.pollParty(PARTY));
        clock.advance(Duration.ofSeconds(3));
        assertDoesNotThrow(() -> poller.pollParty(PARTY));

        verify(spotify, times(2)).currentlyPlaying(TOKEN);
    }

    @Test
    void aFailingStatusUpdateDoesNotEscapeAndIsTriedAgainAtTheNextPoll() {
        queueHolds(item(1, TRACK_A, "QUEUED"));
        spotifyPlays(TRACK_A, true, PLAYLIST_URI);
        doThrow(new UpstreamException(503, "data-server unavailable")).doReturn(null)
                .when(data).updateQueueItemStatus(PARTY, 1, "PLAYING");

        assertDoesNotThrow(() -> poller.pollParty(PARTY));
        verify(sync, never()).requestSync(PARTY);
        clock.advance(Duration.ofSeconds(3));
        poller.pollParty(PARTY);

        verify(data, times(2)).updateQueueItemStatus(PARTY, 1, "PLAYING");
        verify(sync).requestSync(PARTY);
    }

    @Test
    void aPartyWithoutAPlaylistIsNotPolled() {
        assertDoesNotThrow(() -> poller.pollParty(99));
        verifyNoInteractions(tokens);
        verifyNoInteractions(spotify);
    }

    @Test
    void pollAllPollsEveryPartyWithAPlaylistAndOneFailureDoesNotStopTheOthers() {
        playlists.save(8, new PartyPlaylist("pl2", "url2", "host-session-2"));
        when(tokens.accessToken(SESSION)).thenThrow(new IllegalStateException("boom"));
        when(tokens.accessToken("host-session-2")).thenReturn("tok2");
        when(spotify.currentlyPlaying("tok2")).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> poller.pollAll());

        verify(spotify).currentlyPlaying("tok2");
    }

    @Test
    void aPartyWithoutActivityForTheIdleTimeIsNotPolledAndItsEntryIsCleared() {
        spotifyPlays(TRACK_A, false, PLAYLIST_URI);
        poller.pollParty(PARTY); // the first poll starts the idle timer, the song is paused: no activity
        verify(spotify, times(1)).currentlyPlaying(TOKEN);

        clock.advance(Duration.ofMinutes(361));
        poller.pollParty(PARTY);

        verify(spotify, times(1)).currentlyPlaying(TOKEN);
        assertTrue(store.get(PARTY).isEmpty());
    }

    @Test
    void aQueueChangeWakesAnIdlePartyUp() {
        spotifyPlays(TRACK_A, false, PLAYLIST_URI);
        poller.pollParty(PARTY);
        clock.advance(Duration.ofMinutes(361));
        poller.pollParty(PARTY);
        verify(spotify, times(1)).currentlyPlaying(TOKEN);

        store.touch(PARTY, clock.instant()); // PlaylistSyncService.requestSync does this after a queue change
        poller.pollParty(PARTY);

        verify(spotify, times(2)).currentlyPlaying(TOKEN);
    }

    @Test
    void aPlayingSongKeepsThePartyActive() {
        queueHolds(item(1, TRACK_A, "QUEUED"));
        spotifyPlays(TRACK_A, true, PLAYLIST_URI);
        for (int i = 0; i < 8; i++) {
            clock.advance(Duration.ofMinutes(60));
            poller.pollParty(PARTY);
        }

        verify(spotify, times(8)).currentlyPlaying(TOKEN);
    }

    @Test
    void notifiesLiveUpdatesOnTrackChangePauseAndClear() {
        QueueLiveNotifier liveUpdates = mock(QueueLiveNotifier.class);
        NowPlayingPoller notifiedPoller = new NowPlayingPoller(
                playlists, tokens, spotify, data, store, sync, liveUpdates, clock, 3000, Duration.ofMinutes(360));
        when(data.listQueueItems(PARTY)).thenReturn(List.of(item(1, TRACK_A, "QUEUED")));

        spotifyPlays(TRACK_A, true, PLAYLIST_URI);
        notifiedPoller.pollParty(PARTY);
        verify(liveUpdates, times(1)).notifyQueueChanged(PARTY, null, "now_playing_changed");

        // Steady poll with same track & play state should not spam WebSockets.
        notifiedPoller.pollParty(PARTY);
        verify(liveUpdates, times(1)).notifyQueueChanged(anyLong(), isNull(), anyString());

        spotifyPlays(TRACK_A, false, PLAYLIST_URI);
        notifiedPoller.pollParty(PARTY);
        verify(liveUpdates, times(1)).notifyQueueChanged(PARTY, null, "playback_state_changed");

        when(spotify.currentlyPlaying(TOKEN)).thenReturn(Optional.empty());
        notifiedPoller.pollParty(PARTY);
        verify(liveUpdates, times(1)).notifyQueueChanged(PARTY, null, "now_playing_cleared");
    }
}
