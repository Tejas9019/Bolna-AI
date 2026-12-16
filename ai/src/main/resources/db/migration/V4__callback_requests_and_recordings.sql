CREATE TABLE callback_requests (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    phone VARCHAR(16) CHARACTER SET ascii NOT NULL,
    state VARCHAR(24) CHARACTER SET ascii NOT NULL DEFAULT 'pending',
    attempt INT NOT NULL DEFAULT 0,
    machine_detected BOOLEAN NOT NULL DEFAULT FALSE,
    dispatch_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    due_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    last_attempt_at TIMESTAMP(6) NULL,
    active_user_id BIGINT GENERATED ALWAYS AS (
        CASE WHEN state IN ('pending', 'dialing', 'sms_pending', 'sms_sending', 'needs_review')
             THEN user_id ELSE NULL END
    ) STORED,
    CONSTRAINT fk_callback_user FOREIGN KEY (user_id) REFERENCES users(id),
    UNIQUE KEY uq_callback_dispatch (dispatch_id),
    UNIQUE KEY uq_callback_active_user (active_user_id),
    INDEX ix_callback_due (state, due_at)
);

CREATE TABLE voice_recordings (
    recording_sid CHAR(34) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    call_sid CHAR(34) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    voicemail BOOLEAN NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_recording_call FOREIGN KEY (call_sid) REFERENCES voice_calls(call_sid),
    INDEX ix_voice_recording_call (call_sid)
);
