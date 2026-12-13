package dk.via.partay.data.entity;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "party")
public class PartyEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "join_code", nullable = false, length = 6)
    private String joinCode;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Embedded
    private PartyRules rules;

    /** US12: when the host ended the party. Null while it runs. */
    @Column(name = "ended_at")
    private Instant endedAt;

    protected PartyEntity() {
    }

    public PartyEntity(String joinCode, String name, Instant createdAt, PartyRules rules) {
        this.joinCode = joinCode;
        this.name = name;
        this.createdAt = createdAt;
        this.rules = rules;
    }

    public Long getId() { return id; }
    public String getJoinCode() { return joinCode; }
    public String getName() { return name; }
    public Instant getCreatedAt() { return createdAt; }
    public PartyRules getRules() { return rules; }
    public Instant getEndedAt() { return endedAt; }

    /** Sets the end time once. A second call keeps the first time. */
    public void end(Instant at) {
        if (endedAt == null) {
            endedAt = at;
        }
    }
}
