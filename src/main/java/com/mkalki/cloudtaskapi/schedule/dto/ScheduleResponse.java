package com.mkalki.cloudtaskapi.schedule.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.mkalki.cloudtaskapi.schedule.RecurringSchedule;

import java.time.Instant;
import java.util.UUID;

public record ScheduleResponse(
        UUID id,
        String type,
        JsonNode payload,
        int priority,
        String cron,
        String timezone,
        Instant nextFireAt,
        Instant lastFireAt,
        Instant createdAt
) {
    public static ScheduleResponse from(RecurringSchedule schedule) {
        return new ScheduleResponse(
                schedule.getId(),
                schedule.getType(),
                schedule.getPayload(),
                schedule.getPriority(),
                schedule.getCron(),
                schedule.getTimezone(),
                schedule.getNextFireAt(),
                schedule.getLastFireAt(),
                schedule.getCreatedAt());
    }
}
