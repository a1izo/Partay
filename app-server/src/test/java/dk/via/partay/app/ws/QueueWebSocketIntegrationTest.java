package dk.via.partay.app.ws;

import dk.via.partay.app.grpc.DataClient;
import dk.via.partay.app.model.GuestView;
import dk.via.partay.app.model.PartyView;
import dk.via.partay.app.model.QueueItemView;
import dk.via.partay.app.model.VoteView;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spotify.mode=mock",
                "partay.playback.poll-interval-ms=60000"
        }
)
class QueueWebSocketIntegrationTest {

    private static final String JOIN_CODE = "K7QX2M";
    private static final String GUEST_ID = "9a7e0000-0000-0000-0000-000000000001";
    private static final String TRACK_ID = "0VjIjW4GlUZAMYd2vXMi3b";

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate rest;

    @MockitoBean
    private DataClient data;

    @Test
    void votingBroadcastsQueueUpdateOverWebSocketInUnderOneSecond() throws Exception {
        PartyView party = new PartyView(1L, JOIN_CODE, "Friday pre-drinks", Instant.now());
        GuestView guest = new GuestView(GUEST_ID, 1L, "Sofia", "GUEST", Instant.now());
        QueueItemView item = new QueueItemView(3L, 1L, TRACK_ID, "Blinding Lights", "The Weeknd",
                "After Hours", 200040, GUEST_ID, "Sofia", Instant.now(), "QUEUED");

        when(data.getPartyByJoinCode(JOIN_CODE)).thenReturn(party);
        when(data.getGuest(GUEST_ID)).thenReturn(guest);
        when(data.listQueueItems(1L)).thenReturn(List.of(item));
        when(data.listVotes(1L)).thenReturn(List.of(new VoteView(3L, GUEST_ID, 1, Instant.now())));

        // Warm up DispatcherServlet, Jackson, and caches before measuring live update latency.
        assertEquals(HttpStatus.OK, rest.getForEntity("/api/parties/" + JOIN_CODE + "/queue", String.class).getStatusCode());

        CompletableFuture<String> received = new CompletableFuture<>();
        WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(URI.create("ws://localhost:" + port + "/ws/queue"), new WebSocket.Listener() {
                    private final StringBuilder buffer = new StringBuilder();

                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        buffer.append(data);
                        if (last) {
                            received.complete(buffer.toString());
                            buffer.setLength(0);
                        }
                        webSocket.request(1);
                        return null;
                    }
                }).get(5, TimeUnit.SECONDS);

        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("X-Guest-Id", GUEST_ID);

            long startNanos = System.nanoTime();
            ResponseEntity<String> response = rest.exchange(
                    "/api/parties/" + JOIN_CODE + "/queue/3/vote",
                    HttpMethod.PUT,
                    new HttpEntity<>("{\"value\":1}", headers),
                    String.class);
            assertEquals(HttpStatus.OK, response.getStatusCode());

            String payload = received.get(1, TimeUnit.SECONDS);
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            assertTrue(payload.contains("\"joinCode\":\"K7QX2M\""), payload);
            assertTrue(payload.contains("\"reason\":\"vote\""), payload);
            assertTrue(elapsedMs < 1000, "Expected WebSocket update in < 1000 ms, took " + elapsedMs + " ms");
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        }
    }
}
