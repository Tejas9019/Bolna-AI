package com.bolna.ai.dto;

import com.bolna.ai.model.CallerTranscript;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record TextTurnRequest(
        @NotBlank @Size(max = CallerTranscript.MAX_LENGTH) String transcript) {
}
