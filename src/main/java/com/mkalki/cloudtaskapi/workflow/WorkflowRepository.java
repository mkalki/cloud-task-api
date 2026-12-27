package com.mkalki.cloudtaskapi.workflow;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface WorkflowRepository extends JpaRepository<Workflow, UUID> {

    Optional<Workflow> findByIdAndOwnerId(UUID id, Long ownerId);

    /**
     * Locks the workflow row until the surrounding transaction ends. Everything that changes the graph state of a
     * workflow (a job succeeds or dies, cancel, admin retry) takes this lock first, so those changes run one at a
     * time per workflow. Call it through {@link WorkflowProgress#lock} only.
     */
    @Query(value = "select id from workflows where id = :id for update", nativeQuery = true)
    Optional<UUID> lockById(@Param("id") UUID id);
}
