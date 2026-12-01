package dk.via.partay.app.playback;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The song that plays now, per party, in memory. The playback poller (S3-06) writes it. The playlist
 * sync only reads it, so it keeps the playing song and the songs before it in place. An entry exists only
 * while the song plays (or is paused) from the party playlist. The store also remembers when a party last
 * had activity, so the poller can stop polling a party that nobody uses.
 */
@Component
public class NowPlayingStore {

    private final ConcurrentHashMap<Long, NowPlaying> byParty = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Instant> lastActivity = new ConcurrentHashMap<>();

    public Optional<NowPlaying> get(long partyId) {
        return Optional.ofNullable(byParty.get(partyId));
    }

    public void put(long partyId, NowPlaying nowPlaying) {
        byParty.put(partyId, nowPlaying);
    }

    public void clear(long partyId) {
        byParty.remove(partyId);
    }

    /** Notes that the party has activity now: a queue change or a playing song. */
    public void touch(long partyId, Instant at) {
        lastActivity.merge(partyId, at, (old, now) -> now.isAfter(old) ? now : old);
    }

    /** When the party last had activity, or empty when it never had. */
    public Optional<Instant> lastActivity(long partyId) {
        return Optional.ofNullable(lastActivity.get(partyId));
    }
}
