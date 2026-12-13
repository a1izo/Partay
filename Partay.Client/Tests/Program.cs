using System.Net;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Components.Server.ProtectedBrowserStorage;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.AspNetCore.Hosting;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.JSInterop;
using Partay.Client.Services;

var guest = new GuestSessionService();
var changes = 0;
guest.OnSessionChanged += () => changes++;
var handler = new TestHandler();
var host = new HostSessionService(new ProtectedSessionStorage(new UnusedJsRuntime(), new EphemeralDataProtectionProvider()));
var api = new PartayApiClient(new HttpClient(handler) { BaseAddress = new Uri("http://localhost/") }, guest, host);

// The JSON below is what the App Server sends today (app-server web/dto records).
handler.Respond = async request =>
{
    if (request.Method == HttpMethod.Post)
    {
        Check(request.RequestUri!.AbsolutePath == "/api/parties/AB%2FC/guests", "join route");
        using var body = JsonDocument.Parse(await request.Content!.ReadAsStringAsync());
        Check(body.RootElement.GetProperty("nickname").GetString() == "Sam", "join nickname");
        return Json(HttpStatusCode.Created, """{"guestId":"guest-1","nickname":"Sam","role":"GUEST","partyId":7,"joinCode":"AB1234"}""");
    }
    Check(request.Method == HttpMethod.Get && request.RequestUri!.AbsolutePath == "/api/parties/AB%2FC", "party route after join");
    return Json(HttpStatusCode.OK, """{"partyId":7,"joinCode":"AB1234","name":"Party","createdAt":"2026-12-02T10:00:00Z","host":null,"playlistId":null,"playlistUrl":null,"rules":{"theme":"RAVE","explicitFilter":false,"songLimitPerGuest":3,"queueLocked":false}}""");
};
var joined = await api.JoinPartyAsync("AB/C", new JoinPartyRequest("Sam"));
Check(joined.IsOk && joined.Value?.GuestId == "guest-1" && joined.Value.PartyName == "Party" && joined.Value.Theme == "RAVE", "join response");
guest.SetSession(joined.Value!.JoinCode, joined.Value.GuestId, joined.Value.Nickname, joined.Value.PartyName, false,
    joined.Value.Theme);
Check(guest.PartyName == "Party" && !guest.IsAnonymous && changes == 1, "guest session set");
// US13: the guest sees the vibe the host picked.
Check(guest.Vibe == "RAVE" && Vibes.Find(guest.Vibe).Name == "Rave" && Vibes.Find(null) == Vibes.Default, "party vibe for the guest");

handler.Respond = request => Task.FromResult(Json(HttpStatusCode.NotFound, """{"detail":"Party not found"}"""));
var notJoined = await api.JoinPartyAsync("ZZZZZZ", new JoinPartyRequest("Sam"));
Check(!notJoined.IsOk && notJoined.Error == "Party not found", "join error");

// US9: the anonymous choice goes with the join and comes back on the guest.
handler.Respond = async request =>
{
    if (request.Method == HttpMethod.Post)
    {
        using var body = JsonDocument.Parse(await request.Content!.ReadAsStringAsync());
        Check(body.RootElement.GetProperty("anonymous").GetBoolean(), "anonymous flag sent");
        return Json(HttpStatusCode.Created, """{"guestId":"guest-2","nickname":"Kim","role":"GUEST","partyId":7,"joinCode":"AB1234","anonymous":true}""");
    }
    return Json(HttpStatusCode.OK, """{"partyId":7,"joinCode":"AB1234","name":"Party","rules":{"theme":null,"explicitFilter":false,"songLimitPerGuest":3,"queueLocked":false}}""");
};
var hidden = await api.JoinPartyAsync("AB1234", new JoinPartyRequest("Kim", true));
Check(hidden.IsOk && hidden.Value!.Anonymous, "anonymous join");

handler.Respond = request =>
{
    Check(request.Method == HttpMethod.Get && request.RequestUri!.PathAndQuery == "/api/search?q=A%26B%20song", "search route and encoding");
    Check(request.Headers.GetValues("X-Guest-Id").Single() == "guest-1", "guest header");
    return Task.FromResult(Json(HttpStatusCode.OK, """{"query":"A&B song","cached":false,"tookMs":12,"tracks":[{"spotifyTrackId":"track-1","title":"Song","artist":"Artist","album":"Album","durationMs":200000,"imageUrl":"https://i.scdn.co/image/x"}]}"""));
};
var search = await api.SearchTracksAsync("A&B song");
Check(search.IsOk && search.Value?.Single().Title == "Song" && search.Value.Single().AlbumArtUrl == "https://i.scdn.co/image/x", "search response");

