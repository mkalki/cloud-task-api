package com.mkalki.cloudtaskapi.job.handler.digest;

import com.fasterxml.jackson.databind.JsonNode;
import com.mkalki.cloudtaskapi.enums.Status;
import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.job.handler.JobContext;
import com.mkalki.cloudtaskapi.job.handler.JobHandler;
import com.mkalki.cloudtaskapi.repository.TaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Builds a summary of the job owner's tasks and hands it to an {@link EmailSender}.
 *
 * <p>It reads only the owner's tasks: both queries filter on {@code JobContext.ownerId()}, the user who
 * submitted the job. Soft-deleted tasks are not counted. A task is overdue when it is still TODO or
 * IN_PROGRESS and its due date has passed.
 *
 * <p>The payload takes no fields: send {@code {}} or no payload. Delivery is at-least-once, so after a
 * crash the user may get two digests, which is harmless.
 *
 * <p>The counts, the subject and the body are never logged.
 */
@Component
public class DailyDigestHandler implements JobHandler {

    public static final String TYPE = "tasks.daily-digest";
    static final String SUBJECT = "Your daily task digest";

    private static final Logger log = LoggerFactory.getLogger(DailyDigestHandler.class);
    private static final Set<Status> OPEN = EnumSet.of(Status.TODO, Status.IN_PROGRESS);

    private final TaskRepository taskRepository;
    private final EmailSender emailSender;
    private final Clock clock;

    public DailyDigestHandler(TaskRepository taskRepository, EmailSender emailSender, Clock clock) {
        this.taskRepository = taskRepository;
        this.emailSender = emailSender;
        this.clock = clock;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void validatePayload(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            throw new InvalidJobRequestException("tasks.daily-digest payload must be a JSON object");
        }
        if (!payload.isEmpty()) {
            throw new InvalidJobRequestException("tasks.daily-digest takes no payload fields. Send {} or no payload");
        }
    }

    @Override
    public void handle(JobContext ctx) {
        if (ctx.isCancelled()) {
            return;
        }
        Long ownerId = ctx.ownerId();

        Map<Status, Long> counts = new EnumMap<>(Status.class);
        for (Status status : Status.values()) {
            counts.put(status, 0L);
        }
        for (Object[] row : taskRepository.countByStatusForOwner(ownerId)) {
            if (row[0] != null) {
                counts.put((Status) row[0], ((Number) row[1]).longValue());
            }
        }

        // Task.dueAt has no time zone and the rest of the app stamps tasks with the server's local time,
        // so "now" is taken in that same zone.
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault());
        long overdue = taskRepository.countOverdueForOwner(ownerId, OPEN, now);

        emailSender.send(new EmailMessage(ownerId, SUBJECT, body(counts, overdue)));
        log.info("digest sent jobId={} type={} attempt={}", ctx.jobId(), ctx.type(), ctx.attempt());
    }

    private static String body(Map<Status, Long> counts, long overdue) {
        StringBuilder text = new StringBuilder("Task digest");
        for (Map.Entry<Status, Long> entry : counts.entrySet()) {
            text.append('\n').append(entry.getKey()).append(": ").append(entry.getValue());
        }
        text.append("\nOverdue: ").append(overdue);
        return text.toString();
    }
}
