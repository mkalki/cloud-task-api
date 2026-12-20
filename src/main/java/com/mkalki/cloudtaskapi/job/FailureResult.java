package com.mkalki.cloudtaskapi.job;

/** What {@link JobFailureService#recordFailure} did with a failed run. */
public enum FailureResult {

    /** The job is PENDING again with a later run_at and was put in jobs:scheduled. */
    RETRY_SCHEDULED,

    /** No attempts left, or the failure was permanent: the job is DEAD. */
    DEAD,

    /** The run no longer owns the job (cancelled or taken over). Nothing changed except a FENCED attempt row. */
    FENCED
}
