package dk.via.partay.app.playback;

/**
 * The song that plays now, with what a client shows.
 *
 * @param queueItemId       null when the song is not in the queue (the host picked it in the Spotify app)
 * @param addedByNickname   null when the song is not in the queue
 * @param title             null when the song is not in the queue and Spotify could not be asked
 */
public record NowPlayingView(String spotifyTrackId, String title, String artist, String album, int durationMs,
                             long progressMs, boolean isPlaying, Long queueItemId, String addedByNickname) {
}
