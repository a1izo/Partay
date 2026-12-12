package dk.via.partay.app.config;

import dk.via.partay.app.ws.QueueWebSocketHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/** Exposes the App Server WebSocket endpoint (/ws/queue) for live updates to Blazor. */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final QueueWebSocketHandler queueHandler;
    private final String[] allowedOrigins;

    public WebSocketConfig(QueueWebSocketHandler queueHandler,
                           @Value("${partay.cors.allowed-origins}") String[] allowedOrigins) {
        this.queueHandler = queueHandler;
        this.allowedOrigins = allowedOrigins;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(queueHandler, "/ws/queue")
                .setAllowedOriginPatterns(allowedOrigins);
    }
}
