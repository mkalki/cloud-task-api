package com.mkalki.cloudtaskapi.requestlimit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

import java.util.List;
import java.util.Objects;

/**
 * Settings under {@code cloudtask.request-size.*}: the largest request body accepted per path.
 *
 * <p>Example:
 * <pre>
 * cloudtask.request-size.rules[0].method=POST
 * cloudtask.request-size.rules[0].path=/api/v1/jobs
 * cloudtask.request-size.rules[0].max-size=72KB
 * </pre>
 * Setting any rule replaces the default list, so re-list the jobs rule when adding others.
 *
 * @param rules body limits; the first rule that matches a request wins
 */
@ConfigurationProperties(prefix = "cloudtask.request-size")
public record RequestSizeLimitProperties(List<Rule> rules) {

    /**
     * 64 KB of job payload plus room for the other submit fields and JSON whitespace.
     * The exact payload limit is still checked later by the job validator.
     */
    static final Rule DEFAULT_JOB_SUBMIT_RULE =
            new Rule("POST", "/api/v1/jobs", DataSize.ofKilobytes(72));

    /**
     * A whole workflow: up to 100 jobs and 500 dependencies. Each payload is still limited to 64 KB by the job
     * validator, but the body as a whole is capped at 1 MB, so 100 jobs with the largest payload do not fit.
     */
    static final Rule DEFAULT_WORKFLOW_SUBMIT_RULE =
            new Rule("POST", "/api/v1/workflows", DataSize.ofMegabytes(1));

    /** A schedule holds one job template: the same size as one job submit. */
    static final Rule DEFAULT_SCHEDULE_SUBMIT_RULE =
            new Rule("POST", "/api/v1/schedules", DataSize.ofKilobytes(72));

    public RequestSizeLimitProperties {
        rules = (rules == null)
                ? List.of(DEFAULT_JOB_SUBMIT_RULE, DEFAULT_WORKFLOW_SUBMIT_RULE, DEFAULT_SCHEDULE_SUBMIT_RULE)
                : List.copyOf(rules);
    }

    /**
     * @param method  HTTP method such as POST; null matches every method
     * @param path    Ant-style path pattern, for example /api/v1/jobs or /api/v1/tasks/**
     * @param maxSize largest body accepted, for example 72KB
     */
    public record Rule(String method, String path, DataSize maxSize) {
        public Rule {
            Objects.requireNonNull(path, "cloudtask.request-size rule needs a path");
            Objects.requireNonNull(maxSize, "cloudtask.request-size rule needs a max-size");
        }
    }
}
