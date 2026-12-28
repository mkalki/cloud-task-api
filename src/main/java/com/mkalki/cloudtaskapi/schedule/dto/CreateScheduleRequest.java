package com.mkalki.cloudtaskapi.schedule.dto;

import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "A job template that is submitted every time the cron expression fires.")
public record CreateScheduleRequest(

        @Schema(description = "Registered job type.", example = "demo.work")
        @NotBlank(message = "Job type is required")
        @Size(max = 100, message = "Job type cannot exceed 100 characters")
        String type,

        @Schema(description = "JSON payload for every job, at most 64 KB.", example = "{\"durationMs\": 500}")
        JsonNode payload,

        @Schema(description = "0 (lowest) to 9 (highest). Defaults to 5.", example = "5")
        @Min(value = 0, message = "Priority must be between 0 and 9")
        @Max(value = 9, message = "Priority must be between 0 and 9")
        Integer priority,

        @Schema(description = "Six fields: second minute hour day-of-month month day-of-week. "
                + "Fires at most once a minute.", example = "0 0 9 * * MON-FRI")
        @NotBlank(message = "cron is required")
        @Size(max = 100, message = "cron cannot exceed 100 characters")
        String cron,

        @Schema(description = "IANA time zone the cron is read in. Defaults to UTC.", example = "Europe/Berlin")
        @Size(max = 64, message = "timezone cannot exceed 64 characters")
        String timezone
) {
}
