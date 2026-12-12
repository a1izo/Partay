package dk.via.partay.app.model;

import java.time.Instant;

/** @param endedAt US12: when the host ended the party, null while it runs */
public record PartyView(long id, String joinCode, String name, Instant createdAt, PartyRules rules, Instant endedAt) {

    /** A party that runs, with the default rules. */
    public PartyView(long id, String joinCode, String name, Instant createdAt) {
        this(id, joinCode, name, createdAt, PartyRules.defaults());
    }

    /** A party that runs. */
    public PartyView(long id, String joinCode, String name, Instant createdAt, PartyRules rules) {
        this(id, joinCode, name, createdAt, rules, null);
    }

    public boolean ended() {
        return endedAt != null;
    }
}
