package dk.via.partay.app.model;

import java.time.Instant;

/**
 * @param role      HOST or GUEST
 * @param anonymous US9: other guests see "Anonymous guest" instead of the nickname. The host still sees it.
 */
public record GuestView(String id, long partyId, String nickname, String role, Instant joinedAt, boolean anonymous) {

    /** A guest who shows their nickname. */
    public GuestView(String id, long partyId, String nickname, String role, Instant joinedAt) {
        this(id, partyId, nickname, role, joinedAt, false);
    }
}
