package com.bolna.ai.controller;

import java.util.Map;

import com.bolna.ai.repository.CallbackRepository;
import com.bolna.ai.telephony.TwilioRequests;
import com.bolna.ai.telephony.VoiceQueue;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name = "bolna.twilio.enabled", havingValue = "true")
class TwilioWebhookController {
    private static final Logger LOG = LoggerFactory.getLogger(TwilioWebhookController.class);
    private final TwilioRequests requests;
    private final boolean recordCalls;
    private final VoiceQueue queue;

    TwilioWebhookController(TwilioRequests requests, ObjectProvider<CallbackRepository> callbacks,
            ObjectProvider<VoiceQueue> queue,
            @Value("${bolna.twilio.record-agent-calls:false}") boolean recordCalls) {
        this.requests = requests;
        this.recordCalls = recordCalls && callbacks.getIfAvailable() != null;
        this.queue = queue.getIfAvailable();
    }

    @PostMapping(path = TwilioRequests.INBOUND, consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
            produces = MediaType.APPLICATION_XML_VALUE)
    String voice(@RequestHeader(name = "X-Twilio-Signature", required = false) String signature,
            @RequestParam Map<String, String> form) {
        verify(TwilioRequests.INBOUND, signature, form);
        return queue == null ? requests.agentTwiml(recordCalls, false) : queue.enter(recordCalls, false);
    }

    @PostMapping(path = TwilioRequests.STATUS, consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<Void> status(@RequestHeader(name = "X-Twilio-Signature", required = false) String signature,
            @RequestParam Map<String, String> form) {
        verify(TwilioRequests.STATUS, signature, form);
        LOG.info("Twilio callback call={} stream={} callStatus={} streamEvent={}", form.get("CallSid"),
                form.get("StreamSid"), form.get("CallStatus"), form.get("StreamEvent"));
        return ResponseEntity.noContent().build();
    }

    private void verify(String path, String signature, Map<String, String> form) {
        if (!requests.validWebhook(path, signature, form)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }
}
