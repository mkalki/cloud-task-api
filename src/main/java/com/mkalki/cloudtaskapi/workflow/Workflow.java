package com.mkalki.cloudtaskapi.workflow;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * A graph of jobs submitted together. It has no status column: the status is derived from its jobs
 * ({@link WorkflowStatus#derive}), so it can never disagree with them.
 */
@Entity
@Table(name = "workflows")
public class Workflow {

    @Id
    private UUID id;

    private Long ownerId;
    private String name;
    private Instant createdAt;

    protected Workflow() {
    }

    public Workflow(UUID id, Long ownerId, String name, Instant createdAt) {
        this.id = id;
        this.ownerId = ownerId;
        this.name = name;
        this.createdAt = createdAt;
    }

    public UUID getId() {
        return id;
    }

    public Long getOwnerId() {
        return ownerId;
    }

    public String getName() {
        return name;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