handler.Respond = async request =>
{
    Check(request.Method == HttpMethod.Post && request.RequestUri!.AbsolutePath == "/api/parties/AB1234/queue", "queue route");
    using var body = JsonDocument.Parse(await request.Content!.ReadAsStringAsync());
    Check(body.RootElement.GetProperty("spotifyTrackId").GetString() == "track-1", "queue body");
    return Json(HttpStatusCode.Conflict, """{"detail":"Queue is locked"}""");
};
var added = await api.AddTrackAsync("AB1234", new AddTrackRequest("track-1"));
Check(!added.IsOk && added.Status == HttpStatusCode.Conflict && added.Error == "Queue is locked", "queue error");

handler.Respond = _ => Task.FromResult(Json(HttpStatusCode.Created,
    """{"itemId":42,"spotifyTrackId":"track-1","title":"Song","artist":"Artist","album":"Album","durationMs":200000,"addedBy":"Sam","addedAt":"2026-12-02T10:00:00Z"}"""));
added = await api.AddTrackAsync("AB1234", new AddTrackRequest("track-1"));
Check(added.IsOk && added.Value?.ItemId == 42, "queue response");

const string QueueJson = """{"joinCode":"AB1234","partyName":"Party","items":[{"position":1,"itemId":42,"spotifyTrackId":"track-2","title":"Next","artist":"Artist","album":"Album","addedBy":"Sam","score":3,"upvotes":3,"downvotes":0,"myVote":1,"durationMs":200000,"addedAt":"2026-12-02T10:00:00Z","status":"QUEUED","albumArtUrl":"https://i.scdn.co/image/next"}],"nowPlaying":{"spotifyTrackId":"track-1","title":"Playing","artist":"Artist","album":"Album","durationMs":3000,"progressMs":1000,"isPlaying":true,"queueItemId":41,"addedByNickname":"Leo","albumArtUrl":"https://i.scdn.co/image/playing"}}""";
handler.Respond = request =>
{
    Check(request.Method == HttpMethod.Get && request.RequestUri!.AbsolutePath == "/api/parties/AB%2FC/queue", "get queue route");
    Check(request.Headers.GetValues("X-Guest-Id").Single() == "guest-1", "get queue guest header");
    return Task.FromResult(Json(HttpStatusCode.OK, QueueJson));
};
var queue = await api.GetQueueAsync("AB/C");
Check(queue.IsOk && queue.Value?.NowPlaying?.PositionMs == 1000 && queue.Value.NowPlaying.AddedBy == "Leo"
      && queue.Value.NowPlaying.IsPlaying && queue.Value.PartyName == "Party"
      && queue.Value.NowPlaying.AlbumArtUrl == "https://i.scdn.co/image/playing", "now playing mapping");
var entry = queue.Value!.UpNext.Single();
Check(entry.QueueItemId == 42 && entry.VoteCount == 3 && entry.VotedByGuest
      && entry.AlbumArtUrl == "https://i.scdn.co/image/next", "queue entry mapping");

handler.Respond = _ => Task.FromResult(Json(HttpStatusCode.OK, """{"joinCode":"AB1234","partyName":"Party","items":[],"nowPlaying":null}"""));
queue = await api.GetQueueAsync("AB1234");
Check(queue.IsOk && queue.Value!.UpNext.Count == 0 && queue.Value.NowPlaying is null, "empty queue");

handler.Respond = async request =>
{
    Check(request.Method == HttpMethod.Put && request.RequestUri!.AbsolutePath == "/api/parties/AB1234/queue/42/vote", "vote route");
    using var body = JsonDocument.Parse(await request.Content!.ReadAsStringAsync());
    Check(body.RootElement.GetProperty("value").GetInt32() == 1, "like sends value 1");
    return Json(HttpStatusCode.OK, QueueJson);
};
var vote = await api.SetVoteAsync("AB1234", 42, true);
Check(vote.IsOk && vote.Value!.UpNext.Single().VotedByGuest, "vote returns the new queue");

handler.Respond = async request =>
{
    using var body = JsonDocument.Parse(await request.Content!.ReadAsStringAsync());
    Check(request.Method == HttpMethod.Put && body.RootElement.GetProperty("value").GetInt32() == 0, "unlike sends value 0");
    return Json(HttpStatusCode.Conflict, """{"detail":"This song is already playing"}""");
};
vote = await api.SetVoteAsync("AB1234", 41, false);
Check(!vote.IsOk && vote.Error == "This song is already playing", "vote error");

handler.Respond = _ => Task.FromResult(Json(HttpStatusCode.OK, "not json"));
queue = await api.GetQueueAsync("AB1234");
Check(!queue.IsOk && queue.Error == "The App Server returned an unexpected response.", "invalid queue response");

