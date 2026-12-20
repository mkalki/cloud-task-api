package com.mkalki.cloudtaskapi.job.handler.cleanup;

import com.fasterxml.jackson.databind.JsonNode;
import com.mkalki.cloudtaskapi.enums.Role;
import com.mkalki.cloudtaskapi.job.JobAttemptRepository;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.job.exception.JobForbiddenException;
import com.mkalki.cloudtaskapi.job.handler.JobContext;
import com.mkalki.cloudtaskapi.job.handler.JobHandler;
import com.mkalki.cloudtaskapi.job.handler.PermanentJobFailure;
import com.mkalki.cloudtaskapi.job.handler.SubmitContext;
import com.mkalki.cloudtaskapi.repository.TaskRepository;
import com.mkalki.cloudtaskapi.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Hard-deletes old data. Payload (both fields optional):
 * <ul>
 *   <li>{@code olderThanDays}: whole number from 1 to 3650 (default 30)</li>
 *   <li>{@code scope}: {@code OWNER} (default) or {@code GLOBAL}</li>
 * </ul>
 * With scope OWNER it deletes only the job owner's soft-deleted tasks that were deleted more than N days
 * ago, and the attempts older than N days of the owner's finished jobs (SUCCEEDED, DEAD, CANCELLED,
 * UPSTREAM_FAILED). Attempts of jobs that can still run are kept.
 *
 * <p>Scope GLOBAL does the same for every user. It needs ROLE_ADMIN: submit answers 403 otherwise
 * ({@link #validateSubmit}), and the run checks the owner's role again, because a user can lose the role
 * between submit and run. Deleting is idempotent, so a repeated run is harmless.
 *
 * <p>Known limit: each delete is one SQL statement, so a very large backlog is removed in one go.
 */
@Component
public class CleanupHandler implements JobHandler {

    public static final String TYPE = "maintenance.cleanup";
    public static final int DEFAULT_OLDER_THAN_DAYS = 30;
    public static final int MAX_OLDER_THAN_DAYS = 3650;

    static final String ADMIN_ONLY_MESSAGE = "maintenance.cleanup with scope GLOBAL requires the ADMIN role";

    private static final Logger log = LoggerFactory.getLogger(CleanupHandler.class);
    private static final Set<String> FIELDS = Set.of("scope", "olderThanDays");
    private static final List<JobStatus> FINISHED =
            Arrays.stream(JobStatus.values()).filter(JobStatus::isTerminal).toList();

    enum Scope { OWNER, GLOBAL }

    private record Settings(Scope scope, int olderThanDays) {
    }

    private final TaskRepository taskRepository;
    private final JobAttemptRepository attemptRepository;
    private final UserRepository userRepository;
    private final Clock clock;

    public CleanupHandler(
            TaskRepository taskRepository,
            JobAttemptRepository attemptRepository,
            UserRepository userRepository,
            Clock clock
    ) {
        this.taskRepository = taskRepository;
        this.attemptRepository = attemptRepository;
        this.userRepository = userRepository;
        this.clock = clock;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void validatePayload(JsonNode payload) {
        parse(payload);
    }

    /** A bad payload is a 400 for everyone. Only a valid GLOBAL request is then refused with 403 for non-admins. */
    @Override
    public void validateSubmit(JsonNode payload, SubmitContext submitter) {
        Settings settings = parse(payload);
        if (settings.scope() == Scope.GLOBAL && !submitter.admin()) {
            throw new JobForbiddenException(ADMIN_ONLY_MESSAGE);
        }
    }

    @Override
    public void handle(JobContext ctx) {
        Settings settings;
        try {
            settings = parse(ctx.payload());
        } catch (InvalidJobRequestException e) {
            throw new PermanentJobFailure(e.getMessage());
        }
        if (ctx.isCancelled()) {
            return;
        }
        Long ownerId = ctx.ownerId();
        if (settings.scope() == Scope.GLOBAL && !ownerIsAdmin(ownerId)) {
            throw new PermanentJobFailure(ADMIN_ONLY_MESSAGE);
        }

        Instant cutoff = clock.instant().minus(settings.olderThanDays(), ChronoUnit.DAYS);
        // Task dates have no time zone and are stamped with the server's local time (see TaskService).
        LocalDateTime taskCutoff = LocalDateTime.ofInstant(cutoff, ZoneId.systemDefault());

        int tasksDeleted;
        int attemptsDeleted;
        if (settings.scope() == Scope.GLOBAL) {
            tasksDeleted = taskRepository.hardDeleteAllSoftDeletedBefore(taskCutoff);
            attemptsDeleted = attemptRepository.deleteOldAttempts(cutoff, FINISHED);
        } else {
            tasksDeleted = taskRepository.hardDeleteSoftDeletedBefore(ownerId, taskCutoff);
            attemptsDeleted = attemptRepository.deleteOldAttemptsOfOwner(ownerId, cutoff, FINISHED);
        }

        log.info("cleanup finished jobId={} type={} attempt={} scope={} tasksDeleted={} attemptsDeleted={}",
                ctx.jobId(), ctx.type(), ctx.attempt(), settings.scope(), tasksDeleted, attemptsDeleted);
    }

    private boolean ownerIsAdmin(Long ownerId) {
        return userRepository.findById(ownerId)
                .map(user -> user.getRole() == Role.ADMIN)
                .orElse(false);
    }

    private Settings parse(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            throw invalid("payload must be a JSON object");
        }
        payload.fieldNames().forEachRemaining(name -> {
            if (!FIELDS.contains(name)) {
                throw invalid("payload has an unknown field. Allowed fields: " + new TreeSet<>(FIELDS));
            }
        });
        return new Settings(parseScope(payload.get("scope")), parseDays(payload.get("olderThanDays")));
    }

    private Scope parseScope(JsonNode node) {
        if (!present(node)) {
            return Scope.OWNER;
        }
        if (node.isTextual()) {
            String text = node.asText().trim().toUpperCase(Locale.ROOT);
            for (Scope scope : Scope.values()) {
                if (scope.name().equals(text)) {
                    return scope;
                }
            }
        }
        throw invalid("scope must be OWNER or GLOBAL");
    }

    private int parseDays(JsonNode node) {
        if (!present(node)) {
            return DEFAULT_OLDER_THAN_DAYS;
        }
        if (node.isIntegralNumber() && node.canConvertToInt()
                && node.asInt() >= 1 && node.asInt() <= MAX_OLDER_THAN_DAYS) {
            return node.asInt();
        }
        throw invalid("olderThanDays must be a whole number from 1 to " + MAX_OLDER_THAN_DAYS);
    }

    private static boolean present(JsonNode node) {
        return node != null && !node.isNull();
    }

    /** The client's values are never echoed back, so the message cannot carry injected text. */
    private static InvalidJobRequestException invalid(String message) {
        return new InvalidJobRequestException("maintenance.cleanup " + message);
    }
}
