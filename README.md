# Partay PoC

A proof of concept for Partay, a shared party queue. Guests join with a code, search Spotify, add songs and vote,
and the queue reorders by score. It follows the supervisors' three-tier sketch:

| Tier | What | Tech |
|---|---|---|
| T1 | Demo page at http://localhost:8080/, Swagger UI, PowerShell scripts | plain HTML/JS, pwsh 7 |
| T2 | `app-server`: REST API, **all business rules**, Spotify client | Spring Boot 3.5, port 8080 |
| T3 | `data-server`: stores and returns rows, no rules | Spring Boot 3.5 + grpc-java, port 9090 |
| DB | MySQL 8.4 | Docker, or a portable install |

Network technologies: REST (T1 to T2, T2 to Spotify) and gRPC (T2 to T3, contract in
[`proto/src/main/proto/partay_data.proto`](proto/src/main/proto/partay_data.proto)). The full plan and the decisions
behind it are in [PLAN.md](PLAN.md).

## Prerequisites

```
powershell -ExecutionPolicy Bypass -File scripts\setup-check.ps1
```

It checks PowerShell 7, JDK 21+, Git, and Docker or MySQL, and offers to install what is missing (it asks first).
Without admin rights it can install **portable** PowerShell 7 and MySQL 8.4 into `%USERPROFILE%\tools`. In that case,
run the scripts with `%USERPROFILE%\tools\pwsh\pwsh.exe` wherever this README says `pwsh`. Maven is not needed
because the project uses the Maven wrapper.

## Spotify setup (once)

1. Log in at https://developer.spotify.com/dashboard. The app owner needs **Spotify Premium** (required for
   Development Mode apps since February 2026).
2. Create an app: name "Partay PoC", redirect URI `http://127.0.0.1:8080/api/auth/callback` (the host login uses it),
   tick "Web API".
3. `copy .env.example .env` and paste the Client ID and Client Secret into `.env`. `.env` is git-ignored. Never commit
   or screenshot the secret, and rotate it in the dashboard if it leaks.

Without credentials, or with `SPOTIFY_MODE=mock`, T2 uses 20 built-in tracks, so the demo also works offline.

## Run it (under 5 minutes)

```
pwsh scripts\build.ps1          # add -Test to run the tests too
pwsh scripts\run-db.ps1         # Docker if available, else the portable MySQL
pwsh scripts\run-t3.ps1         # terminal 1: T3 data-server (shows gRPC calls and SQL)
pwsh scripts\run-t2.ps1         # terminal 2: T2 app-server (shows REST, gRPC and Spotify hops)
```

Then open http://localhost:8080/ and click **Next step** or **Run all**. Terminal 3 has the backups:

```
pwsh scripts\demo.ps1 -Pause            # the same story, step by step in the terminal
pwsh scripts\demo.ps1 -Stress           # adds 30 parallel votes, prints PASS/FAIL
pwsh scripts\search.ps1 -JoinCode K7QX2M -GuestId <uuid>   # live search while typing
pwsh scripts\search.ps1 -JoinCode K7QX2M -Simple           # prompt-based, for IDE terminals
```

| URL | |
|---|---|
| http://localhost:8080/ | Demo page (T1) |
| http://localhost:8080/swagger-ui.html | Swagger UI, every endpoint can be run from it |
| `localhost:9090` | T3 gRPC with server reflection: Postman (gRPC request) or `grpcurl -plaintext localhost:9090 list` |

### The Blazor Web App (T1)

`Partay.Client` is a Blazor Web App with interactive server rendering (Blazor Server), as in the inception
document. The pages run on its server, keep a SignalR connection to each phone and call T2 over REST.
It needs the .NET 10 SDK.

```
cd Partay.Client
dotnet run                      # http://localhost:5247
```

Settings in `Partay.Client/appsettings.json`: `AppServerUrl` (T2 for server-to-server calls),
`Partay:AppServerPublicUrl` (where the browser starts the Spotify login, keep `127.0.0.1`) and
`Partay:GuestJoinBaseUrl` (the address in the QR code; set it to your laptop's Wi-Fi address, for example
`http://192.168.1.20:5247/`, so phones can open it; run with `dotnet run --urls http://0.0.0.0:5247`).

