package dk.via.partay.app.spotify;

import com.fasterxml.jackson.databind.JsonNode;
import dk.via.partay.app.error.BadRequestException;
import dk.via.partay.app.error.ForbiddenException;
import dk.via.partay.app.error.RateLimitedException;
import dk.via.partay.app.error.UnauthorizedException;
import dk.via.partay.app.error.UpstreamException;
import dk.via.partay.app.trace.TraceRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Spotify calls made on behalf of a logged-in host (Authorization Code with PKCE): the code exchange,
 * the token refresh, GET /me and the party playlist (create it, add and remove tracks). No client secret is sent.
 * Tokens are never logged.
 */
public class SpotifyUserClient {

    private static final Logger log = LoggerFactory.getLogger(SpotifyUserClient.class);

    /** @param refreshToken null when Spotify did not send a new one on a refresh */
    public record UserTokens(String accessToken, String refreshToken, long expiresInSeconds) {
    }

    /** @param product premium, free and so on. Null when Spotify does not report it. */
    public record UserProfile(String id, String displayName, String product) {
    }

    /** @param url the open.spotify.com link of the playlist */
    public record Playlist(String id, String url) {
    }

    /**
     * What plays on the host's account right now.
     *
     * @param spotifyTrackId null for an episode, an ad or a local file
     * @param contextUri     where it plays from, for example {@code spotify:playlist:<id>}. Null without a context.
     */
    public record CurrentlyPlaying(String spotifyTrackId, long progressMs, boolean isPlaying, String contextUri) {
    }

    private record Response(int status, String retryAfter, JsonNode body) {
    }

    static final int MAX_URIS_PER_REQUEST = 100;
    private static final Pattern SPOTIFY_ID = Pattern.compile("^[0-9A-Za-z]+$");
    /** Playlist positions that hold no track (local file, episode, unavailable item) read as this prefix plus the position. */
    public static final String NON_TRACK_PREFIX = "non-track:";
    static final int ITEMS_PAGE_SIZE = 50; // the maximum of Get Playlist Items
    private static final String ITEMS_FIELDS = "next,items(is_local,item(id,type),track(id,type))";

    private final RestClient restClient;
    private final SpotifyProperties props;
    private final TraceRecorder traces;

    public SpotifyUserClient(RestClient restClient, SpotifyProperties props, TraceRecorder traces) {
        this.restClient = restClient;
        this.props = props;
        this.traces = traces;
    }

