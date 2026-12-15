package com.bolna.ai.telephony;

import java.net.URI;
import java.util.List;

import com.bolna.ai.dto.OutboundCallResponse;
import com.twilio.exception.TwilioException;
import com.twilio.http.HttpMethod;
import com.twilio.http.TwilioRestClient;
import com.twilio.rest.api.v2010.account.Call;
import com.twilio.type.PhoneNumber;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@ConditionalOnProperty(name = {"bolna.twilio.enabled", "bolna.twilio.outbound.enabled"}, havingValue = "true")
public class TwilioOutboundCalls {
    private final TwilioRestClient client;
    private final PhoneNumber from;
    private final URI voiceWebhook;
    private final URI statusWebhook;

    TwilioOutboundCalls(TwilioRequests requests, @Value("${bolna.twilio.account-sid}") String account,
            @Value("${bolna.twilio.auth-token}") String token,
            @Value("${bolna.twilio.outbound.from}") String from) {
        if (!account.matches("AC[0-9a-fA-F]{32}") || !from.matches("\\+[1-9][0-9]{1,14}")) {
            throw new IllegalArgumentException("Outbound calls require a Twilio account SID and E.164 caller ID");
        }
        client = new TwilioRestClient.Builder(account, token).build();
        this.from = new PhoneNumber(from);
        voiceWebhook = URI.create(requests.webhook(TwilioRequests.INBOUND));
        statusWebhook = URI.create(requests.webhook(TwilioRequests.STATUS));
    }

    public OutboundCallResponse dial(String to) {
        try {
            Call call = Call.creator(new PhoneNumber(to), from, voiceWebhook)
                    .setMethod(HttpMethod.POST)
                    .setStatusCallback(statusWebhook)
                    .setStatusCallbackMethod(HttpMethod.POST)
                    .setStatusCallbackEvent(List.of("initiated", "ringing", "answered", "completed"))
                    .create(client);
            return new OutboundCallResponse(call.getSid(), call.getStatus().toString());
        } catch (TwilioException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Twilio call creation failed", failure);
        }
    }
}
