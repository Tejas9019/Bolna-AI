package com.bolna.ai.controller;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.bolna.ai.repository.CallbackRepository;
import com.bolna.ai.repository.VoiceJobOutbox;
import com.bolna.ai.telephony.CallbackDispatch;
import com.bolna.ai.telephony.TwilioRequests;
import com.bolna.ai.telephony.VoiceQueue;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("mysql")
@ConditionalOnProperty(name = {"bolna.twilio.enabled", "bolna.callbacks.enabled"}, havingValue = "true")
class FollowUpWebhookController {
    private static final String BASE = CallbackDispatch.WEBHOOK;
    private static final String SIGNATURE = "X-Twilio-Signature";
    private static final String HANGUP = "<Response><Hangup/></Response>";

    private final TwilioRequests requests;
    private final CallbackRepository repository;
    private final CallbackDispatch dispatch;
    private final VoiceQueue queue;
    private final VoiceJobOutbox outbox;

    FollowUpWebhookController(TwilioRequests requests, CallbackRepository repository, CallbackDispatch dispatch,
            ObjectProvider<VoiceQueue> queue, ObjectProvider<VoiceJobOutbox> outbox) {
        this.requests = requests;
        this.repository = repository;
        this.dispatch = dispatch;
        this.queue = queue.getIfAvailable();
        this.outbox = outbox.getIfAvailable();
    }

    @PostMapping(path = BASE + "/{dispatch}/answer", produces = MediaType.APPLICATION_XML_VALUE)
    String answer(@PathVariable UUID dispatch, @RequestHeader(SIGNATURE) String signature,
            @RequestParam Map<String, String> form) {
        verify(BASE + "/" + dispatch + "/answer", signature, form);
        repository.bindCall(dispatch, callSid(form));
        String answeredBy = form.getOrDefault("AnsweredBy", "");
        if (answeredBy.startsWith("machine_end_")) {
            repository.machineDetected(dispatch);
            return """
                    <Response><Say>This is Bolna calling back as requested. Please sign in to Bolna
                    if you would like help.</Say><Hangup/></Response>
                    """;
        }
        if ("fax".equals(answeredBy)) {
            repository.machineDetected(dispatch);
            return HANGUP;
        }
        return queue == null ? requests.agentTwiml(false, true) : queue.enter(false, true);
    }

    @PostMapping(BASE + "/{dispatch}/status")
    ResponseEntity<Void> status(@PathVariable UUID dispatch, @RequestHeader(SIGNATURE) String signature,
            @RequestParam Map<String, String> form) {
        verify(BASE + "/" + dispatch + "/status", signature, form);
        repository.bindCall(dispatch, callSid(form));
        switch (form.getOrDefault("CallStatus", "")) {
            case "completed" -> repository.finishCall(dispatch, false);
            case "busy", "no-answer" -> repository.finishCall(dispatch, true);
            case "failed", "canceled" -> repository.needsReview(dispatch);
            default -> { }
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping(path = CallbackDispatch.VOICEMAIL, produces = MediaType.APPLICATION_XML_VALUE)
    String voicemail(@RequestHeader(SIGNATURE) String signature, @RequestParam Map<String, String> form) {
        verify(CallbackDispatch.VOICEMAIL, signature, form);
        return """
                <Response><Say>Please leave a message after the beep.</Say>
                <Record maxLength="120" action="%s" method="POST"
                    recordingStatusCallback="%s" recordingStatusCallbackMethod="POST"/>
                </Response>
                """.formatted(requests.webhook(BASE + "/end"), requests.webhook(CallbackDispatch.VOICEMAIL_RECORDING));
    }

    @PostMapping(path = BASE + "/end", produces = MediaType.APPLICATION_XML_VALUE)
    String end(@RequestHeader(SIGNATURE) String signature, @RequestParam Map<String, String> form) {
        verify(BASE + "/end", signature, form);
        return HANGUP;
    }

    @PostMapping(CallbackDispatch.RECORDING)
    ResponseEntity<Void> recording(@RequestHeader(SIGNATURE) String signature, @RequestParam Map<String, String> form) {
        return storeRecording(CallbackDispatch.RECORDING, signature, form, false);
    }

    @PostMapping(CallbackDispatch.VOICEMAIL_RECORDING)
    ResponseEntity<Void> voicemailRecording(@RequestHeader(SIGNATURE) String signature,
            @RequestParam Map<String, String> form) {
        return storeRecording(CallbackDispatch.VOICEMAIL_RECORDING, signature, form, true);
    }

    @GetMapping("/api/voicemails")
    ResponseEntity<List<Map<String, Object>>> inbox() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(repository.voicemailInbox());
    }

    @GetMapping(value = "/api/recordings/{sid}", produces = "audio/wav")
    ResponseEntity<byte[]> audio(@PathVariable String sid) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(dispatch.recordingAudio(sid, null));
    }

    @GetMapping("/api/call-transcripts/{sid}")
    ResponseEntity<List<Map<String, Object>>> transcript(@PathVariable String sid) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(repository.callTranscript(sid));
    }

    private ResponseEntity<Void> storeRecording(String path, String signature, Map<String, String> form,
            boolean voicemail) {
        verify(path, signature, form);
        if ("completed".equals(form.get("RecordingStatus"))) {
            String recording = form.getOrDefault("RecordingSid", "");
            if (!recording.matches("RE[0-9a-fA-F]{32}")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            if (outbox == null) {
                repository.recording(callSid(form), recording, voicemail);
            } else {
                outbox.enqueueRecording(callSid(form), recording, voicemail);
            }
        }
        return ResponseEntity.noContent().build();
    }

    private static String callSid(Map<String, String> form) {
        String callSid = form.getOrDefault("CallSid", "");
        if (!callSid.matches("CA[0-9a-fA-F]{32}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return callSid;
    }

    private void verify(String path, String signature, Map<String, String> form) {
        if (!requests.validWebhook(path, signature, form)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }
}
