package com.bolna.ai.telephony;

import java.util.ArrayList;
import java.util.List;

final class SpeechSegments {
    private static final int MAX_SEGMENT = 240;
    private final StringBuilder pending = new StringBuilder();

    List<String> append(String delta) {
        List<String> complete = new ArrayList<>();
        for (int index = 0; index < delta.length(); index++) {
            char next = delta.charAt(index);
            if (Character.isWhitespace(next) && !pending.isEmpty()
                    && (pending.length() >= MAX_SEGMENT || ".?!".indexOf(pending.charAt(pending.length() - 1)) >= 0)) {
                complete.add(finish());
            }
            pending.append(next);
        }
        return complete;
    }

    String finish() {
        String text = pending.toString().strip();
        pending.setLength(0);
        return text;
    }
}
