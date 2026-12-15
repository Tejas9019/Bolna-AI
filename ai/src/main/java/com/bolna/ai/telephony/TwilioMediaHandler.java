package com.bolna.ai.telephony;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

import com.bolna.ai.model.CallerTranscript;
import com.bolna.ai.model.Delivery;
import com.bolna.ai.service.OpenAiAudio;
import com.bolna.ai.service.ReplyService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

@Component
@ConditionalOnProperty(name = "bolna.twilio.enabled", havingValue = "true")
public class TwilioMediaHandler extends TextWebSocketHandler {
    private static final Logger LOG = LoggerFactory.getLogger(TwilioMediaHandler.class);
    private static final int MAX_HISTORY_MESSAGES = 24;
    private static final int MAX_MEDIA_PAYLOAD = 4096;

    private final Map<String, Call> calls = new ConcurrentHashMap<>();
    private final ObjectMapper json;
    private final RealtimeTranscription transcription;
    private final ReplyService replies;
    private final OpenAiAudio audio;
    private final Semaphore capacity;
    private final Scheduler speechWorkers;
    private final String greeting;

    TwilioMediaHandler(ObjectMapper json, RealtimeTranscription transcription, ReplyService replies,
            OpenAiAudio audio, @Value("${bolna.twilio.max-concurrent-calls}") int maxCalls,
            @Value("${bolna.twilio.greeting}") String greeting) {
        if (maxCalls < 1 || greeting.length() > 240) {
            throw new IllegalArgumentException("Invalid Twilio call limit or greeting");
        }
        this.json = json;
        this.transcription = transcription;
        this.replies = replies;
        this.audio = audio;
        this.capacity = new Semaphore(maxCalls);
        this.speechWorkers = Schedulers.newBoundedElastic(maxCalls, 4, "phone-speech");
        this.greeting = greeting.strip();
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession socket) throws IOException {
        if (!capacity.tryAcquire()) {
            socket.close(CloseStatus.SERVICE_OVERLOAD);
            return;
        }
        socket.setTextMessageSizeLimit(16_384);
        var call = new Call(socket);
        calls.put(socket.getId(), call);
        call.scheduleTimeouts();
    }

