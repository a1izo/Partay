using System.Net;
using System.Net.Http.Json;
using System.Text.Json;

namespace Partay.Client.Services;

/// <summary>
/// REST client for the App Server. Runs on the Blazor server, one per user circuit, so it can add the
/// guest and host headers from that user's session.
/// </summary>
public class PartayApiClient(HttpClient http, GuestSessionService guest, HostSessionService host)
{
    private static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);

    public async Task<(bool IsHealthy, string StatusMessage)> CheckHealthAsync()
    {
        try
        {
            var response = await http.GetAsync("api/health");
            return response.IsSuccessStatusCode
                ? (true, "Connected to App Server (200 OK)")
                : (false, $"App Server responded with {(int)response.StatusCode}");
        }
        catch (Exception ex)
        {
            return (false, $"Connection failed: {ex.Message}");
        }
    }

    /// <summary>Swaps the one-time ticket from the Spotify login for the host session.</summary>
    public Task<ApiResult<HostProfile>> RedeemLoginTicketAsync(string ticket) =>
        SendAsync<HostProfile>(HttpMethod.Post, $"api/auth/tickets/{Uri.EscapeDataString(ticket)}", null);

    /// <summary>UC1 steps 5 and 6: creates the party and the playlist on the host's Spotify account.</summary>
    public Task<ApiResult<PartyCreated>> CreatePartyAsync(CreatePartyRequest request) =>
        SendAsync<PartyCreated>(HttpMethod.Post, "api/parties", request);

    /// <summary>UC1 6a: tries the party playlist again.</summary>
    public Task<ApiResult<PlaylistInfo>> RetryPlaylistAsync(string joinCode) =>
        SendAsync<PlaylistInfo>(HttpMethod.Post, $"api/parties/{Uri.EscapeDataString(joinCode)}/playlist", null);

    /// <summary>
    /// UC2: joins the party as a guest. The App Server does not send the party name with the join, so the
    /// client reads it from GET /api/parties/{joinCode} afterwards. The anonymous flag (US9) goes with the join.
    /// </summary>
    public async Task<ApiResult<GuestJoined>> JoinPartyAsync(string joinCode, JoinPartyRequest request)
    {
        var code = Uri.EscapeDataString(joinCode);
        var joined = await SendAsync<JoinPartyResponse>(HttpMethod.Post, $"api/parties/{code}/guests", request);
        if (!joined.IsOk || joined.Value is null)
        {
            return ApiResult<GuestJoined>.Fail(joined.Status, joined.Error ?? "Couldn't join this party.");
        }

        var party = await SendAsync<PartyCreated>(HttpMethod.Get, $"api/parties/{code}", null);
        var j = joined.Value;
        return ApiResult<GuestJoined>.Ok(new GuestJoined(j.GuestId, j.Nickname, party.Value?.Name, j.JoinCode,
            party.Value?.Rules?.Theme, j.Anonymous));
    }

    /// <summary>UC3: searches Spotify through the App Server (GET /api/search).</summary>
    public async Task<ApiResult<IReadOnlyList<TrackSearchResult>>> SearchTracksAsync(string query)
    {
        var result = await SendAsync<SearchResponse>(HttpMethod.Get,
            $"api/search?q={Uri.EscapeDataString(query)}", null);
        if (!result.IsOk || result.Value is null)
        {
            return ApiResult<IReadOnlyList<TrackSearchResult>>.Fail(result.Status, result.Error ?? "Couldn't search Spotify right now.");
        }

        IReadOnlyList<TrackSearchResult> tracks = (result.Value.Tracks ?? [])
            .Select(t => new TrackSearchResult(t.SpotifyTrackId, t.Title, t.Artist, t.ImageUrl, t.Explicit))
            .ToArray();
        return ApiResult<IReadOnlyList<TrackSearchResult>>.Ok(tracks);
    }

    /// <summary>UC3: adds a song to the queue. The guest comes from the X-Guest-Id header.</summary>
    public Task<ApiResult<QueuedTrack>> AddTrackAsync(string joinCode, AddTrackRequest request) =>
        SendAsync<QueuedTrack>(HttpMethod.Post, $"api/parties/{Uri.EscapeDataString(joinCode)}/queue", request);

    /// <summary>The rules of a party (song limit, explicit filter), read from GET /api/parties/{joinCode}.</summary>
    public async Task<ApiResult<PartyRules>> GetPartyRulesAsync(string joinCode)
    {
        var result = await SendAsync<PartyCreated>(HttpMethod.Get, $"api/parties/{Uri.EscapeDataString(joinCode)}", null);
        if (!result.IsOk || result.Value?.Rules is null)
        {
            return ApiResult<PartyRules>.Fail(result.Status, result.Error ?? "Couldn't read the party rules.");
        }
        return ApiResult<PartyRules>.Ok(result.Value.Rules);
    }

    /// <summary>UC5: the ranked queue (QUEUED songs only) and the song that plays now.</summary>
    public async Task<ApiResult<QueueSnapshot>> GetQueueAsync(string joinCode)
    {
        var result = await SendAsync<QueueResponse>(HttpMethod.Get,
            $"api/parties/{Uri.EscapeDataString(joinCode)}/queue", null);
        return ToSnapshot(result);
    }

    /// <summary>
    /// UC4: likes a song or takes the like back (single toggle). The App Server takes value 1 or 0 and
    /// answers with the new ranked queue.
    /// </summary>
    public async Task<ApiResult<QueueSnapshot>> SetVoteAsync(string joinCode, long queueItemId, bool vote)
    {
        var result = await SendAsync<QueueResponse>(HttpMethod.Put,
            $"api/parties/{Uri.EscapeDataString(joinCode)}/queue/{queueItemId}/vote", new VoteRequest(vote ? 1 : 0));
        return ToSnapshot(result);
    }

    /// <summary>
    /// US7: the host removes a song. Sends the host session; the App Server answers with the new ranked queue.
    /// 409 means the song plays now (skip it in the Spotify app), 404 that it is already gone.
    /// </summary>
    public async Task<ApiResult<QueueSnapshot>> RemoveTrackAsync(string joinCode, long queueItemId)
    {
        var result = await SendAsync<QueueResponse>(HttpMethod.Delete,
            $"api/parties/{Uri.EscapeDataString(joinCode)}/queue/{queueItemId}", null);
        return ToSnapshot(result);
    }

    private static ApiResult<QueueSnapshot> ToSnapshot(ApiResult<QueueResponse> result)
    {
        if (!result.IsOk || result.Value is null)
        {
            return ApiResult<QueueSnapshot>.Fail(result.Status, result.Error ?? "Couldn't load the queue.");
        }

        var q = result.Value;
        var upNext = (q.Items ?? [])
            .Select(e => new QueueEntry(e.ItemId, e.Title, e.Artist, e.AlbumArtUrl, e.AddedBy, e.Upvotes, e.MyVote > 0))
            .ToArray();
        var playing = q.NowPlaying is { } np
            ? new PlayingTrack(np.Title ?? "", np.Artist ?? "", np.AlbumArtUrl, np.AddedByNickname, np.ProgressMs,
                np.DurationMs, np.IsPlaying)
            : null;
        return ApiResult<QueueSnapshot>.Ok(new QueueSnapshot(playing, upNext, q.PartyName, q.SongLimit, q.SongsLeft,
            q.Ended == true));
    }

    /// <summary>
    /// US12 (Figma Host 5): the host ends the party and keeps or removes the Spotify playlist. Sends the host
    /// session. Ending twice answers the same.
    /// </summary>
    public Task<ApiResult<PartyEnded>> EndPartyAsync(string joinCode, bool keepPlaylist) =>
        SendAsync<PartyEnded>(HttpMethod.Post, $"api/parties/{Uri.EscapeDataString(joinCode)}/end",
            new EndPartyRequest(keepPlaylist));

    private async Task<ApiResult<T>> SendAsync<T>(HttpMethod method, string path, object? body,
        Func<HttpResponseMessage, Task<T?>>? readResponse = null)
    {
        using var request = new HttpRequestMessage(method, path);
        if (body is not null)
        {
            request.Content = JsonContent.Create(body, options: Json);
        }
        if (!string.IsNullOrWhiteSpace(guest.GuestId))
        {
            request.Headers.Add("X-Guest-Id", guest.GuestId);
        }
        if (!string.IsNullOrWhiteSpace(host.HostSessionId))
        {
            request.Headers.Add("X-Host-Session", host.HostSessionId);
        }

        try
        {
            using var response = await http.SendAsync(request);
            if (response.IsSuccessStatusCode)
            {
                var value = readResponse is null
                    ? await response.Content.ReadFromJsonAsync<T>(Json)
                    : await readResponse(response);
                return value is null ? ApiResult<T>.Fail(response.StatusCode, "Empty answer from the App Server")
                    : ApiResult<T>.Ok(value);
            }
            return ApiResult<T>.Fail(response.StatusCode, await ProblemDetailAsync(response));
        }
        catch (HttpRequestException)
        {
            return ApiResult<T>.Fail(HttpStatusCode.ServiceUnavailable,
                "Partay can't reach its server right now. Try again in a moment.");
        }
        catch (JsonException)
        {
            return ApiResult<T>.Fail(HttpStatusCode.BadGateway, "The App Server returned an unexpected response.");
        }
        catch (NotSupportedException)
        {
            return ApiResult<T>.Fail(HttpStatusCode.BadGateway, "The App Server returned an unexpected response.");
        }
    }

    /// <summary>The App Server answers errors as RFC 9457 ProblemDetail JSON; the text is in "detail".</summary>
    private static async Task<string> ProblemDetailAsync(HttpResponseMessage response)
    {
        try
        {
            var problem = await response.Content.ReadFromJsonAsync<ProblemDetail>(Json);
            if (!string.IsNullOrWhiteSpace(problem?.Detail))
            {
                return problem.Detail;
            }
        }
        catch (JsonException)
        {
        }
        catch (NotSupportedException)
        {
        }
        return $"The App Server answered {(int)response.StatusCode}";
    }

    private sealed record ProblemDetail(string? Title, string? Detail, int? Status);
}

