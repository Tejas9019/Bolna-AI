package com.bolna.ai.model;

import java.util.regex.Pattern;

public enum Delivery {
    NEUTRAL(1.0, 0, "Speak naturally."),
    CALM(0.85, 600, "Speak softly and warmly, with a slightly lower pitch."),
    BRISK(1.2, 0, "Speak briskly and clearly, with minimal pauses.");

    private static final Pattern DISTRESS = Pattern.compile(
            "\\b(?:lost\\s+my\\s+job|laid\\s+off|can'?t\\s+pay|can'?t\\s+afford|no\\s+money)\\b"
                    + "|\\bfinancial(?:ly)?\\s+(?:trouble|difficult|struggl)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HURRY = Pattern.compile(
            "\\b(?:i'?m\\s+driving|make\\s+it\\s+quick|in\\s+a\\s+hurry|no\\s+time|real\\s+quick|hurry\\s+up)\\b",
            Pattern.CASE_INSENSITIVE);

    private final double speed;
    private final int leadingPauseMs;
    private final String instructions;

    Delivery(double speed, int leadingPauseMs, String instructions) {
        this.speed = speed;
        this.leadingPauseMs = leadingPauseMs;
        this.instructions = instructions;
    }

    public double speed() {
        return speed;
    }

    public int leadingPauseMs() {
        return leadingPauseMs;
    }

    public String instructions() {
        return instructions;
    }

    public static Delivery detect(String transcript) {
        String normalized = transcript.replace('’', '\'');
        if (DISTRESS.matcher(normalized).find()) {
            return CALM;
        }
        if (HURRY.matcher(normalized).find()) {
            return BRISK;
        }
        return NEUTRAL;
    }
}