guest.ClearSession();
Check(guest.GuestId is null && guest.JoinCode is null && guest.Nickname is null && guest.PartyName is null
      && !guest.IsAnonymous && guest.Vibe is null && changes == 2, "guest session clear");

// US14: the explicit flag reaches the search results.
handler.Respond = _ => Task.FromResult(Json(HttpStatusCode.OK,
    """{"query":"x","cached":false,"tookMs":1,"tracks":[{"spotifyTrackId":"a","title":"Clean","artist":"A","album":"X","durationMs":1,"imageUrl":null,"explicit":false},{"spotifyTrackId":"b","title":"Rude","artist":"B","album":"X","durationMs":1,"imageUrl":null,"explicit":true}]}"""));
var flagged = await api.SearchTracksAsync("xx");
Check(flagged.IsOk && !flagged.Value![0].Explicit && flagged.Value[1].Explicit, "explicit flag in search results");

// US8: the songs-left counter comes with the queue, and the party rules come from GET /api/parties/{code}.
handler.Respond = _ => Task.FromResult(Json(HttpStatusCode.OK,
    """{"joinCode":"AB1234","partyName":"Party","items":[],"nowPlaying":null,"songLimit":3,"songsLeft":2}"""));
var counter = await api.GetQueueAsync("AB1234");
Check(counter.IsOk && counter.Value!.SongLimit == 3 && counter.Value.SongsLeft == 2, "songs left in the queue answer");

handler.Respond = _ => Task.FromResult(Json(HttpStatusCode.OK,
    """{"joinCode":"AB1234","partyName":"Party","items":[],"nowPlaying":null}"""));
var noCounter = await api.GetQueueAsync("AB1234");
Check(noCounter.IsOk && noCounter.Value!.SongsLeft is null, "no counter without a guest");

handler.Respond = request =>
{
    Check(request.RequestUri!.AbsolutePath == "/api/parties/AB1234", "party rules route");
    return Task.FromResult(Json(HttpStatusCode.OK,
        """{"partyId":7,"joinCode":"AB1234","name":"Party","createdAt":"2026-12-02T10:00:00Z","rules":{"theme":null,"explicitFilter":true,"songLimitPerGuest":2,"queueLocked":false}}"""));
};
var partyRules = await api.GetPartyRulesAsync("AB1234");
Check(partyRules.IsOk && partyRules.Value!.ExplicitFilter && partyRules.Value.SongLimitPerGuest == 2, "party rules");

// US7: the host removes a song. DELETE on the queue item, answer is the new ranked queue.
handler.Respond = request =>
{
    Check(request.Method == HttpMethod.Delete && request.RequestUri!.AbsolutePath == "/api/parties/AB1234/queue/42", "remove route");
    return Task.FromResult(Json(HttpStatusCode.OK,
        """{"joinCode":"AB1234","partyName":"Party","items":[{"position":1,"itemId":43,"spotifyTrackId":"t","title":"Next","artist":"A","album":"X","addedBy":"Sam","score":1,"upvotes":1,"downvotes":0,"myVote":0,"durationMs":1,"addedAt":"2026-12-02T10:00:00Z","status":"QUEUED","albumArtUrl":null}],"nowPlaying":null}"""));
};
var removed = await api.RemoveTrackAsync("AB1234", 42);
Check(removed.IsOk && removed.Value!.UpNext.Single().QueueItemId == 43 && removed.Value.UpNext[0].VoteCount == 1, "remove answer is the new queue");

handler.Respond = _ => Task.FromResult(Json(HttpStatusCode.Conflict, """{"detail":"This song is playing now. Skip it in the Spotify app."}"""));
var playingNow = await api.RemoveTrackAsync("AB1234", 42);
Check(!playingNow.IsOk && playingNow.Status == HttpStatusCode.Conflict && playingNow.Error!.Contains("Spotify app"), "remove of the playing song is a 409");

handler.Respond = _ => Task.FromResult(Json(HttpStatusCode.Forbidden, """{"detail":"Only the host of this party can do that"}"""));
var notHost = await api.RemoveTrackAsync("AB1234", 42);
Check(!notHost.IsOk && notHost.Status == HttpStatusCode.Forbidden, "remove by a non-host is a 403");

// US12: the host ends the party, the queue then says it ended.
handler.Respond = async request =>
{
    Check(request.Method == HttpMethod.Post && request.RequestUri!.AbsolutePath == "/api/parties/AB1234/end", "end route");
    using var body = JsonDocument.Parse(await request.Content!.ReadAsStringAsync());
    Check(!body.RootElement.GetProperty("keepPlaylist").GetBoolean(), "end sends the playlist choice");
    return Json(HttpStatusCode.OK, """{"joinCode":"AB1234","endedAt":"2026-12-12T22:00:00Z","playlistKept":false,"playlistRemoved":true,"playlistUrl":null,"songsPlayed":12}""");
};
var partyEnded = await api.EndPartyAsync("AB1234", keepPlaylist: false);
Check(partyEnded.IsOk && partyEnded.Value!.PlaylistRemoved && partyEnded.Value.SongsPlayed == 12, "end party answer");

