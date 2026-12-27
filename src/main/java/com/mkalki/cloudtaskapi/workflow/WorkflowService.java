package com.mkalki.cloudtaskapi.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkalki.cloudtaskapi.context.RequestContextProvider;
import com.mkalki.cloudtaskapi.enums.AuditAction;
import com.mkalki.cloudtaskapi.enums.AuditResourceType;
import com.mkalki.cloudtaskapi.job.ActiveJobLock;
import com.mkalki.cloudtaskapi.job.Job;
import com.mkalki.cloudtaskapi.job.JobProperties;
import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobRequestValidator;
import com.mkalki.cloudtaskapi.job.JobStateMachine;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.job.ValidatedJob;
import com.mkalki.cloudtaskapi.job.dto.CreateJobRequest;
import com.mkalki.cloudtaskapi.job.exception.ActiveJobLimitExceededException;
import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.job.exception.PayloadTooLargeException;
import com.mkalki.cloudtaskapi.job.handler.SubmitContext;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.realtime.JobEventPublisher;
import com.mkalki.cloudtaskapi.service.AuditService;
import com.mkalki.cloudtaskapi.workflow.JobDependencyRepository.Dependency;
import com.mkalki.cloudtaskapi.workflow.dto.CreateWorkflowRequest;
import com.mkalki.cloudtaskapi.workflow.dto.DependencyRequest;
import com.mkalki.cloudtaskapi.workflow.dto.WorkflowJobRequest;
import com.mkalki.cloudtaskapi.workflow.dto.WorkflowJobResponse;
import com.mkalki.cloudtaskapi.workflow.dto.WorkflowResponse;
import com.mkalki.cloudtaskapi.workflow.exception.WorkflowFinishedException;
import com.mkalki.cloudtaskapi.workflow.exception.WorkflowNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Submit, read and cancel workflows (PRD FR-5.1 to FR-5.6). A workflow and all its jobs belong to the submitter;
 * another user's workflow answers 404, like a missing one.
 */
