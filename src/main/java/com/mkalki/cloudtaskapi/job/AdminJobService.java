package com.mkalki.cloudtaskapi.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkalki.cloudtaskapi.enums.AuditAction;
import com.mkalki.cloudtaskapi.enums.AuditResourceType;
import com.mkalki.cloudtaskapi.job.dto.AdminJobResponse;
import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.job.exception.JobInWorkflowException;
import com.mkalki.cloudtaskapi.job.exception.JobNotDeadException;
import com.mkalki.cloudtaskapi.job.exception.JobNotFoundException;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.realtime.JobEventPublisher;
import com.mkalki.cloudtaskapi.service.AuditService;
import com.mkalki.cloudtaskapi.workflow.ReadyJob;
import com.mkalki.cloudtaskapi.workflow.WorkflowProgress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What administrators do with the dead-letter queue (the jobs in status DEAD): list, retry, delete.
 * Every call is audited. The SecurityConfig rule for /api/v1/admin/** keeps everyone else out.
 *
 * <p>Retry does not count against cloudtask.jobs.max-active-per-user. The cap protects the system from a
 * user who submits too much; an administrator re-opening one job is a deliberate operator action and must not
 * fail with 429 because the owner happens to be at the cap. The cap is checked at submit time only.
 *
 * <p>Delete removes only DEAD rows. Any other status could still be running or be needed by a workflow.
 */
@Service
@Profile("api")
public class AdminJobService {

    private static final Logger log = LoggerFactory.getLogger(AdminJobService.class);

    static final int MAX_PAGE_SIZE = 100;

    private final JobRepository jobRepository;
    private final JobStateMachine stateMachine;
    private final WorkflowProgress workflowProgress;
    private final QueueService queueService;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final JobEventPublisher eventPublisher;

    public AdminJobService(
            JobRepository jobRepository,
            JobStateMachine stateMachine,
            WorkflowProgress workflowProgress,
            QueueService queueService,
            AuditService auditService,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager,
            JobEventPublisher eventPublisher
    ) {
        this.eventPublisher = eventPublisher;
        this.jobRepository = jobRepository;
        this.stateMachine = stateMachine;
        this.workflowProgress = workflowProgress;
        this.queueService = queueService;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** Jobs of every owner in the given status, most recently changed first. */
    public Page<AdminJobResponse> list(JobStatus status, int page, int size) {
        if (page < 0) {
            throw new InvalidJobRequestException("page cannot be negative");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new InvalidJobRequestException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
        Specification<Job> spec = JobSpecification.byStatus(status);
        PageRequest pageable = PageRequest.of(page, size, Sort.by("updatedAt").descending().and(Sort.by("id")));
        Page<AdminJobResponse> result = transactionTemplate.execute(
                tx -> jobRepository.findAll(spec, pageable).map(this::toResponse));

        ObjectNode changes = objectMapper.createObjectNode();
        changes.put("status", status.name());
        changes.put("page", page);
        changes.put("size", size);
        changes.put("returned", result.getNumberOfElements());
        auditService.log(AuditAction.ADMIN_JOBS_VIEWED, AuditResourceType.JOB, null, changes);
        return result;
    }

    /**
     * DEAD to PENDING with attempt = 0 and run_at = now, in one conditional update. The old attempt rows stay as
     * history; the new run's attempts start again at attempt_no 1 and are listed after the old ones (by start time).
     * The row and the audit entry commit together; Redis comes after the commit and a miss is repaired by the
     * reconciler, like at submit.
     */
    public AdminJobResponse retry(UUID id) {
        Instant now = clock.instant();
        Retried retried = transactionTemplate.execute(tx -> {
            Job before = find(id);
            UUID workflowId = before.getWorkflowId();
            if (workflowId != null) {
                // Its UPSTREAM_FAILED descendants re-open too: lock the workflow first (WorkflowProgress.lock).
                workflowProgress.lock(workflowId);
            }
            if (!stateMachine.reopen(id, now)) {
                throw new JobNotDeadException("Job is " + currentStatus(id) + ", only a DEAD job can be retried");
            }
            eventPublisher.publish(id, JobStatus.PENDING);
            List<ReadyJob> ready = workflowId == null
                    ? List.of()
                    : workflowProgress.reopenDescendants(workflowId, id, now);
            auditService.log(AuditAction.ADMIN_JOB_RETRIED, AuditResourceType.JOB, null, changesFor(before));
            return new Retried(toResponse(find(id)), ready);
        });
        AdminJobResponse response = retried.response();
        workflowProgress.enqueue(retried.ready());

        log.info("job retried by admin jobId={} type={} attempt={}", response.id(), response.type(), response.attempt());
        try {
            // A stale processing entry would make the promoter drop the job instead of readying it.
            queueService.release(id);
            queueService.enqueueScheduled(id, response.priority(), response.runAt().toEpochMilli());
        } catch (RuntimeException e) {
            log.warn("could not enqueue retried jobId={} in Redis, the reconciler repairs it: {}", id, e.toString());
        }
        return response;
    }

    /** Permanently removes a DEAD job and its attempts. */
    public void delete(UUID id) {
        transactionTemplate.executeWithoutResult(tx -> {
            Job job = find(id);
            if (job.getWorkflowId() != null) {
                // Its descendants would lose a parent and the workflow its history. Retry it instead.
                throw new JobInWorkflowException("Job belongs to workflow " + job.getWorkflowId()
                        + " and cannot be deleted on its own");
            }
            if (jobRepository.deleteByIdIfStatus(id, JobStatus.DEAD) != 1) {
                throw new JobNotDeadException("Job is " + currentStatus(id) + ", only a DEAD job can be deleted");
            }
            auditService.log(AuditAction.ADMIN_JOB_DELETED, AuditResourceType.JOB, null, changesFor(job));
        });
        log.info("job deleted by admin jobId={}", id);
    }

    private Job find(UUID id) {
        return jobRepository.findById(id).orElseThrow(() -> new JobNotFoundException("Job not found"));
    }

    /** The status for the 409 message. A row that vanished in between is reported as a 404. */
    private JobStatus currentStatus(UUID id) {
        return jobRepository.findStatusById(id).orElseThrow(() -> new JobNotFoundException("Job not found"));
    }

    private ObjectNode changesFor(Job job) {
        ObjectNode changes = objectMapper.createObjectNode();
        changes.put("jobId", job.getId().toString());
        changes.put("ownerId", job.getOwnerId());
        changes.put("type", job.getType());
        return changes;
    }

    /** @param ready workflow descendants that became PENDING, enqueued after the commit */
    private record Retried(AdminJobResponse response, List<ReadyJob> ready) {
    }

    private AdminJobResponse toResponse(Job job) {
        return new AdminJobResponse(
                job.getId(),
                job.getOwnerId(),
                job.getType(),
                job.getStatus(),
                job.getPriority(),
                job.getAttempt(),
                job.getMaxAttempts(),
                job.getRunAt(),
                job.getLastError(),
                job.getStartedAt(),
                job.getFinishedAt(),
                job.getCreatedAt(),
                job.getUpdatedAt());
    }
}
