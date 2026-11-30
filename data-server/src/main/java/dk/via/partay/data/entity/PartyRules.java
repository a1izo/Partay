package dk.via.partay.data.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

/**
 * The rules of a party, as in the domain model: an optional theme label, the explicit filter, the most songs
 * one guest has in the queue at a time (3 by default) and whether the queue is locked.
 */
@Embeddable
public class PartyRules {

    public static final int DEFAULT_SONG_LIMIT = 3;

    @Column(name = "theme", length = 50)
    private String theme;

    @Column(name = "explicit_filter", nullable = false)
    private boolean explicitFilter;

    @Column(name = "song_limit_per_guest", nullable = false)
    private int songLimitPerGuest;

    @Column(name = "queue_locked", nullable = false)
    private boolean queueLocked;

    protected PartyRules() {
    }

    public PartyRules(String theme, boolean explicitFilter, int songLimitPerGuest, boolean queueLocked) {
        this.theme = theme == null || theme.isBlank() ? null : theme;
        this.explicitFilter = explicitFilter;
        this.songLimitPerGuest = songLimitPerGuest;
        this.queueLocked = queueLocked;
    }

    public static PartyRules defaults() {
        return new PartyRules(null, false, DEFAULT_SONG_LIMIT, false);
    }

    public String getTheme() { return theme; }
    public boolean isExplicitFilter() { return explicitFilter; }
    public int getSongLimitPerGuest() { return songLimitPerGuest; }
    public boolean isQueueLocked() { return queueLocked; }
}
