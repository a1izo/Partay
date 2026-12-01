package dk.via.partay.app.model;

import java.time.Instant;

/** @param status QUEUED, PLAYING, PLAYED or REMOVED. An empty status counts as QUEUED. */
public record QueueItemView(long id, long partyId, String spotifyTrackId, String title, String artist, String album,
                            int durationMs, String addedByGuestId, String addedByNickname, Instant addedAt,
                            String status) {

    public static final String QUEUED = "QUEUED";
    public static final String PLAYING = "PLAYING";
    public static final String PLAYED = "PLAYED";
    public static final String REMOVED = "REMOVED";

    public QueueItemView {
        if (status == null || status.isBlank()) {
            status = QUEUED;
        }
    }
}
