package dk.via.partay.app.playback;

import dk.via.partay.app.auth.UserTokenService;
import dk.via.partay.app.error.RateLimitedException;
import dk.via.partay.app.error.UnauthorizedException;
import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.playlist.PartyPlaylist;
import dk.via.partay.app.playlist.PartyPlaylistStore;
import dk.via.partay.app.playlist.PlaylistSyncService;
import dk.via.partay.app.spotify.SpotifyUserClient;
import dk.via.partay.app.ws.QueueLiveNotifier;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Reads what the host plays in the Spotify app (US5, UC5). Every {@code partay.playback.poll-interval-ms}
 * it asks Spotify for the playing song of each party that has a playlist and:
 * <ul>
 *   <li>keeps {@link NowPlayingStore} right: an entry exists only while the song plays (or is paused) from
 *       the party playlist. Another context, an episode, a local file or nothing clears it. So a stale entry
 *       never keeps a prefix of the playlist locked.</li>
 *   <li>keeps the song statuses right when the playing song changes: the queued song with that track becomes
 *       PLAYING, the song that was PLAYING becomes PLAYED. A track that is not in the queue changes nothing
 *       but the old PLAYING song. Then it asks for a playlist sync, so the tail follows the new song.</li>
 * </ul>
 * One daemon thread runs all polls, like {@link PlaylistSyncService}. Nothing escapes the thread: each party
 * has its own try/catch. A party stops being polled after an unknown or expired host session, waits out a
 * Spotify 429, and goes quiet after {@code partay.playback.idle-stop-minutes} without queue activity or a
 * playing song (there is no end-party yet). The next queue change wakes it up again.
 */
@Component
public class NowPlayingPoller {

    private static final Logger log = LoggerFactory.getLogger(NowPlayingPoller.class);
    static final Duration DEFAULT_RETRY_AFTER = Duration.ofSeconds(30);
    static final Duration WARN_EVERY = Duration.ofMinutes(1);

    private final PartyPlaylistStore playlists;
    private final UserTokenService tokens;
    private final SpotifyUserClient spotify;
    private final DataClient data;
    private final NowPlayingStore nowPlaying;
    private final PlaylistSyncService playlistSync;
    private final QueueLiveNotifier liveUpdates;
    private final Clock clock;
    private final long pollIntervalMs;
    private final Duration idleStop;
    private ScheduledExecutorService executor;

    /** Parties whose host session is gone. They are not polled again. */
    private final Set<Long> stopped = ConcurrentHashMap.newKeySet();
    /** party id -> do not ask Spotify before this moment (429). */
    private final Map<Long, Instant> backoffUntil = new ConcurrentHashMap<>();
    /** party id -> when the last WARN for this party was written. */
    private final Map<Long, Instant> lastWarn = new ConcurrentHashMap<>();
    /** party id -> the track of the party playlist that was playing at the last poll. Kept when playback leaves. */
    private final Map<Long, String> lastTrack = new ConcurrentHashMap<>();

    @Autowired
    public NowPlayingPoller(PartyPlaylistStore playlists, UserTokenService tokens, SpotifyUserClient spotify,
                            DataClient data, NowPlayingStore nowPlaying, PlaylistSyncService playlistSync,
                            QueueLiveNotifier liveUpdates,
                            @Value("${partay.playback.poll-interval-ms:3000}") long pollIntervalMs,
                            @Value("${partay.playback.idle-stop-minutes:360}") long idleStopMinutes) {
        this(playlists, tokens, spotify, data, nowPlaying, playlistSync, liveUpdates, Clock.systemUTC(),
                pollIntervalMs, Duration.ofMinutes(idleStopMinutes));
    }

    NowPlayingPoller(PartyPlaylistStore playlists, UserTokenService tokens, SpotifyUserClient spotify,
                     DataClient data, NowPlayingStore nowPlaying, PlaylistSyncService playlistSync, Clock clock,
                     long pollIntervalMs, Duration idleStop) {
        this(playlists, tokens, spotify, data, nowPlaying, playlistSync, QueueLiveNotifier.NOOP, clock,
                pollIntervalMs, idleStop);
    }

    NowPlayingPoller(PartyPlaylistStore playlists, UserTokenService tokens, SpotifyUserClient spotify,
                     DataClient data, NowPlayingStore nowPlaying, PlaylistSyncService playlistSync,
                     QueueLiveNotifier liveUpdates, Clock clock, long pollIntervalMs, Duration idleStop) {
        this.playlists = playlists;
        this.tokens = tokens;
        this.spotify = spotify;
        this.data = data;
        this.nowPlaying = nowPlaying;
        this.playlistSync = playlistSync;
        this.liveUpdates = liveUpdates;
        this.clock = clock;
        this.pollIntervalMs = pollIntervalMs;
        this.idleStop = idleStop;
    }

    @PostConstruct
    void start() {
        executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "now-playing-poller");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::pollAll, pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void shutdown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /** Polls every party that has a playlist. Never throws: a task that throws would never run again. */
    void pollAll() {
        try {
            for (long partyId : playlists.partyIds()) {
                pollParty(partyId);
            }
        } catch (RuntimeException e) {
            log.warn("[T2] now-playing poll failed: {}", e.getMessage());
        }
    }

