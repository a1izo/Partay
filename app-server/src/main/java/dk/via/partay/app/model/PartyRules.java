package dk.via.partay.app.model;

/**
 * The rules of a party, as in the domain model: an optional theme label, the explicit filter, the most
 * songs one guest has in the queue at a time (3 by default) and whether the queue is locked.
 */
public record PartyRules(String theme, boolean explicitFilter, int songLimitPerGuest, boolean queueLocked) {

    public static final int DEFAULT_SONG_LIMIT = 3;
    public static final int MAX_SONG_LIMIT = 10;
    public static final int MAX_THEME_LENGTH = 50;

    public static PartyRules defaults() {
        return new PartyRules(null, false, DEFAULT_SONG_LIMIT, false);
    }
}
