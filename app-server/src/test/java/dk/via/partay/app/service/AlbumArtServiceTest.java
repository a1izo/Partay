package dk.via.partay.app.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dk.via.partay.app.error.UpstreamException;
import dk.via.partay.app.spotify.SpotifyClient;
import dk.via.partay.app.spotify.TrackInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AlbumArtServiceTest {

    private static final String ID = "0VjIjW4GlUZAMYd2vXMi3b";
    private static final String COVER = "https://i.scdn.co/image/cover";

    private Cache<String, TrackInfo> trackCache;
    private SpotifyClient spotify;
    private AlbumArtService covers;

    @BeforeEach
    void setUp() {
        trackCache = Caffeine.newBuilder().build();
        spotify = mock(SpotifyClient.class);
        covers = new AlbumArtService(trackCache, spotify);
    }

    private static TrackInfo track(String cover) {
        return new TrackInfo(ID, "Blinding Lights", "The Weeknd", "After Hours", 200040, cover);
    }

    @Test
    void usesTheTrackCacheWithoutCallingSpotify() {
        trackCache.put(ID, track(COVER));

        assertEquals(COVER, covers.coverFor(ID));
        verifyNoInteractions(spotify);
    }

    @Test
    void asksSpotifyOnceForAnUnknownTrack() {
        when(spotify.getTrack(ID)).thenReturn(track(COVER));

        assertEquals(COVER, covers.coverFor(ID));
        assertEquals(COVER, covers.coverFor(ID));
        verify(spotify, times(1)).getTrack(ID);
        assertEquals(track(COVER), trackCache.getIfPresent(ID));
    }

    @Test
    void aTrackWithoutCoverGivesNullAndIsNotLookedUpAgain() {
        when(spotify.getTrack(ID)).thenReturn(track(null));

        assertNull(covers.coverFor(ID));
        assertNull(covers.coverFor(ID));
        verify(spotify, times(1)).getTrack(ID);
    }

    @Test
    void aSpotifyFailureGivesNullAndIsTriedAgainNextTime() {
        when(spotify.getTrack(ID)).thenThrow(new UpstreamException(503, "Spotify is down")).thenReturn(track(COVER));

        assertNull(covers.coverFor(ID));
        assertEquals(COVER, covers.coverFor(ID));
        verify(spotify, times(2)).getTrack(ID);
    }

    @Test
    void noTrackIdGivesNull() {
        assertNull(covers.coverFor(null));
        assertNull(covers.coverFor(" "));
        verifyNoInteractions(spotify);
    }
}
