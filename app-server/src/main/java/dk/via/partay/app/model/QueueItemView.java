package dk.via.partay.app.model;

import java.time.Instant;
import java.util.List;

/**
 * @param status            QUEUED, PLAYING, PLAYED or REMOVED. An empty status counts as QUEUED.
 * @param addedByAnonymous  US9: the guest who added the song hides their name from the other guests
 */
public record QueueItemView(long id, long partyId, String spotifyTrackId, String title, String artist, String album,
                            int durationMs, String addedByGuestId, String addedByNickname, Instant addedAt,
                            String status, boolean addedByAnonymous) {

    /** A song added by a guest who shows their nickname. */
    public QueueItemView(long id, long partyId, String spotifyTrackId, String title, String artist, String album,
                         int durationMs, String addedByGuestId, String addedByNickname, Instant addedAt,
                         String status) {
        this(id, partyId, spotifyTrackId, title, artist, album, durationMs, addedByGuestId, addedByNickname, addedAt,
                status, false);
    }

    public static final String QUEUED = "QUEUED";
    public static final String PLAYING = "PLAYING";
    public static final String PLAYED = "PLAYED";
    public static final String REMOVED = "REMOVED";

    public QueueItemView {
        if (status == null || status.isBlank()) {
            status = QUEUED;
        }
    }

    /**
     * The one place for the rule "which songs are in the ranked queue and in the wanted playlist order":
     * only QUEUED songs. REMOVED, PLAYING and PLAYED songs are left out.
     */
    public static List<QueueItemView> queued(List<QueueItemView> items) {
        return items.stream().filter(i -> QUEUED.equals(i.status())).toList();
    }
}
