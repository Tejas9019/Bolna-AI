package com.bolna.ai.controller;

import com.bolna.ai.dto.OutboundCallRequest;
import com.bolna.ai.dto.OutboundCallResponse;
import com.bolna.ai.telephony.TwilioOutboundCalls;
import com.bolna.ai.telephony.TwilioRequests;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = {"bolna.twilio.enabled", "bolna.twilio.outbound.enabled"}, havingValue = "true")
class TwilioOutboundController {
    private final TwilioOutboundCalls calls;

    TwilioOutboundController(TwilioOutboundCalls calls) {
        this.calls = calls;
    }

    @PostMapping(path = TwilioRequests.OUTBOUND, consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    OutboundCallResponse dial(@Valid @RequestBody OutboundCallRequest request) {
        return calls.dial(request.to());
    }
}
