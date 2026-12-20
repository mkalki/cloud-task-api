package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.handler.JobContext;
import com.mkalki.cloudtaskapi.job.handler.JobHandler;
import com.mkalki.cloudtaskapi.job.handler.PermanentJobFailure;

/**
 * Fails on purpose. Payload: {"failUntilAttempt": n} fails every attempt below n (default: always fails),
 * {"permanent": true} throws a PermanentJobFailure.
 */
class FlakyHandler implements JobHandler {

    static final String TYPE = "test.flaky";

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void handle(JobContext ctx) {
        if (ctx.payload().path("permanent").asBoolean(false)) {
            throw new PermanentJobFailure("permanent test failure");
        }
        int failUntilAttempt = ctx.payload().path("failUntilAttempt").asInt(Integer.MAX_VALUE);
        if (ctx.attempt() < failUntilAttempt) {
            throw new IllegalStateException("flaky failure on attempt " + ctx.attempt());
        }
    }
}
