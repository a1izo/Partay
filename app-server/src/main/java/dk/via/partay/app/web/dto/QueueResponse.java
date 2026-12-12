package dk.via.partay.app.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * @param nowPlaying the song that plays now from the party playlist, or null. It is not in {@code items}.
 * @param songLimit  the most songs one guest may have in the queue at a time (the party rule). Left out when the
 *                   answer is not for a guest.
 * @param songsLeft  how many songs this guest can still add. Left out without a valid X-Guest-Id.
 * @param ended      US12: true after the host ended the party. Left out while it runs.
 */
public record QueueResponse(String joinCode, String partyName, List<QueueEntryResponse> items,
                            NowPlayingResponse nowPlaying,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Integer songLimit,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Integer songsLeft,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean ended) {

    public QueueResponse(String joinCode, String partyName, List<QueueEntryResponse> items,
                         NowPlayingResponse nowPlaying, Integer songLimit, Integer songsLeft) {
        this(joinCode, partyName, items, nowPlaying, songLimit, songsLeft, null);
    }

    public QueueResponse(String joinCode, String partyName, List<QueueEntryResponse> items,
                         NowPlayingResponse nowPlaying) {
        this(joinCode, partyName, items, nowPlaying, null, null, null);
    }
}
