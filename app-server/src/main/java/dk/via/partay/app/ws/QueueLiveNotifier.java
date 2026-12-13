package dk.via.partay.app.ws;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Publishes queue and playback change notifications to connected WebSocket clients (Blazor Server).
 * Keeps a {@code partyId -> joinCode} index so callers that only know {@code partyId} (like the
 * playback poller) still include the party's join code in the broadcast.
 */
@Component
public class QueueLiveNotifier {

    public static final QueueLiveNotifier NOOP = new QueueLiveNotifier();

    private final QueueWebSocketHandler handler;
    private final ConcurrentHashMap<Long, String> joinCodesByPartyId = new ConcurrentHashMap<>();

    @Autowired
    public QueueLiveNotifier(QueueWebSocketHandler handler) {
        this.handler = handler;
    }

    private QueueLiveNotifier() {
        this.handler = null;
    }

    public void rememberParty(long partyId, String joinCode) {
        if (partyId > 0 && joinCode != null && !joinCode.isBlank()) {
            joinCodesByPartyId.put(partyId, joinCode.trim().toUpperCase(Locale.ROOT));
        }
    }

    public void notifyQueueChanged(long partyId, String joinCode, String reason) {
        if (handler == null) {
            return;
        }
        String resolvedCode = resolveJoinCode(partyId, joinCode);
        handler.broadcast(new QueueUpdateMessage(
                "queue_updated", partyId, resolvedCode, reason, System.currentTimeMillis()));
    }

    private String resolveJoinCode(long partyId, String joinCode) {
        if (joinCode != null && !joinCode.isBlank()) {
            String normalized = joinCode.trim().toUpperCase(Locale.ROOT);
            rememberParty(partyId, normalized);
            return normalized;
        }
        return joinCodesByPartyId.getOrDefault(partyId, "");
    }
}
