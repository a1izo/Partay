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
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.model.VoteView;
import dk.via.partay.app.playlist.PartyPlaylistService;
import dk.via.partay.app.playlist.PlaylistSyncService;
import dk.via.partay.app.spotify.SpotifyClient;
import dk.via.partay.app.spotify.TrackInfo;
import dk.via.partay.app.trace.TraceRecorder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
    private QueueService service;

    @BeforeEach
    void setUp() {
        data = mock(DataClient.class);
        spotify = mock(SpotifyClient.class);
        trackCache = Caffeine.newBuilder().build();
        PartyService parties = new PartyService(data, new JoinCodeGenerator());
        playlists = mock(PartyPlaylistService.class);
        playlistSync = mock(PlaylistSyncService.class);
        service = new QueueService(data, spotify, parties, trackCache, new TraceRecorder(), playlists, playlistSync);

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
}