    /** Polls one party. Never throws. */
    void pollParty(long partyId) {
        try {
            poll(partyId);
        } catch (UnauthorizedException e) {
            if (stopped.add(partyId)) {
                log.warn("[T2] now-playing: host session of party {} is gone, no more polling: {}", partyId,
                        e.getMessage());
            }
        } catch (RateLimitedException e) {
            Duration wait = e.getRetryAfterSeconds() > 0 ? Duration.ofSeconds(e.getRetryAfterSeconds()) : DEFAULT_RETRY_AFTER;
            backoffUntil.put(partyId, clock.instant().plus(wait));
            warnOncePerMinute(partyId, "Spotify rate limit, next poll in " + wait.toSeconds() + " s");
        } catch (RuntimeException e) {
            warnOncePerMinute(partyId, e.getMessage());
        }
    }

    private void poll(long partyId) {
        PartyPlaylist playlist = playlists.find(partyId).orElse(null);
        if (playlist == null || stopped.contains(partyId)) {
            return;
        }
        Instant now = clock.instant();
        Instant until = backoffUntil.get(partyId);
        if (until != null && now.isBefore(until)) {
            return;
        }
        if (isIdle(partyId, now)) {
            clearAndNotifyIfChanged(partyId); // nobody watches this party: nothing stays locked
            return;
        }

        String token = tokens.accessToken(playlist.hostSessionId());
        Optional<SpotifyUserClient.CurrentlyPlaying> current = spotify.currentlyPlaying(token);
        String playlistUri = "spotify:playlist:" + playlist.playlistId();
        if (current.isEmpty() || current.get().spotifyTrackId() == null
                || !playlistUri.equals(current.get().contextUri())) {
            clearAndNotifyIfChanged(partyId); // nothing plays from the party playlist: nothing stays locked
            return;
        }

        SpotifyUserClient.CurrentlyPlaying playing = current.get();
        String trackId = playing.spotifyTrackId();
        NowPlaying previous = nowPlaying.get(partyId).orElse(null);
        // The store first: the playlist sync reads it, and the status changes below end in a sync request.
        nowPlaying.put(partyId, new NowPlaying(trackId, playing.progressMs(), playing.isPlaying(), now));
        if (playing.isPlaying()) {
            nowPlaying.touch(partyId, now);
        }
        if (!trackId.equals(lastTrack.get(partyId))) {
            onTrackChanged(partyId, trackId);
            lastTrack.put(partyId, trackId); // after the status changes, so a failure is tried again at the next poll
        } else if (previous == null || previous.isPlaying() != playing.isPlaying()) {
            liveUpdates.notifyQueueChanged(partyId, null, "playback_state_changed");
        }
    }

    /**
     * A song of the party playlist started. The song that was PLAYING becomes PLAYED, the queued song with this
     * track becomes PLAYING. Both steps read the statuses from the queue, so they are safe to repeat.
     */
    private void onTrackChanged(long partyId, String trackId) {
        List<QueueItemView> items = data.listQueueItems(partyId);
        for (QueueItemView item : items) {
            if (QueueItemView.PLAYING.equals(item.status()) && !item.spotifyTrackId().equals(trackId)) {
                data.updateQueueItemStatus(partyId, item.id(), QueueItemView.PLAYED);
            }
        }
        for (QueueItemView item : items) {
            if (QueueItemView.QUEUED.equals(item.status()) && item.spotifyTrackId().equals(trackId)) {
                data.updateQueueItemStatus(partyId, item.id(), QueueItemView.PLAYING);
                break;
            }
        }
        log.info("[T2] now playing in party {}: track {}", partyId, trackId);
        playlistSync.requestSync(partyId);
        liveUpdates.notifyQueueChanged(partyId, null, "now_playing_changed");
    }

    private void clearAndNotifyIfChanged(long partyId) {
        boolean hadPlaying = nowPlaying.get(partyId).isPresent();
        nowPlaying.clear(partyId);
        if (hadPlaying) {
            liveUpdates.notifyQueueChanged(partyId, null, "now_playing_cleared");
        }
    }

    /** True when the party had no queue activity and no playing song for the idle time. Starts the timer when it is new. */
    private boolean isIdle(long partyId, Instant now) {
        Optional<Instant> last = nowPlaying.lastActivity(partyId);
        if (last.isEmpty()) {
            nowPlaying.touch(partyId, now); // first poll of this party: the idle time starts now
            return false;
        }
        return Duration.between(last.get(), now).compareTo(idleStop) > 0;
    }

    private void warnOncePerMinute(long partyId, String message) {
        Instant now = clock.instant();
        Instant last = lastWarn.get(partyId);
        if (last == null || Duration.between(last, now).compareTo(WARN_EVERY) >= 0) {
            lastWarn.put(partyId, now);
            log.warn("[T2] now-playing poll of party {} failed: {}", partyId, message);
        }
    }
}
