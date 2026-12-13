# Sprint 4 test results

Run on 13 December 2026 on Alex's PC (Windows, JDK 25, portable MySQL 8.4, no Redis, live Spotify search).

## S4-08: 50 simulated guests (scripts/load-test/LoadTest.java)

T3 and T2 started from branch `final/sprint-4-complete`. 50 guests joined one party at the same moment, searched,
added a song each and liked 1 to 4 songs each.

| Request | Count | Median ms | 95th pct ms | Max ms | Errors |
|---|---|---|---|---|---|
| join | 50 | 342 | 377 | 380 | 0 |
| search | 50 | 830 | 931 | 933 | 0 |
| add | 56 | 548 | 573 | 580 | 0 |
| vote | 133 | 238 | 791 | 801 | 0 |
| read queue | 1 | 21 | 21 | 21 | 0 |
| live update (vote to WebSocket) | 133 | 7 | 600 | 600 | - |

- 50 of 50 guests joined, 50 songs added (6 adds were 409: song already queued)
- 133 likes sent, 133 likes in the queue: no like lost
- 95% of live updates arrived within 600 ms (definition of done: 1 s)
- no 5xx answers and no timeouts

### Defect found and fixed (S4-09)

The first run (12 Dec) had 13 of 50 searches fail with 502. 30 guests searched the same 6 words at once, the
search cache was still empty, so T2 sent 30 searches to Spotify together and Spotify answered 503 to 13 of them.
Fix: `SearchService` shares one Spotify call between identical searches that run at the same time and tries a
Spotify 5xx once more after 300 ms (`SearchServiceTest`). The second run above had 0 errors.

## S3-09: playlist reorder with many guests voting at once (ConcurrentVoteReorderTest)

20 songs, song 4 plays. 40 guests sent 182 likes at the same moment through the real QueueService and
PlaylistSyncService against a fake Spotify playlist.

- every like stored once
- the playlist matched the queue order 718 to 744 ms after the last vote (definition of done: 3 s), with 9 moves
- the playing song and the songs before it never moved (risk 11)

## Unit and smoke tests

- `mvnw test`: 282 T2 tests and 8 T3 tests. The 18 T3 integration tests (Testcontainers) skip without Docker.
- `dotnet run --project Partay.Client/Tests`: client smoke tests pass, build has 0 warnings.
