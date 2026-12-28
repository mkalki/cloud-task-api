package com.mkalki.cloudtaskapi.schedule;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Settings under {@code cloudtask.schedules.*}.
 *
 * @param maxPerUser   most recurring schedules one user may hold
 * @param minInterval  shortest allowed gap between two fires of one schedule
 * @param batchSize    most due schedules one poll handles
 * @param repairAfter  how old a fire without a job must be before a poll creates the job for it
 * @param repairWindow how long after the fire a poll keeps trying to create the missing job
 */
@ConfigurationProperties(prefix = "cloudtask.schedules")
public record ScheduleProperties(
        @DefaultValue("20") int maxPerUser,
        @DefaultValue("PT1M") Duration minInterval,
        @DefaultValue("100") int batchSize,
        @DefaultValue("PT30S") Duration repairAfter,
        @DefaultValue("PT10M") Duration repairWindow
) {
}
