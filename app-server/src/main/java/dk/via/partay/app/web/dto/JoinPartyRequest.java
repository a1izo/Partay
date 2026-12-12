package dk.via.partay.app.web.dto;

import jakarta.validation.constraints.NotBlank;

/** @param anonymous US9: optional, true hides the nickname from the other guests */
public record JoinPartyRequest(@NotBlank String nickname, Boolean anonymous) {

    public JoinPartyRequest(String nickname) {
        this(nickname, null);
    }

    public boolean isAnonymous() {
        return Boolean.TRUE.equals(anonymous);
    }
}
