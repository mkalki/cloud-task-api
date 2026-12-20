package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.handler.digest.EmailMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A real worker runs tasks.daily-digest and maintenance.cleanup against real PostgreSQL and Redis, with two or
 * three users, to show that a handler only reaches the data of the job's owner. The e-mail sender is a recorder
 * (see WorkerTestConfig). Fixtures are inserted with SQL so old dates can be set.
 */
@WorkerTestContext
@ExtendWith(OutputCaptureExtension.class)
class DigestCleanupJobIntegrationTest extends WorkerTestSupport {

    private static final String SECRET_TITLE = "secret-title-x91";

    @Autowired
    private RecordingEmailSender sender;

    @BeforeEach
    void clearSender() {
        sender.clear();
    }

    @Test
    void theDigestCountsOnlyTheOwnersTasksAndLogsNoContent(CapturedOutput output) throws Exception {
        String tokenB = registerAndLogin("digest-b");
        long a = userIdOf(token);
        long b = userIdOf(tokenB);
        LocalDateTime now = LocalDateTime.now();

        insertTask(a, SECRET_TITLE + "-1", "TODO", now.plusDays(1), null);
        insertTask(a, SECRET_TITLE + "-2", "TODO", null, null);
        insertTask(a, SECRET_TITLE + "-3", "IN_PROGRESS", now.minusDays(1), null);   // overdue
        insertTask(a, SECRET_TITLE + "-4", "COMPLETED", now.minusDays(3), null);     // finished: not overdue
        insertTask(a, SECRET_TITLE + "-5", "TODO", now.minusDays(2), now.minusDays(1)); // soft-deleted: ignored
        for (int i = 0; i < 5; i++) {
            insertTask(b, "b-task-" + i, "TODO", now.minusDays(1), null);
        }

        UUID jobA = submitJob(token, "tasks.daily-digest", 5, "{}", 300);
        UUID jobB = submitJob(tokenB, "tasks.daily-digest", 5, "{}", 300);
        promoteAll();
        startWorker(props(2, 30_000));
        awaitStatus(jobA, "SUCCEEDED");
        awaitStatus(jobB, "SUCCEEDED");

        assertThat(sender.messages()).hasSize(2);
        assertThat(messageFor(a).body())
                .isEqualTo("Task digest\nTODO: 2\nIN_PROGRESS: 1\nCOMPLETED: 1\nCANCELLED: 0\nOverdue: 1");
        assertThat(messageFor(b).body())
                .isEqualTo("Task digest\nTODO: 5\nIN_PROGRESS: 0\nCOMPLETED: 0\nCANCELLED: 0\nOverdue: 5");
        assertThat(messageFor(a).subject()).isEqualTo("Your daily task digest");

        await().atMost(PATIENCE).untilAsserted(() ->
                assertThat(output.getAll()).contains("digest sent jobId=" + jobA));
        assertThat(output.getAll())
                .doesNotContain(SECRET_TITLE, "Task digest", "Overdue", "Your daily task digest");
    }

    @Test
    void theDigestOfAUserWithoutTasksIsAllZeros() throws Exception {
        long a = userIdOf(token);
        UUID job = submitJob(token, "tasks.daily-digest", 5, "{}", 300);
        promoteAll();
        startWorker(props(1, 30_000));
        awaitStatus(job, "SUCCEEDED");

        assertThat(messageFor(a).body())
                .isEqualTo("Task digest\nTODO: 0\nIN_PROGRESS: 0\nCOMPLETED: 0\nCANCELLED: 0\nOverdue: 0");
    }

    @Test
    void theOwnerScopeDeletesOnlyTheOwnersOldDataAndLogsNoContent(CapturedOutput output) throws Exception {
        String tokenB = registerAndLogin("cleanup-b");
        long a = userIdOf(token);
        long b = userIdOf(tokenB);
        LocalDateTime now = LocalDateTime.now();
        Instant instantNow = Instant.now();

        for (long owner : new long[]{a, b}) {
            insertTask(owner, SECRET_TITLE + "-old-deleted", "TODO", null, now.minusDays(60));
            insertTask(owner, SECRET_TITLE + "-recent-deleted", "TODO", null, now.minusDays(5));
            insertTask(owner, SECRET_TITLE + "-old-but-live", "TODO", null, null);
        }
        UUID finishedA = insertJob(a, "SUCCEEDED");
        insertAttempt(finishedA, 1, instantNow.minus(60, ChronoUnit.DAYS));
        insertAttempt(finishedA, 2, instantNow.minus(1, ChronoUnit.DAYS));
        UUID activeA = insertJob(a, "RUNNING");
        insertAttempt(activeA, 1, instantNow.minus(60, ChronoUnit.DAYS));
        UUID finishedB = insertJob(b, "SUCCEEDED");
        insertAttempt(finishedB, 1, instantNow.minus(60, ChronoUnit.DAYS));

        UUID cleanup = submitJob(token, "maintenance.cleanup", 5, "{\"olderThanDays\": 30}", 300);
        promoteAll();
        startWorker(props(1, 30_000));
        awaitStatus(cleanup, "SUCCEEDED");

        // User A: the old soft-deleted task is gone. The recent soft-deleted and the live task stay.
        assertThat(taskCount(a)).isEqualTo(2);
        assertThat(attemptCount(finishedA)).as("old attempt of a finished job is deleted, the recent one stays").isEqualTo(1);
        assertThat(attemptCount(activeA)).as("a job that can still run keeps its history").isEqualTo(1);
        // User B: nothing changed.
        assertThat(taskCount(b)).isEqualTo(3);
        assertThat(attemptCount(finishedB)).isEqualTo(1);

        await().atMost(PATIENCE).untilAsserted(() -> assertThat(output.getAll())
                .contains("cleanup finished jobId=" + cleanup
                        + " type=maintenance.cleanup attempt=1 scope=OWNER tasksDeleted=1 attemptsDeleted=1"));
        assertThat(output.getAll()).doesNotContain(SECRET_TITLE);
    }

