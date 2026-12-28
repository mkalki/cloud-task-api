package com.mkalki.cloudtaskapi.job;

import org.slf4j.MDC;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Puts jobId, workerId and attempt into the SLF4J MDC for a block of code, so every log line written on this thread
 * in that block carries them (also lines from handlers, Hibernate or the HTTP client). The log pattern prints them
 * (logging.pattern.level in application.properties).
 *
 * <pre>{@code
 * try (JobMdc ignored = JobMdc.put(jobId, attempt, workerId)) {
 *     ...
 * }
 * }</pre>
 *
 * <p>A null argument leaves that key alone. {@link #close()} puts back what was there before, so a worker thread that
 * carries its workerId for its whole life keeps it after a job block ends. The MDC is per thread: code that hands
 * work to another thread opens its own block there.
 */
public final class JobMdc implements AutoCloseable {

    public static final String JOB_ID = "jobId";
    public static final String WORKER_ID = "workerId";
    public static final String ATTEMPT = "attempt";

    /** Key to the value it had before this block; null means the key was absent. */
    private final Map<String, String> previous = new LinkedHashMap<>();

    private JobMdc() {
    }

    public static JobMdc put(UUID jobId, Integer attempt, String workerId) {
        JobMdc mdc = new JobMdc();
        mdc.set(JOB_ID, jobId == null ? null : jobId.toString());
        mdc.set(ATTEMPT, attempt == null ? null : attempt.toString());
        mdc.set(WORKER_ID, workerId);
        return mdc;
    }

    public static JobMdc forWorker(String workerId) {
        return put(null, null, workerId);
    }

    private void set(String key, String value) {
        if (value == null) {
            return;
        }
        previous.put(key, MDC.get(key));
        MDC.put(key, value);
    }

    @Override
    public void close() {
        previous.forEach((key, value) -> {
            if (value == null) {
                MDC.remove(key);
            } else {
                MDC.put(key, value);
            }
        });
    }
}
