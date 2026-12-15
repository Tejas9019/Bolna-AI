package com.bolna.ai.controller;

import java.io.IOException;

import com.bolna.ai.dto.SpeechDelta;
import com.bolna.ai.dto.TextTurnRequest;
import com.bolna.ai.model.CallerTranscript;
import com.bolna.ai.service.VoiceTurnService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/api/turns")
class TurnController {
    private static final String WAVE = "audio/wav";

    private final VoiceTurnService turns;

    TurnController(VoiceTurnService turns) {
        this.turns = turns;
    }

    @PostMapping(path = "/reply", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    Flux<ServerSentEvent<SpeechDelta>> stream(@Valid @RequestBody TextTurnRequest turn) {
        return turns.stream(new CallerTranscript(turn.transcript()))
                .map(text -> ServerSentEvent.builder(new SpeechDelta(text)).event("delta").build());
    }

    @PostMapping(path = "/voice", consumes = MediaType.APPLICATION_JSON_VALUE, produces = WAVE)
    byte[] voice(@Valid @RequestBody TextTurnRequest turn) throws IOException {
        return turns.render(new CallerTranscript(turn.transcript()));
    }

    @PostMapping(path = "/voice", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = WAVE)
    byte[] voice(@RequestPart("audio") MultipartFile recording) throws IOException {
        if (recording.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Audio is empty");
        }
        return turns.render(recording.getResource());
    }
}
