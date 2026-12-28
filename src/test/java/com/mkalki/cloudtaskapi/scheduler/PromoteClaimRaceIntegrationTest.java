package com.mkalki.cloudtaskapi.scheduler;

import com.mkalki.cloudtaskapi.job.JobApiTestSupport;
import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStateMachine;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import com.mkalki.cloudtaskapi.realtime.JobEventPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression test for a race found by the F8 load test. The promoter moves a batch to jobs:ready first and makes
 * the rows QUEUED one by one afterwards. An idle worker that claims a job in between finds its row still PENDING
 * and drops it from Redis. Before the fix the job, now QUEUED, was in no Redis queue until the reconciler ran
 * (up to 60 s later).
 *
 * <p>The worker is simulated inside the promoter's update: it claims the job from Redis, its conditional database
 * claim fails because the row is PENDING, and it releases the job, as Worker.runClaimed does.
 */
@SpringBootTest
@AutoConfigureMockMvc
class PromoteClaimRaceIntegrationTest extends JobApiTestSupport {

    @Autowired
    private QueueService queue;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private SchedulerProperties properties;

    @Autowired
    private JobEventPublisher eventPublisher;

    @Autowired
    private Clock clock;

    @Autowired
    private StringRedisTemplate redis;

    private String token;

    @BeforeEach
    void cleanSlate() throws Exception {
        redis.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        jdbc.update("delete from jobs");
        token = registerAndLogin("race");
    }

    @Test
    void aJobDroppedByAnEarlyClaimIsBackInReadyAfterThePromoteRun() throws Exception {
        UUID id = UUID.fromString(submitOk(token, """
                {"type": "demo.work", "priority": 5}
                """));
        boolean[] workerDroppedIt = {false};

        JobStateMachine racing = new JobStateMachine(jobRepository) {
            @Override
            public boolean transitionIf(UUID jobId, JobStatus from, JobStatus to, Instant now) {
                if (jobId.equals(id) && to == JobStatus.QUEUED) {
                    Optional<UUID> claimed = queue.claim(clock.millis() + 30_000);
                    boolean databaseClaim = claim(jobId, "early-worker", now, now.plusSeconds(30));
                    if (claimed.equals(Optional.of(id)) && !databaseClaim) {
                        queue.release(jobId);
                        workerDroppedIt[0] = true;
                    }
                }
                return super.transitionIf(jobId, from, to, now);
            }
        };
        JobPromoter promoter = new JobPromoter(queue, jobRepository, racing, properties, clock, eventPublisher);

        assertThat(promoter.promoteDue()).containsExactly(id);

        assertThat(workerDroppedIt[0]).as("the simulated worker claimed and dropped the job").isTrue();
        assertThat(jdbc.queryForObject("select status from jobs where id = ?", String.class, id))
                .isEqualTo("QUEUED");
        assertThat(redis.opsForZSet().score(RedisKeys.READY, id.toString()))
                .as("the QUEUED job must be claimable again without waiting for the reconciler")
                .isNotNull();
        assertThat(redis.opsForZSet().score(RedisKeys.PROCESSING, id.toString())).isNull();
    }

    @Test
    void aJobNobodyClaimedIsInReadyExactlyOnce() throws Exception {
        UUID id = UUID.fromString(submitOk(token, """
                {"type": "demo.work", "priority": 5}
                """));
        JobPromoter promoter = new JobPromoter(
                queue, jobRepository, new JobStateMachine(jobRepository), properties, clock, eventPublisher);

        assertThat(promoter.promoteDue()).containsExactly(id);

        assertThat(redis.opsForZSet().zCard(RedisKeys.READY)).isEqualTo(1);
        assertThat(redis.opsForZSet().score(RedisKeys.READY, id.toString())).isNotNull();
    }
}
