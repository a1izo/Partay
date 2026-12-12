package dk.via.partay.app.service;

import dk.via.partay.app.error.ConflictException;
import dk.via.partay.app.error.ForbiddenException;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.GuestView;
import dk.via.partay.app.model.PartyRules;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.playback.NowPlaying;
import dk.via.partay.app.playback.NowPlayingStore;
import dk.via.partay.app.playlist.PartyPlaylist;
import dk.via.partay.app.playlist.PartyPlaylistService;
import dk.via.partay.app.ws.QueueLiveNotifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** US12: the host ends the party. */
class EndPartyServiceTest {

    private static final String CODE = "K7QX2M";
    private static final String SESSION = "host-session-1";
    private static final Instant T0 = Instant.parse("2026-12-12T20:00:00Z");
    private static final PartyView RUNNING = new PartyView(1, CODE, "Friday pre-drinks", T0);
    private static final PartyView ENDED = new PartyView(1, CODE, "Friday pre-drinks", T0, PartyRules.defaults(),
            T0.plusSeconds(3600));
    private static final String URL = "https://open.spotify.com/playlist/pl1";

    private DataClient data;
    private PartyPlaylistService playlists;
    private NowPlayingStore nowPlaying;
    private QueueLiveNotifier notifier;
    private EndPartyService service;

    private static QueueItemView item(long id, String status) {
        return new QueueItemView(id, 1, String.format("%022d", id), "Song " + id, "Artist", "Album", 180000,
                "9a7e0000-0000-0000-0000-000000000001", "Sofia", T0, status);
    }

    @BeforeEach
    void setUp() {
        data = mock(DataClient.class);
        playlists = mock(PartyPlaylistService.class);
        notifier = mock(QueueLiveNotifier.class);
        nowPlaying = new NowPlayingStore();
        when(data.getPartyByJoinCode(CODE)).thenReturn(RUNNING);
        when(data.endParty(1)).thenReturn(ENDED);
        when(playlists.find(1)).thenReturn(Optional.of(new PartyPlaylist("pl1", URL, SESSION)));
        when(data.listQueueItems(1)).thenReturn(List.of(item(1, "PLAYED"), item(2, "PLAYING"), item(3, "QUEUED"),
                item(4, "REMOVED")));
        service = new EndPartyService(new PartyService(data, new JoinCodeGenerator()), playlists, data, nowPlaying,
                notifier);
    }

    @Test
    void keepingThePlaylistEndsThePartyAndTellsTheGuests() {
        nowPlaying.put(1, new NowPlaying("x", 0, true, T0));

        EndPartyService.Result r = service.end(CODE, SESSION, true);

        assertEquals(ENDED.endedAt(), r.endedAt());
        assertTrue(r.playlistKept());
        assertFalse(r.playlistRemoved());
        assertEquals(URL, r.playlistUrl());
        assertEquals(2, r.songsPlayed());
        verify(playlists).endParty(1, false);
        verify(notifier).notifyQueueChanged(1, CODE, "party_ended");
        assertTrue(nowPlaying.get(1).isEmpty());
    }

    @Test
    void removingThePlaylistAsksSpotifyToRemoveIt() {
        when(playlists.endParty(1, true)).thenReturn(true);

        EndPartyService.Result r = service.end(CODE, SESSION, false);

        assertFalse(r.playlistKept());
        assertTrue(r.playlistRemoved());
        assertNull(r.playlistUrl());
    }

    @Test
    void onlyTheHostCanEndTheParty() {
        doThrow(new ForbiddenException("Only the host of this party can do this"))
                .when(playlists).requireHostOfParty(1, "someone-else");

        assertThrows(ForbiddenException.class, () -> service.end(CODE, "someone-else", true));
        verify(data, never()).endParty(anyLong());
        verify(playlists, never()).endParty(anyLong(), anyBoolean());
    }

    @Test
    void endingTwiceKeepsTheFirstEnd() {
        when(data.getPartyByJoinCode(CODE)).thenReturn(ENDED);

        assertEquals(ENDED.endedAt(), service.end(CODE, SESSION, true).endedAt());
        verify(data, never()).endParty(anyLong());
    }

    @Test
    void afterTheEndNobodyJoinsAddsOrVotes() {
        when(data.getPartyByJoinCode(CODE)).thenReturn(ENDED);
        String sofia = "9a7e0000-0000-0000-0000-000000000001";
        when(data.getGuest(sofia)).thenReturn(new GuestView(sofia, 1, "Sofia", "GUEST", T0));
        PartyService parties = new PartyService(data, new JoinCodeGenerator());

        ConflictException join = assertThrows(ConflictException.class, () -> parties.join(CODE, "Sam"));
        assertEquals(PartyService.PARTY_ENDED, join.getMessage());
        assertThrows(ConflictException.class, () -> parties.requireMember(CODE, sofia));
        assertEquals(ENDED, parties.getParty(CODE)); // the queue can still be read
    }
}
