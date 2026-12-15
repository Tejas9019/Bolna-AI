package com.bolna.ai.service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;

import com.bolna.ai.model.Delivery;

import org.springframework.ai.audio.transcription.TranscriptionModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Service
public class OpenAiAudio {
    private static final AudioFormat PCM = new AudioFormat(24_000, 16, 1, true, false);

    private final RestClient client;
    private final TranscriptionModel transcription;
    private final String speechModel;
    private final String voice;

    OpenAiAudio(RestClient.Builder builder, TranscriptionModel transcription,
            @Value("${spring.ai.openai.api-key}") String apiKey,
            @Value("${spring.ai.openai.base-url}") String baseUrl,
            @Value("${bolna.audio.speech-model}") String speechModel,
            @Value("${bolna.audio.voice}") String voice) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(10));
        factory.setReadTimeout(Duration.ofSeconds(60));
        this.client = builder.baseUrl(baseUrl).requestFactory(factory)
                .defaultHeaders(headers -> headers.setBearerAuth(apiKey)).build();
        this.transcription = transcription;
        this.speechModel = speechModel;
        this.voice = voice;
    }

    public String transcribe(Resource audio) {
        String transcript;
        try {
            transcript = transcription.transcribe(audio);
        } catch (RuntimeException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Transcription failed", failure);
        }
        if (transcript == null) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Missing transcription");
        }
        return transcript;
    }

    public byte[] speak(String reply, Delivery delivery) throws IOException {
        return wave(synthesizePcm(reply, delivery), delivery.leadingPauseMs());
    }

    public byte[] synthesizePcm(String reply, Delivery delivery) {
        byte[] speech;
        try {
            speech = client.post().uri("/v1/audio/speech").contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("model", speechModel, "voice", voice, "input", reply,
                            "response_format", "pcm", "speed", delivery.speed(),
                            "instructions", delivery.instructions()))
                    .retrieve().body(byte[].class);
        } catch (RestClientException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Speech synthesis failed", failure);
        }

        if (speech == null || speech.length == 0 || speech.length % PCM.getFrameSize() != 0) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid speech audio");
        }
        return speech;
    }

    static byte[] wave(byte[] speech, int leadingPauseMs) throws IOException {
        int silentFrames = (int) (PCM.getFrameRate() * leadingPauseMs / 1000);
        int silentBytes = silentFrames * PCM.getFrameSize();
        byte[] pcm = new byte[silentBytes + speech.length];
        System.arraycopy(speech, 0, pcm, silentBytes, speech.length);
        try (var output = new ByteArrayOutputStream();
                var audio = new AudioInputStream(new ByteArrayInputStream(pcm), PCM,
                        pcm.length / PCM.getFrameSize())) {
            AudioSystem.write(audio, AudioFileFormat.Type.WAVE, output);
            return output.toByteArray();
        }
    }
}
