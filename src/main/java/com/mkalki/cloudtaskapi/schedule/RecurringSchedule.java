package com.mkalki.cloudtaskapi.schedule;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * A job template and the next time it fires. {@code nextFireAt} is changed only by the conditional update in
 * {@link ScheduleRepository#advance}, so this entity has no setters.
 */
@Entity
@Table(name = "recurring_schedules")
public class RecurringSchedule {

    @Id
    private UUID id;
    private Long ownerId;
    private String type;

    @JdbcTypeCode(SqlTypes.JSON)
    private JsonNode payload;

    @JdbcTypeCode(SqlTypes.SMALLINT)
    private int priority;
    private String cron;
    private String timezone;
    private Instant nextFireAt;
    private Instant lastFireAt;
    private Instant createdAt;

    protected RecurringSchedule() {
    }

    public RecurringSchedule(UUID id, Long ownerId, String type, JsonNode payload, int priority,
                             String cron, String timezone, Instant nextFireAt, Instant createdAt) {
        this.id = id;
        this.ownerId = ownerId;
        this.type = type;
        this.payload = payload;
        this.priority = priority;
        this.cron = cron;
        this.timezone = timezone;
        this.nextFireAt = nextFireAt;
        this.createdAt = createdAt;
    }

    public UUID getId() {
        return id;
    }

    public Long getOwnerId() {
        return ownerId;
    }

    public String getType() {
        return type;
    }

    public JsonNode getPayload() {
        return payload;
    }

    public int getPriority() {
        return priority;
    }

    public String getCron() {
        return cron;
    }

    public String getTimezone() {
        return timezone;
    }

    public Instant getNextFireAt() {
        return nextFireAt;
    }

    public Instant getLastFireAt() {
        return lastFireAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