public sealed record ApiResult<T>(T? Value, HttpStatusCode Status, string? Error)
{
    public bool IsOk => Error is null;
    public static ApiResult<T> Ok(T value) => new(value, HttpStatusCode.OK, null);
    public static ApiResult<T> Fail(HttpStatusCode status, string error) => new(default, status, error);
}

public sealed record HostProfile(string HostSessionId, string SpotifyUserId, string? DisplayName, string? Product);

public sealed record CreatePartyRequest(string Name, string HostNickname, string? Theme, bool ExplicitFilter,
    int SongLimitPerGuest);

public sealed record PartyRules(string? Theme, bool ExplicitFilter, int SongLimitPerGuest, bool QueueLocked);

public sealed record GuestSummary(string GuestId, string Nickname, string Role);

public sealed record PartyCreated(long PartyId, string JoinCode, string Name, GuestSummary? Host,
    string? PlaylistId, string? PlaylistUrl, PartyRules? Rules);

public sealed record PlaylistInfo(string PlaylistId, string PlaylistUrl);

public sealed record EndPartyRequest(bool KeepPlaylist);

/// <param name="PlaylistRemoved">False with KeepPlaylist false means Spotify failed: the host removes it in the Spotify app.</param>
public sealed record PartyEnded(string JoinCode, DateTimeOffset? EndedAt, bool PlaylistKept, bool PlaylistRemoved,
    string? PlaylistUrl, int SongsPlayed);

