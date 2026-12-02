package dk.via.partay.app.spotify;

/** Track data as Spotify returns it. {@code previewImageUrl} is an album image that is sharp on a phone (300 px when Spotify has it), or null. */
public record TrackInfo(String spotifyTrackId, String title, String artist, String album, int durationMs,
                        String previewImageUrl) {
}
