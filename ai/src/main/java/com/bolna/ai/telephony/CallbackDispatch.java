package com.bolna.ai.telephony;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import com.bolna.ai.repository.CallbackRepository;
import com.twilio.exception.TwilioException;
import com.twilio.http.HttpMethod;
import com.twilio.http.TwilioRestClient;
import com.twilio.rest.api.v2010.account.Call;
import com.twilio.rest.api.v2010.account.Message;
import com.twilio.rest.verify.v2.service.Verification;
import com.twilio.rest.verify.v2.service.VerificationCheck;
import com.twilio.type.PhoneNumber;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Service
@EnableScheduling
@Profile("mysql")
@ConditionalOnProperty(name = {"bolna.twilio.enabled", "bolna.callbacks.enabled"}, havingValue = "true")
public class CallbackDispatch {
    private static final Logger LOG = LoggerFactory.getLogger(CallbackDispatch.class);
    public static final String WEBHOOK = "/api/twilio/follow-up";
    public static final String RECORDING = WEBHOOK + "/recording";
    public static final String VOICEMAIL = WEBHOOK + "/voicemail";
    public static final String VOICEMAIL_RECORDING = WEBHOOK + "/voicemail-recording";
    private final CallbackRepository repository;
    private final TwilioRequests requests;
    private final TwilioRestClient client;
    private final PhoneNumber from;
    private final String verifyService;
    private final String messagingService;
    private final RestClient recordings;
    private final String accountSid;
    private final SharedCallSlots slots;
    private final boolean awsJobs;

    CallbackDispatch(CallbackRepository repository, TwilioRequests requests, RestClient.Builder rest,
            ObjectProvider<SharedCallSlots> slots,
            @Value("${bolna.twilio.account-sid}") String account,
            @Value("${bolna.twilio.auth-token}") String token,
            @Value("${bolna.twilio.outbound.from}") String from,
            @Value("${bolna.callbacks.verify-service}") String verifyService,
            @Value("${bolna.callbacks.messaging-service}") String messagingService,
            @Value("${bolna.aws.jobs.enabled:false}") boolean awsJobs) {
        if (!account.matches("AC[0-9a-fA-F]{32}") || !from.matches("\\+[1-9][0-9]{1,14}")
                || !verifyService.matches("VA[0-9a-fA-F]{32}") || !messagingService.matches("MG[0-9a-fA-F]{32}")) {
            throw new IllegalArgumentException("Callback requests require a Twilio caller ID, Verify service and Messaging service");
        }
        this.repository = repository;
        this.requests = requests;
        this.client = new TwilioRestClient.Builder(account, token).build();
        this.from = new PhoneNumber(from);
        this.verifyService = verifyService;
        this.messagingService = messagingService;
        this.accountSid = account;
        this.slots = slots.getIfAvailable();
        this.awsJobs = awsJobs;
        if (awsJobs && this.slots == null) {
            throw new IllegalArgumentException("AWS callback workers require shared call slots");
        }
        this.recordings = rest.baseUrl("https://api.twilio.com")
                .defaultHeaders(headers -> headers.setBasicAuth(account, token)).build();
    }

    public byte[] recordingAudio(String recordingSid, Long userId) {
        if (!recordingSid.matches("RE[0-9a-fA-F]{32}") || !repository.recordingExists(recordingSid, userId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        try {
            return recordings.get().uri("/2010-04-01/Accounts/{account}/Recordings/{sid}.wav",
                    accountSid, recordingSid).retrieve().body(byte[].class);
        } catch (RestClientException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not load the recording");
        }
    }

    public void sendCode(String phone) {
        try {
            Verification.creator(verifyService, phone, "sms").create(client);
        } catch (TwilioException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not send the verification code");
        }
    }

    public boolean verified(String phone, String code) {
        try {
            return "approved".equals(VerificationCheck.creator(verifyService)
                    .setTo(phone).setCode(code).create(client).getStatus());
        } catch (com.twilio.exception.ApiException failure) {
            if (failure.getStatusCode() == 404 || failure.getStatusCode() == 400) {
                return false;
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not verify the phone number");
        }
    }

    @Scheduled(fixedDelay = 30_000)
    void maintainCallbacks() {
        if (awsJobs) {
            return;
        }
        repository.flagStalled();
        if (slots == null) {
            dispatchDue();
        }
    }

    @Scheduled(fixedDelay = 1_000)
    void dispatchWithQueue() {
        if (!awsJobs && slots != null) {
            dispatchDue();
        }
    }

    private void dispatchDue() {
        for (var job : repository.due()) {
            dispatch(job);
        }
    }

    public boolean hasVoiceCapacity() {
        return slots == null || slots.hasCallbackCapacity();
    }

    public void dispatch(CallbackRepository.Job job) {
        if (!job.sms() && slots != null && !slots.permitCallback()) {
            return;
        }
        UUID dispatch = UUID.randomUUID();
        if (!repository.claim(job, dispatch)) {
            return;
        }
        try {
            if (job.sms()) {
                Message.creator(new PhoneNumber(job.phone()), messagingService,
                        "Bolna tried to reach you for the callback you requested. Sign in to Bolna for help.")
                        .create(client);
                repository.smsSent(dispatch);
            } else {
                dial(job.phone(), dispatch);
            }
        } catch (RuntimeException failure) {
            // Provider acceptance can precede a network or database failure.
            repository.needsReview(dispatch);
            LOG.warn("Callback dispatch needs review job={} error={}", job.id(), failure.getClass().getSimpleName());
        }
    }

    private void dial(String phone, UUID dispatch) {
        Call call = Call.creator(new PhoneNumber(phone), from,
                        URI.create(requests.webhook(WEBHOOK + "/" + dispatch + "/answer")))
                .setMethod(HttpMethod.POST)
                .setMachineDetection("DetectMessageEnd")
                .setStatusCallback(requests.webhook(WEBHOOK + "/" + dispatch + "/status"))
                .setStatusCallbackMethod(HttpMethod.POST)
                .setStatusCallbackEvent(List.of("completed"))
                .setRecord(true)
                .setRecordingStatusCallback(requests.webhook(RECORDING))
                .setRecordingStatusCallbackMethod(HttpMethod.POST)
                .setRecordingStatusCallbackEvent(List.of("completed"))
                .create(client);
        repository.bindCall(dispatch, call.getSid());
    }
}
