package com.bolna.ai.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.sound.sampled.AudioSystem;

import com.bolna.ai.model.CallerTranscript;
import com.bolna.ai.model.Delivery;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VoiceTurnTests {
    private final ReplyService replies = mock(ReplyService.class);
    private final OpenAiAudio audio = mock(OpenAiAudio.class);
    private final VoiceTurnService turns = new VoiceTurnService(replies, audio);

    @Test
    void deliverySignalsMatchTheExperiment() {
        assertThat(Delivery.detect("I lost my job. I can\u2019t pay. Make it quick.")).isEqualTo(Delivery.CALM);
        assertThat(Delivery.detect("I\u2019m driving, make it quick.")).isEqualTo(Delivery.BRISK);
        assertThat(Delivery.detect("Could we reschedule?")).isEqualTo(Delivery.NEUTRAL);
    }

    @Test
    void forwardsSplitTextWithoutChangingChunkContents() {
        String transcript = "I lost my job.";
        when(replies.stream(transcript)).thenReturn(Flux.just("I", "'m ", "sorry."));

        assertThat(turns.stream(new CallerTranscript(transcript)).collectList().block())
                .containsExactly("I", "'m ", "sorry.");
    }

    @Test
    void forwardsDeliverySeparatelyFromSpokenReply() throws IOException {
        String transcript = "I lost my job.";
        String reply = "I'm sorry to hear that.";
        when(replies.reply(transcript)).thenReturn(reply);

        turns.render(new CallerTranscript(transcript));

        verify(audio).speak(reply, Delivery.CALM);
    }

    @Test
    void calmWaveHasSixHundredMillisecondsOfSilenceBeforeSpeech() throws Exception {
        byte[] speech = {1, 2, 3, 4};
        byte[] wave = OpenAiAudio.wave(speech, Delivery.CALM.leadingPauseMs());

        try (var audio = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wave))) {
            assertThat(audio.getFormat().getSampleRate()).isEqualTo(24_000);
            assertThat(audio.readNBytes(28_800)).containsOnly((byte) 0);
            assertThat(audio.readAllBytes()).isEqualTo(speech);
        }
    }
}
