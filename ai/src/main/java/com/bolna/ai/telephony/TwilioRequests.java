package com.bolna.ai.telephony;

import java.net.URI;
import java.util.Map;

import com.twilio.security.RequestValidator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "bolna.twilio.enabled", havingValue = "true")
public class TwilioRequests {
    public static final String INBOUND = "/api/twilio/voice";
    public static final String STATUS = "/api/twilio/status";
    public static final String MEDIA = "/api/twilio/media";
    public static final String OUTBOUND = "/api/twilio/calls";

    private final String publicOrigin;
    private final RequestValidator validator;

    public TwilioRequests(@Value("${bolna.twilio.public-origin}") URI origin,
            @Value("${bolna.twilio.auth-token}") String token) {
        if (!"https".equals(origin.getScheme()) || origin.getHost() == null || origin.getPort() != -1
                || origin.getUserInfo() != null || origin.getQuery() != null || origin.getFragment() != null
                || !(origin.getPath().isEmpty() || "/".equals(origin.getPath())) || token.isBlank()) {
            throw new IllegalArgumentException("Twilio requires a public HTTPS origin and auth token");
        }
        publicOrigin = "https://" + origin.getHost();
        validator = new RequestValidator(token);
    }

    public String webhook(String path) {
        return publicOrigin + path;
    }

    public String mediaUrl() {
        return "wss://" + URI.create(publicOrigin).getHost() + MEDIA;
    }

    public String agentTwiml(boolean startRecording, boolean alreadyRecording) {
        return agentTwiml(startRecording, alreadyRecording, null);
    }

    String agentTwiml(boolean startRecording, boolean alreadyRecording, String finishedUrl) {
        String recording = "";
        if (startRecording) {
            recording = """
                    <Say>This call will be recorded.</Say>
                    <Start><Recording recordingStatusCallback="%s" recordingStatusCallbackMethod="POST"/></Start>
                    """.formatted(webhook(CallbackDispatch.RECORDING));
        } else if (alreadyRecording) {
            recording = "<Say>This call is being recorded.</Say>";
        }
        return """
                <Response>
                  %s
                  <Connect><Stream url="%s" statusCallback="%s" statusCallbackMethod="POST"/></Connect>
                  %s
                </Response>
                """.formatted(recording, mediaUrl(), webhook(STATUS), finishedUrl == null ? "<Hangup/>"
                        : "<Redirect method=\"POST\">" + finishedUrl + "</Redirect>");
    }

    public boolean validWebhook(String path, String signature, Map<String, String> form) {
        return signature != null && validator.validate(webhook(path), form, signature);
    }

    public boolean validMedia(String signature) {
        return signature != null && (validator.validate(webhook(MEDIA), Map.of(), signature)
                || validator.validate(webhook(MEDIA) + "/", Map.of(), signature)
                || validator.validate(mediaUrl(), Map.of(), signature)
                || validator.validate(mediaUrl() + "/", Map.of(), signature));
    }
}
