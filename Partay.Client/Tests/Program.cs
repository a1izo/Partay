using System.Net;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Components.Server.ProtectedBrowserStorage;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.JSInterop;
using Partay.Client.Services;

var guest = new GuestSessionService();
var changes = 0;
guest.OnSessionChanged += () => changes++;
var handler = new TestHandler();
var host = new HostSessionService(new ProtectedSessionStorage(new UnusedJsRuntime(), new EphemeralDataProtectionProvider()));
var api = new PartayApiClient(new HttpClient(handler) { BaseAddress = new Uri("http://localhost/") }, guest, host,
    new DemoPartyService(false));

handler.Respond = async request =>
{
    Check(request.Method == HttpMethod.Post && request.RequestUri!.AbsolutePath == "/api/parties/AB%2FC/guests", "join route");
    using var body = JsonDocument.Parse(await request.Content!.ReadAsStringAsync());
    Check(body.RootElement.GetProperty("nickname").GetString() == "Sam", "join nickname");
    Check(body.RootElement.GetProperty("anonymous").GetBoolean(), "join anonymous flag");
    return Json(HttpStatusCode.OK, """{"guestId":"guest-1","nickname":"Sam","partyName":"Party","joinCode":"AB1234","theme":null}""");
};
var joined = await api.JoinPartyAsync("AB/C", new JoinPartyRequest("Sam", true));
Check(joined.IsOk && joined.Value?.GuestId == "guest-1", "join response");
guest.SetSession(joined.Value!.JoinCode, joined.Value.GuestId, joined.Value.Nickname, joined.Value.PartyName, true);
Check(guest.PartyName == "Party" && guest.IsAnonymous && changes == 1, "guest session set");

handler.Respond = request =>
{
    Check(request.Method == HttpMethod.Get && request.RequestUri!.PathAndQuery == "/api/parties/AB1234/tracks/search?q=A%26B%20song", "search route and encoding");
    Check(request.Headers.GetValues("X-Guest-Id").Single() == "guest-1", "guest header");
    return Task.FromResult(Json(HttpStatusCode.OK, """[{"spotifyTrackId":"track-1","title":"Song","artist":"Artist","albumArtUrl":null,"previewUrl":null,"explicit":false}]"""));
};
var search = await api.SearchTracksAsync("AB1234", "A&B song");
Check(search.IsOk && search.Value?.Single().Title == "Song", "search response");

handler.Respond = async request =>
{
    Check(request.Method == HttpMethod.Post && request.RequestUri!.AbsolutePath == "/api/parties/AB1234/queue", "queue route");
    using var body = JsonDocument.Parse(await request.Content!.ReadAsStringAsync());
    Check(body.RootElement.GetProperty("spotifyTrackId").GetString() == "track-1", "queue body");
    return Json(HttpStatusCode.Conflict, """{"detail":"Queue is locked"}""");
};
var added = await api.AddTrackAsync("AB1234", new AddTrackRequest("track-1"));
Check(!added.IsOk && added.Status == HttpStatusCode.Conflict && added.Error == "Queue is locked", "queue error");

handler.Respond = _ => Task.FromResult(Json(HttpStatusCode.OK,
    """{"queueItemId":"item-1","spotifyTrackId":"track-1","title":"Song","artist":"Artist"}"""));
added = await api.AddTrackAsync("AB1234", new AddTrackRequest("track-1"));
Check(added.IsOk && added.Value?.QueueItemId == "item-1", "queue response");

