package dk.via.partay.app.playlist;

import dk.via.partay.app.auth.UserTokenService;
import dk.via.partay.app.error.ForbiddenException;
import dk.via.partay.app.error.NotFoundException;
import dk.via.partay.app.spotify.SpotifyUserClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Spotify playlist of a party, kept on the host's account. The playlist is private and the host
 * keeps it after the party. The queue in Partay stays the source of truth.
 */
@Service
public class PartyPlaylistService {

    private static final Logger log = LoggerFactory.getLogger(PartyPlaylistService.class);

    private final PartyPlaylistStore store;
    private final SpotifyUserClient spotify;
    private final UserTokenService tokens;
    /** party id -> host session that created it, so only that host can retry a failed playlist (UC1 6a). */
    private final Map<Long, String> hosts = new ConcurrentHashMap<>();

    public PartyPlaylistService(PartyPlaylistStore store, SpotifyUserClient spotify, UserTokenService tokens) {
        this.store = store;
        this.spotify = spotify;
        this.tokens = tokens;
    }

    /**
     * Checks that the host session is valid and returns the host's Spotify user id.
     *
     * @throws dk.via.partay.app.error.UnauthorizedException when the host session is unknown or expired for good
     */
    public String requireHost(String hostSessionId) {
        tokens.accessToken(hostSessionId);
        return tokens.spotifyUserId(hostSessionId);
    }

    /** Creates the private playlist on the host's account and remembers it for the party. */
    public PartyPlaylist createFor(long partyId, String partyName, String joinCode, String hostSessionId) {
        String sessionId = hostSessionId.trim();
        hosts.put(partyId, sessionId);
        String accessToken = tokens.accessToken(sessionId);
        SpotifyUserClient.Playlist created = spotify.createPlaylist(accessToken, "Partay: " + partyName,
                "Made with Partay. Join code " + joinCode);
        PartyPlaylist playlist = new PartyPlaylist(created.id(), created.url(), sessionId);
        store.save(partyId, playlist);
        log.info("[T2] playlist {} created for party {}", created.id(), partyId);
        return playlist;
    }

    /** Does nothing when the party has no playlist (mock mode, or the party was created without a host login). */
    public void addTrack(long partyId, String trackId) {
        PartyPlaylist playlist = store.find(partyId).orElse(null);
        if (playlist == null) {
            return;
        }
        String accessToken = tokens.accessToken(playlist.hostSessionId());
        spotify.addTracks(accessToken, playlist.playlistId(), List.of(trackId));
    }

    /**
     * The playlist of a party for its host.
     *
     * @throws dk.via.partay.app.error.UnauthorizedException host session unknown
     * @throws NotFoundException                              the party has no playlist
     * @throws ForbiddenException                             the session is not the host of this playlist
     */
    public PartyPlaylist requireForHost(long partyId, String hostSessionId) {
        requireHost(hostSessionId);
        PartyPlaylist playlist = store.find(partyId)
                .orElseThrow(() -> new NotFoundException("This party has no Spotify playlist"));
        if (!playlist.hostSessionId().equals(hostSessionId.trim())) {
            throw new ForbiddenException("Only the host of this party can read its playlist");
        }
        return playlist;
    }

    /**
     * Tries again to create the playlist of a party whose playlist failed (UC1 6a). Returns the existing
     * playlist when there already is one.
     *
     * @throws dk.via.partay.app.error.UnauthorizedException host session unknown
     * @throws ForbiddenException                             the session did not create this party
     */
    public PartyPlaylist retryFor(long partyId, String partyName, String joinCode, String hostSessionId) {
        requireHost(hostSessionId);
        String owner = hosts.get(partyId);
        if (owner == null || !owner.equals(hostSessionId.trim())) {
            throw new ForbiddenException("Only the host who created this party can make its playlist");
        }
        return store.find(partyId).orElseGet(() -> createFor(partyId, partyName, joinCode, hostSessionId));
    }

    /** Does nothing when the party has no playlist, like {@link #addTrack}. */
    public void removeTrack(long partyId, String trackId) {
        PartyPlaylist playlist = store.find(partyId).orElse(null);
        if (playlist == null) {
            return;
        }
        String accessToken = tokens.accessToken(playlist.hostSessionId());
        spotify.removeTracks(accessToken, playlist.playlistId(), List.of(trackId));
    }

    /**
     * Checks that the session is the host of the party: the session that created its playlist. A party
     * without a recorded host (mock mode, or created without a host login) has no host here.
     *
     * @throws dk.via.partay.app.error.UnauthorizedException host session unknown
     * @throws ForbiddenException                             the session is not the host of this party
     */
    /** US12: the playlist of a party, if it has one. */
    public java.util.Optional<PartyPlaylist> find(long partyId) {
        return store.find(partyId);
    }

    /**
     * US12: the party has ended. Removes the playlist from the host's library when the host asked for it, then
     * forgets the playlist so nobody polls or syncs it again. Returns true when Spotify removed the playlist.
     * A Spotify failure is logged and gives false: the party ends anyway.
     */
    public boolean endParty(long partyId, boolean removePlaylist) {
        PartyPlaylist playlist = store.find(partyId).orElse(null);
        store.remove(partyId);
        if (playlist == null || !removePlaylist) {
            return false;
        }
        try {
            spotify.removePlaylistFromLibrary(tokens.accessToken(playlist.hostSessionId()), playlist.playlistId());
            log.info("[T2] playlist {} of party {} removed from the host's library", playlist.playlistId(), partyId);
            return true;
        } catch (RuntimeException e) {
            log.warn("[T2] could not remove playlist {} of party {}: {}", playlist.playlistId(), partyId, e.getMessage());
            return false;
        }
    }

    /**
     * True when {@code hostSessionId} is the session that created this party. Does not ask Spotify and never
     * throws: for reads that only decide what a viewer sees (US9).
     */
    public boolean isHostOfParty(long partyId, String hostSessionId) {
        if (hostSessionId == null || hostSessionId.isBlank()) {
            return false;
        }
        String owner = hosts.get(partyId);
        if (owner == null) {
            owner = store.find(partyId).map(PartyPlaylist::hostSessionId).orElse(null);
        }
        return owner != null && owner.equals(hostSessionId.trim());
    }

    public void requireHostOfParty(long partyId, String hostSessionId) {
        requireHost(hostSessionId);
        String owner = hosts.get(partyId);
        if (owner == null) {
            owner = store.find(partyId).map(PartyPlaylist::hostSessionId).orElse(null);
        }
        if (owner == null || !owner.equals(hostSessionId.trim())) {
            throw new ForbiddenException("Only the host of this party can do this");
        }
    }
}
