-- F4: audit events for the administrator job and queue endpoints, and an index for the reaper. Follows V12.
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
                'ADMIN_QUEUES_VIEWED'
            )
        );

ALTER TABLE audit_logs
    DROP CONSTRAINT chk_audit_resource_type;

ALTER TABLE audit_logs
    ADD CONSTRAINT chk_audit_resource_type
        CHECK (
            resource_type IS NULL
            OR resource_type IN ('TASK', 'SESSION', 'USER', 'JOB', 'WORKER', 'QUEUE')
        );

-- The reaper looks for RUNNING rows whose lease has expired every few seconds. Only RUNNING rows
-- are indexed, so the index stays tiny whatever the number of finished jobs.
CREATE INDEX idx_jobs_running_lease
    ON jobs (lease_expires_at)
    WHERE status = 'RUNNING';
