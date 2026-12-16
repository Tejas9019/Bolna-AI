package com.bolna.ai.telephony;

import com.bolna.ai.repository.CallbackRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = {"bolna.twilio.enabled", "bolna.twilio.queue.enabled"}, havingValue = "true")
public class VoiceQueue {
    public static final String BASE = "/api/twilio/admission";
    private static final String HANGUP = "<Response><Hangup/></Response>";
    private final TwilioRequests requests;
    private final SharedCallSlots slots;
    private final int maxWaitSeconds;
    private final boolean voicemailEnabled;

    VoiceQueue(TwilioRequests requests, SharedCallSlots slots, ObjectProvider<CallbackRepository> callbacks,
            @Value("${bolna.twilio.queue.max-wait-seconds}") int maxWaitSeconds) {
        if (maxWaitSeconds < 5 || maxWaitSeconds > 1800) {
            throw new IllegalArgumentException("Voice queue wait must be between 5 and 1800 seconds");
        }
        this.requests = requests;
        this.slots = slots;
        this.maxWaitSeconds = maxWaitSeconds;
        voicemailEnabled = callbacks.getIfAvailable() != null;
    }

    public String enter(boolean recordOnConnect, boolean alreadyRecording) {
        String mode = alreadyRecording ? "recording" : recordOnConnect ? "record" : "plain";
        return """
                <Response>
                  <Enqueue waitUrl="%s" waitUrlMethod="POST">bolna-agent</Enqueue>
                  <Redirect method="POST">%s</Redirect>
                </Response>
                """.formatted(requests.webhook(BASE + "/wait"), requests.webhook(BASE + "/connect/" + mode));
    }

    public String waitForSlot(String callSid, int position, int elapsedSeconds, boolean requestedExit) {
        if (requestedExit || elapsedSeconds >= maxWaitSeconds) {
            return "<Response><Leave/></Response>";
        }
        try {
            if (position == 1 && slots.reserve(callSid)) {
                return "<Response><Leave/></Response>";
            }
        } catch (DataAccessException unavailable) {
            return "<Response><Leave/></Response>";
        }
        String gather = voicemailEnabled ? """
                <Gather numDigits="1" action="%s" method="POST" timeout="4">
                  <Say>All agents are busy. Press 1 to leave a voicemail.</Say>
                </Gather>
                """.formatted(requests.webhook(BASE + "/wait")) : """
                <Say>All agents are busy. Please hold.</Say><Pause length="5"/>
                """;
        return "<Response>" + gather + "</Response>";
    }

    public String connect(String callSid, String mode) {
        try {
            if (slots.reserved(callSid)) {
                return requests.agentTwiml("record".equals(mode), "recording".equals(mode),
                        requests.webhook(BASE + "/finished"));
            }
        } catch (DataAccessException unavailable) {
            return overflow();
        }
        return overflow();
    }

    public String finished(String callSid) {
        try {
            return slots.wasReady(callSid) ? HANGUP : overflow();
        } catch (DataAccessException unavailable) {
            return HANGUP;
        }
    }

    private String overflow() {
        if (voicemailEnabled) {
            return """
                    <Response><Say>We could not connect you. You can request a callback on the Bolna website.</Say>
                      <Redirect method="POST">%s</Redirect>
                    </Response>
                    """.formatted(requests.webhook(CallbackDispatch.VOICEMAIL));
        }
        return """
                <Response><Say>All agents are busy. Please call again later.</Say><Hangup/></Response>
                """;
    }
}
