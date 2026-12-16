package com.bolna.ai.repository;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Profile("mysql")
@ConditionalOnProperty(name = {"bolna.twilio.enabled", "bolna.callbacks.enabled"}, havingValue = "true")
@DependsOnDatabaseInitialization
public class CallbackRepository {
    private final JdbcTemplate jdbc;

    CallbackRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long userId(String issuer, String subject) {
        return jdbc.queryForObject("SELECT id FROM users WHERE issuer = ? AND subject = ?", Long.class,
                issuer.getBytes(StandardCharsets.UTF_8), subject.getBytes(StandardCharsets.UTF_8));
    }

    public boolean enqueue(long userId, String phone) {
        try {
            jdbc.update("INSERT INTO callback_requests (user_id, phone) VALUES (?, ?)", userId, phone);
            return true;
        } catch (DuplicateKeyException alreadyScheduled) {
            return false;
        }
    }

    public List<Job> due() {
        return jdbc.query("""
                SELECT id, phone, state, attempt FROM callback_requests
                WHERE state IN ('pending', 'sms_pending') AND due_at <= CURRENT_TIMESTAMP(6)
                ORDER BY (state = 'sms_pending') DESC, due_at, id LIMIT 20
                """, (row, index) -> new Job(row.getLong("id"), row.getString("phone"),
                        "sms_pending".equals(row.getString("state")), row.getInt("attempt")));
    }

    public boolean claim(Job job, UUID dispatch) {
        if (job.sms()) {
            return jdbc.update("""
                UPDATE callback_requests SET state = 'sms_sending', dispatch_id = ?,
                    due_at = CURRENT_TIMESTAMP(6)
                WHERE id = ? AND state = 'sms_pending' AND attempt = ?
                    """, dispatch.toString(), job.id(), job.attempt()) == 1;
        }
        return jdbc.update("""
                UPDATE callback_requests SET state = 'dialing', dispatch_id = ?, attempt = attempt + 1,
                    last_attempt_at = CURRENT_TIMESTAMP(6), machine_detected = FALSE
                WHERE id = ? AND state = 'pending' AND attempt = ? AND attempt < 3
                    AND due_at <= CURRENT_TIMESTAMP(6)
                """, dispatch.toString(), job.id(), job.attempt()) == 1;
    }

    @Transactional
    public void bindCall(UUID dispatch, String callSid) {
        jdbc.update("""
                INSERT INTO voice_calls (call_sid, user_id)
                SELECT ?, user_id FROM callback_requests WHERE dispatch_id = ?
                ON DUPLICATE KEY UPDATE user_id = COALESCE(voice_calls.user_id,
                    (SELECT user_id FROM callback_requests WHERE dispatch_id = ?))
                """, callSid, dispatch.toString(), dispatch.toString());
    }

    public void finishCall(UUID dispatch, boolean missed) {
        jdbc.update("""
                UPDATE callback_requests SET
                    state = CASE WHEN ? = FALSE AND machine_detected = FALSE THEN 'completed'
                                 WHEN attempt = 3 THEN 'sms_pending' ELSE 'pending' END,
                    due_at = CASE WHEN attempt < 3 THEN last_attempt_at + INTERVAL 24 HOUR
                                  ELSE CURRENT_TIMESTAMP(6) END,
                    dispatch_id = NULL, publish_after = NULL
                WHERE dispatch_id = ? AND state IN ('dialing', 'needs_review')
                """, missed, dispatch.toString());
    }

    public void machineDetected(UUID dispatch) {
        jdbc.update("""
                UPDATE callback_requests SET machine_detected = TRUE
                WHERE dispatch_id = ? AND state IN ('dialing', 'needs_review')
                """, dispatch.toString());
    }

    public void smsSent(UUID dispatch) {
        jdbc.update("UPDATE callback_requests SET state = 'sms_sent' WHERE dispatch_id = ? AND state = 'sms_sending'",
                dispatch.toString());
    }

    public void needsReview(UUID dispatch) {
        jdbc.update("""
                UPDATE callback_requests SET state = 'needs_review'
                WHERE dispatch_id = ? AND state IN ('dialing', 'sms_sending')
                """, dispatch.toString());
    }

    public void flagStalled() {
        jdbc.update("""
                UPDATE callback_requests SET state = 'needs_review'
                WHERE (state = 'dialing' AND last_attempt_at < CURRENT_TIMESTAMP(6) - INTERVAL 2 HOUR)
                   OR (state = 'sms_sending' AND due_at < CURRENT_TIMESTAMP(6) - INTERVAL 2 HOUR)
                """);
    }

    @Transactional
    public void recording(String callSid, String recordingSid, boolean voicemail) {
        jdbc.update("""
                INSERT INTO voice_calls (call_sid) VALUES (?) ON DUPLICATE KEY UPDATE call_sid = call_sid
                """, callSid);
        jdbc.update("""
                INSERT INTO voice_recordings (recording_sid, call_sid, voicemail) VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE recording_sid = recording_sid
                """, recordingSid, callSid, voicemail);
    }

    public List<Map<String, Object>> voicemailInbox() {
        return jdbc.queryForList("""
                SELECT recording_sid, call_sid, created_at FROM voice_recordings
                WHERE voicemail = TRUE ORDER BY created_at DESC LIMIT 100
                """);
    }

    public boolean recordingExists(String recordingSid, Long userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM voice_recordings r JOIN voice_calls c ON c.call_sid = r.call_sid
                    WHERE r.recording_sid = ? AND (? IS NULL OR c.user_id = ?)
                )
                """, Boolean.class, recordingSid, userId, userId));
    }

    public List<Map<String, Object>> recordings(long userId) {
        return jdbc.queryForList("""
                SELECT r.recording_sid, r.call_sid, r.created_at
                FROM voice_recordings r JOIN voice_calls c ON c.call_sid = r.call_sid
                WHERE c.user_id = ? ORDER BY r.created_at DESC LIMIT 100
                """, userId);
    }

    public List<Map<String, Object>> callTranscript(String callSid) {
        return jdbc.queryForList("""
                SELECT speaker, utterance, created_at FROM voice_transcript_entries
                WHERE call_sid = ? ORDER BY id
                """, callSid);
    }

    public List<Map<String, Object>> history(long userId) {
        return jdbc.queryForList("""
                SELECT c.call_sid, e.speaker, e.utterance, e.created_at
                FROM voice_calls c JOIN voice_transcript_entries e ON e.call_sid = c.call_sid
                WHERE c.user_id = ? ORDER BY e.id DESC LIMIT 200
                """, userId);
    }

    public record Job(long id, String phone, boolean sms, int attempt) {}
}
