package dk.via.partay.data.entity;

import jakarta.persistence.*;

@Entity
@Table(name = "host_spotify")
public class HostSpotifyEntity {

    @Id
    @Column(name = "party_id")
    private long partyId;

    @Column(name = "spotify_user_id", nullable = false, length = 64)
    private String spotifyUserId;

    protected HostSpotifyEntity() {
    }

    public HostSpotifyEntity(long partyId, String spotifyUserId) {
        this.partyId = partyId;
        this.spotifyUserId = spotifyUserId;
    }

    public long getPartyId() { return partyId; }
    public String getSpotifyUserId() { return spotifyUserId; }
}
