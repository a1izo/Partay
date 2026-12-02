package dk.via.partay.app.web;

import dk.via.partay.app.error.NotFoundException;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.playback.NowPlayingService;
import dk.via.partay.app.playback.NowPlayingView;
import dk.via.partay.app.service.AlbumArtService;
import dk.via.partay.app.service.PartyService;
import dk.via.partay.app.web.dto.NowPlayingResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NowPlayingControllerTest {

    private static final String CODE = "K7QX2M";
    private static final PartyView PARTY = new PartyView(1, CODE, "Friday pre-drinks", Instant.now());

    private PartyService parties;
    private NowPlayingService nowPlaying;
    private AlbumArtService covers;
    private NowPlayingController controller;

    @BeforeEach
    void setUp() {
        parties = mock(PartyService.class);
        nowPlaying = mock(NowPlayingService.class);
        covers = mock(AlbumArtService.class);
        controller = new NowPlayingController(parties, nowPlaying, covers);
        when(parties.getParty(CODE)).thenReturn(PARTY);
    }

    @Test
    void answers200WithTheSongThatPlays() {
        when(nowPlaying.view(1)).thenReturn(Optional.of(new NowPlayingView("0VjIjW4GlUZAMYd2vXMi3b", "Blinding Lights",
                "The Weeknd", "After Hours", 200040, 12000, true, 3L, "Sofia")));
        when(covers.coverFor("0VjIjW4GlUZAMYd2vXMi3b")).thenReturn("https://i.scdn.co/image/cover");

        ResponseEntity<NowPlayingResponse> r = controller.get(CODE);

        assertEquals(HttpStatus.OK, r.getStatusCode());
        NowPlayingResponse body = r.getBody();
        assertEquals("Blinding Lights", body.title());
        assertEquals("The Weeknd", body.artist());
        assertEquals(200040, body.durationMs());
        assertEquals(12000, body.progressMs());
        assertEquals(true, body.isPlaying());
        assertEquals(3L, body.queueItemId());
        assertEquals("Sofia", body.addedByNickname());
        assertEquals("https://i.scdn.co/image/cover", body.albumArtUrl());
    }

    @Test
    void answers200WithNullQueueFieldsForASongThatIsNotInTheQueue() {
        when(nowPlaying.view(1)).thenReturn(Optional.of(new NowPlayingView("7qiZfU4dY1lWllzX7mPBI3", "Shape of You",
                "Ed Sheeran", "Divide", 233000, 0, false, null, null)));

        NowPlayingResponse body = controller.get(CODE).getBody();

        assertNull(body.queueItemId());
        assertNull(body.addedByNickname());
        assertEquals(false, body.isPlaying());
    }

    @Test
    void answers204WhenNothingPlaysFromThePartyPlaylist() {
        when(nowPlaying.view(1)).thenReturn(Optional.empty());

        ResponseEntity<NowPlayingResponse> r = controller.get(CODE);

        assertEquals(HttpStatus.NO_CONTENT, r.getStatusCode());
        assertNull(r.getBody());
    }

    @Test
    void anUnknownPartyIsNotFound() {
        when(parties.getParty("NOPE00")).thenThrow(new NotFoundException("Party not found"));
        assertThrows(NotFoundException.class, () -> controller.get("NOPE00"));
        verifyNoInteractions(nowPlaying);
    }
}
