package dk.via.partay.app.playlist;

import dk.via.partay.app.auth.UserTokenService;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.playback.NowPlayingStore;
import dk.via.partay.app.service.QueueRanker;
import dk.via.partay.app.spotify.SpotifyUserClient;
import dk.via.partay.app.trace.TraceRecorder;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the Spotify playlist of a party in the order of the ranked queue (C4 code level, US6).
 *
 * <p>How it works:
 * <ul>
 *   <li>{@link #requestSync(long)} is called after every queue change. It does not call Spotify. It plans
 *       one sync after a short delay ({@code partay.playlist.sync-delay-ms}). Calls for the same party
 *       inside that window share the one planned sync, which reads the queue when it runs, so it always
 *       uses the latest votes.</li>
 *   <li>One thread runs all syncs, one after the other. So two syncs never run for the same party at once.</li>
 *   <li>{@link #syncNow(long)} reads the ranked queue and the playlist and moves songs until the playlist
 *       matches. The song that plays now and the songs before it stay where they are (risk 11: the Spotify
 *       app may not follow a reorder of the song it plays). Only the songs after it move.</li>
 *   <li>The queue in Partay is the source of truth. A Spotify failure is logged and swallowed. The next
 *       change plans a new sync, so a failed sync is repaired by itself.</li>
 * </ul>
 */
@Service
public class PlaylistSyncService {

    private static final Logger log = LoggerFactory.getLogger(PlaylistSyncService.class);

    private final PartyPlaylistStore store;
    private final UserTokenService tokens;
    private final SpotifyUserClient spotify;
    private final DataClient data;
    private final NowPlayingStore nowPlaying;
    private final TraceRecorder traces;
    private final long delayMs;
    private final ScheduledExecutorService executor;
    /** Parties with a sync planned that has not started yet. */
    private final Set<Long> planned = ConcurrentHashMap.newKeySet();

    public PlaylistSyncService(PartyPlaylistStore store, UserTokenService tokens, SpotifyUserClient spotify,
                               DataClient data, NowPlayingStore nowPlaying, TraceRecorder traces,
                               @Value("${partay.playlist.sync-delay-ms:750}") long delayMs) {
        this.store = store;
        this.tokens = tokens;
        this.spotify = spotify;
        this.data = data;
        this.nowPlaying = nowPlaying;
        this.traces = traces;
        this.delayMs = delayMs;
        this.executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "playlist-sync");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /** Plans a sync of this party's playlist. Returns at once and never throws. */
    public void requestSync(long partyId) {
        nowPlaying.touch(partyId, Instant.now()); // queue activity: the playback poller keeps polling this party
        if (!planned.add(partyId)) {
            return; // a sync is planned already and will read the latest queue
        }
        try {
            executor.schedule(() -> runPlanned(partyId), delayMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            planned.remove(partyId);
            log.warn("[T2] could not plan the playlist sync of party {}: {}", partyId, e.getMessage());
        }
    }

    private void runPlanned(long partyId) {
        planned.remove(partyId); // a change that comes while the sync runs plans the next one
        syncNow(partyId);
    }

    /** Puts the Spotify playlist of the party in queue order. Never throws: a failure is logged. */
    public void syncNow(long partyId) {
        long start = System.nanoTime();
        try {
            PartyPlaylist playlist = store.find(partyId).orElse(null);
            if (playlist == null) {
                return; // no playlist: mock mode, or the party was made without a host login
            }
            int moves = reorder(partyId, playlist);
            log.info("[T2] playlist sync party {}: {} moves ({} ms)", partyId, moves, millisSince(start));
        } catch (RuntimeException e) {
            log.warn("[T2] playlist sync of party {} failed: {}", partyId, e.getMessage());
            traces.hop("SPOTIFY", "playlist sync party " + partyId, "FAILED", millisSince(start));
        }
    }

    /** @return the number of Spotify move calls */
    private int reorder(long partyId, PartyPlaylist playlist) {
        String token = tokens.accessToken(playlist.hostSessionId());
        // Only QUEUED songs: a removed song must not come back, a playing or played song must not move.
        List<String> wanted = QueueRanker.rank(QueueItemView.queued(data.listQueueItems(partyId)), data.listVotes(partyId), null).stream()
                .map(ranked -> ranked.item().spotifyTrackId()).distinct().toList();
        List<String> current = new ArrayList<>(spotify.playlistTrackIds(token, playlist.playlistId()));

        // Songs that are in the queue but not in the playlist go to the end first.
        Set<String> inPlaylist = new HashSet<>(current);
        List<String> missing = wanted.stream().filter(id -> !inPlaylist.contains(id)).toList();
        if (!missing.isEmpty()) {
            log.info("[T2] playlist sync party {}: adding {} missing songs", partyId, missing.size());
            spotify.addTracks(token, playlist.playlistId(), missing);
            current.addAll(missing);
        }

        int locked = lockedPrefixLength(partyId, current);
        List<String> tail = tailKeys(current, locked);
        List<PlaylistMoves.Move> moves = PlaylistMoves.between(tail, wantedTail(tail, wanted));

        String snapshotId = null; // the first move has none: the playlist read gives no snapshot id
        for (PlaylistMoves.Move move : moves) {
            PlaylistMoves.Move at = move.shifted(locked);
            snapshotId = spotify.moveItems(token, playlist.playlistId(), at.rangeStart(), at.insertBefore(), snapshotId);
        }
        return moves.size();
    }

    /**
     * How many playlist entries stay where they are: the song that plays now and everything before it.
     * 0 when nothing plays, or when the playing song is not in this playlist (the host plays something else).
     */
    private int lockedPrefixLength(long partyId, List<String> current) {
        return nowPlaying.get(partyId)
                .map(np -> current.indexOf(np.spotifyTrackId()))
                .filter(index -> index >= 0)
                .map(index -> index + 1)
                .orElse(0);
    }

    /**
     * One distinct key per entry after the locked prefix. A song gets its track id. An entry that holds no
     * track, or a song that is in the playlist twice, gets a key of its own, so it counts as a foreign item.
     */
    private static List<String> tailKeys(List<String> current, int locked) {
        Set<String> seen = new HashSet<>(current.subList(0, locked));
        List<String> keys = new ArrayList<>();
        for (int i = locked; i < current.size(); i++) {
            String id = current.get(i);
            boolean usable = !SpotifyUserClient.isNonTrack(id) && seen.add(id);
            keys.add(usable ? id : "foreign:" + i);
        }
        return keys;
    }

    /**
     * The tail in the wanted order: the queued songs of the tail in queue order, then the foreign entries
     * (not in the queue, for example added by the host in Spotify) in their old order.
     */
    private static List<String> wantedTail(List<String> tailKeys, List<String> wanted) {
        Set<String> inTail = new HashSet<>(tailKeys);
        Set<String> queued = new HashSet<>(wanted);
        List<String> result = new ArrayList<>(tailKeys.size());
        for (String id : wanted) {
            if (inTail.contains(id)) {
                result.add(id);
            }
        }
        for (String key : tailKeys) {
            if (!queued.contains(key)) {
                result.add(key);
            }
        }
        return result;
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
