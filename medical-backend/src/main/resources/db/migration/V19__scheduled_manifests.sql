-- A scheduled manifest is an immutable, authorized intent until rescheduled/cancelled.
-- request_id is passed unchanged to the existing manifest idempotency claim at activation.
CREATE TABLE t_scheduled_manifest (
    id UUID PRIMARY KEY,
    request_id UUID NOT NULL UNIQUE,
    payload_fingerprint VARCHAR(64) NOT NULL,
    manifest_payload JSONB NOT NULL,
    robot_id VARCHAR(50) NOT NULL REFERENCES m_robot(robot_id),
    created_by VARCHAR(100) NOT NULL,
    scheduled_at TIMESTAMPTZ NOT NULL,
    timezone VARCHAR(80) NOT NULL,
    state VARCHAR(32) NOT NULL CHECK (state IN
        ('SCHEDULED','ACTIVATION_PENDING','VALIDATION_HOLD','QUEUED','CANCELLED')),
    version BIGINT NOT NULL DEFAULT 0,
    manifest_id UUID,
    last_error_code VARCHAR(80),
    activation_attempts INTEGER NOT NULL DEFAULT 0,
    last_attempt_at TIMESTAMPTZ,
    lease_until TIMESTAMPTZ,
    lease_owner UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_t_scheduled_manifest_due ON t_scheduled_manifest(state,scheduled_at,id);