    @Override
    protected void handleTextMessage(WebSocketSession socket, TextMessage message) {
        Call call = calls.get(socket.getId());
        if (call != null) {
            try {
                call.receive(json.readTree(message.getPayload()));
            } catch (IOException | RuntimeException failure) {
                call.close(CloseStatus.BAD_DATA);
            }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) {
        Call call = calls.get(socket.getId());
        if (call != null) {
            call.close(status);
        }
    }

    @Override
    public void handleTransportError(WebSocketSession socket, Throwable error) {
        Call call = calls.get(socket.getId());
        if (call != null) {
            call.close(CloseStatus.SERVER_ERROR);
        }
    }

    @PreDestroy
    void shutdown() {
        calls.values().forEach(call -> call.close(CloseStatus.GOING_AWAY));
        speechWorkers.dispose();
    }

    private final class Call implements RealtimeTranscription.Events {
        private final WebSocketSession socket;
        private final List<Message> history = new ArrayList<>();
        private final Map<String, String> pendingPlayback = new HashMap<>();
        private RealtimeTranscription.Connection asr;
        private Disposable response;
        private Disposable setupTimeout;
        private Disposable callTimeout;
        private String streamSid;
        private String callerItem;
        private long generation;
        private long markId;
        private boolean ready;
        private boolean closed;

        private Call(WebSocketSession socket) {
            this.socket = socket;
        }

        synchronized void scheduleTimeouts() {
            if (closed) {
                return;
            }
            setupTimeout = Mono.delay(Duration.ofSeconds(10)).subscribe(ignored -> setupExpired());
            callTimeout = Mono.delay(Duration.ofMinutes(30)).subscribe(ignored -> close(CloseStatus.NORMAL));
        }

        private synchronized void setupExpired() {
            if (!ready) {
                close(CloseStatus.POLICY_VIOLATION);
            }
        }

        synchronized void receive(JsonNode frame) throws IOException {
            if (closed) {
                return;
            }
            String event = frame.path("event").asText();
            LOG.trace("Twilio WebSocket event type={} stream={}", event, streamSid);
            switch (event) {
                case "start" -> start(frame.path("start"));
                case "media", "mark", "stop" -> {
                    if (streamSid == null || !streamSid.equals(frame.path("streamSid").asText())) {
                        close(CloseStatus.BAD_DATA);
                        return;
                    }
                    switch (event) {
                        case "media" -> appendAudio(frame.path("media"));
                        case "mark" -> played(frame.path("mark").path("name").asText());
                        case "stop" -> close(CloseStatus.NORMAL);
                        default -> throw new IllegalStateException();
                    }
                }
                default -> { }
            }
        }

        private void start(JsonNode start) {
            String sid = start.path("streamSid").asText();
            JsonNode format = start.path("mediaFormat");
            if (streamSid != null || !sid.matches("MZ[0-9a-fA-F]{32}")
                    || !"audio/x-mulaw".equals(format.path("encoding").asText())
                    || format.path("sampleRate").asInt() != 8_000 || format.path("channels").asInt() != 1) {
                close(CloseStatus.BAD_DATA);
                return;
            }
            streamSid = sid;
            asr = transcription.open(this);
            LOG.info("Twilio media stream opened stream={}", streamSid);
        }

        private void appendAudio(JsonNode media) {
            String payload = media.path("payload").asText();
            if (!"inbound".equals(media.path("track").asText()) || payload.isEmpty()
                    || payload.length() > MAX_MEDIA_PAYLOAD) {
                close(CloseStatus.BAD_DATA);
                return;
            }
            Base64.getDecoder().decode(payload);
            if (!asr.append(payload)) {
                close(CloseStatus.SERVICE_OVERLOAD);
            }
        }

        @Override
        public synchronized void ready() {
            if (closed || ready) {
                return;
            }
            ready = true;
            if (setupTimeout != null) {
                setupTimeout.dispose();
            }
            if (callerItem == null && !greeting.isEmpty()) {
                respond(Flux.just(greeting), Delivery.NEUTRAL);
            }
        }

        @Override
        public synchronized void speaking(String itemId) {
            if (closed || itemId.isBlank()) {
                return;
            }
            callerItem = itemId;
            interrupt(true);
        }

        @Override
        public synchronized void transcript(String itemId, String text) {
            if (closed || !itemId.equals(callerItem) || text.isBlank()) {
                return;
            }
            callerItem = null;
            if (text.length() > CallerTranscript.MAX_LENGTH) {
                text = text.substring(0, CallerTranscript.MAX_LENGTH);
            }
            addHistory(new UserMessage(text));
            var segments = new SpeechSegments();
            Flux<String> speech = replies.stream(List.copyOf(history)).timeout(Duration.ofSeconds(15)).take(1_000)
                    .concatMapIterable(segments::append)
                    .concatWith(Flux.defer(() -> Flux.just(segments.finish())))
                    .filter(segment -> !segment.isBlank() && segment.length() <= 1_000)
                    .take(12);
            respond(speech, Delivery.detect(text));
        }

        private void respond(Flux<String> segments, Delivery delivery) {
            long turn = ++generation;
            response = segments.index()
                    .concatMap(segment -> Mono.fromCallable(() -> PhoneAudio.mulaw(
                                    audio.synthesizePcm(segment.getT2(), delivery),
                                    segment.getT1() == 0 ? delivery.leadingPauseMs() : 0))
                            .subscribeOn(speechWorkers)
                            .timeout(Duration.ofSeconds(20))
                            .doOnNext(bytes -> play(turn, segment.getT2(), bytes)), 1)
                    .subscribeOn(speechWorkers)
                    .subscribe(ignored -> { }, failure -> responseFailed(turn));
        }

        private synchronized void play(long turn, String text, byte[] audioBytes) {
            if (closed || generation != turn || audioBytes.length == 0) {
                return;
            }
            if (audioBytes.length > 240_000 || pendingPlayback.size() >= 12) {
                close(CloseStatus.SERVICE_OVERLOAD);
                return;
            }
            String name = Long.toString(++markId);
            pendingPlayback.put(name, text);
            try {
                send("media", Map.of("media", Map.of("payload", Base64.getEncoder().encodeToString(audioBytes))));
                send("mark", Map.of("mark", Map.of("name", name)));
            } catch (IOException failure) {
                close(CloseStatus.SERVER_ERROR);
            }
        }

        private void played(String mark) {
            String text = pendingPlayback.remove(mark);
            if (text == null) {
                return;
            }
            if (!history.isEmpty() && history.getLast() instanceof AssistantMessage prior) {
                history.set(history.size() - 1, new AssistantMessage(prior.getText() + " " + text));
            } else {
                addHistory(new AssistantMessage(text));
            }
        }

        private void addHistory(Message message) {
            history.add(message);
            if (history.size() > MAX_HISTORY_MESSAGES) {
                history.removeFirst();
            }
        }

        private void interrupt(boolean clearAudio) {
            generation++;
            if (response != null) {
                response.dispose();
                response = null;
            }
            boolean hasPlayback = !pendingPlayback.isEmpty();
            pendingPlayback.clear();
            if (clearAudio && hasPlayback) {
                try {
                    send("clear", Map.of());
                } catch (IOException failure) {
                    close(CloseStatus.SERVER_ERROR);
                }
            }
        }

        private synchronized void responseFailed(long turn) {
            if (!closed && generation == turn) {
                LOG.warn("Voice response failed stream={}", streamSid);
                close(CloseStatus.SERVER_ERROR);
            }
        }

        private void send(String event, Map<String, Object> fields) throws IOException {
            Map<String, Object> frame = new HashMap<>(fields);
            frame.put("event", event);
            frame.put("streamSid", streamSid);
            socket.sendMessage(new TextMessage(json.writeValueAsString(frame)));
        }

        @Override
        public void failed() {
            close(CloseStatus.SERVER_ERROR);
        }

        synchronized void close(CloseStatus status) {
            if (closed) {
                return;
            }
            closed = true;
            calls.remove(socket.getId(), this);
            interrupt(false);
            if (setupTimeout != null) {
                setupTimeout.dispose();
            }
            if (callTimeout != null) {
                callTimeout.dispose();
            }
            if (asr != null) {
                asr.close();
            }
            try {
                socket.close(status);
            } catch (IOException failure) {
                LOG.debug("Twilio socket close failed stream={}", streamSid);
            } finally {
                capacity.release();
            }
            LOG.info("Twilio media stream closed stream={} code={}", streamSid, status.getCode());
        }
    }
}
