package com.bolna.ai.service;

import java.io.IOException;

import com.bolna.ai.model.CallerTranscript;
import com.bolna.ai.model.Delivery;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;

@Service
public class VoiceTurnService {
    private final ReplyService replies;
    private final OpenAiAudio audio;

    VoiceTurnService(ReplyService replies, OpenAiAudio audio) {
        this.replies = replies;
        this.audio = audio;
    }

    public Flux<String> stream(CallerTranscript transcript) {
        return replies.stream(transcript.text());
    }

    public byte[] render(Resource recording) throws IOException {
        String transcript = audio.transcribe(recording);
        CallerTranscript callerTranscript;
        try {
            callerTranscript = new CallerTranscript(transcript);
        } catch (IllegalArgumentException failure) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Audio must contain a usable caller transcript", failure);
        }
        return render(callerTranscript);
    }

    public byte[] render(CallerTranscript transcript) throws IOException {
        Delivery delivery = Delivery.detect(transcript.text());
        String reply = replies.reply(transcript.text());
        if (reply == null || reply.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Missing model reply");
        }
        return audio.speak(reply, delivery);
    }
}
