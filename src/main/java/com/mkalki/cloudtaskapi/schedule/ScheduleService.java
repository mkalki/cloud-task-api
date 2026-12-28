package com.mkalki.cloudtaskapi.schedule;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkalki.cloudtaskapi.context.RequestContextProvider;
import com.mkalki.cloudtaskapi.enums.AuditAction;
import com.mkalki.cloudtaskapi.enums.AuditResourceType;
import com.mkalki.cloudtaskapi.job.JobRequestValidator;
import com.mkalki.cloudtaskapi.job.ValidatedJob;
import com.mkalki.cloudtaskapi.job.dto.CreateJobRequest;
import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.job.handler.SubmitContext;
import com.mkalki.cloudtaskapi.schedule.dto.CreateScheduleRequest;
import com.mkalki.cloudtaskapi.schedule.dto.ScheduleResponse;
import com.mkalki.cloudtaskapi.schedule.exception.ScheduleLimitExceededException;
import com.mkalki.cloudtaskapi.schedule.exception.ScheduleNotFoundException;
import com.mkalki.cloudtaskapi.service.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Create, list and delete the caller's schedules. Firing them is {@link ScheduleFirer}'s job. */
@Service
public class ScheduleService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleService.class);

    static final String DEFAULT_TIMEZONE = "UTC";
    /** How many future gaps are checked against the minimum interval. */
    private static final int INTERVAL_SAMPLES = 10;

    private final ScheduleRepository repository;
    private final JobRequestValidator validator;
    private final ScheduleProperties properties;
    private final AuditService auditService;
    private final RequestContextProvider requestContextProvider;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public ScheduleService(
            ScheduleRepository repository,
            JobRequestValidator validator,
            ScheduleProperties properties,
            AuditService auditService,
            RequestContextProvider requestContextProvider,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this.repository = repository;
        this.validator = validator;
        this.properties = properties;
        this.auditService = auditService;
        this.requestContextProvider = requestContextProvider;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public ScheduleResponse create(CreateScheduleRequest request) {
        Long userId = currentUserId();

        // The template is checked now with the same rules as POST /jobs, so a bad type or payload is a 400 here
        // and not a failure at 03:00.
        ValidatedJob template = validator.validate(
                new CreateJobRequest(request.type(), request.payload(), request.priority(), null, null, null, null),
                new SubmitContext(requestContextProvider.isCurrentUserAdmin()));

        String timezone = request.timezone() == null || request.timezone().isBlank()
                ? DEFAULT_TIMEZONE : request.timezone().trim();
        CronSchedule cron = CronSchedule.parse(request.cron(), timezone);
        Instant now = clock.instant();
        Instant first = firstFireTime(cron, now);

        repository.lockOwner(userId);
        if (repository.countByOwnerId(userId) >= properties.maxPerUser()) {
            throw new ScheduleLimitExceededException("Schedule limit of " + properties.maxPerUser() + " reached");
        }

        RecurringSchedule saved = repository.save(new RecurringSchedule(
                UUID.randomUUID(), userId, template.type(), template.payload(), template.priority(),
                request.cron().trim(), timezone, first, now));

        ObjectNode changes = objectMapper.createObjectNode();
        changes.put("scheduleId", saved.getId().toString());
        changes.put("type", saved.getType());
        changes.put("cron", saved.getCron());
        changes.put("timezone", saved.getTimezone());
        auditService.log(AuditAction.SCHEDULE_CREATED, AuditResourceType.SCHEDULE, null, changes);

        log.info("schedule created scheduleId={} type={} nextFireAt={}", saved.getId(), saved.getType(), first);
        return ScheduleResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public List<ScheduleResponse> list() {
        return repository.findByOwnerIdOrderByCreatedAtAscIdAsc(currentUserId()).stream()
                .map(ScheduleResponse::from)
                .toList();
    }

    /** Removes the schedule and its fire records. Jobs it already created are not touched. */
    @Transactional
    public void delete(UUID id) {
        RecurringSchedule schedule = repository.findByIdAndOwnerId(id, currentUserId())
                .orElseThrow(() -> new ScheduleNotFoundException("Schedule not found"));
        repository.delete(schedule);

        ObjectNode changes = objectMapper.createObjectNode();
        changes.put("scheduleId", schedule.getId().toString());
        changes.put("type", schedule.getType());
        auditService.log(AuditAction.SCHEDULE_DELETED, AuditResourceType.SCHEDULE, null, changes);

        log.info("schedule deleted scheduleId={} type={}", schedule.getId(), schedule.getType());
    }

    /**
     * The first fire time, after checking the expression fires at all and never more often than the minimum
     * interval. The interval check samples the next few occurrences, which catches "* * * * * *" and
     * "0/10 * * * * *" without walking the whole year.
     */
    private Instant firstFireTime(CronSchedule cron, Instant now) {
        Instant first = cron.nextAfter(now);
        if (first == null) {
            throw new InvalidJobRequestException("cron never fires");
        }
        Instant previous = first;
        for (int i = 0; i < INTERVAL_SAMPLES; i++) {
            Instant next = cron.nextAfter(previous);
            if (next == null) {
                break;
            }
            if (java.time.Duration.between(previous, next).compareTo(properties.minInterval()) < 0) {
                throw new InvalidJobRequestException(
                        "cron fires more often than every " + properties.minInterval().toSeconds() + " seconds");
            }
            previous = next;
        }
        return first;
    }

    private Long currentUserId() {
        return requestContextProvider.getCurrentContext().userId();
    }
}
