package com.mkalki.cloudtaskapi.workflow.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/** {@code to} runs only after {@code from} has succeeded. Both are job keys of the same workflow. */
public record DependencyRequest(
        @Schema(example = "fetch") String from,
        @Schema(example = "report") String to
) {
}
