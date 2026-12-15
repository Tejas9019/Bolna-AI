package com.bolna.ai.controller;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;

import com.bolna.ai.dto.CallPageDetails;
import com.bolna.ai.service.CallPageService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/call")
class CallPageController {
    private static final long MAX_AUDIO_BYTES = 2_000_000;
    private static final Set<String> AUDIO_TYPES = Set.of("audio/webm", "audio/mp4", "audio/ogg");
    private static final String WAVE = "audio/wav";
    private final CallPageService page;

    CallPageController(CallPageService page) {
        this.page = page;
    }

    @GetMapping("/config")
    ResponseEntity<CallPageDetails> details() {
        return ResponseEntity.ok().cacheControl(CacheControl.noCache()).body(page.details());
    }

    @GetMapping(path = "/qr.png", produces = MediaType.IMAGE_PNG_VALUE)
    ResponseEntity<byte[]> qr() {
        return ResponseEntity.ok().cacheControl(CacheControl.noCache()).body(page.qrImage());
    }

    @PostMapping(path = "/voice", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = WAVE)
    ResponseEntity<byte[]> voice(@RequestPart("audio") MultipartFile audio) throws IOException {
        if (audio.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Recording is empty");
        }
        if (audio.getSize() > MAX_AUDIO_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        }
        String contentType = audio.getContentType();
        if (contentType == null || !AUDIO_TYPES.contains(contentType.split(";", 2)[0].toLowerCase(Locale.ROOT))) {
            throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page.speak(audio.getResource()));
    }
}
