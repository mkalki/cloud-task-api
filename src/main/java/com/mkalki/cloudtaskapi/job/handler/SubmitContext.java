package com.mkalki.cloudtaskapi.job.handler;

/**
 * Facts about the user who submits a job that a handler may need to judge a payload.
 *
 * @param admin true when the submitter has ROLE_ADMIN
 */
public record SubmitContext(boolean admin) {
}
