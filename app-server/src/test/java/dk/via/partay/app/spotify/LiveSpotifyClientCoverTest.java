package dk.via.partay.app.spotify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class LiveSpotifyClientCoverTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode album(String images) throws Exception {
        return JSON.readTree("{\"images\":" + images + "}");
    }

    @Test
    void picksThe300PxImageFromSpotifysThreeSizes() throws Exception {
        String images = "[{\"url\":\"big\",\"width\":640},{\"url\":\"mid\",\"width\":300},{\"url\":\"small\",\"width\":64}]";
        assertEquals("mid", LiveSpotifyClient.coverUrl(album(images)));
    }

    @Test
    void doesNotRelyOnTheOrder() throws Exception {
        String images = "[{\"url\":\"small\",\"width\":64},{\"url\":\"big\",\"width\":640},{\"url\":\"mid\",\"width\":300}]";
        assertEquals("mid", LiveSpotifyClient.coverUrl(album(images)));
    }

    @Test
    void takesTheWidestWhenNoneIsSharpEnough() throws Exception {
        String images = "[{\"url\":\"tiny\",\"width\":32},{\"url\":\"small\",\"width\":64}]";
        assertEquals("small", LiveSpotifyClient.coverUrl(album(images)));
    }

    @Test
    void noImagesGivesNull() throws Exception {
        assertNull(LiveSpotifyClient.coverUrl(album("[]")));
        assertNull(LiveSpotifyClient.coverUrl(JSON.readTree("{}")));
    }
}
