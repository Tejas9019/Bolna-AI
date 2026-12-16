package com.bolna.ai.controller;

import java.util.Map;

import com.bolna.ai.telephony.TwilioRequests;
import com.bolna.ai.telephony.VoiceQueue;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name = {"bolna.twilio.enabled", "bolna.twilio.queue.enabled"}, havingValue = "true")
class VoiceQueueWebhookController {
    private static final String SIGNATURE = "X-Twilio-Signature";
    private final TwilioRequests requests;
    private final VoiceQueue queue;

    VoiceQueueWebhookController(TwilioRequests requests, VoiceQueue queue) {
        this.requests = requests;
        this.queue = queue;
    }

    @PostMapping(path = VoiceQueue.BASE + "/wait", produces = MediaType.APPLICATION_XML_VALUE)
    String waitForSlot(@RequestHeader(SIGNATURE) String signature, @RequestParam Map<String, String> form) {
        String callSid = verify("/wait", signature, form);
        return queue.waitForSlot(callSid, number(form, "QueuePosition", Integer.MAX_VALUE),
                number(form, "QueueTime", 0), "1".equals(form.get("Digits")));
    }

    @PostMapping(path = VoiceQueue.BASE + "/connect/{mode:plain|record|recording}",
            produces = MediaType.APPLICATION_XML_VALUE)
    String connect(@PathVariable String mode, @RequestHeader(SIGNATURE) String signature,
            @RequestParam Map<String, String> form) {
        return queue.connect(verify("/connect/" + mode, signature, form), mode);
    }

    @PostMapping(path = VoiceQueue.BASE + "/finished", produces = MediaType.APPLICATION_XML_VALUE)
    String finished(@RequestHeader(SIGNATURE) String signature, @RequestParam Map<String, String> form) {
        return queue.finished(verify("/finished", signature, form));
    }

    private String verify(String suffix, String signature, Map<String, String> form) {
        if (!requests.validWebhook(VoiceQueue.BASE + suffix, signature, form)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        String callSid = form.getOrDefault("CallSid", "");
        if (!callSid.matches("CA[0-9a-fA-F]{32}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return callSid;
    }

    private static int number(Map<String, String> form, String key, int fallback) {
        try {
            return Integer.parseInt(form.getOrDefault(key, Integer.toString(fallback)));
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }
}
