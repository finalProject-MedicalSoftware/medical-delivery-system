-- Durable NEVO -> SIMRS intent. This records mock delivery synchronization, not physical handoff.
CREATE TABLE t_simrs_outbound_sync (
    id UUID PRIMARY KEY,
    mission_id UUID NOT NULL REFERENCES t_mission(id),
    request_code VARCHAR(160) NOT NULL,
    source VARCHAR(24) NOT NULL DEFAULT 'SIMULATED' CHECK (source='SIMULATED'),
    to_status VARCHAR(40) NOT NULL CHECK (to_status IN
        ('PENDING_INTEGRATION','MOCK_IN_TRANSIT','MOCK_ARRIVED_AT_ROOM','CANCELLED')),
    sequence_no BIGSERIAL UNIQUE,
    idempotency_key VARCHAR(64) NOT NULL UNIQUE,
    note TEXT,
    compartment_no INTEGER,
    state VARCHAR(32) NOT NULL DEFAULT 'PENDING' CHECK (state IN
        ('PENDING','IN_FLIGHT','RETRY_PENDING','SUCCEEDED','NEEDS_RECONCILIATION')),
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_owner UUID,
    lease_until TIMESTAMPTZ,
    last_http_status INTEGER,
    last_error_code VARCHAR(60),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (mission_id,request_code,to_status)
);
CREATE INDEX idx_simrs_outbound_due ON t_simrs_outbound_sync(state,next_attempt_at,lease_until);
CREATE INDEX idx_simrs_outbound_request ON t_simrs_outbound_sync(request_code,sequence_no);

CREATE TABLE h_simrs_sync_action (
    id BIGSERIAL PRIMARY KEY,
    sync_id UUID REFERENCES t_simrs_outbound_sync(id),
    actor VARCHAR(100) NOT NULL,
    action VARCHAR(40) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

ALTER TABLE h_webhook_simrs_event
    ADD COLUMN projection_status VARCHAR(40) NOT NULL DEFAULT 'PENDING_RECONCILIATION'
        CHECK (projection_status IN ('PENDING_RECONCILIATION','MOCK_CONFIRMED','ALREADY_RECORDED','IGNORED'));
ALTER TABLE h_webhook_simrs_event ADD COLUMN projection_attempts INTEGER NOT NULL DEFAULT 0;
ALTER TABLE h_webhook_simrs_event ADD COLUMN projection_updated_at TIMESTAMPTZ;

ALTER TABLE h_mission_mock_handoff_evidence ALTER COLUMN request_code TYPE VARCHAR(160);
