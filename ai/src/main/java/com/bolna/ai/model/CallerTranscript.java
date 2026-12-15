package com.bolna.ai.model;

public record CallerTranscript(String text) {
    public static final int MAX_LENGTH = 8_000;

    public CallerTranscript {
        if (text == null || text.isBlank() || text.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("Caller transcript is blank or too long");
        }
    }
}
