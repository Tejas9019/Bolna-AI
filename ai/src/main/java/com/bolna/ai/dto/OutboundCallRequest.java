package com.bolna.ai.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record OutboundCallRequest(@NotBlank @Pattern(regexp = "\\+[1-9][0-9]{1,14}") String to) {
}
