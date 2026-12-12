package dk.via.partay.app.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dk.via.partay.app.error.BadRequestException;
import dk.via.partay.app.error.ConflictException;
import dk.via.partay.app.error.ForbiddenException;
import dk.via.partay.app.error.NotFoundException;
import dk.via.partay.app.error.UpstreamException;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.GuestView;
import dk.via.partay.app.model.PartyRules;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.model.VoteView;
import dk.via.partay.app.playback.NowPlaying;
import dk.via.partay.app.playback.NowPlayingService;
import dk.via.partay.app.playback.NowPlayingStore;
import dk.via.partay.app.playlist.PartyPlaylistService;
import dk.via.partay.app.playlist.PlaylistSyncService;
import dk.via.partay.app.spotify.SpotifyClient;
import dk.via.partay.app.spotify.TrackInfo;
import dk.via.partay.app.trace.TraceRecorder;
import dk.via.partay.app.ws.QueueLiveNotifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class QueueServiceTest {

    private static final String CODE = "K7QX2M";
    private static final String SOFIA_ID = "9a7e0000-0000-0000-0000-000000000001";
    private static final String TRACK_ID = "0VjIjW4GlUZAMYd2vXMi3b";
    private static final PartyView PARTY = new PartyView(1, CODE, "Friday pre-drinks", Instant.now());
    private static final GuestView SOFIA = new GuestView(SOFIA_ID, 1, "Sofia", "GUEST", Instant.now());
    private static final String HOST_SESSION = "host-session-1";
    private static final TrackInfo BLINDING = new TrackInfo(TRACK_ID, "Blinding Lights", "The Weeknd", "After Hours", 200040, null);
    private static final QueueItemView ITEM = new QueueItemView(3, 1, TRACK_ID, "Blinding Lights", "The Weeknd",
            "After Hours", 200040, SOFIA_ID, "Sofia", Instant.now(), "QUEUED");

    private DataClient data;
    private SpotifyClient spotify;
    private Cache<String, TrackInfo> trackCache;
    private PartyPlaylistService playlists;
    private PlaylistSyncService playlistSync;
    private NowPlayingStore nowPlayingStore;
    private QueueLiveNotifier liveUpdates;
    private QueueService service;

    @BeforeEach
    void setUp() {
        data = mock(DataClient.class);
        spotify = mock(SpotifyClient.class);
        trackCache = Caffeine.newBuilder().build();
        PartyService parties = new PartyService(data, new JoinCodeGenerator());
        playlists = mock(PartyPlaylistService.class);
        playlistSync = mock(PlaylistSyncService.class);
        nowPlayingStore = new NowPlayingStore();
        liveUpdates = mock(QueueLiveNotifier.class);
        NowPlayingService nowPlaying = new NowPlayingService(nowPlayingStore, data, spotify, trackCache);
        service = new QueueService(data, spotify, parties, trackCache, new TraceRecorder(), playlists, playlistSync,
                nowPlaying, liveUpdates);

        when(data.getPartyByJoinCode(CODE)).thenReturn(PARTY);
        when(data.getGuest(SOFIA_ID)).thenReturn(SOFIA);
        when(data.listQueueItems(1)).thenReturn(List.of(ITEM));
        when(data.listVotes(1)).thenReturn(List.of());
    }

    @Test
    void voteZeroCallsDeleteVote() {
        service.vote(CODE, SOFIA_ID, 3, 0);
        verify(data).deleteVote(3, SOFIA_ID);
        verify(data, never()).upsertVote(anyLong(), anyString(), anyInt());
    }

    @Test
    void voteOneCallsUpsertVote() {
        when(data.listVotes(1)).thenReturn(List.of(new VoteView(3, SOFIA_ID, 1, Instant.now())));
        QueueService.Queue queue = service.vote(CODE, SOFIA_ID, 3, 1);
        verify(data).upsertVote(3, SOFIA_ID, 1);
        verify(data, never()).deleteVote(anyLong(), anyString());
        assertEquals(1, queue.items().get(0).score());
        assertEquals(1, queue.items().get(0).myVote());
    }

    @Test
    void voteFiveIsBadRequest() {
        assertThrows(BadRequestException.class, () -> service.vote(CODE, SOFIA_ID, 3, 5));
        verifyNoInteractions(data);
    }

    @Test
    void voteOnItemOfAnotherPartyIsNotFound() {
        assertThrows(NotFoundException.class, () -> service.vote(CODE, SOFIA_ID, 99, 1));
        verify(data, never()).upsertVote(anyLong(), anyString(), anyInt());
    }

    @Test
    void guestFromAnotherPartyIsForbidden() {
        String larsId = "1a250000-0000-0000-0000-000000000002";
        when(data.getGuest(larsId)).thenReturn(new GuestView(larsId, 2, "Lars", "HOST", Instant.now()));
        assertThrows(ForbiddenException.class, () -> service.vote(CODE, larsId, 3, 1));
        verify(data, never()).upsertVote(anyLong(), anyString(), anyInt());
    }

    @Test
    void unknownOrInvalidGuestIdIsForbidden() {
        when(data.getGuest("00000000-0000-0000-0000-000000000000")).thenThrow(new NotFoundException("guest not found"));
        assertThrows(ForbiddenException.class, () -> service.vote(CODE, "00000000-0000-0000-0000-000000000000", 3, 1));
        assertThrows(ForbiddenException.class, () -> service.vote(CODE, "not-a-uuid", 3, 1));
    }

    @Test
    void addSongUsesTheCacheBeforeSpotify() {
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(1, TRACK_ID, "Blinding Lights", "The Weeknd", "After Hours", 200040, SOFIA_ID))
                .thenReturn(ITEM);

        service.addSong(CODE, SOFIA_ID, TRACK_ID);

        verifyNoInteractions(spotify);
        verify(data).addQueueItem(1, TRACK_ID, "Blinding Lights", "The Weeknd", "After Hours", 200040, SOFIA_ID);
    }

    @Test
    void addSongFetchesFromSpotifyOnCacheMissAndCachesIt() {
        when(spotify.getTrack(TRACK_ID)).thenReturn(BLINDING);
        when(data.addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(ITEM);

        service.addSong(CODE, SOFIA_ID, TRACK_ID);

        verify(spotify).getTrack(TRACK_ID);
        assertEquals(BLINDING, trackCache.getIfPresent(TRACK_ID));
    }

    @Test
    void addSongRejectsInvalidTrackId() {
        assertThrows(BadRequestException.class, () -> service.addSong(CODE, SOFIA_ID, "not a track"));
        verifyNoInteractions(spotify);
    }

    @Test
    void duplicateSongIsConflict() {
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenThrow(new ConflictException("Duplicate entry"));
        ConflictException e = assertThrows(ConflictException.class, () -> service.addSong(CODE, SOFIA_ID, TRACK_ID));
        assertEquals("This song is already in the queue", e.getMessage());
    }

    @Test
    void addSongAddsTheTrackToThePartyPlaylist() {
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(ITEM);

        service.addSong(CODE, SOFIA_ID, TRACK_ID);

        verify(playlists).addTrack(1, TRACK_ID);
    }

    @Test
    void aSpotifyFailureWhileAddingToThePlaylistKeepsTheQueueItem() {
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(ITEM);
        doThrow(new UpstreamException(502, "Spotify down")).when(playlists).addTrack(1, TRACK_ID);

        QueueItemView added = assertDoesNotThrow(() -> service.addSong(CODE, SOFIA_ID, TRACK_ID));

        assertEquals(ITEM, added);
        verify(data).addQueueItem(1, TRACK_ID, "Blinding Lights", "The Weeknd", "After Hours", 200040, SOFIA_ID);
    }

    @Test
    void aDuplicateSongIsNotSentToThePlaylist() {
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenThrow(new ConflictException("Duplicate entry"));
        assertThrows(ConflictException.class, () -> service.addSong(CODE, SOFIA_ID, TRACK_ID));
        verifyNoInteractions(playlists);
    }

    private static QueueItemView withStatus(QueueItemView item, String status) {
        return new QueueItemView(item.id(), item.partyId(), item.spotifyTrackId(), item.title(), item.artist(),
                item.album(), item.durationMs(), item.addedByGuestId(), item.addedByNickname(), item.addedAt(), status);
    }

    @Test
    void theHostRemovesASongSoItGetsStatusRemovedAndLeavesThePlaylist() {
        QueueItemView removed = withStatus(ITEM, "REMOVED");
        when(data.listQueueItems(1)).thenReturn(List.of(ITEM)).thenReturn(List.of(removed));

        QueueService.Queue queue = service.removeSong(CODE, HOST_SESSION, 3);

        verify(playlists).requireHostOfParty(1, HOST_SESSION);
        verify(data).updateQueueItemStatus(1, 3, "REMOVED");
        verify(playlists).removeTrack(1, TRACK_ID);
        assertEquals(List.of(), queue.items());
    }

    @Test
    void aSpotifyFailureWhileRemovingKeepsTheRemoval() {
        doThrow(new UpstreamException(502, "Spotify down")).when(playlists).removeTrack(1, TRACK_ID);

        QueueService.Queue queue = assertDoesNotThrow(() -> service.removeSong(CODE, HOST_SESSION, 3));

        verify(data).updateQueueItemStatus(1, 3, "REMOVED");
        assertEquals(1, queue.party().id());
    }

    @Test
    void aGuestWhoIsNotTheHostCannotRemoveASong() {
        doThrow(new ForbiddenException("Only the host of this party can do this")).when(playlists)
                .requireHostOfParty(1, "other-session");

        assertThrows(ForbiddenException.class, () -> service.removeSong(CODE, "other-session", 3));

        verify(data, never()).updateQueueItemStatus(anyLong(), anyLong(), anyString());
        verify(playlists, never()).removeTrack(anyLong(), anyString());
    }

    @Test
    void removingAnUnknownItemIsNotFound() {
        assertThrows(NotFoundException.class, () -> service.removeSong(CODE, HOST_SESSION, 99));
        verify(data, never()).updateQueueItemStatus(anyLong(), anyLong(), anyString());
    }

    @Test
    void removingAnAlreadyRemovedOrPlayedItemIsNotFound() {
        when(data.listQueueItems(1)).thenReturn(List.of(withStatus(ITEM, "REMOVED")));
        assertThrows(NotFoundException.class, () -> service.removeSong(CODE, HOST_SESSION, 3));
        when(data.listQueueItems(1)).thenReturn(List.of(withStatus(ITEM, "PLAYED")));
        assertThrows(NotFoundException.class, () -> service.removeSong(CODE, HOST_SESSION, 3));
        verify(data, never()).updateQueueItemStatus(anyLong(), anyLong(), anyString());
    }

    @Test
    void theSongThatPlaysNowCannotBeRemoved() {
        when(data.listQueueItems(1)).thenReturn(List.of(withStatus(ITEM, "PLAYING")));

        ConflictException e = assertThrows(ConflictException.class, () -> service.removeSong(CODE, HOST_SESSION, 3));

        assertEquals("This song is playing now. Skip it in the Spotify app.", e.getMessage());
        verify(data, never()).updateQueueItemStatus(anyLong(), anyLong(), anyString());
        verify(playlists, never()).removeTrack(anyLong(), anyString());
    }

    @Test
    void removedAndPlayedSongsAreNotInTheQueue() {
        QueueItemView queued = withStatus(ITEM, "QUEUED");
        QueueItemView removed = new QueueItemView(4, 1, "11dFghVXANMlKmJXsNCbNl", "Levitating", "Dua Lipa",
                "Future Nostalgia", 203000, SOFIA_ID, "Sofia", Instant.now(), "REMOVED");
        QueueItemView played = new QueueItemView(5, 1, "7qiZfU4dY1lWllzX7mPBI3", "Shape of You", "Ed Sheeran",
                "Divide", 233000, SOFIA_ID, "Sofia", Instant.now(), "PLAYED");
        when(data.listQueueItems(1)).thenReturn(List.of(queued, removed, played));

        QueueService.Queue queue = service.getQueue(CODE, null);

        assertEquals(1, queue.items().size());
        assertEquals(3, queue.items().get(0).item().id());
    }

    @Test
    void votingOnARemovedSongIsNotFound() {
        when(data.listQueueItems(1)).thenReturn(List.of(withStatus(ITEM, "REMOVED")));
        assertThrows(NotFoundException.class, () -> service.vote(CODE, SOFIA_ID, 3, 1));
        verify(data, never()).upsertVote(anyLong(), anyString(), anyInt());
    }

    @Test
    void addingARemovedSongAgainPutsItBackInTheQueueAndOnThePlaylist() {
        trackCache.put(TRACK_ID, BLINDING);
        QueueItemView removed = withStatus(ITEM, "REMOVED");
        when(data.listQueueItems(1)).thenReturn(List.of(removed));
        when(data.addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenThrow(new ConflictException("Duplicate entry"));
        when(data.updateQueueItemStatus(1, 3, "QUEUED")).thenReturn(ITEM);

        QueueItemView added = service.addSong(CODE, SOFIA_ID, TRACK_ID);

        assertEquals(ITEM, added);
        verify(data).updateQueueItemStatus(1, 3, "QUEUED");
        verify(playlists).addTrack(1, TRACK_ID);
    }

    @Test
    void addingASongThatIsPlayedStaysAConflict() {
        trackCache.put(TRACK_ID, BLINDING);
        when(data.listQueueItems(1)).thenReturn(List.of(withStatus(ITEM, "PLAYED")));
        when(data.addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenThrow(new ConflictException("Duplicate entry"));

        assertThrows(ConflictException.class, () -> service.addSong(CODE, SOFIA_ID, TRACK_ID));

        verify(data, never()).updateQueueItemStatus(anyLong(), anyLong(), anyString());
        verifyNoInteractions(playlists);
    }

    @Test
    void addSongPlansAPlaylistSync() {
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(ITEM);

        service.addSong(CODE, SOFIA_ID, TRACK_ID);

        verify(playlistSync).requestSync(1);
    }

    @Test
    void aDuplicateSongPlansNoPlaylistSync() {
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenThrow(new ConflictException("Duplicate entry"));
        assertThrows(ConflictException.class, () -> service.addSong(CODE, SOFIA_ID, TRACK_ID));
        verifyNoInteractions(playlistSync);
    }

    @Test
    void aVotePlansAPlaylistSync() {
        service.vote(CODE, SOFIA_ID, 3, 1);
        verify(playlistSync).requestSync(1);
    }

    @Test
    void clearingAVotePlansAPlaylistSync() {
        service.vote(CODE, SOFIA_ID, 3, 0);
        verify(playlistSync).requestSync(1);
    }

    @Test
    void aRejectedVotePlansNoPlaylistSync() {
        assertThrows(NotFoundException.class, () -> service.vote(CODE, SOFIA_ID, 99, 1));
        verifyNoInteractions(playlistSync);
    }

    @Test
    void aFailingPlaylistSyncDoesNotBreakTheVote() {
        doThrow(new IllegalStateException("executor stopped")).when(playlistSync).requestSync(1);
        QueueService.Queue queue = assertDoesNotThrow(() -> service.vote(CODE, SOFIA_ID, 3, 1));
        assertEquals(1, queue.items().size());
    }

    @Test
    void aFailingPlaylistSyncDoesNotBreakAddSong() {
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(ITEM);
        doThrow(new IllegalStateException("executor stopped")).when(playlistSync).requestSync(1);
        assertEquals(ITEM, assertDoesNotThrow(() -> service.addSong(CODE, SOFIA_ID, TRACK_ID)));
    }

    private static QueueItemView item(long id, String trackId, String status) {
        return new QueueItemView(id, 1, trackId, "Title " + id, "Artist " + id, "Album " + id, 180000 + (int) id,
                SOFIA_ID, "Sofia", Instant.parse("2026-12-01T09:00:00Z").plusSeconds(id), status);
    }

    @Test
    void getQueueRanksOnlyQueuedSongs() {
        when(data.listQueueItems(1)).thenReturn(List.of(
                item(3, TRACK_ID, "QUEUED"),
                item(4, "11dFghVXANMlKmJXsNCbNl", "PLAYING"),
                item(5, "7qiZfU4dY1lWllzX7mPBI3", "REMOVED"),
                item(6, "2takcwOaAZWiXQijPHIx7B", "PLAYED"),
                item(7, "3n3Ppam7vgaVa1iaRUc9Lp", "QUEUED")));

        QueueService.Queue queue = service.getQueue(CODE, null);

        assertEquals(List.of(3L, 7L), queue.items().stream().map(r -> r.item().id()).toList());
        assertEquals(List.of(1, 2), queue.items().stream().map(r -> r.position()).toList());
    }

    @Test
    void nowPlayingIsNullWhenNothingPlaysFromThePartyPlaylist() {
        assertNull(service.getQueue(CODE, null).nowPlaying());
    }

    @Test
    void nowPlayingIsFilledFromTheQueueItemAndTheSongIsNotInTheRankedQueue() {
        when(data.listQueueItems(1)).thenReturn(List.of(withStatus(ITEM, "PLAYING")));
        nowPlayingStore.put(1, new NowPlaying(TRACK_ID, 42000, true, Instant.now()));

        QueueService.Queue queue = service.getQueue(CODE, null);

        assertEquals(List.of(), queue.items());
        assertEquals(TRACK_ID, queue.nowPlaying().spotifyTrackId());
        assertEquals("Blinding Lights", queue.nowPlaying().title());
        assertEquals("The Weeknd", queue.nowPlaying().artist());
        assertEquals("After Hours", queue.nowPlaying().album());
        assertEquals(200040, queue.nowPlaying().durationMs());
        assertEquals(42000, queue.nowPlaying().progressMs());
        assertTrue(queue.nowPlaying().isPlaying());
        assertEquals(3L, queue.nowPlaying().queueItemId());
        assertEquals("Sofia", queue.nowPlaying().addedByNickname());
        verifyNoInteractions(spotify);
    }

    @Test
    void nowPlayingOfASongOutsideTheQueueComesFromSpotifyOnceAndThenFromTheCache() {
        String other = "7qiZfU4dY1lWllzX7mPBI3";
        when(spotify.getTrack(other)).thenReturn(new TrackInfo(other, "Shape of You", "Ed Sheeran", "Divide", 233000, null));
        nowPlayingStore.put(1, new NowPlaying(other, 1000, false, Instant.now()));

        QueueService.Queue first = service.getQueue(CODE, null);
        QueueService.Queue second = service.getQueue(CODE, null);

        assertEquals("Shape of You", first.nowPlaying().title());
        assertEquals("Ed Sheeran", first.nowPlaying().artist());
        assertEquals(233000, first.nowPlaying().durationMs());
        assertFalse(first.nowPlaying().isPlaying());
        assertNull(first.nowPlaying().queueItemId());
        assertNull(first.nowPlaying().addedByNickname());
        assertEquals("Shape of You", second.nowPlaying().title());
        verify(spotify, times(1)).getTrack(other);
    }

    @Test
    void aSpotifyFailureWhileLookingUpTheNowPlayingSongDoesNotBreakTheQueue() {
        String other = "7qiZfU4dY1lWllzX7mPBI3";
        when(spotify.getTrack(other)).thenThrow(new UpstreamException(503, "Spotify unreachable"));
        nowPlayingStore.put(1, new NowPlaying(other, 1000, true, Instant.now()));

        QueueService.Queue queue = assertDoesNotThrow(() -> service.getQueue(CODE, null));

        assertEquals(other, queue.nowPlaying().spotifyTrackId());
        assertNull(queue.nowPlaying().title());
        assertEquals(1, queue.items().size());
    }

    @Test
    void aRemovedSongThatStillPlaysIsLookedUpAtSpotifyAndHasNoQueueItem() {
        when(data.listQueueItems(1)).thenReturn(List.of(withStatus(ITEM, "REMOVED")));
        nowPlayingStore.put(1, new NowPlaying(TRACK_ID, 1000, true, Instant.now()));
        trackCache.put(TRACK_ID, BLINDING);

        QueueService.Queue queue = service.getQueue(CODE, null);

        assertNull(queue.nowPlaying().queueItemId());
        assertEquals("Blinding Lights", queue.nowPlaying().title());
    }

    @Test
    void theVoteResponseAlsoCarriesTheNowPlayingSong() {
        when(data.listQueueItems(1)).thenReturn(List.of(ITEM, item(4, "11dFghVXANMlKmJXsNCbNl", "PLAYING")));
        nowPlayingStore.put(1, new NowPlaying("11dFghVXANMlKmJXsNCbNl", 5, true, Instant.now()));

        QueueService.Queue queue = service.vote(CODE, SOFIA_ID, 3, 1);

        assertEquals(1, queue.items().size());
        assertEquals(4L, queue.nowPlaying().queueItemId());
    }

    @Test
    void votingOnTheSongThatPlaysNowIsAConflict() {
        when(data.listQueueItems(1)).thenReturn(List.of(withStatus(ITEM, "PLAYING")));

        ConflictException e = assertThrows(ConflictException.class, () -> service.vote(CODE, SOFIA_ID, 3, 1));

        assertEquals("This song is already playing", e.getMessage());
        verify(data, never()).upsertVote(anyLong(), anyString(), anyInt());
        verify(data, never()).deleteVote(anyLong(), anyString());
        verifyNoInteractions(playlistSync);
    }

    @Test
    void votingOnAPlayedSongIsNotFound() {
        when(data.listQueueItems(1)).thenReturn(List.of(withStatus(ITEM, "PLAYED")));
        assertThrows(NotFoundException.class, () -> service.vote(CODE, SOFIA_ID, 3, 1));
        verify(data, never()).upsertVote(anyLong(), anyString(), anyInt());
    }

    @Test
    void theQueueAfterARemovalListsOnlyQueuedSongsAndKeepsTheNowPlayingSong() {
        QueueItemView playing = item(4, "11dFghVXANMlKmJXsNCbNl", "PLAYING");
        when(data.listQueueItems(1)).thenReturn(List.of(ITEM, playing))
                .thenReturn(List.of(withStatus(ITEM, "REMOVED"), playing));
        nowPlayingStore.put(1, new NowPlaying("11dFghVXANMlKmJXsNCbNl", 5, true, Instant.now()));

        QueueService.Queue queue = service.removeSong(CODE, HOST_SESSION, 3);

        assertEquals(List.of(), queue.items());
        assertEquals(4L, queue.nowPlaying().queueItemId());
        verify(data).updateQueueItemStatus(1, 3, "REMOVED");
        verify(liveUpdates).notifyQueueChanged(1, CODE, "song_removed");
    }

    @Test
    void addSongAndVoteNotifyLiveUpdatesAndRejectedActionsDoNot() {
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(ITEM);

        service.addSong(CODE, SOFIA_ID, TRACK_ID);
        service.vote(CODE, SOFIA_ID, 3, 1);

        verify(liveUpdates).notifyQueueChanged(1, CODE, "song_added");
        verify(liveUpdates).notifyQueueChanged(1, CODE, "vote");

        assertThrows(NotFoundException.class, () -> service.vote(CODE, SOFIA_ID, 99, 1));
        verifyNoMoreInteractions(liveUpdates);
    }

    // ---- US8: song limit per guest -----------------------------------------------------------------------

    private static QueueItemView waitingBy(long id, String guestId, String status) {
        return new QueueItemView(id, 1, String.format("%022d", id), "Song " + id, "Artist", "Album", 180000, guestId,
                "x", Instant.now(), status);
    }

    private static PartyView partyWith(PartyRules rules) {
        return new PartyView(1, CODE, "Friday pre-drinks", Instant.now(), rules);
    }

    @Test
    void addSongIsRefusedWhenTheGuestHasUsedAllTheirSongs() {
        when(data.getPartyByJoinCode(CODE)).thenReturn(partyWith(new PartyRules(null, false, 2, false)));
        when(data.listQueueItems(1)).thenReturn(List.of(waitingBy(1, SOFIA_ID, "QUEUED"), waitingBy(2, SOFIA_ID, "QUEUED")));

        ConflictException e = assertThrows(ConflictException.class, () -> service.addSong(CODE, SOFIA_ID, TRACK_ID));

        assertTrue(e.getMessage().contains("2 songs"));
        verify(data, never()).addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString());
        verifyNoInteractions(spotify);
    }

    @Test
    void addSongIsAllowedOneBelowTheLimit() {
        when(data.getPartyByJoinCode(CODE)).thenReturn(partyWith(new PartyRules(null, false, 2, false)));
        when(data.listQueueItems(1)).thenReturn(List.of(waitingBy(1, SOFIA_ID, "QUEUED")));
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(1, TRACK_ID, "Blinding Lights", "The Weeknd", "After Hours", 200040, SOFIA_ID))
                .thenReturn(ITEM);

        assertEquals(3, service.addSong(CODE, SOFIA_ID, TRACK_ID).id());
    }

    @Test
    void songsThatPlayedWereRemovedOrPlayNowDoNotCountForTheLimit() {
        when(data.getPartyByJoinCode(CODE)).thenReturn(partyWith(new PartyRules(null, false, 1, false)));
        when(data.listQueueItems(1)).thenReturn(List.of(waitingBy(1, SOFIA_ID, "PLAYED"),
                waitingBy(2, SOFIA_ID, "REMOVED"), waitingBy(3, SOFIA_ID, "PLAYING")));
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(1, TRACK_ID, "Blinding Lights", "The Weeknd", "After Hours", 200040, SOFIA_ID))
                .thenReturn(ITEM);

        assertDoesNotThrow(() -> service.addSong(CODE, SOFIA_ID, TRACK_ID));
    }

    @Test
    void theLimitIsPerGuest() {
        when(data.getPartyByJoinCode(CODE)).thenReturn(partyWith(new PartyRules(null, false, 1, false)));
        when(data.listQueueItems(1)).thenReturn(List.of(waitingBy(1, "1a250000-0000-0000-0000-000000000002", "QUEUED")));
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(1, TRACK_ID, "Blinding Lights", "The Weeknd", "After Hours", 200040, SOFIA_ID))
                .thenReturn(ITEM);

        assertDoesNotThrow(() -> service.addSong(CODE, SOFIA_ID, TRACK_ID));
    }

    @Test
    void songsLeftIsTheLimitMinusTheGuestsWaitingSongsAndNeverBelowZero() {
        PartyView party = partyWith(new PartyRules(null, false, 3, false));
        List<dk.via.partay.app.model.RankedItem> items = List.of(
                new dk.via.partay.app.model.RankedItem(1, waitingBy(1, SOFIA_ID, "QUEUED"), 0, 0, 0, 0),
                new dk.via.partay.app.model.RankedItem(2, waitingBy(2, "other", "QUEUED"), 0, 0, 0, 0));
        assertEquals(2, QueueService.songsLeft(new QueueService.Queue(party, items), SOFIA_ID));

        PartyView strict = partyWith(new PartyRules(null, false, 1, false));
        assertEquals(0, QueueService.songsLeft(new QueueService.Queue(strict, items), SOFIA_ID));
    }

    // ---- US14: explicit filter ---------------------------------------------------------------------------

    private static final TrackInfo EXPLICIT = new TrackInfo(TRACK_ID, "Lose Yourself", "Eminem", "8 Mile", 326466, null, true);

    @Test
    void explicitSongIsRefusedWhenThePartyHasTheFilter() {
        when(data.getPartyByJoinCode(CODE)).thenReturn(partyWith(new PartyRules(null, true, 3, false)));
        trackCache.put(TRACK_ID, EXPLICIT);

        BadRequestException e = assertThrows(BadRequestException.class, () -> service.addSong(CODE, SOFIA_ID, TRACK_ID));

        assertTrue(e.getMessage().contains("explicit"));
        verify(data, never()).addQueueItem(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyString());
        verifyNoInteractions(playlists);
    }

    @Test
    void explicitSongIsAllowedWhenThePartyHasNoFilter() {
        when(data.getPartyByJoinCode(CODE)).thenReturn(partyWith(new PartyRules(null, false, 3, false)));
        trackCache.put(TRACK_ID, EXPLICIT);
        when(data.addQueueItem(1, TRACK_ID, "Lose Yourself", "Eminem", "8 Mile", 326466, SOFIA_ID)).thenReturn(ITEM);

        assertDoesNotThrow(() -> service.addSong(CODE, SOFIA_ID, TRACK_ID));
    }

    @Test
    void cleanSongPassesTheFilter() {
        when(data.getPartyByJoinCode(CODE)).thenReturn(partyWith(new PartyRules(null, true, 3, false)));
        trackCache.put(TRACK_ID, BLINDING);
        when(data.addQueueItem(1, TRACK_ID, "Blinding Lights", "The Weeknd", "After Hours", 200040, SOFIA_ID))
                .thenReturn(ITEM);

        assertDoesNotThrow(() -> service.addSong(CODE, SOFIA_ID, TRACK_ID));
    }
}
