package dk.via.partay.app.playlist;

import java.util.Optional;
import java.util.Set;

/**
 * Maps a party to its Spotify playlist. In memory until S2-19 adds playlist_id and spotify_user_id to
 * the schema. The swap to gRPC is one new implementation of this interface.
 */
public interface PartyPlaylistStore {

    void save(long partyId, PartyPlaylist playlist);

    Optional<PartyPlaylist> find(long partyId);

    /** Forgets the playlist of a party: the now-playing poller stops for it (US12). */
    void remove(long partyId);

    /** The ids of all parties that have a playlist. */
    Set<Long> partyIds();
}
