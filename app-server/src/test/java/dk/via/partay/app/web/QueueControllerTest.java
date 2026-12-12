package dk.via.partay.app.web;

import dk.via.partay.app.error.ForbiddenException;
import dk.via.partay.app.error.UnauthorizedException;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.model.RankedItem;
import dk.via.partay.app.playback.NowPlayingView;
import dk.via.partay.app.service.AlbumArtService;
import dk.via.partay.app.service.QueueService;
import dk.via.partay.app.web.dto.QueueResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class QueueControllerTest {

    private static final String CODE = "K7QX2M";
    private static final String SESSION = "host-session-1";
    private static final PartyView PARTY = new PartyView(1, CODE, "Friday pre-drinks", Instant.now());
    private static final QueueItemView ITEM = new QueueItemView(3, 1, "0VjIjW4GlUZAMYd2vXMi3b", "Blinding Lights",
            "The Weeknd", "After Hours", 200040, "9a7e0000-0000-0000-0000-000000000001", "Sofia", Instant.now(),
            "QUEUED");

    private QueueService queue;
    private AlbumArtService covers;
    private QueueController controller;

    @BeforeEach
    void setUp() {
        queue = mock(QueueService.class);
        covers = mock(AlbumArtService.class);
        controller = new QueueController(queue, covers);
    }

    @Test
    void removeReturnsTheRankedQueueWithTheStatusOfEachSong() {
        when(queue.removeSong(CODE, SESSION, 9))
                .thenReturn(new QueueService.Queue(PARTY, List.of(new RankedItem(1, ITEM, 0, 0, 0, 0))));

        QueueResponse r = controller.remove(CODE, 9, SESSION);

        assertEquals(CODE, r.joinCode());
        assertEquals(1, r.items().size());
        assertEquals(3, r.items().get(0).itemId());
        assertEquals("QUEUED", r.items().get(0).status());
    }

    @Test
    void removeWithoutTheHostHeaderIsUnauthorizedAndNothingHappens() {
        assertThrows(UnauthorizedException.class, () -> controller.remove(CODE, 3, null));
        assertThrows(UnauthorizedException.class, () -> controller.remove(CODE, 3, " "));
        verifyNoInteractions(queue);
    }

    @Test
    void removeByANonHostPassesTheForbiddenOn() {
        when(queue.removeSong(CODE, "other", 3)).thenThrow(new ForbiddenException("Only the host"));
        assertThrows(ForbiddenException.class, () -> controller.remove(CODE, 3, "other"));
    }

    @Test
    void getCarriesTheNowPlayingSongAsTheLastField() {
        NowPlayingView playing = new NowPlayingView("11dFghVXANMlKmJXsNCbNl", "Levitating", "Dua Lipa",
                "Future Nostalgia", 203000, 41000, true, 4L, "Sofia");
        when(queue.getQueue(CODE, null)).thenReturn(new QueueService.Queue(PARTY, List.of(), playing));

        QueueResponse r = controller.get(CODE, null);

        assertEquals("11dFghVXANMlKmJXsNCbNl", r.nowPlaying().spotifyTrackId());
        assertEquals("Levitating", r.nowPlaying().title());
        assertEquals(41000, r.nowPlaying().progressMs());
        assertEquals(true, r.nowPlaying().isPlaying());
        assertEquals(4L, r.nowPlaying().queueItemId());
        assertEquals("Sofia", r.nowPlaying().addedByNickname());
    }

    @Test
    void getHasNoNowPlayingWhenNothingPlays() {
        when(queue.getQueue(CODE, null))
                .thenReturn(new QueueService.Queue(PARTY, List.of(new RankedItem(1, ITEM, 0, 0, 0, 0))));

        assertNull(controller.get(CODE, null).nowPlaying());
    }

    @Test
    void eachQueueEntryCarriesTheAlbumCover() {
        when(queue.getQueue(CODE, null))
                .thenReturn(new QueueService.Queue(PARTY, List.of(new RankedItem(1, ITEM, 0, 0, 0, 0))));
        when(covers.coverFor(ITEM.spotifyTrackId())).thenReturn("https://i.scdn.co/image/cover");

        QueueResponse r = controller.get(CODE, null);

        assertEquals("https://i.scdn.co/image/cover", r.items().get(0).albumArtUrl());
    }

    @Test
    void getWithAGuestIdSaysHowManySongsTheGuestHasLeft() {
        String sofia = "9a7e0000-0000-0000-0000-000000000001";
        when(queue.getQueue(CODE, sofia))
                .thenReturn(new QueueService.Queue(PARTY, List.of(new RankedItem(1, ITEM, 0, 0, 0, 0))));

        QueueResponse r = controller.get(CODE, sofia);

        assertEquals(3, r.songLimit());
        assertEquals(2, r.songsLeft());
    }

    @Test
    void getWithoutAGuestIdLeavesTheSongCounterOut() {
        when(queue.getQueue(CODE, null)).thenReturn(new QueueService.Queue(PARTY, List.of()));

        QueueResponse r = controller.get(CODE, null);

        assertNull(r.songLimit());
        assertNull(r.songsLeft());
    }

    // ---- US9: stay anonymous ------------------------------------------------------------------------------

    private static final QueueItemView HIDDEN = new QueueItemView(4, 1, "0VjIjW4GlUZAMYd2vXMi3c", "Levitating",
            "Dua Lipa", "Future Nostalgia", 203064, "9a7e0000-0000-0000-0000-000000000001", "Sofia", Instant.now(),
            "QUEUED", true);

    @Test
    void otherGuestsSeeAnonymousGuestOnTheSongsOfAnAnonymousGuest() {
        String other = "9a7e0000-0000-0000-0000-000000000002";
        when(queue.getQueue(CODE, other))
                .thenReturn(new QueueService.Queue(PARTY, List.of(new RankedItem(1, HIDDEN, 0, 0, 0, 0))));

        assertEquals("Anonymous guest", controller.get(CODE, other).items().get(0).addedBy());
    }

    @Test
    void theAnonymousGuestSeesTheirOwnName() {
        String sofia = "9a7e0000-0000-0000-0000-000000000001";
        when(queue.getQueue(CODE, sofia))
                .thenReturn(new QueueService.Queue(PARTY, List.of(new RankedItem(1, HIDDEN, 0, 0, 0, 0))));

        assertEquals("Sofia", controller.get(CODE, sofia).items().get(0).addedBy());
    }

    @Test
    void theHostSeesTheNameOfAnAnonymousGuest() {
        dk.via.partay.app.playlist.PartyPlaylistService hosts =
                mock(dk.via.partay.app.playlist.PartyPlaylistService.class);
        when(hosts.isHostOfParty(1, SESSION)).thenReturn(true);
        QueueController withHosts = new QueueController(queue, covers, hosts);
        when(queue.getQueue(CODE, null))
                .thenReturn(new QueueService.Queue(PARTY, List.of(new RankedItem(1, HIDDEN, 0, 0, 0, 0))));

        assertEquals("Sofia", withHosts.get(CODE, null, SESSION).items().get(0).addedBy());
        assertEquals("Anonymous guest", withHosts.get(CODE, null, "not-the-host").items().get(0).addedBy());
    }
}