handler.Respond = request =>
{
    Check(request.Method == HttpMethod.Get && request.RequestUri!.AbsolutePath == "/api/parties/AB%2FC/queue", "get queue route");
    Check(request.Headers.GetValues("X-Guest-Id").Single() == "guest-1", "get queue guest header");
    return Task.FromResult(Json(HttpStatusCode.OK, """{"nowPlaying":{"title":"Playing","artist":"Artist","albumArtUrl":null,"addedBy":"Sam","positionMs":1000,"durationMs":3000},"upNext":[{"queueItemId":"item-1","title":"Next","artist":"Artist","albumArtUrl":null,"addedBy":"Sam","voteCount":3,"votedByGuest":true}]}"""));
};
var queue = await api.GetQueueAsync("AB/C");
Check(queue.IsOk && queue.Value?.NowPlaying?.PositionMs == 1000 && queue.Value.UpNext?.Single().VotedByGuest == true, "queue snapshot");

handler.Respond = request =>
{
    Check(request.Method == HttpMethod.Put && request.RequestUri!.AbsolutePath == "/api/parties/AB1234/queue/item%2F1/vote", "vote route");
    return Task.FromResult(new HttpResponseMessage(HttpStatusCode.NoContent));
};
Check((await api.SetVoteAsync("AB1234", "item/1", true)).IsOk, "vote no-content response");
handler.Respond = request =>
{
    Check(request.Method == HttpMethod.Delete && request.RequestUri!.AbsolutePath == "/api/parties/AB1234/queue/item-1/vote", "remove vote route");
    return Task.FromResult(Json(HttpStatusCode.Conflict, """{"detail":"Voting is closed"}"""));
};
var vote = await api.SetVoteAsync("AB1234", "item-1", false);
Check(!vote.IsOk && vote.Error == "Voting is closed", "vote error");

handler.Respond = async request =>
{
    Check(request.Method == HttpMethod.Patch && request.RequestUri!.AbsolutePath == "/api/parties/AB1234/guests/guest%2F1", "nickname route");
    using var body = JsonDocument.Parse(await request.Content!.ReadAsStringAsync());
    Check(body.RootElement.GetProperty("nickname").GetString() == "Leo", "nickname body");
    return new HttpResponseMessage(HttpStatusCode.NoContent);
};
Check((await api.UpdateNicknameAsync("AB1234", "guest/1", "Leo")).IsOk, "nickname no-content response");
handler.Respond = request =>
{
    Check(request.Method == HttpMethod.Delete && request.RequestUri!.AbsolutePath == "/api/parties/AB1234/guests/guest-1", "leave route");
    return Task.FromResult(new HttpResponseMessage(HttpStatusCode.NoContent));
};
Check((await api.LeavePartyAsync("AB1234", "guest-1")).IsOk, "leave no-content response");

handler.Respond = _ => Task.FromResult(Json(HttpStatusCode.OK, "not json"));
queue = await api.GetQueueAsync("AB1234");
Check(!queue.IsOk && queue.Error == "The App Server returned an unexpected response.", "invalid queue response");

guest.ClearSession();
Check(guest.GuestId is null && guest.JoinCode is null && guest.Nickname is null && guest.PartyName is null
      && !guest.IsAnonymous && changes == 2, "guest session clear");

handler.Respond = request =>
{
    Check(request.RequestUri!.AbsolutePath == "/api/parties/DEMO01/guests", "disabled demo forwards to server");
    return Task.FromResult(Json(HttpStatusCode.NotFound, """{"detail":"Party not found"}"""));
};
Check(!(await api.JoinPartyAsync("DEMO01", new JoinPartyRequest("Sam", true))).IsOk, "demo disabled outside development");

var demo = new DemoPartyService(true);
var demoGuest = new GuestSessionService();
var demoHandler = new TestHandler { Respond = _ => throw new InvalidOperationException("Demo must not call the server") };
var demoHttp = new HttpClient(demoHandler) { BaseAddress = new Uri("http://localhost/") };
var demoApi = new PartayApiClient(demoHttp, demoGuest, host, demo);
var demoJoined = await demoApi.JoinPartyAsync("demo01", new JoinPartyRequest("Sam", true));
Check(demoJoined.IsOk && demoJoined.Value?.JoinCode == DemoPartyService.JoinCode, "demo join");
demoGuest.SetSession(demoJoined.Value!.JoinCode, demoJoined.Value.GuestId, demoJoined.Value.Nickname,
    demoJoined.Value.PartyName, true);
