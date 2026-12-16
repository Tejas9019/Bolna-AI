package com.bolna.ai.repository;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@Profile("mysql")
@ConditionalOnProperty(name = {"bolna.twilio.enabled", "bolna.callbacks.enabled", "bolna.aws.jobs.enabled"},
        havingValue = "true")
@DependsOnDatabaseInitialization
public class VoiceJobOutbox {
    private final JdbcTemplate jdbc;

    VoiceJobOutbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<CallbackJob> callbacksToPublish() {
        return jdbc.query("""
                SELECT id, attempt, state FROM callback_requests
                WHERE state IN ('pending', 'sms_pending') AND due_at <= CURRENT_TIMESTAMP(6)
                    AND (publish_after IS NULL OR publish_after <= CURRENT_TIMESTAMP(6))
                ORDER BY (state = 'sms_pending') DESC, due_at, id LIMIT 10
                """, (row, index) -> new CallbackJob(row.getLong("id"), row.getInt("attempt"),
                        "sms_pending".equals(row.getString("state"))));
    }

    public boolean reservePublish(CallbackJob job) {
        return jdbc.update("""
                UPDATE callback_requests SET publish_after = CURRENT_TIMESTAMP(6) + INTERVAL 90 SECOND
                WHERE id = ? AND attempt = ? AND state = ? AND due_at <= CURRENT_TIMESTAMP(6)
                    AND (publish_after IS NULL OR publish_after <= CURRENT_TIMESTAMP(6))
                """, job.id(), job.attempt(), job.sms() ? "sms_pending" : "pending") == 1;
    }

    public CallbackRepository.Job callback(CallbackJob job) {
        return jdbc.query("""
                SELECT phone FROM callback_requests
                WHERE id = ? AND attempt = ? AND state = ? AND due_at <= CURRENT_TIMESTAMP(6)
                """, (row, index) -> new CallbackRepository.Job(job.id(), row.getString("phone"),
                        job.sms(), job.attempt()), job.id(), job.attempt(), job.sms() ? "sms_pending" : "pending")
                .stream().findFirst().orElse(null);
    }

    public void enqueueRecording(String callSid, String recordingSid, boolean voicemail) {
        jdbc.update("""
                INSERT INTO recording_outbox (recording_sid, call_sid, voicemail)
                SELECT ?, ?, ? WHERE NOT EXISTS (SELECT 1 FROM voice_recordings WHERE recording_sid = ?)
                ON DUPLICATE KEY UPDATE recording_sid = recording_sid
                """, recordingSid, callSid, voicemail, recordingSid);
    }

    public List<RecordingEvent> recordingsToPublish() {
        return jdbc.query("""
                SELECT recording_sid, call_sid, voicemail FROM recording_outbox
                WHERE publish_after <= CURRENT_TIMESTAMP(6) ORDER BY publish_after LIMIT 10
                """, (row, index) -> new RecordingEvent(row.getString("recording_sid"),
                        row.getString("call_sid"), row.getBoolean("voicemail")));
    }

    public boolean reserveRecording(String recordingSid) {
        return jdbc.update("""
                UPDATE recording_outbox SET publish_after = CURRENT_TIMESTAMP(6) + INTERVAL 90 SECOND
                WHERE recording_sid = ? AND publish_after <= CURRENT_TIMESTAMP(6)
                """, recordingSid) == 1;
    }

    public void recordingPublished(String recordingSid) {
        jdbc.update("""
                UPDATE recording_outbox SET publish_after = CURRENT_TIMESTAMP(6) + INTERVAL 10 MINUTE
                WHERE recording_sid = ?
                """, recordingSid);
    }

    public RecordingEvent pendingRecording(String recordingSid) {
        return jdbc.query("""
                SELECT recording_sid, call_sid, voicemail FROM recording_outbox WHERE recording_sid = ?
                """, (row, index) -> new RecordingEvent(row.getString("recording_sid"),
                        row.getString("call_sid"), row.getBoolean("voicemail")), recordingSid)
                .stream().findFirst().orElse(null);
    }

    public void completeRecording(String recordingSid) {
        jdbc.update("DELETE FROM recording_outbox WHERE recording_sid = ?", recordingSid);
    }

    public record CallbackJob(long id, int attempt, boolean sms) {}

    public record RecordingEvent(String recordingSid, String callSid, boolean voicemail) {}
}
