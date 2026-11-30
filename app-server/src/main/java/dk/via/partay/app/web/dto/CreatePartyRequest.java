package dk.via.partay.app.web.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * {@code theme}, {@code explicitFilter} and {@code songLimitPerGuest} are optional. Missing values get the
 * defaults: no theme, no filter, 3 songs per guest. The host's Spotify user comes from the X-Host-Session
 * header, never from the body.
 */
public record CreatePartyRequest(@NotBlank String name, @NotBlank String hostNickname, String theme,
                                 Boolean explicitFilter, Integer songLimitPerGuest) {

    public CreatePartyRequest(String name, String hostNickname) {
        this(name, hostNickname, null, null, null);
    }
}