@Service
@Profile("api")
public class WorkflowService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowService.class);

    private final WorkflowRepository workflowRepository;
    private final JobRepository jobRepository;
    private final JobDependencyRepository dependencies;
    private final JobRequestValidator jobValidator;
    private final DagValidator dagValidator = new DagValidator();
    private final ActiveJobLock activeJobLock;
    private final JobProperties properties;
    private final JobStateMachine stateMachine;
    private final WorkflowProgress progress;
    private final QueueService queueService;
    private final AuditService auditService;
    private final RequestContextProvider requestContextProvider;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final JobEventPublisher eventPublisher;

    public WorkflowService(
            WorkflowRepository workflowRepository,
            JobRepository jobRepository,
            JobDependencyRepository dependencies,
            JobRequestValidator jobValidator,
            ActiveJobLock activeJobLock,
            JobProperties properties,
            JobStateMachine stateMachine,
            WorkflowProgress progress,
            QueueService queueService,
            AuditService auditService,
            RequestContextProvider requestContextProvider,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager,
            JobEventPublisher eventPublisher
    ) {
        this.eventPublisher = eventPublisher;
        this.workflowRepository = workflowRepository;
        this.jobRepository = jobRepository;
        this.dependencies = dependencies;
        this.jobValidator = jobValidator;
        this.activeJobLock = activeJobLock;
        this.properties = properties;
        this.stateMachine = stateMachine;
        this.progress = progress;
        this.queueService = queueService;
        this.auditService = auditService;
        this.requestContextProvider = requestContextProvider;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * Validates the whole graph and every job before anything is written, then stores the workflow, its jobs and its
     * edges in ONE transaction: either all of it exists or none of it. Jobs without parents are PENDING, the others
     * BLOCKED with pending_parents = their number of parents. The roots go to Redis after the commit; if that fails
     * the reconciler adds them, like any PENDING row.
     */
    public WorkflowResponse submit(CreateWorkflowRequest request) {
        Long userId = currentUserId();
        List<WorkflowJobRequest> jobRequests = request.jobs();
        List<DependencyRequest> edgeRequests = request.dependencies() == null ? List.of() : request.dependencies();

        DagValidator.Dag dag = dagValidator.validate(
                jobRequests.stream().map(WorkflowJobRequest::key).toList(),
                edgeRequests.stream()
                        .map(edge -> edge == null ? null : new DagValidator.Edge(edge.from(), edge.to()))
                        .toList());

        SubmitContext submitter = new SubmitContext(requestContextProvider.isCurrentUserAdmin());
        Map<String, ValidatedJob> validated = new LinkedHashMap<>();
        for (WorkflowJobRequest job : jobRequests) {
            validated.put(job.key(), validateJob(job, submitter));
        }

        UUID workflowId = UUID.randomUUID();
        Created created = transactionTemplate.execute(
                tx -> create(userId, workflowId, request.name(), validated, dag, edgeRequests));

        log.info("workflow submitted workflowId={} jobs={} dependencies={}",
                workflowId, validated.size(), edgeRequests.size());
        progress.enqueue(created.roots());
        return created.response();
    }

    public WorkflowResponse get(UUID id) {
        Long userId = currentUserId();
        return transactionTemplate.execute(tx -> toResponse(findOwned(id, userId)));
    }

    /**
     * Cancels every job of the workflow that has not finished, under the workflow lock, so no job can succeed or die
     * at the same moment and release a child. Running jobs notice at their next lease renewal: the row is no longer
     * RUNNING, their handler is interrupted and their result is ignored. Cancelling a cancelled workflow is a no-op;
     * a workflow that already succeeded or failed answers 409.
     */
    public WorkflowResponse cancel(UUID id) {
        Long userId = currentUserId();
        Instant now = clock.instant();
        Cancelled cancelled = transactionTemplate.execute(tx -> {
            Workflow workflow = findOwned(id, userId);
            progress.lock(id);
            List<UUID> active = jobRepository.findIdsByWorkflowIdAndStatusIn(id, JobStatus.activeStatuses());
            if (active.isEmpty()) {
                WorkflowResponse current = toResponse(workflow);
                if (current.status() == WorkflowStatus.CANCELLED) {
                    return new Cancelled(current, List.of());
                }
                throw new WorkflowFinishedException(
                        "Workflow is already " + current.status() + " and cannot be cancelled");
            }

            int count = stateMachine.cancelWorkflow(id, now);
            // The workflow lock is held, so every job in `active` has just become CANCELLED.
            eventPublisher.publishAll(active, JobStatus.CANCELLED);
            ObjectNode changes = objectMapper.createObjectNode();
            changes.put("workflowId", id.toString());
            changes.put("cancelledJobs", count);
            auditService.log(AuditAction.WORKFLOW_CANCELLED, AuditResourceType.WORKFLOW, null, changes);
            return new Cancelled(toResponse(workflow), active);
        });

        for (UUID jobId : cancelled.jobIds()) {
            try {
                queueService.remove(jobId);
            } catch (RuntimeException e) {
                log.warn("could not remove cancelled jobId={} from Redis, the promoter drops it later: {}",
                        jobId, e.toString());
            }
        }
        if (!cancelled.jobIds().isEmpty()) {
            log.info("workflow cancelled workflowId={} cancelledJobs={}", id, cancelled.jobIds().size());
        }
        return cancelled.response();
    }

    private Created create(
            Long userId,
            UUID workflowId,
            String name,
            Map<String, ValidatedJob> validated,
            DagValidator.Dag dag,
            List<DependencyRequest> edgeRequests) {
        // Same per-user lock as a single submit, so the cap cannot be passed by submitting in parallel.
        activeJobLock.lockFor(userId);
        long active = jobRepository.countActiveByOwnerId(userId);
        if (active + validated.size() > properties.maxActivePerUser()) {
            throw new ActiveJobLimitExceededException(
                    "Active job limit of " + properties.maxActivePerUser() + " reached: the workflow has "
                            + validated.size() + " jobs and " + active + " are already active");
        }

        Instant now = clock.instant();
        // Lock order holds here too: the workflow row is written (and so locked) before any job row. Until the
        // commit no other transaction can see these rows, so nothing else can wait for them.
        Workflow workflow = workflowRepository.saveAndFlush(new Workflow(workflowId, userId, name.trim(), now));

        Map<String, UUID> idByKey = new HashMap<>();
        List<Job> jobs = new ArrayList<>();
        for (Map.Entry<String, ValidatedJob> entry : validated.entrySet()) {
            String key = entry.getKey();
            UUID jobId = UUID.randomUUID();
            idByKey.put(key, jobId);
            int parents = dag.parents().get(key).size();
            jobs.add(Job.newInWorkflow(jobId, userId, workflowId, key, entry.getValue(), parents, now));
        }
        // Flushed now: the edges below reference these rows.
        jobRepository.saveAllAndFlush(jobs);

        dependencies.insertAll(edgeRequests.stream()
                .map(edge -> new Dependency(idByKey.get(edge.to()), idByKey.get(edge.from())))
                .toList());

        ObjectNode changes = objectMapper.createObjectNode();
        changes.put("workflowId", workflowId.toString());
        changes.put("jobs", jobs.size());
        changes.put("dependencies", edgeRequests.size());
        auditService.log(AuditAction.WORKFLOW_SUBMITTED, AuditResourceType.WORKFLOW, null, changes);

        eventPublisher.publishAll(idsWithStatus(jobs, JobStatus.PENDING), JobStatus.PENDING);
        eventPublisher.publishAll(idsWithStatus(jobs, JobStatus.BLOCKED), JobStatus.BLOCKED);

        List<ReadyJob> roots = jobs.stream()
                .filter(job -> job.getStatus() == JobStatus.PENDING)
                .map(job -> new ReadyJob(job.getId(), job.getPriority(), job.getRunAt()))
                .toList();
        return new Created(toResponse(workflow), roots);
    }

    /** The job rules of a standalone submit. The message says which job broke them. */
    private ValidatedJob validateJob(WorkflowJobRequest job, SubmitContext submitter) {
        CreateJobRequest asJob = new CreateJobRequest(
                job.type(), job.payload(), job.priority(), null, null, job.maxAttempts(), job.timeoutSeconds());
        // The key passed DagValidator's pattern, so it is safe to repeat. The validator's own messages never echo
        // payload values.
        try {
            return jobValidator.validate(asJob, submitter);
        } catch (InvalidJobRequestException e) {
            throw new InvalidJobRequestException("Job " + job.key() + ": " + e.getMessage());
        } catch (PayloadTooLargeException e) {
            throw new PayloadTooLargeException("Job " + job.key() + ": " + e.getMessage());
        }
    }

    private Workflow findOwned(UUID id, Long userId) {
        return workflowRepository.findByIdAndOwnerId(id, userId)
                .orElseThrow(() -> new WorkflowNotFoundException("Workflow not found"));
    }

    private WorkflowResponse toResponse(Workflow workflow) {
        List<Job> jobs = jobRepository.findByWorkflowIdOrderByWorkflowKeyAsc(workflow.getId());
        Map<UUID, String> keyById = new HashMap<>();
        jobs.forEach(job -> keyById.put(job.getId(), job.getWorkflowKey()));

        List<DependencyRequest> edges = dependencies.findByWorkflowId(workflow.getId()).stream()
                .map(edge -> new DependencyRequest(keyById.get(edge.dependsOnJobId()), keyById.get(edge.jobId())))
                .sorted(Comparator.comparing(DependencyRequest::from).thenComparing(DependencyRequest::to))
                .toList();

        return new WorkflowResponse(
                workflow.getId(),
                workflow.getName(),
                WorkflowStatus.derive(jobs.stream().map(Job::getStatus).toList()),
                workflow.getCreatedAt(),
                jobs.stream().map(WorkflowService::toJobResponse).toList(),
                edges);
    }

    private static List<UUID> idsWithStatus(List<Job> jobs, JobStatus status) {
        return jobs.stream().filter(job -> job.getStatus() == status).map(Job::getId).toList();
    }

    private static WorkflowJobResponse toJobResponse(Job job) {
        return new WorkflowJobResponse(
                job.getWorkflowKey(),
                job.getId(),
                job.getType(),
                job.getStatus(),
                job.getPriority(),
                job.getAttempt(),
                job.getMaxAttempts(),
                job.getPendingParents(),
                job.getLastError(),
                job.getStartedAt(),
                job.getFinishedAt());
    }

    private Long currentUserId() {
        return requestContextProvider.getCurrentContext().userId();
    }

    private record Created(WorkflowResponse response, List<ReadyJob> roots) {
    }

    private record Cancelled(WorkflowResponse response, List<UUID> jobIds) {
    }
}
