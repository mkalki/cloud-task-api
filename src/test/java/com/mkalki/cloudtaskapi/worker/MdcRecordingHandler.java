package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.handler.JobContext;
import com.mkalki.cloudtaskapi.job.handler.JobHandler;
import org.slf4j.MDC;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Remembers the MDC its handler thread had while it ran each job, so a test can check what log lines would carry. */
class MdcRecordingHandler implements JobHandler {

    static final String TYPE = "test.mdc";

    private final Map<UUID, Map<String, String>> seen = new ConcurrentHashMap<>();

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void handle(JobContext ctx) {
        Map<String, String> context = MDC.getCopyOfContextMap();
        seen.put(ctx.jobId(), context == null ? Map.of() : context);
    }

    Map<String, String> mdcOf(UUID jobId) {
        return seen.get(jobId);
    }
}
