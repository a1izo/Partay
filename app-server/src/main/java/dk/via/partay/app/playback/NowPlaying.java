package dk.via.partay.app.playback;

import java.time.Instant;

/**
 * The song the host plays in the Spotify app right now.
 *
 * @param spotifyTrackId the Spotify track id (not the URI)
 * @param progressMs     how far the song is
 * @param updatedAt      when Spotify last reported this
 */
public record NowPlaying(String spotifyTrackId, long progressMs, boolean isPlaying, Instant updatedAt) {
}