// Guest pages: requests and App Server responses (web/dto in app-server).
/// <param name="Anonymous">US9: other guests see "Anonymous guest" on this guest's songs. The host still sees the name.</param>
public sealed record JoinPartyRequest(string Nickname, bool Anonymous = false);

public sealed record JoinPartyResponse(string GuestId, string Nickname, string Role, long PartyId, string JoinCode,
    bool Anonymous = false);

public sealed record SearchResponse(string? Query, bool Cached, long TookMs, IReadOnlyList<TrackResponse>? Tracks);

public sealed record TrackResponse(string SpotifyTrackId, string Title, string Artist, string? Album, int DurationMs,
    string? ImageUrl, bool Explicit = false);

public sealed record AddTrackRequest(string SpotifyTrackId);

public sealed record QueuedTrack(long ItemId, string SpotifyTrackId, string Title, string Artist);

public sealed record VoteRequest(int Value);

public sealed record QueueResponse(string? JoinCode, string? PartyName, IReadOnlyList<QueueEntryResponse>? Items,
    NowPlayingResponse? NowPlaying, int? SongLimit = null, int? SongsLeft = null, bool? Ended = null);

public sealed record QueueEntryResponse(int Position, long ItemId, string SpotifyTrackId, string Title, string Artist,
    string? Album, string? AddedBy, int Score, int Upvotes, int Downvotes, int MyVote, int DurationMs, string? Status, string? AlbumArtUrl);

public sealed record NowPlayingResponse(string? SpotifyTrackId, string? Title, string? Artist, string? Album,
    int DurationMs, long ProgressMs, bool IsPlaying, long? QueueItemId, string? AddedByNickname, string? AlbumArtUrl);

// View models the guest pages render.
public sealed record GuestJoined(string GuestId, string Nickname, string? PartyName, string JoinCode, string? Theme,
    bool Anonymous = false);

public sealed record TrackSearchResult(string SpotifyTrackId, string Title, string Artist, string? AlbumArtUrl,
    bool Explicit = false);

/// <param name="SongsLeft">How many songs this guest can still add (US8). Null when the App Server did not say.</param>
/// <param name="Ended">US12: the host ended the party. Guests can read the queue but not add or vote.</param>
public sealed record QueueSnapshot(PlayingTrack? NowPlaying, IReadOnlyList<QueueEntry> UpNext, string? PartyName,
    int? SongLimit = null, int? SongsLeft = null, bool Ended = false);

public sealed record PlayingTrack(string Title, string Artist, string? AlbumArtUrl, string? AddedBy,
    long? PositionMs, long? DurationMs, bool IsPlaying);

public sealed record QueueEntry(long QueueItemId, string Title, string Artist, string? AlbumArtUrl,
    string? AddedBy, int VoteCount, bool VotedByGuest);
