package dk.via.partay.app.web.dto;

/** US12 (Figma Host 5): true keeps the Spotify playlist on the host's account, false removes it. */
public record EndPartyRequest(boolean keepPlaylist) {
}
