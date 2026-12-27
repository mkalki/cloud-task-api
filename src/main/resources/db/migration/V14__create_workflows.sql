-- F5: workflows (DAGs of jobs). A workflow owns its jobs; job_dependencies holds the edges.
-- A job waits in BLOCKED while pending_parents > 0 and becomes PENDING when the counter reaches 0 (ADR 008).

CREATE TABLE workflows (
    id         UUID PRIMARY KEY,
    owner_id   BIGINT       NOT NULL,
    name       VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL,

    CONSTRAINT fk_workflows_owner
        FOREIGN KEY (owner_id) REFERENCES users (id)
);

CREATE INDEX idx_workflows_owner_created ON workflows (owner_id, created_at);

-- V9 created jobs.workflow_id without a foreign key because this table did not exist yet.
ALTER TABLE jobs
    ADD CONSTRAINT fk_jobs_workflow
        FOREIGN KEY (workflow_id) REFERENCES workflows (id);

-- The key the client gave the job inside its workflow ("fetch", "report"). Set exactly when workflow_id is set.
ALTER TABLE jobs
    ADD COLUMN workflow_key VARCHAR(64);

ALTER TABLE jobs
    ADD CONSTRAINT chk_jobs_workflow_key
        CHECK ((workflow_id IS NULL) = (workflow_key IS NULL));

CREATE UNIQUE INDEX uq_jobs_workflow_key
    ON jobs (workflow_id, workflow_key)
    WHERE workflow_id IS NOT NULL;

-- One row per edge: job_id runs only after depends_on_job_id has SUCCEEDED.
CREATE TABLE job_dependencies (
    job_id            UUID NOT NULL,
    depends_on_job_id UUID NOT NULL,

    CONSTRAINT pk_job_dependencies
        PRIMARY KEY (job_id, depends_on_job_id),
    CONSTRAINT fk_job_dependencies_job
        FOREIGN KEY (job_id) REFERENCES jobs (id) ON DELETE CASCADE,
    CONSTRAINT fk_job_dependencies_parent
        FOREIGN KEY (depends_on_job_id) REFERENCES jobs (id) ON DELETE CASCADE,
    CONSTRAINT chk_job_dependencies_no_self
        CHECK (job_id <> depends_on_job_id)
);

-- "Children of this job": used on every success and every DEAD inside a workflow.
CREATE INDEX idx_job_dependencies_parent ON job_dependencies (depends_on_job_id);

-- The reconciler's safety net: BLOCKED jobs whose parents have all succeeded. Normally empty.
CREATE INDEX idx_jobs_blocked_ready
    ON jobs (id)
    WHERE status = 'BLOCKED' AND pending_parents = 0;

-- Audit events for workflow submit and cancel. Follows V13.
ALTER TABLE audit_logs
    DROP CONSTRAINT chk_audit_action;

ALTER TABLE audit_logs
    ADD CONSTRAINT chk_audit_action
        CHECK (
            action IN (
                'USER_LOGIN',
                'USER_LOGOUT',
                'TOKEN_REFRESH',
                'USER_REGISTERED',
                'TASK_CREATED',
                'TASK_UPDATED',
                'TASK_DELETED',
                'JOB_SUBMITTED',
                'JOB_CANCELLED',
                'ADMIN_WORKERS_VIEWED',
                'ADMIN_JOBS_VIEWED',
                'ADMIN_JOB_RETRIED',
                'ADMIN_JOB_DELETED',
                'ADMIN_QUEUES_VIEWED',
                'WORKFLOW_SUBMITTED',
                'WORKFLOW_CANCELLED'
            )
        );

ALTER TABLE audit_logs
    DROP CONSTRAINT chk_audit_resource_type;

ALTER TABLE audit_logs
    ADD CONSTRAINT chk_audit_resource_type
        CHECK (
            resource_type IS NULL
            OR resource_type IN ('TASK', 'SESSION', 'USER', 'JOB', 'WORKER', 'QUEUE', 'WORKFLOW')
        );
