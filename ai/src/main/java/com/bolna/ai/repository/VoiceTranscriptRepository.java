package com.bolna.ai.repository;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Profile("mysql")
@ConditionalOnProperty(name = "bolna.twilio.transcript.enabled", havingValue = "true")
@DependsOnDatabaseInitialization
public class VoiceTranscriptRepository {
    private final JdbcTemplate jdbc;

    VoiceTranscriptRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void open(String callSid) {
        jdbc.update("""
                INSERT INTO voice_calls (call_sid) VALUES (?)
                ON DUPLICATE KEY UPDATE call_sid = call_sid
                """, callSid);
    }

    @Transactional
    public void append(String callSid, String speaker, String utterance) {
        open(callSid);
        jdbc.update("""
                INSERT INTO voice_transcript_entries (call_sid, speaker, utterance)
                VALUES (?, ?, ?)
                """, callSid, speaker, utterance);
    }
}
