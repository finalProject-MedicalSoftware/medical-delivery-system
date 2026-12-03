-- Mock SIMRS handoff is evidence for operator monitoring only, never physical receipt.
-- Each manifest member is already one t_mission row; do not reuse legacy t_mission_stop.
CREATE TABLE h_mission_mock_handoff_evidence (
    event_id UUID PRIMARY KEY REFERENCES h_webhook_simrs_event(event_id),
    mission_id UUID NOT NULL UNIQUE REFERENCES t_mission(id) ON DELETE CASCADE,
    request_code VARCHAR(100) NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_h_mission_mock_handoff_request_code
    ON h_mission_mock_handoff_evidence(request_code);

-- A client request ID identifies one logical manifest creation, committed atomically
-- with its mission rows. Legacy clients may continue without a request ID.
CREATE TABLE t_manifest_request (
    request_id UUID PRIMARY KEY,
    payload_fingerprint CHAR(64) NOT NULL,
    manifest_id UUID NOT NULL UNIQUE,
    robot_id VARCHAR(50) NOT NULL,
    activation_status VARCHAR(32) NOT NULL DEFAULT 'PENDING' CHECK (activation_status IN
        ('PENDING','REQUESTED','RETRY_PENDING','ACTIVE','RECONCILIATION_REQUIRED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
