package com.bolna.ai.telephony;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "bolna.twilio.enabled", havingValue = "true")
class RealtimeTranscription {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json;
    private final URI url;
    private final String apiKey;
    private final String model;

    RealtimeTranscription(ObjectMapper json, @Value("${bolna.realtime-transcription.url}") URI url,
            @Value("${spring.ai.openai.api-key}") String apiKey,
            @Value("${bolna.realtime-transcription.model}") String model) {
        if (!"wss".equals(url.getScheme()) || url.getHost() == null) {
            throw new IllegalArgumentException("Realtime transcription requires a WSS endpoint");
        }
        this.json = json;
        this.url = url;
        this.apiKey = apiKey;
        this.model = model;
    }

    interface Events {
        void ready();
        void speaking(String itemId);
        void transcript(String itemId, String transcript);
        void failed();
    }

    Connection open(Events events) {
        return new Connection(events);
    }

    final class Connection implements WebSocket.Listener, AutoCloseable {
        private final Events events;
        private final StringBuilder incoming = new StringBuilder();
        private final CompletableFuture<WebSocket> socket;
        private CompletableFuture<WebSocket> outgoing;
        private int queued;
        private boolean closed;

        private Connection(Events events) {
            this.events = events;
            String setup = encode(Map.of("type", "session.update", "session", Map.of(
                    "type", "transcription", "audio", Map.of("input", Map.of(
                            "format", Map.of("type", "audio/pcmu"),
                            "transcription", Map.of("model", model),
                            "turn_detection", Map.of("type", "server_vad", "silence_duration_ms", 500))))));
            socket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + apiKey).buildAsync(url, this);
            outgoing = socket.thenCompose(ws -> ws.sendText(setup, true));
            outgoing.whenCompleteAsync((ws, failure) -> {
                if (failure != null) {
                    events.failed();
                }
            });
        }

        synchronized boolean append(String payload) {
            if (closed || queued >= 150) {
                return false;
            }
            queued++;
            String message = encode(Map.of("type", "input_audio_buffer.append", "audio", payload));
            outgoing = outgoing.thenCompose(ws -> ws.sendText(message, true))
                    .orTimeout(4, TimeUnit.SECONDS);
            outgoing.whenCompleteAsync((ws, failure) -> {
                synchronized (this) {
                    queued--;
                }
                if (failure != null) {
                    events.failed();
                }
            });
            return true;
        }

        @Override
        public void onOpen(WebSocket socket) {
            socket.request(1);
        }

        @Override
        public CompletableFuture<Void> onText(WebSocket socket, CharSequence data, boolean last) {
            try {
                if (incoming.length() + data.length() > 64_000) {
                    throw new IOException("Oversized transcription event");
                }
                incoming.append(data);
                if (last) {
                    var event = json.readTree(incoming.toString());
                    incoming.setLength(0);
                    String itemId = event.path("item_id").asText();
                    switch (event.path("type").asText()) {
                        case "session.updated" -> events.ready();
                        case "input_audio_buffer.speech_started" -> events.speaking(itemId);
                        case "conversation.item.input_audio_transcription.completed" ->
                            events.transcript(itemId, event.path("transcript").asText());
                        case "conversation.item.input_audio_transcription.failed", "error" -> events.failed();
                        default -> { }
                    }
                }
                socket.request(1);
            } catch (IOException | RuntimeException failure) {
                events.failed();
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> onClose(WebSocket socket, int status, String reason) {
            events.failed();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket socket, Throwable error) {
            events.failed();
        }

        @Override
        public synchronized void close() {
            closed = true;
            socket.thenAccept(WebSocket::abort);
        }
    }

    private String encode(Object event) {
        try {
            return json.writeValueAsString(event);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode transcription event", failure);
        }
    }
}
