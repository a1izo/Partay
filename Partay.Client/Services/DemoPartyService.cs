using System.Net;

namespace Partay.Client.Services;

public class DemoPartyService(bool enabled)
{
    public const string JoinCode = "DEMO01";

    private readonly object sync = new();
    private readonly TrackSearchResult[] tracks =
    [
        new("demo-1", "Blinding Lights", "The Weeknd", null, null, false),
        new("demo-2", "Levitating", "Dua Lipa", null, null, false),
        new("demo-3", "Get Lucky", "Daft Punk", null, null, false),
        new("demo-4", "Dancing Queen", "ABBA", null, null, false),
        new("demo-5", "September", "Earth, Wind & Fire", null, null, false)
    ];
    private readonly List<QueueEntry> queue = [];
    private string? guestId;
    private PlayingTrack? nowPlaying;

    public bool IsEnabled { get; } = enabled;

    public GuestJoined Join(JoinPartyRequest request)
    {
        lock (sync)
        {
            guestId = Guid.NewGuid().ToString("N");
            nowPlaying = new PlayingTrack(tracks[0].Title, tracks[0].Artist, tracks[0].AlbumArtUrl,
                "Demo host", 45000, 200000);
            queue.Clear();
            queue.Add(new QueueEntry(Guid.NewGuid().ToString("N"), tracks[1].Title, tracks[1].Artist,
                tracks[1].AlbumArtUrl, "Demo host", 2, false));
            return new GuestJoined(guestId, request.Nickname, "Demo Party", JoinCode, null);
        }
    }

    public bool IsSession(string joinCode, string? guestId)
    {
        lock (sync)
        {
            return IsEnabled && this.guestId is not null &&
                   string.Equals(joinCode, JoinCode, StringComparison.OrdinalIgnoreCase) &&
                   string.Equals(guestId, this.guestId, StringComparison.Ordinal);
        }
    }

    public IReadOnlyList<TrackSearchResult> Search(string query)
    {
        var term = query.Trim();
        return tracks.Where(track => track.Title.Contains(term, StringComparison.OrdinalIgnoreCase) ||
                                     track.Artist.Contains(term, StringComparison.OrdinalIgnoreCase)).ToArray();
    }

    public ApiResult<QueuedTrack> Add(AddTrackRequest request, string? nickname)
    {
        var track = tracks.FirstOrDefault(item => item.SpotifyTrackId == request.SpotifyTrackId);
        if (track is null)
        {
            return ApiResult<QueuedTrack>.Fail(HttpStatusCode.NotFound, "Track not found.");
        }

        lock (sync)
        {
            if (guestId is null)
            {
                return ApiResult<QueuedTrack>.Fail(HttpStatusCode.Unauthorized, "No active demo session.");
            }

            var queueItemId = Guid.NewGuid().ToString("N");
            queue.Add(new QueueEntry(queueItemId, track.Title, track.Artist, track.AlbumArtUrl, nickname, 0, false));
            return ApiResult<QueuedTrack>.Ok(new QueuedTrack(queueItemId, track.SpotifyTrackId, track.Title, track.Artist));
        }
    }

    public QueueSnapshot GetQueue()
    {
        lock (sync)
        {
            return new QueueSnapshot(nowPlaying, queue.ToArray());
        }
    }

    public ApiResult<bool> SetVote(string queueItemId, bool vote)
    {
        lock (sync)
        {
            var index = queue.FindIndex(item => item.QueueItemId == queueItemId);
            if (index < 0)
            {
                return ApiResult<bool>.Fail(HttpStatusCode.NotFound, "Queue item not found.");
            }

            var item = queue[index];
            if (item.VotedByGuest != vote)
            {
                queue[index] = item with { VoteCount = item.VoteCount + (vote ? 1 : -1), VotedByGuest = vote };
            }
            return ApiResult<bool>.Ok(true);
        }
    }

    public void Leave()
    {
        lock (sync)
        {
            guestId = null;
            nowPlaying = null;
            queue.Clear();
        }
    }
}