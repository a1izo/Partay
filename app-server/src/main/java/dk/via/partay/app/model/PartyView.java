package dk.via.partay.app.model;

import java.time.Instant;

public record PartyView(long id, String joinCode, String name, Instant createdAt, PartyRules rules) {

    /** A party with the default rules. */
    public PartyView(long id, String joinCode, String name, Instant createdAt) {
        this(id, joinCode, name, createdAt, PartyRules.defaults());
    }
}
