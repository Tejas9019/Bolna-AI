package com.bolna.ai.controller;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.bolna.ai.repository.CallbackRepository;
import com.bolna.ai.telephony.CallbackDispatch;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/call/follow-up")
@Profile("mysql")
@ConditionalOnProperty(name = {"bolna.twilio.enabled", "bolna.callbacks.enabled"}, havingValue = "true")
class CallbackRequestController {
    private static final String CHALLENGE = CallbackRequestController.class.getName();
    private final CallbackDispatch dispatch;
    private final CallbackRepository repository;

    CallbackRequestController(CallbackDispatch dispatch, CallbackRepository repository) {
        this.dispatch = dispatch;
        this.repository = repository;
    }

    @GetMapping
    ResponseEntity<Map<String, Boolean>> available() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("enabled", true));
    }

    @PostMapping("/code")
    ResponseEntity<Void> code(@Valid @RequestBody Phone request, HttpSession session) {
        if (session.getAttribute(CHALLENGE) instanceof Challenge existing
                && existing.sentAt().plusSeconds(60).isAfter(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }
        dispatch.sendCode(request.phone());
        session.setAttribute(CHALLENGE, new Challenge(request.phone(), Instant.now()));
        return ResponseEntity.noContent().build();
    }

    @PostMapping
    ResponseEntity<Map<String, String>> request(@AuthenticationPrincipal OidcUser user,
            @Valid @RequestBody Code request, HttpSession session) {
        if (!(session.getAttribute(CHALLENGE) instanceof Challenge challenge)
                || challenge.sentAt().plusSeconds(600).isBefore(Instant.now())
                || !dispatch.verified(challenge.phone(), request.code())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The verification code is invalid or expired");
        }
        session.removeAttribute(CHALLENGE);
        boolean added = repository.enqueue(userId(user), challenge.phone());
        return ResponseEntity.accepted().body(Map.of("status", added ? "scheduled" : "already-scheduled"));
    }

    @GetMapping("/history")
    ResponseEntity<List<Map<String, Object>>> history(@AuthenticationPrincipal OidcUser user) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(repository.history(userId(user)));
    }

    @GetMapping("/recordings")
    ResponseEntity<List<Map<String, Object>>> recordings(@AuthenticationPrincipal OidcUser user) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(repository.recordings(userId(user)));
    }

    @GetMapping(value = "/recordings/{sid}", produces = "audio/wav")
    ResponseEntity<byte[]> audio(@AuthenticationPrincipal OidcUser user, @PathVariable String sid) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(dispatch.recordingAudio(sid, userId(user)));
    }

    private long userId(OidcUser user) {
        return repository.userId(user.getIssuer().toString(), user.getSubject());
    }

    record Phone(@NotNull @Pattern(regexp = "\\+[1-9][0-9]{1,14}") String phone) {}
    record Code(@NotNull @Pattern(regexp = "[0-9]{4,10}") String code) {}
    private record Challenge(String phone, Instant sentAt) implements java.io.Serializable {}
}