Host login: **Host with Spotify** → T2 `/api/auth/login` → Spotify → T2 `/api/auth/callback` → the client at
`/host/signed-in?ticket=...`. The ticket works once for 2 minutes; the client server swaps it for the host
session, so the session id never shows in a URL. T2 finds the client through `PARTAY_CLIENT_URL`
(default `http://localhost:5247`). Set it to an empty value to get the old JSON answer from `/callback`.

## Endpoints (T2)

Guests identify themselves with the `X-Guest-Id` header (the `guestId` from create or join). Errors are
`ProblemDetail` JSON.

| Method | Path | Notes |
|---|---|---|
| GET | `/api/health` | T2 → gRPC Ping → T3 → `SELECT 1`. 503 if a tier is down |
| POST | `/api/parties` | `{name, hostNickname, theme?, explicitFilter?, songLimitPerGuest?}` → 201 with `joinCode`, the host's `guestId` and the rules (songLimitPerGuest 1–10, default 3). Optional header `X-Host-Session`: stores the host's Spotify user and creates the private party playlist |
| GET | `/api/auth/login` | Starts the host login (open in a browser, on 127.0.0.1) |
| GET | `/api/auth/callback` | Spotify comes back here. Redirects to the client with `?ticket=` or `?error=denied, expired, not_premium, not_allowed or failed` |
| POST | `/api/auth/tickets/{ticket}` | Swaps a one-time login ticket for the host profile and `hostSessionId` (send it as `X-Host-Session`) |
| POST | `/api/parties/{joinCode}/playlist` | `X-Host-Session` of the host who created the party. Tries the Spotify playlist again (UC1 6a) |
| GET | `/api/parties/{joinCode}` | 404 for an unknown code. Codes are case-insensitive. `endedAt` is set after the host ended the party |
| POST | `/api/parties/{joinCode}/guests` | `{nickname, anonymous?}` → 201 with `guestId`. 409 if the nickname is taken (case-insensitive) or the party has ended. With `anonymous: true` other guests see "Anonymous guest" on this guest's songs, the host and the guest still see the name (US9) |
| POST | `/api/parties/{joinCode}/end` | `X-Host-Session` of the host, `{keepPlaylist}`. Ends the party (US12): no joins, adds or votes after it (409), the queue answer has `ended: true`, guests get a live update. `keepPlaylist: false` removes the playlist from the host's Spotify library |
| GET | `/api/search?q=&limit=` | q 2–100 chars, limit 1–10 (default 5). Cached 60 s, response says `cached` and `tookMs`. Every track has `explicit` (Spotify's flag) |
| POST | `/api/parties/{joinCode}/queue` | `X-Guest-Id`, `{spotifyTrackId}`. T2 fetches title/artist/duration. 409 for a duplicate, or when the guest already has `songLimitPerGuest` songs waiting (US8). 400 for an explicit song when the party has the explicit filter (US14). Adds the song to the Spotify playlist and plans a playlist sync |
| GET | `/api/parties/{joinCode}/queue` | Only QUEUED songs, ranked by score, then time added. Optional `X-Guest-Id` fills `myVote` and adds `songLimit` and `songsLeft` (the guest's songs that wait count against the limit). `nowPlaying` is the song that plays now from the party playlist, or null (it is not in `items`) |
| PUT | `/api/parties/{joinCode}/queue/{itemId}/vote` | `X-Guest-Id`, `{value: 1, -1 or 0}`. Replaces the earlier vote; 0 clears. Returns the queue. Plans a playlist sync. 409 when the song plays now |
| DELETE | `/api/parties/{joinCode}/queue/{itemId}` | `X-Host-Session` of the host who created the party. Sets the song to REMOVED, removes it from the Spotify playlist and returns the queue. 401 no or unknown session, 403 not the host, 404 unknown or already removed song, 409 the song plays now. A removed song can be added again |
| GET | `/api/parties/{joinCode}/now-playing` | The song that plays now from the party playlist: `{spotifyTrackId, title, artist, album, durationMs, progressMs, isPlaying, queueItemId, addedByNickname}`. `queueItemId` and `addedByNickname` are null for a song that is not in the queue. 204 when nothing plays from the party playlist. No header needed |
| WS | `/ws/queue?joinCode=` | Live updates (US5). A message `{type: "queue_updated", partyId, joinCode, reason, timestampMs}` after every add, vote, remove, song change and party end. The Blazor server keeps one connection and refreshes the open pages |
| GET | `/api/debug/traces?after=` | Hops of recent requests (read by the demo page) |
| DELETE | `/api/debug/traces` | Clears the trace buffer |

Status codes: 400 invalid input or missing `X-Guest-Id`, 403 guest not in this party, 404 not found, 409 conflict,
502/503 T3 or Spotify problems.

### Playlist sync

After a song is added or a vote changes, T2 puts the Spotify party playlist in queue order. Changes inside
`partay.playlist.sync-delay-ms` (default 750 ms) share one sync. The song that plays now (when known) and
the songs before it stay in place (risk 11). A Spotify failure is logged and never breaks the queue.

### Now playing

Every `partay.playback.poll-interval-ms` (default 3000 ms) T2 asks Spotify what the host plays
(`GET /me/player/currently-playing`, scope `user-read-currently-playing`) for each party with a playlist. A song
counts only when it plays from the party playlist (`spotify:playlist:{id}`). When the song changes, the queued
song becomes PLAYING and the song that was PLAYING becomes PLAYED. The ranked queue lists only QUEUED songs.
A party with no queue change and no playing song for `partay.playback.idle-stop-minutes` (default 360) is not
polled until the next queue change. A host who logged in before this change must log in again (new scope).

## Tests

`.\mvnw test` runs the T2 unit tests (`QueueRankerTest`, `QueueServiceTest`, `QueueFlowTest`,
`ConcurrentVoteReorderTest`, `EndPartyServiceTest` and more) and the T3 tests, among them the integration test
`PartayDataGrpcServiceIT` (Testcontainers MySQL 8.4 and Redis 7 with an in-process gRPC channel). The integration
test skips itself when Docker is not running.

`dotnet run --project Partay.Client/Tests` runs the Blazor client smoke tests.

`ConcurrentVoteReorderTest` is the risk 11 check (S3-09): 40 guests vote at once while a song plays. It prints how
long the playlist took to follow the queue.

### Load test with 50 guests (S4-08)

Start MySQL, T3 and T2, then from the repo root:

```powershell
java scripts/load-test/LoadTest.java http://localhost:8080 50
```

50 simulated guests join one party, search, add and like songs at the same time. The script prints the time of
every request type, the time from a vote to its live update on the WebSocket, and checks that no like is lost and
that 95% of live updates arrive within 1 s.

## Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| T3 exits right after start | No non-daemon thread | `GrpcServerConfig` starts an `awaitTermination` thread; check it is there |
| `Public Key Retrieval is not allowed` | MySQL 8.4 auth | Keep `allowPublicKeyRetrieval=true&useSSL=false` in the JDBC URL |
| `Communications link failure` | MySQL not ready or wrong port | Wait for `run-db.ps1` to report it is up, check `DB_PORT` |
| Port 3306 in use | Another local MySQL | Set `DB_PORT=3307` in `.env`, rerun `run-db.ps1` |
| `Unknown column` or `doesn't have a default value` in T3 | The local database has the old schema | Reset it once: `docker compose down -v`, then `run-db.ps1` |
| Requests take 0.5 s longer | Redis is not running | `run-db.ps1` starts MySQL and Redis with `docker compose up -d` |
| T2 returns 503 data-server unavailable | T3 not running or wrong port | Start T3 first, check `DATA_SERVER_PORT` |
| All gRPC calls fail with DEADLINE_EXCEEDED after a minute | Deadline set on the shared stub | Deadlines are set per call in `DataClient`; keep it that way |
| Spotify 400 `invalid_client` | Wrong ID or secret | Copy them from the dashboard again, restart T2 |
| Spotify 403 | Owner has no Premium or app is restricted | Check the subscription, or set `SPOTIFY_MODE=mock` |
| Spotify 400 on search | `limit` above 10 | T2 caps it at 10 |
| Song titles show broken characters | Windows PowerShell 5.1 | Run the scripts with `pwsh` (PowerShell 7) |
| `search.ps1` does not react to keys | Terminal without key events (some IDE terminals) | Use Windows Terminal, or `-Simple` |
| `protoc` version error at build | protoc and protobuf-java differ | Set `protobuf.version` in `pom.xml` to the runtime version from `.\mvnw dependency:tree -pl proto` |
| `.ps1 cannot be loaded because running scripts is disabled` | Execution policy | `pwsh -ExecutionPolicy Bypass -File scripts\...` |
