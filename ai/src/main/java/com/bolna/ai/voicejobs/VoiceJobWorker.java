package com.bolna.ai.voicejobs;

import java.util.ArrayList;
import java.util.function.Consumer;

import com.bolna.ai.repository.CallbackRepository;
import com.bolna.ai.repository.VoiceJobOutbox;
import com.bolna.ai.repository.VoiceJobOutbox.CallbackJob;
import com.bolna.ai.repository.VoiceJobOutbox.RecordingEvent;
import com.bolna.ai.telephony.CallbackDispatch;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishBatchRequestEntry;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;

@Component
@Profile("mysql")
@ConditionalOnProperty(name = {"bolna.twilio.enabled", "bolna.callbacks.enabled", "bolna.aws.jobs.enabled",
        "bolna.aws.worker.enabled"},
        havingValue = "true")
class VoiceJobWorker {
    private static final Logger LOG = LoggerFactory.getLogger(VoiceJobWorker.class);
    private final VoiceJobOutbox outbox;
    private final CallbackRepository repository;
    private final CallbackDispatch callbacks;
    private final ObjectMapper json;
    private final SqsClient sqs;
    private final SnsClient sns;
    private final String callbackQueue;
    private final String recordingQueue;
    private final String recordingTopic;

    VoiceJobWorker(VoiceJobOutbox outbox, CallbackRepository repository, CallbackDispatch callbacks,
            ObjectMapper json, SqsClient sqs, SnsClient sns,
            @Value("${bolna.aws.jobs.callback-queue-url}") String callbackQueue,
            @Value("${bolna.aws.jobs.recording-queue-url}") String recordingQueue,
            @Value("${bolna.aws.jobs.recording-topic-arn}") String recordingTopic) {
        Assert.hasText(callbackQueue, "Set BOLNA_AWS_CALLBACK_QUEUE_URL");
        Assert.hasText(recordingQueue, "Set BOLNA_AWS_RECORDING_QUEUE_URL");
        Assert.hasText(recordingTopic, "Set BOLNA_AWS_RECORDING_TOPIC_ARN");
        Assert.isTrue(!callbackQueue.equals(recordingQueue), "Callback and recording queues must be distinct");
        this.outbox = outbox;
        this.repository = repository;
        this.callbacks = callbacks;
        this.json = json;
        this.sqs = sqs;
        this.sns = sns;
        this.callbackQueue = callbackQueue;
        this.recordingQueue = recordingQueue;
        this.recordingTopic = recordingTopic;
    }

    @Scheduled(fixedDelay = 1_000, scheduler = "voiceAwsScheduler")
    void publish() {
        // The database keeps the work due until a consumer claims or completes it.
        // Separate error boundaries let recording publication continue if SQS is unavailable.
        try {
            publishCallbacks();
        } catch (RuntimeException failure) {
            LOG.warn("Callback queue publication will retry ({})", failure.getClass().getSimpleName());
        }
        try {
            publishRecordings();
        } catch (RuntimeException failure) {
            LOG.warn("Recording event publication will retry ({})", failure.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelay = 30_000, scheduler = "voiceAwsScheduler")
    void maintainCallbacks() {
        repository.flagStalled();
    }

    private void publishCallbacks() {
        var entries = new ArrayList<SendMessageBatchRequestEntry>();
        boolean voiceQueued = false;
        for (var job : outbox.callbacksToPublish()) {
            if (!job.sms() && (voiceQueued || !callbacks.hasVoiceCapacity())) {
                break;
            }
            if (outbox.reservePublish(job)) {
                entries.add(SendMessageBatchRequestEntry.builder().id(Long.toString(job.id()))
                        .messageBody(encode(job)).build());
                voiceQueued = !job.sms();
            }
        }
        if (!entries.isEmpty()) {
            var result = sqs.sendMessageBatch(request -> request.queueUrl(callbackQueue).entries(entries));
            if (!result.failed().isEmpty()) {
                LOG.warn("{} callback queue publications will retry", result.failed().size());
            }
        }
    }

    private void publishRecordings() {
        var entries = new ArrayList<PublishBatchRequestEntry>();
        for (var event : outbox.recordingsToPublish()) {
            if (outbox.reserveRecording(event.recordingSid())) {
                entries.add(PublishBatchRequestEntry.builder().id(event.recordingSid())
                        .subject("recording.ready").message(encode(event)).build());
            }
        }
        if (!entries.isEmpty()) {
            var result = sns.publishBatch(request -> request.topicArn(recordingTopic)
                    .publishBatchRequestEntries(entries));
            result.successful().forEach(entry -> outbox.recordingPublished(entry.id()));
            if (!result.failed().isEmpty()) {
                LOG.warn("{} recording event publications will retry", result.failed().size());
            }
        }
    }

    @Scheduled(fixedDelay = 250, scheduler = "voiceAwsScheduler")
    void consumeCallbacks() {
        consume(callbackQueue, 5, CallbackJob.class, job -> {
            if (job.id() <= 0 || job.attempt() < 0 || job.attempt() > 3
                    || job.sms() != (job.attempt() == 3)) {
                throw new IllegalArgumentException("Invalid callback job");
            }
            var due = outbox.callback(job);
            if (due != null) {
                // Capacity deferral keeps the MySQL row due so it can be republished.
                callbacks.dispatch(due);
            }
        });
    }

    @Scheduled(fixedDelay = 250, scheduler = "voiceAwsScheduler")
    void consumeRecordings() {
        consume(recordingQueue, 10, RecordingEvent.class, event -> {
            if (event.recordingSid() == null || !event.recordingSid().matches("RE[0-9a-fA-F]{32}")) {
                throw new IllegalArgumentException("Invalid recording event");
            }
            var pending = outbox.pendingRecording(event.recordingSid());
            if (pending != null) {
                repository.recording(pending.callSid(), pending.recordingSid(), pending.voicemail());
                outbox.completeRecording(pending.recordingSid());
            }
        });
    }

    private <T> void consume(String queue, int limit, Class<T> type, Consumer<T> handler) {
        var messages = sqs.receiveMessage(request -> request.queueUrl(queue)
                .maxNumberOfMessages(limit).waitTimeSeconds(10)).messages();
        var acknowledgments = new ArrayList<DeleteMessageBatchRequestEntry>();
        for (var message : messages) {
            try {
                handler.accept(json.readValue(message.body(), type));
                acknowledgments.add(DeleteMessageBatchRequestEntry.builder()
                        .id(Integer.toString(acknowledgments.size())).receiptHandle(message.receiptHandle()).build());
            } catch (JsonProcessingException | RuntimeException failure) {
                LOG.warn("Voice job retained for retry id={} error={}",
                        message.messageId(), failure.getClass().getSimpleName());
            }
        }
        if (!acknowledgments.isEmpty()) {
            var result = sqs.deleteMessageBatch(request -> request.queueUrl(queue).entries(acknowledgments));
            if (!result.failed().isEmpty()) {
                LOG.warn("{} voice job acknowledgments will be retried by SQS delivery", result.failed().size());
            }
        }
    }

    private String encode(Object message) {
        try {
            return json.writeValueAsString(message);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Could not encode voice job", failure);
        }
    }
}
