package dk.via.partay.app.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class QueueWebSocketHandlerTest {

    @Test
    void broadcastsToAllOpenSessionsAndFiltersByJoinCodeWhenPresent() throws Exception {
        QueueWebSocketHandler handler = new QueueWebSocketHandler(new ObjectMapper());
        WebSocketSession allParties = session("s1", "/ws/queue");
        WebSocketSession matchingParty = session("s2", "/ws/queue?joinCode=k7qx2m");
        WebSocketSession otherParty = session("s3", "/ws/queue?joinCode=AAAAAA");

        handler.afterConnectionEstablished(allParties);
        handler.afterConnectionEstablished(matchingParty);
        handler.afterConnectionEstablished(otherParty);
        assertEquals(3, handler.subscriberCount());

        QueueLiveNotifier notifier = new QueueLiveNotifier(handler);
        notifier.notifyQueueChanged(1L, "k7qx2m", "vote");

        verify(allParties).sendMessage(argThat((TextMessage msg) ->
                msg.getPayload().contains("\"joinCode\":\"K7QX2M\"")
                        && msg.getPayload().contains("\"reason\":\"vote\"")));
        verify(matchingParty).sendMessage(any(TextMessage.class));
        verify(otherParty, never()).sendMessage(any(TextMessage.class));

        handler.afterConnectionClosed(matchingParty, CloseStatus.NORMAL);
        assertEquals(2, handler.subscriberCount());
    }

    @Test
    void notifierResolvesRememberedJoinCodeFromPartyId() throws Exception {
        QueueWebSocketHandler handler = new QueueWebSocketHandler(new ObjectMapper());
        WebSocketSession allParties = session("s1", "/ws/queue");
        handler.afterConnectionEstablished(allParties);

        QueueLiveNotifier notifier = new QueueLiveNotifier(handler);
        notifier.rememberParty(7L, "ab12cd");
        notifier.notifyQueueChanged(7L, null, "now_playing_changed");

        verify(allParties).sendMessage(argThat((TextMessage msg) ->
                msg.getPayload().contains("\"partyId\":7")
                        && msg.getPayload().contains("\"joinCode\":\"AB12CD\"")));
    }

    @Test
    void closedSessionIsPrunedOnBroadcast() throws Exception {
        QueueWebSocketHandler handler = new QueueWebSocketHandler(new ObjectMapper());
        WebSocketSession closed = session("s1", "/ws/queue");
        handler.afterConnectionEstablished(closed);
        when(closed.isOpen()).thenReturn(false);

        handler.broadcast(new QueueUpdateMessage("queue_updated", 1L, "K7QX2M", "vote", 1L));

        verify(closed, never()).sendMessage(any());
        assertTrue(handler.subscriberCount() == 0);
    }

    private static WebSocketSession session(String id, String uri) {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.getUri()).thenReturn(URI.create("ws://localhost:8080" + uri));
        when(session.isOpen()).thenReturn(true);
        return session;
    }
}
