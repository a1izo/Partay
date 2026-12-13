package dk.via.partay.app.playback;

/**
 * The song that plays now, with what a client shows.
 *
 * @param queueItemId       null when the song is not in the queue (the host picked it in the Spotify app)
 * @param addedByNickname   null when the song is not in the queue
 * @param title             null when the song is not in the queue and Spotify could not be asked
 * @param addedByGuestId    null when the song is not in the queue
 * @param addedByAnonymous  US9: the guest who added it hides their name from other guests
 */
public record NowPlayingView(String spotifyTrackId, String title, String artist, String album, int durationMs,
                             long progressMs, boolean isPlaying, Long queueItemId, String addedByNickname,
                             String addedByGuestId, boolean addedByAnonymous) {

    public NowPlayingView(String spotifyTrackId, String title, String artist, String album, int durationMs,
                          long progressMs, boolean isPlaying, Long queueItemId, String addedByNickname) {
        this(spotifyTrackId, title, artist, album, durationMs, progressMs, isPlaying, queueItemId, addedByNickname,
                null, false);
    }
}
