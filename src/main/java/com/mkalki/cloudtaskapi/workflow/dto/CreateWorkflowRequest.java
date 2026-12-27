package com.mkalki.cloudtaskapi.workflow.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * A workflow submit. The graph rules (unique keys, known keys, no cycle, limits) are checked by
 * {@link com.mkalki.cloudtaskapi.workflow.DagValidator}, so the messages can name the offending keys.
 */
@Schema(description = "A graph of jobs. A dependency {from, to} means: run 'to' only after 'from' has succeeded.")
public record CreateWorkflowRequest(
        @Schema(description = "A name for your own reference.", example = "nightly-report")
        @NotBlank(message = "Workflow name is required")
        @Size(max = 100, message = "Workflow name cannot exceed 100 characters")
        String name,

        @Schema(description = "1 to 100 jobs.")
        @NotNull(message = "jobs is required")
        List<@NotNull(message = "A job cannot be null") @Valid WorkflowJobRequest> jobs,

        @Schema(description = "At most 500 dependencies. May be left out for independent jobs.")
        List<DependencyRequest> dependencies
) {
}
