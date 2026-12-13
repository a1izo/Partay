package dk.via.partay.app.web.dto;

import java.time.Instant;

/**
 * @param playlistKept    the playlist stays on the host's Spotify account
 * @param playlistRemoved Spotify removed the playlist. False with keepPlaylist false means Spotify failed or the
 *                        party had no playlist: the host can remove it in the Spotify app.
 * @param playlistUrl     the playlist to keep, or null
 * @param songsPlayed     songs that played or were playing when the party ended
 */
public record EndPartyResponse(String joinCode, Instant endedAt, boolean playlistKept, boolean playlistRemoved,
                               String playlistUrl, int songsPlayed) {
}