var demoSearch = await demoApi.SearchTracksAsync(DemoPartyService.JoinCode, "a");
Check(demoSearch.IsOk && demoSearch.Value is { Count: > 0 }, "demo search");
Check((await demoApi.SearchTracksAsync(DemoPartyService.JoinCode, "no-such-track")).Value?.Count == 0, "demo empty search");
var demoTrack = demoSearch.Value![0];
var demoAdded = await demoApi.AddTrackAsync(DemoPartyService.JoinCode, new AddTrackRequest(demoTrack.SpotifyTrackId));
Check(demoAdded.IsOk, "demo add");
Check(!(await demoApi.AddTrackAsync(DemoPartyService.JoinCode, new AddTrackRequest("unknown"))).IsOk, "demo unknown track");
var demoQueue = await demoApi.GetQueueAsync(DemoPartyService.JoinCode);
Check(demoQueue.IsOk && demoQueue.Value?.NowPlaying is not null &&
      demoQueue.Value.UpNext!.Any(track => track.QueueItemId == demoAdded.Value!.QueueItemId), "demo queue contains added track");
var demoItem = demoQueue.Value!.UpNext!.First(track => track.QueueItemId == demoAdded.Value!.QueueItemId);
Check((await demoApi.SetVoteAsync(DemoPartyService.JoinCode, demoItem.QueueItemId, true)).IsOk, "demo vote");
Check((await demoApi.SetVoteAsync(DemoPartyService.JoinCode, demoItem.QueueItemId, true)).IsOk, "demo repeated vote");
var votedItem = (await demoApi.GetQueueAsync(DemoPartyService.JoinCode)).Value!.UpNext!.First(track => track.QueueItemId == demoItem.QueueItemId);
Check(votedItem.VotedByGuest && votedItem.VoteCount == demoItem.VoteCount + 1, "demo vote is idempotent");
Check((await demoApi.SetVoteAsync(DemoPartyService.JoinCode, demoItem.QueueItemId, false)).IsOk, "demo unvote");
Check(!(await demoApi.SetVoteAsync(DemoPartyService.JoinCode, "unknown", true)).IsOk, "demo unknown vote");
Check((await demoApi.UpdateNicknameAsync(DemoPartyService.JoinCode, demoGuest.GuestId!, "Leo")).IsOk, "demo nickname");
Check(!new DemoPartyService(true).IsSession(DemoPartyService.JoinCode, demoGuest.GuestId), "demo sessions are isolated");
Check(!demo.IsSession(DemoPartyService.JoinCode, "other-guest"), "demo checks guest identity");
Check((await demoApi.LeavePartyAsync(DemoPartyService.JoinCode, demoGuest.GuestId!)).IsOk &&
      !demo.IsSession(DemoPartyService.JoinCode, demoGuest.GuestId), "demo leave");
Console.WriteLine("Guest API and session smoke tests passed.");

static HttpResponseMessage Json(HttpStatusCode status, string body) => new(status)
{
    Content = new StringContent(body, Encoding.UTF8, "application/json")
};

static void Check(bool condition, string description)
{
    if (!condition)
    {
        throw new InvalidOperationException($"Failed: {description}");
    }
}

sealed class TestHandler : HttpMessageHandler
{
    public Func<HttpRequestMessage, Task<HttpResponseMessage>> Respond { get; set; } = null!;

    protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
        Respond(request);
}

sealed class UnusedJsRuntime : IJSRuntime
{
    public ValueTask<TValue> InvokeAsync<TValue>(string identifier, object?[]? args) => throw new NotSupportedException();
    public ValueTask<TValue> InvokeAsync<TValue>(string identifier, CancellationToken cancellationToken, object?[]? args) =>
        throw new NotSupportedException();
}