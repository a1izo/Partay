package dk.via.partay.app.web.dto;

/** @param explicit Spotify's explicit flag. A party with the explicit filter refuses these songs. */
public record TrackResponse(String spotifyTrackId, String title, String artist, String album, int durationMs,
                            String imageUrl, boolean explicit) {
}
