package com.mkalki.cloudtaskapi.worker;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Worker heartbeats in Redis: one key per worker with a short TTL. A worker that stops refreshing
 * its key disappears from {@link #listLive()} when the TTL runs out.
 *
 * <p>The heartbeat is for display (the admin view, later the dashboard). It never decides whether a
 * job is recovered: that is the job lease (ADR 003).
 */
@Service
public class WorkerHeartbeats {

    private static final Logger log = LoggerFactory.getLogger(WorkerHeartbeats.class);

    /** Keys asked from Redis per SCAN step. It is a hint, not a limit. */
    private static final int SCAN_COUNT = 100;

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public WorkerHeartbeats(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    /** Writes the status and (re)starts its TTL in one command. */
    public void publish(WorkerStatus status, Duration ttl) {
        String json;
        try {
            json = objectMapper.writeValueAsString(status);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not write the heartbeat of worker " + status.workerId(), e);
        }
        redis.opsForValue().set(RedisKeys.workerHeartbeat(status.workerId()), json, ttl);
    }

    /** Deletes the key of a worker that stopped on purpose. A crashed worker's key expires by itself. */
    public void remove(String workerId) {
        redis.delete(RedisKeys.workerHeartbeat(workerId));
    }

    /** Workers whose heartbeat key still exists, oldest start first. Unreadable values are skipped. */
    public List<WorkerStatus> listLive() {
        List<String> keys = new ArrayList<>();
        ScanOptions options = ScanOptions.scanOptions()
                .match(RedisKeys.WORKER_HEARTBEAT_PATTERN)
                .count(SCAN_COUNT)
                .build();
        // SCAN, not KEYS: KEYS blocks Redis while it walks the whole keyspace.
        try (Cursor<String> cursor = redis.scan(options)) {
            cursor.forEachRemaining(keys::add);
        }
        if (keys.isEmpty()) {
            return List.of();
        }

        List<String> values = redis.opsForValue().multiGet(keys);
        List<WorkerStatus> workers = new ArrayList<>();
        if (values == null) {
            return workers;
        }
        for (String value : values) {
            if (value == null) {
                // The key expired between the SCAN and the read.
                continue;
            }
            try {
                workers.add(objectMapper.readValue(value, WorkerStatus.class));
            } catch (JsonProcessingException e) {
                log.warn("ignoring an unreadable worker heartbeat: {}", e.getOriginalMessage());
            }
        }
        workers.sort(Comparator.comparing(WorkerStatus::startedAt).thenComparing(WorkerStatus::workerId));
        return workers;
    }
}
