package dk.via.partay.app.web.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The song that plays now in the host's Spotify app.
 *
 * @param queueItemId     null when the song is not in the queue
 * @param addedByNickname null when the song is not in the queue
 * @param albumArtUrl     the album cover, null when Spotify has none
 */
public record NowPlayingResponse(String spotifyTrackId, String title, String artist, String album, int durationMs,
                                 long progressMs, @JsonProperty("isPlaying") boolean isPlaying, Long queueItemId,
                                 String addedByNickname, String albumArtUrl) {
}
