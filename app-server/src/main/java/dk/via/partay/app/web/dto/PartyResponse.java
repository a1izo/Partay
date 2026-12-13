package dk.via.partay.app.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import dk.via.partay.app.model.PartyRules;

import java.time.Instant;

/**
 * {@code host} is only set in the response to creating a party. {@code playlistId} and {@code playlistUrl}
 * are only set when the party was created with a host session and Spotify made the playlist.
 * {@code endedAt} is only set after the host ended the party (US12).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PartyResponse(long partyId, String joinCode, String name, Instant createdAt, GuestSummary host,
                            String playlistId, String playlistUrl, PartyRules rules, Instant endedAt) {

    public PartyResponse(long partyId, String joinCode, String name, Instant createdAt, GuestSummary host,
                         String playlistId, String playlistUrl, PartyRules rules) {
        this(partyId, joinCode, name, createdAt, host, playlistId, playlistUrl, rules, null);
    }

    public PartyResponse(long partyId, String joinCode, String name, Instant createdAt, GuestSummary host,
                         String playlistId, String playlistUrl) {
        this(partyId, joinCode, name, createdAt, host, playlistId, playlistUrl, null, null);
    }

    public PartyResponse(long partyId, String joinCode, String name, Instant createdAt, GuestSummary host) {
        this(partyId, joinCode, name, createdAt, host, null, null, null, null);
    }

    /** True after the host ended the party. */
    public boolean ended() {
        return endedAt != null;
    }
}
