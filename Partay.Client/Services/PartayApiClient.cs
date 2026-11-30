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

    private async Task<ApiResult<T>> SendAsync<T>(HttpMethod method, string path, object? body)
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
                var value = await response.Content.ReadFromJsonAsync<T>(Json);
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
