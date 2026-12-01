package dk.via.partay.app.web.dto;

import java.util.List;

/** @param nowPlaying the song that plays now from the party playlist, or null. It is not in {@code items}. */
public record QueueResponse(String joinCode, String partyName, List<QueueEntryResponse> items,
                            NowPlayingResponse nowPlaying) {
}