    public UserTokens exchangeCode(String code, String codeVerifier) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("redirect_uri", props.redirectUri());
        form.add("client_id", props.clientId());
        form.add("code_verifier", codeVerifier);
        Response r = postToken("authorization_code", form);
        String error = r.body().path("error").asText("");
        if (r.status() == 400 && "invalid_grant".equals(error)) {
            throw new BadRequestException("Spotify rejected the login code. Start again at /api/auth/login");
        }
        if (r.status() != 200 || !r.body().hasNonNull("access_token") || !r.body().hasNonNull("refresh_token")) {
            throw new UpstreamException(502, "Spotify token request failed: " + r.status() + " " + error);
        }
        return new UserTokens(r.body().get("access_token").asText(), r.body().get("refresh_token").asText(),
                r.body().path("expires_in").asLong(3600));
    }

    /** Spotify may send a new refresh token. The result holds it, or null when the old one stays valid. */
    public UserTokens refresh(String refreshToken) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "refresh_token");
        form.add("refresh_token", refreshToken);
        form.add("client_id", props.clientId());
        Response r = postToken("refresh_token", form);
        String error = r.body().path("error").asText("");
        if ((r.status() == 400 || r.status() == 401) && "invalid_grant".equals(error)) {
            throw new UnauthorizedException("Spotify no longer accepts this host session. Log in again at /api/auth/login");
        }
        if (r.status() != 200 || !r.body().hasNonNull("access_token")) {
            throw new UpstreamException(502, "Spotify token refresh failed: " + r.status() + " " + error);
        }
        String newRefresh = r.body().hasNonNull("refresh_token") ? r.body().get("refresh_token").asText() : null;
        return new UserTokens(r.body().get("access_token").asText(), newRefresh,
                r.body().path("expires_in").asLong(3600));
    }

    public UserProfile me(String accessToken) {
        long start = System.nanoTime();
        Response r;
        try {
            r = restClient.get()
                    .uri(props.apiUrl() + "/me")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .exchange((req, res) -> new Response(res.getStatusCode().value(),
                            res.getHeaders().getFirst(HttpHeaders.RETRY_AFTER), LiveSpotifyClient.readJson(res)));
        } catch (ResourceAccessException e) {
            traces.hop("SPOTIFY", "GET /me", "ERROR", (System.nanoTime() - start) / 1_000_000);
            throw new UpstreamException(503, "Spotify unreachable: " + e.getMessage());
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        log.info("[T2] HTTP -> Spotify GET /me {} ({} ms)", r.status(), ms);
        traces.hop("SPOTIFY", "GET /me", String.valueOf(r.status()), ms);

        String message = r.body().path("error").path("message").asText("");
        if (r.status() == 403) {
            throw new ForbiddenException("Spotify refused this account" + (message.isEmpty() ? "" : ": " + message)
                    + ". In Development Mode the account must be added under User Management in the Spotify dashboard.");
        }
        if (r.status() == 429) {
            String wait = r.retryAfter() == null ? "?" : r.retryAfter();
            throw new UpstreamException(503, "Spotify rate limit, retry in " + wait + " s");
        }
        if (r.status() != 200 || !r.body().hasNonNull("id")) {
            throw new UpstreamException(502, "Spotify returned " + r.status() + " for /me"
                    + (message.isEmpty() ? "" : ": " + message));
        }
        String id = r.body().get("id").asText();
        String displayName = r.body().hasNonNull("display_name") ? r.body().get("display_name").asText() : id;
        String product = r.body().hasNonNull("product") && !r.body().get("product").asText().isBlank()
                ? r.body().get("product").asText() : null;
        return new UserProfile(id, displayName, product);
    }

    /** Creates a private playlist on the account of the token owner. Needs the playlist-modify-private scope. */
    public Playlist createPlaylist(String accessToken, String name, String description) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("description", description);
        body.put("public", false);
        Response r = postJson(accessToken, "POST /me/playlists", props.apiUrl() + "/me/playlists", body);
        requireSuccess(r, "create the playlist");
        if (!r.body().hasNonNull("id")) {
            throw new UpstreamException(502, "Spotify did not return a playlist id");
        }
        String id = r.body().get("id").asText();
        String url = r.body().path("external_urls").path("spotify").asText("https://open.spotify.com/playlist/" + id);
        return new Playlist(id, url);
    }

    /** Appends tracks to a playlist, at most 100 per request. */
    public void addTracks(String accessToken, String playlistId, List<String> trackIds) {
        if (playlistId == null || !SPOTIFY_ID.matcher(playlistId).matches()) {
            throw new IllegalArgumentException("Invalid playlist id");
        }
        for (int from = 0; from < trackIds.size(); from += MAX_URIS_PER_REQUEST) {
            List<String> uris = trackIds.subList(from, Math.min(from + MAX_URIS_PER_REQUEST, trackIds.size()))
                    .stream().map(id -> "spotify:track:" + id).toList();
            String path = "/playlists/" + playlistId + "/items";
            Response r = postJson(accessToken, "POST " + path, props.apiUrl() + path, Map.of("uris", uris));
            requireSuccess(r, "add tracks to the playlist");
        }
    }

    private Response postJson(String accessToken, String hop, String url, Object body) {
        long start = System.nanoTime();
        Response r;
        try {
            r = restClient.post()
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .exchange((req, res) -> new Response(res.getStatusCode().value(),
                            res.getHeaders().getFirst(HttpHeaders.RETRY_AFTER), LiveSpotifyClient.readJson(res)));
        } catch (ResourceAccessException e) {
            traces.hop("SPOTIFY", hop, "ERROR", (System.nanoTime() - start) / 1_000_000);
            throw new UpstreamException(503, "Spotify unreachable: " + e.getMessage());
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        log.info("[T2] HTTP -> Spotify {} {} ({} ms)", hop, r.status(), ms);
        traces.hop("SPOTIFY", hop, String.valueOf(r.status()), ms);
        return r;
    }

    private static void requireSuccess(Response r, String action) {
        if (r.status() >= 200 && r.status() < 300) {
            return;
        }
        String message = r.body().path("error").path("message").asText("");
        String suffix = message.isEmpty() ? "" : ": " + message;
        if (r.status() == 401) {
            throw new UnauthorizedException("Spotify rejected the host token. Log in again at /api/auth/login");
        }
        if (r.status() == 403) {
            throw new ForbiddenException("Spotify refused to " + action + suffix);
        }
        if (r.status() == 429) {
            String wait = r.retryAfter() == null ? "?" : r.retryAfter();
            throw new RateLimitedException(parseSeconds(r.retryAfter()), "Spotify rate limit, retry in " + wait + " s");
        }
        throw new UpstreamException(502, "Spotify returned " + r.status() + " when trying to " + action + suffix);
    }

    private Response postToken(String grantType, MultiValueMap<String, String> form) {
        String hop = "POST /api/token " + grantType;
        long start = System.nanoTime();
        Response r;
        try {
            r = restClient.post()
                    .uri(props.accountsUrl() + "/api/token")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .exchange((req, res) -> new Response(res.getStatusCode().value(), null, LiveSpotifyClient.readJson(res)));
        } catch (ResourceAccessException e) {
            traces.hop("SPOTIFY", hop, "ERROR", (System.nanoTime() - start) / 1_000_000);
            throw new UpstreamException(503, "Spotify unreachable: " + e.getMessage());
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        log.info("[T2] HTTP -> Spotify {} {} ({} ms)", hop, r.status(), ms);
        traces.hop("SPOTIFY", hop, String.valueOf(r.status()), ms);
        return r;
    }

    /**
     * Removes tracks from a playlist, at most 100 per request. Spotify removes every occurrence of a URI.
     * Reference: https://developer.spotify.com/documentation/web-api/reference/remove-items-playlist
     * (DELETE /playlists/{playlist_id}/items, body {"items":[{"uri":"spotify:track:..."}]}, needs the
     * playlist-modify-private scope).
     */
    public void removeTracks(String accessToken, String playlistId, List<String> trackIds) {
        if (playlistId == null || !SPOTIFY_ID.matcher(playlistId).matches()) {
            throw new IllegalArgumentException("Invalid playlist id");
        }
        for (int from = 0; from < trackIds.size(); from += MAX_URIS_PER_REQUEST) {
            List<Map<String, String>> items = trackIds.subList(from, Math.min(from + MAX_URIS_PER_REQUEST, trackIds.size()))
                    .stream().map(id -> Map.of("uri", "spotify:track:" + id)).toList();
            String path = "/playlists/" + playlistId + "/items";
            Response r = deleteJson(accessToken, "DELETE " + path, props.apiUrl() + path, Map.of("items", items));
            requireSuccess(r, "remove tracks from the playlist");
        }
    }

    /**
     * US12: removes the party playlist from the host's library. Spotify has no "delete playlist": a playlist
     * the owner no longer follows is gone from their account.
     * Reference (checked 2026-12-12): https://developer.spotify.com/documentation/web-api/reference/remove-library-items
     * (DELETE /me/library?uris=spotify:playlist:{id}, replaces the removed DELETE /playlists/{id}/followers,
     * playlists need the playlist-modify-public scope).
     */
    public void removePlaylistFromLibrary(String accessToken, String playlistId) {
        requirePlaylistId(playlistId);
        String url = props.apiUrl() + "/me/library?uris=spotify:playlist:" + playlistId;
        long start = System.nanoTime();
        Response r;
        try {
            r = restClient.method(HttpMethod.DELETE)
                    .uri(URI.create(url))
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .exchange((req, res) -> new Response(res.getStatusCode().value(),
                            res.getHeaders().getFirst(HttpHeaders.RETRY_AFTER), LiveSpotifyClient.readJson(res)));
        } catch (ResourceAccessException e) {
            traces.hop("SPOTIFY", "DELETE /me/library", "ERROR", (System.nanoTime() - start) / 1_000_000);
            throw new UpstreamException(503, "Spotify unreachable: " + e.getMessage());
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        log.info("[T2] HTTP -> Spotify DELETE /me/library {} ({} ms)", r.status(), ms);
        traces.hop("SPOTIFY", "DELETE /me/library", String.valueOf(r.status()), ms);
        requireSuccess(r, "remove the playlist from the library");
    }

    private Response deleteJson(String accessToken, String hop, String url, Object body) {
        long start = System.nanoTime();
        Response r;
        try {
            r = restClient.method(HttpMethod.DELETE)
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .exchange((req, res) -> new Response(res.getStatusCode().value(),
                            res.getHeaders().getFirst(HttpHeaders.RETRY_AFTER), LiveSpotifyClient.readJson(res)));
        } catch (ResourceAccessException e) {
            traces.hop("SPOTIFY", hop, "ERROR", (System.nanoTime() - start) / 1_000_000);
            throw new UpstreamException(503, "Spotify unreachable: " + e.getMessage());
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        log.info("[T2] HTTP -> Spotify {} {} ({} ms)", hop, r.status(), ms);
        traces.hop("SPOTIFY", hop, String.valueOf(r.status()), ms);
        return r;
    }

    /** True for a placeholder that {@link #playlistTrackIds} returns for a position that holds no track. */
    public static boolean isNonTrack(String entry) {
        return entry.startsWith(NON_TRACK_PREFIX);
    }

    /**
     * Reads the order of a playlist, 50 items per request, following {@code next}. A position that holds no
     * track (local file, episode, unavailable item) gets the placeholder {@code non-track:<position>}, so
     * every index stays the real playlist position. Needs the playlist-read-private scope.
     */
    // Spotify docs (checked 2026-12-01): https://developer.spotify.com/documentation/web-api/reference/get-playlists-items
    // GET /playlists/{id}/items, limit max 50, item replaces the deprecated track field, next is a full URL.
    public List<String> playlistTrackIds(String accessToken, String playlistId) {
        requirePlaylistId(playlistId);
        String apiRoot = props.apiUrl();
        String hop = "GET /playlists/" + playlistId + "/items";
        List<String> entries = new ArrayList<>();
        URI page = URI.create(apiRoot + "/playlists/" + playlistId + "/items?limit=" + ITEMS_PAGE_SIZE
                + "&fields=" + ITEMS_FIELDS);
        while (page != null) {
            Response r = getJson(accessToken, hop, page);
            requireSuccess(r, "read the playlist");
            JsonNode items = r.body().path("items");
            for (JsonNode entry : items) {
                entries.add(entryToTrackId(entry, entries.size()));
            }
            // Only follow a next link that stays on the Spotify API: the token goes with it.
            String next = r.body().hasNonNull("next") ? r.body().get("next").asText() : "";
            page = items.isEmpty() || !next.startsWith(apiRoot) ? null : URI.create(next);
        }
        return entries;
    }

    /**
     * Moves one item inside a playlist: the item at {@code rangeStart} goes before the item that sits at
     * {@code insertBefore} now ({@code insertBefore == size} moves it to the end). Returns the new snapshot
     * id, or null when Spotify sends none. Pass the snapshot id of the previous call, or null.
     */
    // Spotify docs (checked 2026-12-01): https://developer.spotify.com/documentation/web-api/reference/reorder-or-replace-playlists-items
    // PUT /playlists/{id}/items with range_start, insert_before, range_length (default 1) and snapshot_id.
    public String moveItems(String accessToken, String playlistId, int rangeStart, int insertBefore, String snapshotId) {
        requirePlaylistId(playlistId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("range_start", rangeStart);
        body.put("insert_before", insertBefore);
        if (snapshotId != null && !snapshotId.isBlank()) {
            body.put("snapshot_id", snapshotId);
        }
        String path = "/playlists/" + playlistId + "/items";
        Response r = putJson(accessToken, "PUT " + path, props.apiUrl() + path, body);
        requireSuccess(r, "reorder the playlist");
        return r.body().hasNonNull("snapshot_id") ? r.body().get("snapshot_id").asText() : null;
    }

    private static void requirePlaylistId(String playlistId) {
        if (playlistId == null || !SPOTIFY_ID.matcher(playlistId).matches()) {
            throw new IllegalArgumentException("Invalid playlist id");
        }
    }

    private static String entryToTrackId(JsonNode entry, int position) {
        JsonNode item = entry.hasNonNull("item") ? entry.get("item") : entry.path("track");
        boolean isTrack = !entry.path("is_local").asBoolean(false)
                && "track".equals(item.path("type").asText(""))
                && item.hasNonNull("id");
        return isTrack ? item.get("id").asText() : NON_TRACK_PREFIX + position;
    }

    private Response getJson(String accessToken, String hop, URI url) {
        return getJson(accessToken, hop, url, false);
    }

    /** @param quiet log the call at DEBUG, for calls that repeat every few seconds */
    private Response getJson(String accessToken, String hop, URI url, boolean quiet) {
        long start = System.nanoTime();
        Response r;
        try {
            r = restClient.get()
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .exchange((req, res) -> new Response(res.getStatusCode().value(),
                            res.getHeaders().getFirst(HttpHeaders.RETRY_AFTER), LiveSpotifyClient.readJson(res)));
        } catch (ResourceAccessException e) {
            traces.hop("SPOTIFY", hop, "ERROR", (System.nanoTime() - start) / 1_000_000);
            throw new UpstreamException(503, "Spotify unreachable: " + e.getMessage());
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        if (quiet) {
            log.debug("[T2] HTTP -> Spotify {} {} ({} ms)", hop, r.status(), ms);
        } else {
            log.info("[T2] HTTP -> Spotify {} {} ({} ms)", hop, r.status(), ms);
        }
        traces.hop("SPOTIFY", hop, String.valueOf(r.status()), ms);
        return r;
    }

    private Response putJson(String accessToken, String hop, String url, Object body) {
        long start = System.nanoTime();
        Response r;
        try {
            r = restClient.put()
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .exchange((req, res) -> new Response(res.getStatusCode().value(),
                            res.getHeaders().getFirst(HttpHeaders.RETRY_AFTER), LiveSpotifyClient.readJson(res)));
        } catch (ResourceAccessException e) {
            traces.hop("SPOTIFY", hop, "ERROR", (System.nanoTime() - start) / 1_000_000);
            throw new UpstreamException(503, "Spotify unreachable: " + e.getMessage());
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        log.info("[T2] HTTP -> Spotify {} {} ({} ms)", hop, r.status(), ms);
        traces.hop("SPOTIFY", hop, String.valueOf(r.status()), ms);
        return r;
    }

    /**
     * Reads what plays on the host's account. Empty when Spotify answers 204 or sends no body (no active
     * device, nothing playing). The track id is null for an episode, an ad or a local file. Needs the
     * user-read-currently-playing scope (the docs list only that one for this endpoint).
     *
     * @throws RateLimitedException on 429, with the Retry-After seconds
     */
    // Spotify docs (checked 2026-12-01): https://developer.spotify.com/documentation/web-api/reference/get-the-users-currently-playing-track
    // GET /me/player/currently-playing?additional_types=track,episode. 200 with context{uri}, progress_ms,
    // is_playing, currently_playing_type and item (track or episode, null for an ad). 204 is not on the page.
    public Optional<CurrentlyPlaying> currentlyPlaying(String accessToken) {
        String path = "/me/player/currently-playing";
        Response r = getJson(accessToken, "GET " + path,
                URI.create(props.apiUrl() + path + "?additional_types=track,episode"), true);
        if (r.status() == 204 || (r.status() == 200 && r.body().isMissingNode())) {
            return Optional.empty();
        }
        requireSuccess(r, "read the playback state");
        JsonNode body = r.body();
        JsonNode item = body.path("item");
        boolean isTrack = "track".equals(item.path("type").asText(""))
                && !item.path("is_local").asBoolean(false)
                && item.hasNonNull("id");
        String contextUri = body.path("context").hasNonNull("uri") ? body.path("context").get("uri").asText() : null;
        return Optional.of(new CurrentlyPlaying(isTrack ? item.get("id").asText() : null,
                body.path("progress_ms").asLong(0), body.path("is_playing").asBoolean(false), contextUri));
    }

    /** Seconds from a Retry-After header, 0 when it is missing or not a number. */
    private static long parseSeconds(String retryAfter) {
        if (retryAfter == null) {
            return 0;
        }
        try {
            return Math.max(0, Long.parseLong(retryAfter.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
