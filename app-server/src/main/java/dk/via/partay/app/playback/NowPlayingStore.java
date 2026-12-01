package dk.via.partay.app.playback;

import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The song that plays now, per party, in memory. The playback poller (S3-06) writes it. The playlist
 * sync only reads it, so it keeps the playing song and the songs before it in place.
 */
@Component
public class NowPlayingStore {

    private final ConcurrentHashMap<Long, NowPlaying> byParty = new ConcurrentHashMap<>();

    public Optional<NowPlaying> get(long partyId) {
        return Optional.ofNullable(byParty.get(partyId));
    }

    public void put(long partyId, NowPlaying nowPlaying) {
        byParty.put(partyId, nowPlaying);
    }

    public void clear(long partyId) {
        byParty.remove(partyId);
    }
}