handler.Respond = _ => Task.FromResult(Json(HttpStatusCode.OK,
    """{"joinCode":"AB1234","partyName":"Party","items":[],"nowPlaying":null,"ended":true}"""));
var endedQueue = await api.GetQueueAsync("AB1234");
Check(endedQueue.IsOk && endedQueue.Value!.Ended, "queue says the party ended");

handler.Respond = _ => Task.FromResult(Json(HttpStatusCode.Conflict, """{"detail":"This party has ended"}"""));
var lateAdd = await api.AddTrackAsync("AB1234", new AddTrackRequest("0VjIjW4GlUZAMYd2vXMi3b"));
Check(!lateAdd.IsOk && lateAdd.Error == "This party has ended", "no adds after the end");


// Live update WebSocket client & URI resolution tests.
var httpConfig = new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
{
    ["AppServerUrl"] = "http://localhost:8080/"
}).Build();
Check(QueueLiveUpdateService.ResolveWebSocketUri(httpConfig).ToString() == "ws://localhost:8080/ws/queue", "ws uri from http");

var httpsConfig = new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
{
    ["AppServerUrl"] = "https://partay.example.com/app/"
}).Build();
Check(QueueLiveUpdateService.ResolveWebSocketUri(httpsConfig).ToString() == "wss://partay.example.com/app/ws/queue", "wss uri from https");

var wsAppBuilder = WebApplication.CreateBuilder();
wsAppBuilder.WebHost.UseUrls("http://127.0.0.1:0");
await using var wsApp = wsAppBuilder.Build();
wsApp.UseWebSockets();
var clientConnected = new TaskCompletionSource<WebSocket>(TaskCreationOptions.RunContinuationsAsynchronously);
wsApp.Map("/ws/queue", async ctx =>
{
    if (!ctx.WebSockets.IsWebSocketRequest) { ctx.Response.StatusCode = 400; return; }
    using var serverSocket = await ctx.WebSockets.AcceptWebSocketAsync();
    clientConnected.TrySetResult(serverSocket);
    var buf = new byte[64];
    while (serverSocket.State == WebSocketState.Open)
    {
        var res = await serverSocket.ReceiveAsync(buf, CancellationToken.None);
        if (res.MessageType == WebSocketMessageType.Close) break;
    }
});
await wsApp.StartAsync();
var serverUrl = wsApp.Urls.Single();
var wsUri = new Uri(serverUrl.Replace("http://", "ws://") + "/ws/queue");

using var liveService = new QueueLiveUpdateService(wsUri, NullLogger<QueueLiveUpdateService>.Instance);
var receivedUpdate = new TaskCompletionSource<QueueUpdateEvent>(TaskCreationOptions.RunContinuationsAsynchronously);
liveService.OnQueueChanged += evt => receivedUpdate.TrySetResult(evt);

await liveService.StartAsync(CancellationToken.None);
var connectedSocket = await clientConnected.Task.WaitAsync(TimeSpan.FromSeconds(3));
var sw = System.Diagnostics.Stopwatch.StartNew();
var payload = Encoding.UTF8.GetBytes("""{"type":"queue_updated","partyId":1,"joinCode":"AB1234","reason":"vote","timestampMs":12345}""");
await connectedSocket.SendAsync(payload, WebSocketMessageType.Text, true, CancellationToken.None);
var evt = await receivedUpdate.Task.WaitAsync(TimeSpan.FromSeconds(1));
sw.Stop();
Check(evt.JoinCode == "AB1234" && evt.Reason == "vote" && sw.ElapsedMilliseconds < 1000, "live websocket update received under 1s");
await liveService.StopAsync(CancellationToken.None);

// The QR code: a configured URL wins, a real address stays, localhost becomes this PC's Wi-Fi address if it has one.
Check(LanAddress.GuestBaseUrl("http://10.0.0.5:5247/", "http://localhost:5247/") == "http://10.0.0.5:5247/", "configured join URL wins");
Check(LanAddress.GuestBaseUrl("", "http://partay.example/") == "http://partay.example/", "public address stays");
var lanBase = LanAddress.GuestBaseUrl(null, "http://localhost:5247/");
Check(lanBase == "http://localhost:5247/" || (lanBase.EndsWith(":5247/") && !lanBase.Contains("localhost")), "localhost becomes the Wi-Fi address");

Console.WriteLine("Guest API, session, and live WebSocket smoke tests passed.");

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