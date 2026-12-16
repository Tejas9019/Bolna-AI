package com.bolna.ai.voicejobs;

import java.util.List;
import java.util.function.Consumer;

import com.bolna.ai.repository.CallbackRepository;
import com.bolna.ai.repository.VoiceJobOutbox;
import com.bolna.ai.repository.VoiceJobOutbox.CallbackJob;
import com.bolna.ai.repository.VoiceJobOutbox.RecordingEvent;
import com.bolna.ai.telephony.CallbackDispatch;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchRequest;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchResponse;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VoiceJobWorkerTests {
    private final VoiceJobOutbox outbox = mock(VoiceJobOutbox.class);
    private final CallbackRepository repository = mock(CallbackRepository.class);
    private final CallbackDispatch callbacks = mock(CallbackDispatch.class);
    private final SqsClient sqs = mock(SqsClient.class);
    private final ObjectMapper json = new ObjectMapper();
    private final VoiceJobWorker worker = new VoiceJobWorker(outbox, repository, callbacks, json, sqs,
            mock(SnsClient.class), "callbacks", "recordings", "topic");

    @Test
    void acknowledgesCurrentAndStaleDeliveriesAndRetainsMalformedMessages() throws Exception {
        var current = new CallbackJob(1, 0, false);
        var scheduled = new CallbackRepository.Job(1, "+12025550101", false, 0);
        when(outbox.callback(current)).thenReturn(scheduled, (CallbackRepository.Job) null);
        String body = json.writeValueAsString(current);
        receive(message("original", body), message("duplicate", body), message("malformed", "{"));
        worker.consumeCallbacks();
        verify(callbacks).dispatch(scheduled);
        assertThat(acknowledged().entries()).extracting(entry -> entry.receiptHandle())
                .containsExactly("original", "duplicate");
    }

    @Test
    void usesTheDatabaseRecordingMetadataRatherThanTheMessageFields() throws Exception {
        String recording = "RE" + "1".repeat(32);
        var stored = new RecordingEvent(recording, "CA" + "1".repeat(32), true);
        when(outbox.pendingRecording(recording)).thenReturn(stored);
        receive(message("recording", json.writeValueAsString(new RecordingEvent(recording, "other", false))));
        worker.consumeRecordings();
        verify(repository).recording(stored.callSid(), recording, true);
        verify(outbox).completeRecording(recording);
        assertThat(acknowledged().queueUrl()).isEqualTo("recordings");
    }

    private void receive(Message... messages) {
        when(sqs.receiveMessage(org.mockito.ArgumentMatchers.<Consumer<ReceiveMessageRequest.Builder>>any()))
                .thenReturn(ReceiveMessageResponse.builder().messages(List.of(messages)).build());
        when(sqs.deleteMessageBatch(org.mockito.ArgumentMatchers.<Consumer<DeleteMessageBatchRequest.Builder>>any()))
                .thenReturn(DeleteMessageBatchResponse.builder().build());
    }

    private DeleteMessageBatchRequest acknowledged() {
        var capture = ArgumentCaptor.<Consumer<DeleteMessageBatchRequest.Builder>>captor();
        verify(sqs).deleteMessageBatch(capture.capture());
        var request = DeleteMessageBatchRequest.builder();
        capture.getValue().accept(request);
        return request.build();
    }

    private static Message message(String id, String body) {
        return Message.builder().messageId(id).receiptHandle(id).body(body).build();
    }
}
