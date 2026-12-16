CREATE TABLE voice_calls (
    call_sid CHAR(34) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    user_id BIGINT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_voice_calls_user FOREIGN KEY (user_id) REFERENCES users(id)
);

CREATE TABLE voice_transcript_entries (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    call_sid CHAR(34) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    speaker VARCHAR(16) CHARACTER SET ascii NOT NULL,
    utterance TEXT CHARACTER SET utf8mb4 NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_voice_transcript_call FOREIGN KEY (call_sid) REFERENCES voice_calls(call_sid),
    INDEX ix_voice_transcript_order (call_sid, id)
);
