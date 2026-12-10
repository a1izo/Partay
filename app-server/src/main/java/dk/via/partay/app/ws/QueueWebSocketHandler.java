package dk.via.partay.app.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * WebSocket broadcast handler for live queue updates ({@code /ws/queue}).
 * Clients may connect without a filter to receive all party updates (used by Blazor Server),
 * or pass {@code ?joinCode=CODE} to receive updates for one party only.
 */
@Component
public class QueueWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(QueueWebSocketHandler.class);
    private static final int SEND_TIME_LIMIT_MS = 2000;
    private static final int BUFFER_SIZE_LIMIT_BYTES = 64 * 1024;

    private record Subscriber(WebSocketSession session, String joinCodeFilter) {
    }

    private final Map<String, Subscriber> subscribers = new ConcurrentHashMap<>();
    private final ObjectMapper mapper;

    public QueueWebSocketHandler(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        String filter = extractJoinCode(session.getUri());
        WebSocketSession safeSession = new ConcurrentWebSocketSessionDecorator(
                session, SEND_TIME_LIMIT_MS, BUFFER_SIZE_LIMIT_BYTES);
        subscribers.put(session.getId(), new Subscriber(safeSession, filter));
        log.info("[T2] WebSocket connected: {} (joinCode={})", session.getId(), filter == null ? "*" : filter);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        subscribers.remove(session.getId());
        log.info("[T2] WebSocket disconnected: {} ({})", session.getId(), status);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        subscribers.remove(session.getId());
        log.warn("[T2] WebSocket transport error for {}: {}", session.getId(), exception.getMessage());
    }

    public void broadcast(QueueUpdateMessage update) {
        if (subscribers.isEmpty()) {
            return;
        }
        String payload;
        try {
            payload = mapper.writeValueAsString(update);
        } catch (IOException e) {
            log.warn("[T2] could not serialize queue update: {}", e.getMessage());
            return;
        }
        TextMessage message = new TextMessage(payload);
        for (Map.Entry<String, Subscriber> entry : subscribers.entrySet()) {
            Subscriber sub = entry.getValue();
            if (sub.joinCodeFilter() != null && update.joinCode() != null
                    && !sub.joinCodeFilter().equalsIgnoreCase(update.joinCode())) {
                continue;
            }
            if (!sub.session().isOpen()) {
                subscribers.remove(entry.getKey());
                continue;
            }
            try {
                sub.session().sendMessage(message);
            } catch (Exception e) {
                log.warn("[T2] WebSocket send to {} failed: {}", entry.getKey(), e.getMessage());
                subscribers.remove(entry.getKey());
            }
        }
    }

    int subscriberCount() {
        return subscribers.size();
    }

    private static String extractJoinCode(URI uri) {
        if (uri == null || uri.getRawQuery() == null) {
            return null;
        }
        for (String param : uri.getRawQuery().split("&")) {
            int eq = param.indexOf('=');
            if (eq > 0 && "joinCode".equals(param.substring(0, eq))) {
                String value = URLDecoder.decode(param.substring(eq + 1), StandardCharsets.UTF_8).trim();
                return value.isEmpty() ? null : value.toUpperCase(Locale.ROOT);
            }
        }
        return null;
    }
}
