package dk.via.partay.app.spotify;

/**
 * Track data as Spotify returns it. {@code previewImageUrl} is an album image that is sharp on a phone (300 px when
 * Spotify has it), or null. {@code explicit} is Spotify's explicit flag, false when Spotify does not send one.
 */
public record TrackInfo(String spotifyTrackId, String title, String artist, String album, int durationMs,
                        String previewImageUrl, boolean explicit) {

    /** A track that is not explicit. */
    public TrackInfo(String spotifyTrackId, String title, String artist, String album, int durationMs,
                     String previewImageUrl) {
        this(spotifyTrackId, title, artist, album, durationMs, previewImageUrl, false);
    }
}
