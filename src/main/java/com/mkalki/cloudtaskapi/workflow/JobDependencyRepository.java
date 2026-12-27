package com.mkalki.cloudtaskapi.workflow;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The edges of workflow graphs (table job_dependencies). Plain JDBC: an edge is two ids and needs no entity.
 * The JDBC calls join the surrounding JPA transaction, like {@link com.mkalki.cloudtaskapi.job.ActiveJobLock}.
 */
@Repository
public class JobDependencyRepository {

    /** {@code jobId} runs only after {@code dependsOnJobId} has succeeded. */
    public record Dependency(UUID jobId, UUID dependsOnJobId) {
    }

    private final JdbcTemplate jdbc;

    public JobDependencyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insertAll(List<Dependency> dependencies) {
        if (dependencies.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(
                "insert into job_dependencies (job_id, depends_on_job_id) values (?, ?)",
                dependencies,
                dependencies.size(),
                (statement, dependency) -> {
                    statement.setObject(1, dependency.jobId());
                    statement.setObject(2, dependency.dependsOnJobId());
                });
    }

    /** The jobs that wait for {@code parentId} directly. */
    public List<UUID> childIdsOf(UUID parentId) {
        return jdbc.query(
                "select job_id from job_dependencies where depends_on_job_id = ?",
                (rs, row) -> rs.getObject("job_id", UUID.class),
                parentId);
    }

    /**
     * Every job that waits for {@code parentId}, directly or through other jobs. UNION (not UNION ALL) drops repeats,
     * so the recursion stops even on a graph that reaches a job twice. A workflow has at most 100 jobs.
     */
    public List<UUID> descendantIdsOf(UUID parentId) {
        return jdbc.query("""
                        with recursive descendants(id) as (
                            select d.job_id from job_dependencies d where d.depends_on_job_id = ?
                            union
                            select d.job_id from job_dependencies d
                              join descendants on d.depends_on_job_id = descendants.id
                        )
                        select id from descendants
                        """,
                (rs, row) -> rs.getObject("id", UUID.class),
                parentId);
    }

    /** Every edge of the workflow. */
    public List<Dependency> findByWorkflowId(UUID workflowId) {
        return jdbc.query("""
                        select d.job_id, d.depends_on_job_id
                          from job_dependencies d
                          join jobs j on j.id = d.job_id
                         where j.workflow_id = ?
                        """,
                (rs, row) -> new Dependency(
                        rs.getObject("job_id", UUID.class), rs.getObject("depends_on_job_id", UUID.class)),
                workflowId);
    }

    /** For every job of the workflow that has parents: its parents. Roots are not in the map. */
    public Map<UUID, List<UUID>> parentsByJob(UUID workflowId) {
        Map<UUID, List<UUID>> parents = new HashMap<>();
        for (Dependency dependency : findByWorkflowId(workflowId)) {
            parents.computeIfAbsent(dependency.jobId(), id -> new ArrayList<>()).add(dependency.dependsOnJobId());
        }
        return parents;
    }
}
