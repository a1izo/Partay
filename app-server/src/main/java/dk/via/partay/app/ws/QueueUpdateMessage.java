package dk.via.partay.app.ws;

/**
 * Payload broadcast over WebSocket to Blazor when a party's queue or now-playing state changes.
 */
public record QueueUpdateMessage(String type, long partyId, String joinCode, String reason, long timestampMs) {
}