    @Test
    void anAdminsGlobalCleanupReachesEveryUser() throws Exception {
        String tokenB = registerAndLogin("cleanup-global-b");
        String admin = registerAndLogin("cleanup-global-admin");
        makeAdmin(admin);
        long a = userIdOf(token);
        long b = userIdOf(tokenB);
        LocalDateTime now = LocalDateTime.now();
        Instant instantNow = Instant.now();

        insertTask(a, "a-old-deleted", "TODO", null, now.minusDays(60));
        insertTask(b, "b-old-deleted", "TODO", null, now.minusDays(60));
        insertTask(b, "b-recent-deleted", "TODO", null, now.minusDays(2));
        UUID finishedA = insertJob(a, "DEAD");
        insertAttempt(finishedA, 1, instantNow.minus(60, ChronoUnit.DAYS));
        UUID finishedB = insertJob(b, "CANCELLED");
        insertAttempt(finishedB, 1, instantNow.minus(60, ChronoUnit.DAYS));

        UUID cleanup = submitJob(admin, "maintenance.cleanup", 5, "{\"scope\": \"GLOBAL\", \"olderThanDays\": 30}", 300);
        promoteAll();
        startWorker(props(1, 30_000));
        awaitStatus(cleanup, "SUCCEEDED");

        assertThat(taskCount(a)).isZero();
        assertThat(taskCount(b)).as("only the recent soft-deleted task of user B stays").isEqualTo(1);
        assertThat(attemptCount(finishedA)).isZero();
        assertThat(attemptCount(finishedB)).isZero();
    }

    @Test
    void aGlobalJobFailsAndDeletesNothingWhenTheOwnerLostTheAdminRoleBeforeItRan() throws Exception {
        String admin = registerAndLogin("cleanup-demoted");
        makeAdmin(admin);
        long a = userIdOf(token);
        insertTask(a, "a-old-deleted", "TODO", null, LocalDateTime.now().minusDays(60));

        UUID cleanup = submitJob(admin, "maintenance.cleanup", 5, "{\"scope\": \"GLOBAL\"}", 300);
        jdbc.update("update users set role = 'USER' where id = ?", userIdOf(admin));
        promoteAll();
        startWorker(props(1, 30_000));
        awaitStatus(cleanup, "DEAD");

        assertThat(jdbc.queryForObject("select last_error from jobs where id = ?", String.class, cleanup))
                .contains("requires the ADMIN role");
        assertThat(taskCount(a)).isEqualTo(1);
    }

    private EmailMessage messageFor(long ownerId) {
        List<EmailMessage> mine = sender.messages().stream()
                .filter(message -> message.ownerId() == ownerId)
                .toList();
        assertThat(mine).as("messages for owner " + ownerId).hasSize(1);
        return mine.get(0);
    }

    private void makeAdmin(String userToken) {
        jdbc.update("update users set role = 'ADMIN' where id = ?", userIdOf(userToken));
    }

    private long taskCount(long ownerId) {
        return jdbc.queryForObject("select count(*) from tasks where owner_id = ?", Long.class, ownerId);
    }

    private long attemptCount(UUID jobId) {
        return jdbc.queryForObject("select count(*) from job_attempts where job_id = ?", Long.class, jobId);
    }

    private void insertTask(long ownerId, String title, String status, LocalDateTime dueAt, LocalDateTime deletedAt) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        jdbc.update("""
                        insert into tasks (created_at, updated_at, deleted, deleted_at, title, status, priority, due_at, owner_id)
                        values (?, ?, ?, cast(? as timestamp), ?, ?, 'MEDIUM', cast(? as timestamp), ?)
                        """,
                now, now, deletedAt != null, toTimestamp(deletedAt), title, status, toTimestamp(dueAt), ownerId);
    }

    /** Inserted directly, so the job is in no Redis queue and no worker touches it. */
    private UUID insertJob(long ownerId, String status) {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("""
                        insert into jobs (id, owner_id, type, priority, status, run_at, created_at, updated_at)
                        values (?, ?, 'demo.work', 5, ?, ?, ?, ?)
                        """,
                id, ownerId, status, now, now, now);
        return id;
    }

    private void insertAttempt(UUID jobId, int attemptNo, Instant finishedAt) {
        jdbc.update("""
                        insert into job_attempts (job_id, attempt_no, worker_id, started_at, finished_at, outcome, duration_ms)
                        values (?, ?, 'old-worker', ?, ?, 'SUCCEEDED', 10)
                        """,
                jobId, attemptNo, Timestamp.from(finishedAt.minusSeconds(1)), Timestamp.from(finishedAt));
    }

    private static Timestamp toTimestamp(LocalDateTime time) {
        return time == null ? null : Timestamp.valueOf(time);
    }
}
