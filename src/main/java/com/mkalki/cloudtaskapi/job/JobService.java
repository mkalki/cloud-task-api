package com.mkalki.cloudtaskapi.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkalki.cloudtaskapi.context.RequestContextProvider;
import com.mkalki.cloudtaskapi.enums.AuditAction;
import com.mkalki.cloudtaskapi.enums.AuditResourceType;
import com.mkalki.cloudtaskapi.job.dto.CreateJobRequest;
import com.mkalki.cloudtaskapi.job.dto.JobResponse;
import com.mkalki.cloudtaskapi.job.dto.JobSummaryResponse;
import com.mkalki.cloudtaskapi.job.exception.ActiveJobLimitExceededException;
import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.job.exception.JobInWorkflowException;
import com.mkalki.cloudtaskapi.job.exception.JobNotCancellableException;
import com.mkalki.cloudtaskapi.job.exception.JobNotFoundException;
import com.mkalki.cloudtaskapi.job.handler.SubmitContext;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.realtime.JobEventPublisher;
import com.mkalki.cloudtaskapi.service.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class JobService {

    private static final Logger log = LoggerFactory.getLogger(JobService.class);

    static final int MAX_PAGE_SIZE = 100;
    static final int MAX_IDEMPOTENCY_KEY_LENGTH = 255;
    /** How often cancel re-reads and retries when another writer changes the status first. */
    static final int MAX_CANCEL_ATTEMPTS = 3;
    /**
     * The only fields a client may sort by. Anything else is rejected before it reaches JPA,
     * so a client cannot sort by payload (slow) or by a property it should not see.
     * A List, not a Set, so the error message lists them in a fixed order.
     */
    static final List<String> SORTABLE_FIELDS =
            List.of("createdAt", "updatedAt", "runAt", "priority", "status", "type");
    /** The client's value is never echoed back, so the message cannot carry injected text. */
    static final String INVALID_SORT_MESSAGE =
            "sort must be field or field,asc or field,desc, where field is one of " + SORTABLE_FIELDS;

    private final JobRepository jobRepository;
    private final JobAttemptRepository attemptRepository;
    private final ActiveJobLock activeJobLock;
    private final JobRequestValidator validator;
    private final JobStateMachine stateMachine;
    private final JobProperties properties;
    private final JobMapper mapper;
    private final AuditService auditService;
    private final RequestContextProvider requestContextProvider;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final QueueService queueService;
    private final JobEventPublisher eventPublisher;

    public JobService(
            JobRepository jobRepository,
            JobAttemptRepository attemptRepository,
            ActiveJobLock activeJobLock,
            JobRequestValidator validator,
            JobStateMachine stateMachine,
            JobProperties properties,
            JobMapper mapper,
            AuditService auditService,
            RequestContextProvider requestContextProvider,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager,
            QueueService queueService,
            JobEventPublisher eventPublisher
    ) {
        this.eventPublisher = eventPublisher;
        this.jobRepository = jobRepository;
        this.attemptRepository = attemptRepository;
        this.activeJobLock = activeJobLock;
        this.validator = validator;
        this.stateMachine = stateMachine;
        this.properties = properties;
        this.mapper = mapper;
        this.auditService = auditService;
        this.requestContextProvider = requestContextProvider;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.queueService = queueService;
    }

    /**
     * Not annotated with @Transactional on purpose. When two requests race on the same
     * Idempotency-Key, the loser's insert fails the unique index and PostgreSQL aborts
     * that transaction. The fallback read must therefore run after it ends.
     *
     * <p>There is no surrounding transaction, so the row is already committed when
     * transactionTemplate.execute returns. Only then is the job put in Redis.
     */
    public SubmitResult submit(CreateJobRequest request, String idempotencyKey) {
        return submitAs(currentUserId(), requestContextProvider.isCurrentUserAdmin(), request, idempotencyKey, true);
    }

    /**
     * The same path as {@link #submit}, for a caller that is not an HTTP request (the recurring-schedule
     * firer). The owner is passed in because there is no logged-in user, and no audit row is written because
     * the audit trail records the request context (user, IP address) that does not exist here.
     */
    public SubmitResult submitForOwner(Long ownerId, boolean ownerIsAdmin, CreateJobRequest request, String idempotencyKey) {
        return submitAs(ownerId, ownerIsAdmin, request, idempotencyKey, false);
    }

    private SubmitResult submitAs(
            Long userId, boolean admin, CreateJobRequest request, String idempotencyKey, boolean audit) {
        String key = normalizeKey(idempotencyKey);
        ValidatedJob validated = validator.validate(request, new SubmitContext(admin));

        if (key != null) {
            Optional<Job> existing = jobRepository.findByOwnerIdAndIdempotencyKey(userId, key);
            if (existing.isPresent()) {
                return new SubmitResult(mapper.toResponse(existing.get()), false);
            }
        }

        try {
            SubmitResult result = transactionTemplate.execute(status -> create(userId, key, validated, audit));
            if (result.created()) {
                enqueueQuietly(result.job());
                eventPublisher.publish(result.job().id(), JobStatus.PENDING);
            }
            return result;
        } catch (DataIntegrityViolationException e) {
            if (key == null) {
                throw e;
            }
            Job winner = jobRepository.findByOwnerIdAndIdempotencyKey(userId, key)
                    .orElseThrow(() -> e);
            return new SubmitResult(mapper.toResponse(winner), false);
        }
    }

    @Transactional(readOnly = true)
    public JobResponse get(UUID id) {
        Job job = findOwnedJob(id);
        List<JobAttempt> attempts =
                attemptRepository.findByJobIdOrderByStartedAtAscIdAsc(job.getId());
        return mapper.toResponse(job, attempts);
    }

    @Transactional(readOnly = true)
    public Page<JobSummaryResponse> list(JobStatus status, String type, int page, int size, String sort) {
        Specification<Job> spec = JobSpecification.byOwnerId(currentUserId());
        if (status != null) {
            spec = spec.and(JobSpecification.byStatus(status));
        }
        if (type != null && !type.isBlank()) {
            spec = spec.and(JobSpecification.byType(type.trim()));
        }
        return jobRepository.findAll(spec, toPageable(page, size, sort))
                .map(mapper::toSummary);
    }

    /**
     * PostgreSQL is authoritative: the row becomes CANCELLED first, and only the row decides
     * that the job never runs (the promoter and, from F3, the claim check it). Removing the job
     * from Redis after the commit is best effort. Cancelling an already cancelled job is a no-op.
     *
     * <p>The change is one conditional update ({@code WHERE status = <what we read>}), so a
     * worker that finishes the job between our read and our update wins: the update matches
     * no row, we read again, see SUCCEEDED and return 409. If another cancel won, we return 200.
     */
    public JobResponse cancel(UUID id) {
        JobResponse response = transactionTemplate.execute(status -> cancelInTransaction(id));
        try {
            queueService.remove(id);
        } catch (RuntimeException e) {
            log.warn("could not remove cancelled jobId={} from Redis, the promoter drops it later: {}",
                    id, e.toString());
        }
        return response;
    }

    private JobResponse cancelInTransaction(UUID id) {
        for (int i = 0; i < MAX_CANCEL_ATTEMPTS; i++) {
            Job job = findOwnedJob(id);
            if (job.getWorkflowId() != null) {
                // Its children would wait forever for a parent that never succeeds.
                throw new JobInWorkflowException("Job belongs to workflow " + job.getWorkflowId()
                        + ". Cancel the workflow instead: POST /api/v1/workflows/" + job.getWorkflowId() + "/cancel");
            }
            JobStatus previous = job.getStatus();

            if (previous == JobStatus.CANCELLED) {
                return mapper.toResponse(job);
            }
            if (previous.isTerminal()) {
                throw new JobNotCancellableException(
                        "Job is already " + previous + " and cannot be cancelled");
            }

            if (stateMachine.transitionIf(id, previous, JobStatus.CANCELLED, clock.instant())) {
                Job cancelled = findOwnedJob(id);
                // Sent after the transaction commits.
                eventPublisher.publish(id, JobStatus.CANCELLED);

                ObjectNode changes = objectMapper.createObjectNode();
                changes.put("jobId", cancelled.getId().toString());
                changes.put("type", cancelled.getType());
                changes.put("previousStatus", previous.name());
                auditService.log(AuditAction.JOB_CANCELLED, AuditResourceType.JOB, null, changes);

                log.info("job cancelled jobId={} type={} attempt={} previousStatus={}",
                        cancelled.getId(), cancelled.getType(), cancelled.getAttempt(), previous);
                return mapper.toResponse(cancelled);
            }
            // Another writer changed the status after our read. Loop: read again and decide.
        }
        throw new ObjectOptimisticLockingFailureException(Job.class, id);
    }

    /**
     * A Redis failure never fails the request: the row is committed, and the reconciler puts any
     * PENDING row that is missing from Redis back into jobs:scheduled.
     */
    private void enqueueQuietly(JobResponse job) {
        try {
            queueService.enqueueScheduled(job.id(), job.priority(), job.runAt().toEpochMilli());
        } catch (RuntimeException e) {
            log.warn("could not enqueue jobId={} in Redis, the reconciler repairs it: {}", job.id(), e.toString());
        }
    }

    private SubmitResult create(Long userId, String key, ValidatedJob validated, boolean audit) {
        // Held until this transaction commits, so the count below and the insert are not
        // interleaved with another submit from the same user.
        activeJobLock.lockFor(userId);

        // Look the key up again now that we hold the lock. A request with the same key may have
        // committed while we waited for it, and a retry must get that job back, never the 429
        // below. The check in submit() is only a fast path that skips the lock and transaction.
        if (key != null) {
            Optional<Job> existing = jobRepository.findByOwnerIdAndIdempotencyKey(userId, key);
            if (existing.isPresent()) {
                return new SubmitResult(mapper.toResponse(existing.get()), false);
            }
        }

        long active = jobRepository.countActiveByOwnerId(userId);
        if (active >= properties.maxActivePerUser()) {
            throw new ActiveJobLimitExceededException(
                    "Active job limit of " + properties.maxActivePerUser() + " reached");
        }

        Instant now = clock.instant();
        Job job = Job.newPending(UUID.randomUUID(), userId, validated, key, now);
        // Flush now so a duplicate Idempotency-Key fails inside this transaction callback.
        Job saved = jobRepository.saveAndFlush(job);

        // audit_logs.resource_id is a BIGINT and job ids are UUIDs, so the id goes in "changes".
        // The payload is never audited or logged: it may contain personal data.
        if (audit) {
            ObjectNode changes = objectMapper.createObjectNode();
            changes.put("jobId", saved.getId().toString());
            changes.put("type", saved.getType());
            auditService.log(AuditAction.JOB_SUBMITTED, AuditResourceType.JOB, null, changes);
        }

        log.info("job submitted jobId={} type={} attempt={}",
                saved.getId(), saved.getType(), saved.getAttempt());
        return new SubmitResult(mapper.toResponse(saved), true);
    }

    /** A job that is missing and a job owned by someone else both look like 404. */
    private Job findOwnedJob(UUID id) {
        return jobRepository.findByIdAndOwnerId(id, currentUserId())
                .orElseThrow(() -> new JobNotFoundException("Job not found"));
    }

    private Long currentUserId() {
        return requestContextProvider.getCurrentContext().userId();
    }

    private String normalizeKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        String key = idempotencyKey.trim();
        if (key.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new InvalidJobRequestException(
                    "Idempotency-Key cannot exceed " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        return key;
    }

    private Pageable toPageable(int page, int size, String sort) {
        if (page < 0) {
            throw new InvalidJobRequestException("page cannot be negative");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new InvalidJobRequestException("size must be between 1 and " + MAX_PAGE_SIZE);
        }

        String[] parts = sort.split(",", -1);
        String field = parts[0].trim();
        if (parts.length > 2 || !SORTABLE_FIELDS.contains(field)) {
            throw new InvalidJobRequestException(INVALID_SORT_MESSAGE);
        }
        String direction = parts.length == 2 ? parts[1].trim().toLowerCase(java.util.Locale.ROOT) : "asc";
        if (!direction.equals("asc") && !direction.equals("desc")) {
            throw new InvalidJobRequestException(INVALID_SORT_MESSAGE);
        }
        Sort sortObject = (direction.equals("desc") ? Sort.by(field).descending() : Sort.by(field).ascending())
                .and(Sort.by("id"));
        return PageRequest.of(page, size, sortObject);
    }
}
