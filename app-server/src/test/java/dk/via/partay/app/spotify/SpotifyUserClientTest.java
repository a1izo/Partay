package dk.via.partay.app.spotify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dk.via.partay.app.error.BadRequestException;
import dk.via.partay.app.error.ForbiddenException;
import dk.via.partay.app.error.RateLimitedException;
import dk.via.partay.app.error.UnauthorizedException;
import dk.via.partay.app.error.UpstreamException;
import dk.via.partay.app.spotify.SpotifyUserClient.UserProfile;
import dk.via.partay.app.spotify.SpotifyUserClient.UserTokens;
import dk.via.partay.app.trace.RequestTrace;
import dk.via.partay.app.trace.TraceHop;
import dk.via.partay.app.trace.TraceRecorder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class SpotifyUserClientTest {

    private static final String REDIRECT = "http://127.0.0.1:8080/api/auth/callback";

    private MockRestServiceServer server;
    private TraceRecorder traces;
    private SpotifyUserClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        traces = new TraceRecorder();
        SpotifyProperties props = new SpotifyProperties("live", "client123", "secret", "https://accounts.spotify.com",
                "https://api.spotify.com/v1", REDIRECT, "user-read-private");
        client = new SpotifyUserClient(builder.build(), props, traces);
    }

    @Test
    void exchangeCodeSendsThePkceFormWithoutAClientSecret() {
        server.expect(requestTo("https://accounts.spotify.com/api/token"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andExpect(content().formDataContains(Map.of(
                        "grant_type", "authorization_code",
                        "code", "auth-code",
                        "redirect_uri", REDIRECT,
                        "client_id", "client123",
                        "code_verifier", "verifier-1")))
                .andRespond(withSuccess("{\"access_token\":\"a1\",\"refresh_token\":\"r1\",\"expires_in\":3600}",
                        MediaType.APPLICATION_JSON));

        traces.start("GET", "/api/auth/callback", null);
        UserTokens tokens = client.exchangeCode("auth-code", "verifier-1");
        RequestTrace trace = traces.finish(200);

        assertEquals(new UserTokens("a1", "r1", 3600), tokens);
        assertEquals(java.util.List.of("POST /api/token authorization_code"),
                trace.hops().stream().map(TraceHop::name).toList());
        assertEquals("SPOTIFY", trace.hops().get(0).type());
        assertEquals("200", trace.hops().get(0).status());
        server.verify();
    }

    @Test
    void aRejectedCodeIsBadRequest() {
        server.expect(requestTo("https://accounts.spotify.com/api/token"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":\"invalid_grant\",\"error_description\":\"Invalid authorization code\"}"));
        assertThrows(BadRequestException.class, () -> client.exchangeCode("bad", "verifier-1"));
    }

    @Test
    void refreshSendsTheRefreshFormAndKeepsNullWhenNoNewRefreshTokenComes() {
        server.expect(requestTo("https://accounts.spotify.com/api/token"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andExpect(content().formDataContains(Map.of(
                        "grant_type", "refresh_token",
                        "refresh_token", "r1",
                        "client_id", "client123")))
                .andRespond(withSuccess("{\"access_token\":\"a2\",\"expires_in\":3600}", MediaType.APPLICATION_JSON));

        UserTokens tokens = client.refresh("r1");

        assertEquals(new UserTokens("a2", null, 3600), tokens);
        server.verify();
    }

    @Test
    void refreshReturnsANewRefreshTokenWhenSpotifySendsOne() {
        server.expect(requestTo("https://accounts.spotify.com/api/token"))
                .andRespond(withSuccess("{\"access_token\":\"a2\",\"refresh_token\":\"r2\",\"expires_in\":1800}",
                        MediaType.APPLICATION_JSON));
        assertEquals(new UserTokens("a2", "r2", 1800), client.refresh("r1"));
    }

    @Test
    void aRevokedRefreshTokenIsUnauthorized() {
        server.expect(requestTo("https://accounts.spotify.com/api/token"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":\"invalid_grant\",\"error_description\":\"Refresh token revoked\"}"));
        assertThrows(UnauthorizedException.class, () -> client.refresh("r1"));
    }

    @Test
    void meSendsTheBearerTokenAndReadsTheProfile() {
        server.expect(requestTo("https://api.spotify.com/v1/me"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer tok"))
                .andRespond(withSuccess("{\"id\":\"u1\",\"display_name\":\"Alex\",\"product\":\"premium\"}",
                        MediaType.APPLICATION_JSON));

        traces.start("GET", "/api/auth/callback", null);
        UserProfile profile = client.me("tok");
        RequestTrace trace = traces.finish(200);

        assertEquals(new UserProfile("u1", "Alex", "premium"), profile);
        assertEquals("GET /me", trace.hops().get(0).name());
        server.verify();
    }

    @Test
    void meWithoutProductOrDisplayNameFallsBack() {
        server.expect(requestTo("https://api.spotify.com/v1/me"))
                .andRespond(withSuccess("{\"id\":\"u1\",\"display_name\":null}", MediaType.APPLICATION_JSON));
        UserProfile profile = client.me("tok");
        assertEquals("u1", profile.displayName());
        assertNull(profile.product());
    }

    @Test
    void meForAnAccountNotInTheDashboardIsForbidden() {
        server.expect(requestTo("https://api.spotify.com/v1/me"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"status\":403,\"message\":\"User not registered in the Developer Dashboard\"}}"));
        ForbiddenException e = assertThrows(ForbiddenException.class, () -> client.me("tok"));
        assertEquals(true, e.getMessage().contains("User not registered in the Developer Dashboard"));
    }

    private static JsonNode jsonBody(org.springframework.http.client.ClientHttpRequest request) throws IOException {
        return new ObjectMapper().readTree(((MockClientHttpRequest) request).getBodyAsString());
    }

    @Test
    void createPlaylistSendsAPrivatePlaylistWithNameAndDescription() {
        server.expect(requestTo("https://api.spotify.com/v1/me/playlists"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer tok"))
                .andExpect(request -> {
                    JsonNode body = jsonBody(request);
                    assertEquals("Partay: Friday", body.get("name").asText());
                    assertEquals("Made with Partay. Join code K7QX2M", body.get("description").asText());
                    assertTrue(body.has("public"));
                    assertEquals(false, body.get("public").asBoolean(true));
                })
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"id\":\"pl123\",\"external_urls\":{\"spotify\":\"https://open.spotify.com/playlist/pl123\"}}"));

        traces.start("POST", "/api/parties", null);
        SpotifyUserClient.Playlist playlist = client.createPlaylist("tok", "Partay: Friday",
                "Made with Partay. Join code K7QX2M");
        RequestTrace trace = traces.finish(201);

        assertEquals(new SpotifyUserClient.Playlist("pl123", "https://open.spotify.com/playlist/pl123"), playlist);
        assertEquals("POST /me/playlists", trace.hops().get(0).name());
        assertEquals("201", trace.hops().get(0).status());
        server.verify();
    }

    @Test
    void createPlaylistWithAnExpiredTokenIsUnauthorized() {
        server.expect(requestTo("https://api.spotify.com/v1/me/playlists"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"status\":401,\"message\":\"The access token expired\"}}"));
        assertThrows(UnauthorizedException.class, () -> client.createPlaylist("tok", "n", "d"));
    }

    @Test
    void createPlaylistWhenRateLimitedIsUpstream503() {
        server.expect(requestTo("https://api.spotify.com/v1/me/playlists"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header(HttpHeaders.RETRY_AFTER, "7"));
        UpstreamException e = assertThrows(UpstreamException.class, () -> client.createPlaylist("tok", "n", "d"));
        assertEquals(503, e.getStatus());
        assertTrue(e.getMessage().contains("7"));
    }

    @Test
    void addTracksSendsTrackUrisToTheItemsEndpoint() {
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer tok"))
                .andExpect(request -> {
                    JsonNode uris = jsonBody(request).get("uris");
                    assertEquals(2, uris.size());
                    assertEquals("spotify:track:0VjIjW4GlUZAMYd2vXMi3b", uris.get(0).asText());
                    assertEquals("spotify:track:11dFghVXANMlKmJXsNCbNl", uris.get(1).asText());
                })
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"snapshot_id\":\"abc\"}"));

        client.addTracks("tok", "pl123", List.of("0VjIjW4GlUZAMYd2vXMi3b", "11dFghVXANMlKmJXsNCbNl"));

        server.verify();
    }

    @Test
    void addTracksSplitsMoreThan100TracksIntoSeveralRequests() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            ids.add(String.format("%022d", i));
        }
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andExpect(request -> assertEquals(100, jsonBody(request).get("uris").size()))
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).body("{}"));
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andExpect(request -> assertEquals(1, jsonBody(request).get("uris").size()))
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).body("{}"));

        client.addTracks("tok", "pl123", ids);

        server.verify();
    }

    @Test
    void addTracksToAPlaylistOfAnotherAccountIsForbidden() {
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"status\":403,\"message\":\"Insufficient client scope\"}}"));
        ForbiddenException e = assertThrows(ForbiddenException.class,
                () -> client.addTracks("tok", "pl123", List.of("0VjIjW4GlUZAMYd2vXMi3b")));
        assertTrue(e.getMessage().contains("Insufficient client scope"));
    }

    @Test
    void addTracksRejectsAPlaylistIdThatIsNotAnId() {
        assertThrows(IllegalArgumentException.class,
                () -> client.addTracks("tok", "../me", List.of("0VjIjW4GlUZAMYd2vXMi3b")));
    }

    @Test
    void removeTracksSendsADeleteWithTrackUrisToTheItemsEndpoint() {
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andExpect(method(HttpMethod.DELETE))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer tok"))
                .andExpect(request -> {
                    JsonNode items = jsonBody(request).get("items");
                    assertEquals(2, items.size());
                    assertEquals("spotify:track:0VjIjW4GlUZAMYd2vXMi3b", items.get(0).get("uri").asText());
                    assertEquals("spotify:track:11dFghVXANMlKmJXsNCbNl", items.get(1).get("uri").asText());
                })
                .andRespond(withSuccess("{\"snapshot_id\":\"abc\"}", MediaType.APPLICATION_JSON));

        traces.start("DELETE", "/api/parties/K7QX2M/queue/3", null);
        client.removeTracks("tok", "pl123", List.of("0VjIjW4GlUZAMYd2vXMi3b", "11dFghVXANMlKmJXsNCbNl"));
        RequestTrace trace = traces.finish(200);

        assertEquals("DELETE /playlists/pl123/items", trace.hops().get(0).name());
        assertEquals("200", trace.hops().get(0).status());
        server.verify();
    }

    private static final String ITEMS_URL = "https://api.spotify.com/v1/playlists/pl123/items?limit=50"
            + "&fields=next,items(is_local,item(id,type),track(id,type))";

    @Test
    void playlistTrackIdsReadsTheOrderAndKeepsPositionsForItemsThatAreNoTracks() {
        server.expect(requestTo(ITEMS_URL))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer tok"))
                .andRespond(withSuccess("{\"next\":null,\"items\":["
                        + "{\"is_local\":false,\"item\":{\"id\":\"T1\",\"type\":\"track\"}},"
                        + "{\"is_local\":true,\"item\":{\"id\":null,\"type\":\"track\"}},"
                        + "{\"is_local\":false,\"item\":{\"id\":\"E1\",\"type\":\"episode\"}},"
                        + "{\"is_local\":false,\"item\":null},"
                        + "{\"is_local\":false,\"track\":{\"id\":\"T5\",\"type\":\"track\"}}"
                        + "]}", MediaType.APPLICATION_JSON));

        traces.start("PUT", "/api/parties/K7QX2M/queue/1/vote", null);
        List<String> ids = client.playlistTrackIds("tok", "pl123");
        RequestTrace trace = traces.finish(200);

        assertEquals(List.of("T1", "non-track:1", "non-track:2", "non-track:3", "T5"), ids);
        assertTrue(SpotifyUserClient.isNonTrack(ids.get(1)));
        assertEquals(false, SpotifyUserClient.isNonTrack(ids.get(0)));
        assertEquals("GET /playlists/pl123/items", trace.hops().get(0).name());
        server.verify();
    }

    @Test
    void removeTracksSplitsMoreThan100TracksIntoSeveralRequests() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            ids.add(String.format("%022d", i));
        }
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andExpect(request -> assertEquals(100, jsonBody(request).get("items").size()))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andExpect(request -> assertEquals(1, jsonBody(request).get("items").size()))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        client.removeTracks("tok", "pl123", ids);

        server.verify();
    }

    @Test
    void playlistTrackIdsFollowsTheNextLinkAndKeepsAbsolutePositions() {
        String page2 = "https://api.spotify.com/v1/playlists/pl123/items?offset=50&limit=50"
                + "&fields=next,items(is_local,item(id,type),track(id,type))";
        server.expect(requestTo(ITEMS_URL))
                .andRespond(withSuccess("{\"next\":\"" + page2 + "\",\"items\":["
                        + "{\"item\":{\"id\":\"T1\",\"type\":\"track\"}},"
                        + "{\"item\":{\"id\":\"T2\",\"type\":\"track\"}}]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(page2))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer tok"))
                .andRespond(withSuccess("{\"next\":null,\"items\":["
                        + "{\"is_local\":true,\"item\":{\"id\":null,\"type\":\"track\"}},"
                        + "{\"item\":{\"id\":\"T4\",\"type\":\"track\"}}]}", MediaType.APPLICATION_JSON));

        assertEquals(List.of("T1", "T2", "non-track:2", "T4"), client.playlistTrackIds("tok", "pl123"));

        server.verify();
    }

    @Test
    void playlistTrackIdsDoesNotFollowANextLinkToAnotherHost() {
        server.expect(requestTo(ITEMS_URL))
                .andRespond(withSuccess("{\"next\":\"https://evil.example.com/steal\",\"items\":["
                        + "{\"item\":{\"id\":\"T1\",\"type\":\"track\"}}]}", MediaType.APPLICATION_JSON));

        assertEquals(List.of("T1"), client.playlistTrackIds("tok", "pl123"));

        server.verify();
    }

    @Test
    void removeTracksWithAnExpiredTokenIsUnauthorized() {
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"status\":401,\"message\":\"The access token expired\"}}"));
        assertThrows(UnauthorizedException.class,
                () -> client.removeTracks("tok", "pl123", List.of("0VjIjW4GlUZAMYd2vXMi3b")));
    }

    @Test
    void removeTracksFromAPlaylistOfAnotherAccountIsForbidden() {
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"status\":403,\"message\":\"Insufficient client scope\"}}"));
        ForbiddenException e = assertThrows(ForbiddenException.class,
                () -> client.removeTracks("tok", "pl123", List.of("0VjIjW4GlUZAMYd2vXMi3b")));
        assertTrue(e.getMessage().contains("Insufficient client scope"));
    }

    @Test
    void removeTracksWhenRateLimitedIsUpstream503() {
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header(HttpHeaders.RETRY_AFTER, "7"));
        UpstreamException e = assertThrows(UpstreamException.class,
                () -> client.removeTracks("tok", "pl123", List.of("0VjIjW4GlUZAMYd2vXMi3b")));
        assertEquals(503, e.getStatus());
        assertTrue(e.getMessage().contains("7"));
    }

    @Test
    void playlistTrackIdsOfAnEmptyPlaylistIsEmpty() {
        server.expect(requestTo(ITEMS_URL))
                .andRespond(withSuccess("{\"next\":null,\"items\":[]}", MediaType.APPLICATION_JSON));
        assertEquals(List.of(), client.playlistTrackIds("tok", "pl123"));
    }

    @Test
    void playlistTrackIdsWhenRateLimitedIsUpstream503() {
        server.expect(requestTo(ITEMS_URL))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header(HttpHeaders.RETRY_AFTER, "3"));
        UpstreamException e = assertThrows(UpstreamException.class, () -> client.playlistTrackIds("tok", "pl123"));
        assertEquals(503, e.getStatus());
    }

    @Test
    void playlistTrackIdsRejectsAPlaylistIdThatIsNotAnId() {
        assertThrows(IllegalArgumentException.class, () -> client.playlistTrackIds("tok", "../me"));
    }

    @Test
    void moveItemsSendsAPutWithRangeStartInsertBeforeAndSnapshotId() {
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer tok"))
                .andExpect(request -> {
                    JsonNode body = jsonBody(request);
                    assertEquals(3, body.get("range_start").asInt());
                    assertEquals(0, body.get("insert_before").asInt());
                    assertEquals("snap1", body.get("snapshot_id").asText());
                    assertEquals(false, body.has("uris"));
                })
                .andRespond(withSuccess("{\"snapshot_id\":\"snap2\"}", MediaType.APPLICATION_JSON));

        traces.start("PUT", "/api/parties/K7QX2M/queue/1/vote", null);
        String snapshot = client.moveItems("tok", "pl123", 3, 0, "snap1");
        RequestTrace trace = traces.finish(200);

        assertEquals("snap2", snapshot);
        assertEquals("PUT /playlists/pl123/items", trace.hops().get(0).name());
        server.verify();
    }

    @Test
    void moveItemsWithoutASnapshotIdLeavesItOutOfTheBody() {
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(request -> assertEquals(false, jsonBody(request).has("snapshot_id")))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        assertNull(client.moveItems("tok", "pl123", 2, 5, null));

        server.verify();
    }

    @Test
    void moveItemsWhenRateLimitedIsUpstream503() {
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header(HttpHeaders.RETRY_AFTER, "7"));
        UpstreamException e = assertThrows(UpstreamException.class, () -> client.moveItems("tok", "pl123", 1, 0, null));
        assertEquals(503, e.getStatus());
        assertTrue(e.getMessage().contains("7"));
    }

    @Test
    void removeTracksRejectsAPlaylistIdThatIsNotAnId() {
        assertThrows(IllegalArgumentException.class,
                () -> client.removeTracks("tok", "../me", List.of("0VjIjW4GlUZAMYd2vXMi3b")));
    }

    @Test
    void moveItemsOnAPlaylistOfAnotherAccountIsForbidden() {
        server.expect(requestTo("https://api.spotify.com/v1/playlists/pl123/items"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"status\":403,\"message\":\"Insufficient client scope\"}}"));
        assertThrows(ForbiddenException.class, () -> client.moveItems("tok", "pl123", 1, 0, null));
    }

    @Test
    void moveItemsRejectsAPlaylistIdThatIsNotAnId() {
        assertThrows(IllegalArgumentException.class, () -> client.moveItems("tok", "../me", 1, 0, null));
    }

    private static final String CURRENTLY_PLAYING_URL =
            "https://api.spotify.com/v1/me/player/currently-playing?additional_types=track,episode";

    @Test
    void currentlyPlayingReadsTheTrackProgressAndPlaylistContext() {
        server.expect(requestTo(CURRENTLY_PLAYING_URL))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer tok"))
                .andRespond(withSuccess("{\"is_playing\":true,\"progress_ms\":12345,"
                        + "\"currently_playing_type\":\"track\","
                        + "\"context\":{\"type\":\"playlist\",\"uri\":\"spotify:playlist:pl123\"},"
                        + "\"item\":{\"id\":\"0VjIjW4GlUZAMYd2vXMi3b\",\"type\":\"track\",\"is_local\":false}}",
                        MediaType.APPLICATION_JSON));

        traces.start("GET", "/api/parties/K7QX2M/now-playing", null);
        Optional<SpotifyUserClient.CurrentlyPlaying> playing = client.currentlyPlaying("tok");
        RequestTrace trace = traces.finish(200);

        assertEquals(new SpotifyUserClient.CurrentlyPlaying("0VjIjW4GlUZAMYd2vXMi3b", 12345, true,
                "spotify:playlist:pl123"), playing.orElseThrow());
        assertEquals("GET /me/player/currently-playing", trace.hops().get(0).name());
        assertEquals("200", trace.hops().get(0).status());
        server.verify();
    }

    @Test
    void currentlyPlayingReadsAPausedTrack() {
        server.expect(requestTo(CURRENTLY_PLAYING_URL))
                .andRespond(withSuccess("{\"is_playing\":false,\"progress_ms\":500,"
                        + "\"context\":{\"uri\":\"spotify:playlist:pl123\"},"
                        + "\"item\":{\"id\":\"0VjIjW4GlUZAMYd2vXMi3b\",\"type\":\"track\"}}",
                        MediaType.APPLICATION_JSON));

        SpotifyUserClient.CurrentlyPlaying playing = client.currentlyPlaying("tok").orElseThrow();

        assertFalse(playing.isPlaying());
        assertEquals(500, playing.progressMs());
    }

    @Test
    void currentlyPlayingGivesNoTrackIdForAnEpisode() {
        server.expect(requestTo(CURRENTLY_PLAYING_URL))
                .andRespond(withSuccess("{\"is_playing\":true,\"progress_ms\":1000,"
                        + "\"currently_playing_type\":\"episode\","
                        + "\"context\":{\"type\":\"show\",\"uri\":\"spotify:show:abc\"},"
                        + "\"item\":{\"id\":\"EP1\",\"type\":\"episode\"}}", MediaType.APPLICATION_JSON));

        SpotifyUserClient.CurrentlyPlaying playing = client.currentlyPlaying("tok").orElseThrow();

        assertNull(playing.spotifyTrackId());
        assertEquals("spotify:show:abc", playing.contextUri());
    }

    @Test
    void currentlyPlayingGivesNoTrackIdForALocalFileOrAnAd() {
        server.expect(requestTo(CURRENTLY_PLAYING_URL))
                .andRespond(withSuccess("{\"is_playing\":true,\"context\":{\"uri\":\"spotify:playlist:pl123\"},"
                        + "\"item\":{\"id\":null,\"type\":\"track\",\"is_local\":true}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(CURRENTLY_PLAYING_URL))
                .andRespond(withSuccess("{\"is_playing\":true,\"currently_playing_type\":\"ad\",\"item\":null}",
                        MediaType.APPLICATION_JSON));

        assertNull(client.currentlyPlaying("tok").orElseThrow().spotifyTrackId());
        SpotifyUserClient.CurrentlyPlaying ad = client.currentlyPlaying("tok").orElseThrow();
        assertNull(ad.spotifyTrackId());
        assertNull(ad.contextUri());
        assertEquals(0, ad.progressMs());
    }

    @Test
    void currentlyPlayingWithoutAContextHasANullContextUri() {
        server.expect(requestTo(CURRENTLY_PLAYING_URL))
                .andRespond(withSuccess("{\"is_playing\":true,\"progress_ms\":9,\"context\":null,"
                        + "\"item\":{\"id\":\"0VjIjW4GlUZAMYd2vXMi3b\",\"type\":\"track\"}}", MediaType.APPLICATION_JSON));

        assertNull(client.currentlyPlaying("tok").orElseThrow().contextUri());
    }

    @Test
    void currentlyPlayingIsEmptyOn204AndOnAnEmptyBody() {
        server.expect(requestTo(CURRENTLY_PLAYING_URL)).andRespond(withStatus(HttpStatus.NO_CONTENT));
        server.expect(requestTo(CURRENTLY_PLAYING_URL)).andRespond(withSuccess("", MediaType.APPLICATION_JSON));

        assertEquals(Optional.empty(), client.currentlyPlaying("tok"));
        assertEquals(Optional.empty(), client.currentlyPlaying("tok"));
        server.verify();
    }

    @Test
    void currentlyPlayingWhenRateLimitedCarriesTheRetryAfterSeconds() {
        server.expect(requestTo(CURRENTLY_PLAYING_URL))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header(HttpHeaders.RETRY_AFTER, "7"));
        RateLimitedException e = assertThrows(RateLimitedException.class, () -> client.currentlyPlaying("tok"));
        assertEquals(503, e.getStatus());
        assertEquals(7, e.getRetryAfterSeconds());
        assertTrue(e.getMessage().contains("7"));
    }

    @Test
    void aRateLimitWithoutRetryAfterHasZeroSeconds() {
        server.expect(requestTo(CURRENTLY_PLAYING_URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        RateLimitedException e = assertThrows(RateLimitedException.class, () -> client.currentlyPlaying("tok"));
        assertEquals(0, e.getRetryAfterSeconds());
    }

    @Test
    void currentlyPlayingWithAnExpiredTokenIsUnauthorized() {
        server.expect(requestTo(CURRENTLY_PLAYING_URL))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"status\":401,\"message\":\"The access token expired\"}}"));
        assertThrows(UnauthorizedException.class, () -> client.currentlyPlaying("tok"));
    }

    @Test
    void currentlyPlayingWithoutTheScopeIsForbidden() {
        server.expect(requestTo(CURRENTLY_PLAYING_URL))
                .andRespond(withStatus(HttpStatus.FORBIDDEN).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"status\":403,\"message\":\"Insufficient client scope\"}}"));
        ForbiddenException e = assertThrows(ForbiddenException.class, () -> client.currentlyPlaying("tok"));
        assertTrue(e.getMessage().contains("Insufficient client scope"));
    }
}
