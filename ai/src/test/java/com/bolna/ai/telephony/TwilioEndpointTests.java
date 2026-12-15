package com.bolna.ai.telephony;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.bolna.ai.model.Delivery;
import com.bolna.ai.service.OpenAiAudio;
import com.bolna.ai.service.ReplyService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.ai.openai.api-key=test-key",
        "spring.security.user.password=test-password",
        "bolna.twilio.enabled=true",
        "bolna.twilio.outbound.enabled=true",
        "bolna.twilio.account-sid=AC00000000000000000000000000000000",
        "bolna.twilio.outbound.from=+12025550100",
        "bolna.twilio.public-origin=https://voice.example.com",
        "bolna.twilio.auth-token=webhook-test-token",
        "bolna.twilio.greeting="
})
class TwilioEndpointTests {
    @LocalServerPort
    private int port;

    @MockitoBean
    private RealtimeTranscription transcription;

    @MockitoBean
    private ReplyService replies;

    @MockitoBean
    private OpenAiAudio audio;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void webhookReturnsTwimlOnlyForValidSignature() throws Exception {
        var form = Map.of("CallSid", "CA-test");
        var url = "https://voice.example.com" + TwilioRequests.INBOUND;
        var valid = post(TwilioRequests.INBOUND, "CallSid=CA-test", signature(url, form));

        assertThat(valid.statusCode()).isEqualTo(200);
        assertThat(valid.body()).contains("<Connect>", "wss://voice.example.com/api/twilio/media",
                "https://voice.example.com/api/twilio/status");
        assertThat(post(TwilioRequests.INBOUND, "CallSid=CA-tampered", signature(url, form)).statusCode())
                .isEqualTo(403);
    }

    @Test
    void verifiesStatusCallbackAndRequiresAuthenticationForOutboundCalls() throws Exception {
        String url = "https://voice.example.com" + TwilioRequests.STATUS;
        var form = Map.of("CallSid", "CA-test", "CallStatus", "completed");
        assertThat(post(TwilioRequests.STATUS, "CallSid=CA-test&CallStatus=completed", signature(url, form))
                .statusCode()).isEqualTo(204);
        var outbound = HttpRequest.newBuilder(local(TwilioRequests.OUTBOUND))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"to\":\"+12025550101\"}")).build();
        assertThat(client.send(outbound, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
    }

    @Test
    void verifiesWebSocketUpgradeAndReturnsSpeechForIncomingMedia() throws Exception {
        var callbacks = new AtomicReference<RealtimeTranscription.Events>();
        var connection = mock(RealtimeTranscription.Connection.class);
        var received = new CompletableFuture<String>();
        when(transcription.open(any())).thenAnswer(invocation -> {
            callbacks.set(invocation.getArgument(0));
            return connection;
        });
        when(connection.append(any())).thenAnswer(invocation -> {
            received.complete(invocation.getArgument(0));
            return true;
        });
        when(replies.stream(anyList())).thenReturn(Flux.just("Hello."));
        when(audio.synthesizePcm("Hello.", Delivery.NEUTRAL)).thenReturn(new byte[6]);
        URI media = URI.create("ws://127.0.0.1:" + port + TwilioRequests.MEDIA);
        var incoming = new LinkedBlockingQueue<String>();
        var listener = new WebSocket.Listener() {
            private final StringBuilder frame = new StringBuilder();

            @Override
            public CompletionStage<Void> onText(WebSocket socket, CharSequence text,
                    boolean last) {
                frame.append(text);
                if (last) {
                    incoming.add(frame.toString());
                    frame.setLength(0);
                }
                socket.request(1);
                return CompletableFuture.completedFuture(null);
            }
        };
        var unsigned = client.newWebSocketBuilder().buildAsync(media, listener);
        assertThatThrownBy(() -> unsigned.get(5, TimeUnit.SECONDS))
                .cause().isInstanceOfSatisfying(WebSocketHandshakeException.class,
                        failure -> assertThat(failure.getResponse().statusCode()).isEqualTo(403));

        var socket = client.newWebSocketBuilder()
                .header("X-Twilio-Signature",
                        signature("https://voice.example.com" + TwilioRequests.MEDIA, Map.of()))
                .buildAsync(media, listener).get(5, TimeUnit.SECONDS);
        try {
            socket.sendText(TwilioMediaHandlerTests.startFrame(), true).get(5, TimeUnit.SECONDS);
            verify(transcription, timeout(2_000)).open(any());
            socket.sendText("""
                    {"event":"media","streamSid":"MZ00000000000000000000000000000001",
                    "media":{"track":"inbound","payload":"/w=="}}
                    """, true).get(5, TimeUnit.SECONDS);
            assertThat(received.get(5, TimeUnit.SECONDS)).isEqualTo("/w==");
            callbacks.get().ready();
            callbacks.get().speaking("item-1");
            callbacks.get().transcript("item-1", "Hi");

            var mapper = new ObjectMapper();
            String playback = incoming.poll(5, TimeUnit.SECONDS);
            assertThat(playback).isNotNull();
            assertThat(mapper.readTree(playback).path("media").path("payload").asText()).isEqualTo("/w==");
            String mark = incoming.poll(5, TimeUnit.SECONDS);
            assertThat(mark).isNotNull();
            assertThat(mapper.readTree(mark).path("event").asText()).isEqualTo("mark");
        } finally {
            socket.abort();
        }
    }

    private HttpResponse<String> post(String path, String body, String signature) throws Exception {
        var request = HttpRequest.newBuilder(local(path)).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-Twilio-Signature", signature)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI local(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static String signature(String url, Map<String, String> form) throws Exception {
        var input = new StringBuilder(url);
        new TreeMap<>(form).forEach((key, value) -> input.append(key).append(value));
        var mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec("webhook-test-token".getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
        return Base64.getEncoder().encodeToString(mac.doFinal(input.toString().getBytes(StandardCharsets.UTF_8)));
    }
}
