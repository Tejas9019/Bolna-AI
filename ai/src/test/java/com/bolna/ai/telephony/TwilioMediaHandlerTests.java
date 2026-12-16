package com.bolna.ai.telephony;

import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.bolna.ai.model.Delivery;
import com.bolna.ai.repository.VoiceTranscriptRepository;
import com.bolna.ai.service.OpenAiAudio;
import com.bolna.ai.service.ReplyService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TwilioMediaHandlerTests {
    private static final String SID = "MZ00000000000000000000000000000001";
    private static final String CALL = "CA00000000000000000000000000000001";

    @Test
    void interruptionClearsUnplayedAudioAndKeepsAcknowledgedWordsInHistory() throws Exception {
        var json = new ObjectMapper();
        var replies = mock(ReplyService.class);
        var audio = mock(OpenAiAudio.class);
        var asr = mock(RealtimeTranscription.class);
        var connection = mock(RealtimeTranscription.Connection.class);
        var events = new AtomicReference<RealtimeTranscription.Events>();
        when(asr.open(any())).thenAnswer(invocation -> {
            events.set(invocation.getArgument(0));
            return connection;
        });
        when(connection.append("/w==")).thenReturn(true);
        when(audio.synthesizePcm(anyString(), any(Delivery.class))).thenReturn(new byte[6]);
        var nextContext = new AtomicReference<List<Message>>();
        when(replies.stream(anyList())).thenAnswer(invocation -> {
            List<Message> history = invocation.getArgument(0);
            if (history.size() > 1) {
                nextContext.set(history);
                return Flux.empty();
            }
            return Flux.just("First sent", "ence. Sec", "ond sentence.");
        });
        var socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn("test-socket");
        var output = new LinkedBlockingQueue<JsonNode>();
        doAnswer(invocation -> {
            TextMessage frame = invocation.getArgument(0);
            output.add(json.readTree(frame.getPayload()));
            return null;
        }).when(socket).sendMessage(any());

        var handler = new TwilioMediaHandler(json, asr, replies, audio, 1, "");
        var transcripts = mock(VoiceTranscriptRepository.class);
        handler.configureTranscriptArchive(transcripts);
        try {
            handler.afterConnectionEstablished(socket);
            handler.handleTextMessage(socket, new TextMessage(startFrame()));
            handler.handleTextMessage(socket, new TextMessage("""
                    {"event":"media","streamSid":"%s","media":{"track":"inbound","payload":"/w=="}}
                    """.formatted(SID)));
            verify(connection).append("/w==");

            events.get().ready();
            events.get().speaking("first");
            events.get().transcript("first", "Hello.");
            assertThat(next(output, "media").path("media").path("payload").asText()).isEqualTo("/w==");
            String first = next(output, "mark").path("mark").path("name").asText();
            next(output, "media");
            String second = next(output, "mark").path("mark").path("name").asText();

            handler.handleTextMessage(socket, new TextMessage(mark(first)));
            events.get().speaking("second");
            next(output, "clear");
            handler.handleTextMessage(socket, new TextMessage(mark(second)));
            events.get().transcript("second", "Wait.");

            assertThat(nextContext.get()).extracting(Message::getText)
                    .containsExactly("Hello.", "First sentence.", "Wait.");
            verify(transcripts).open(CALL);
            verify(transcripts).append(CALL, "caller", "Hello.");
            verify(transcripts).append(CALL, "assistant", "First sentence.");
            verify(transcripts, org.mockito.Mockito.never()).append(CALL, "assistant", "Second sentence.");
        } finally {
            handler.shutdown();
        }
        verify(connection).close();
    }

    @Test
    void calmPhoneAudioAddsExactlySixHundredMillisecondsOfMulawSilence() {
        assertThat(PhoneAudio.mulaw(new byte[6], 600)).hasSize(4801).containsOnly((byte) 0xff);
    }

    static String startFrame() {
        return """
                {"event":"start","start":{"streamSid":"%s","callSid":"%s",
                 "mediaFormat":{"encoding":"audio/x-mulaw","sampleRate":8000,"channels":1}}}
                """.formatted(SID, CALL);
    }

    private static JsonNode next(LinkedBlockingQueue<JsonNode> output, String event) throws InterruptedException {
        var frame = output.poll(5, TimeUnit.SECONDS);
        assertThat(frame).as(event).isNotNull();
        assertThat(frame.path("event").asText()).isEqualTo(event);
        return frame;
    }

    private static String mark(String name) {
        return """
                {"event":"mark","streamSid":"%s","mark":{"name":"%s"}}
                """.formatted(SID, name);
    }
}
