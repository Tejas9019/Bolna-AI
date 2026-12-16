ALTER TABLE callback_requests
    ADD COLUMN publish_after TIMESTAMP(6) NULL,
    ADD INDEX ix_callback_publish (state, publish_after, due_at);

CREATE TABLE recording_outbox (
    recording_sid CHAR(34) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    call_sid CHAR(34) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    voicemail BOOLEAN NOT NULL,
    publish_after TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX ix_recording_outbox_due (publish_after)
);
