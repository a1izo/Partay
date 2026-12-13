package dk.via.partay.app.web.dto;

public record JoinPartyResponse(String guestId, String nickname, String role, long partyId, String joinCode,
                                boolean anonymous) {

    public JoinPartyResponse(String guestId, String nickname, String role, long partyId, String joinCode) {
        this(guestId, nickname, role, partyId, joinCode, false);
    }
}
