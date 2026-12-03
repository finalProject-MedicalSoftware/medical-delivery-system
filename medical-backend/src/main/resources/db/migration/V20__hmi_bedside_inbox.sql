-- Dormant until nevo.hmi.integration-enabled is explicitly approved and enabled.
-- No row here is physical medication receipt evidence.
CREATE TABLE m_hmi_device (
    device_id UUID PRIMARY KEY,
    robot_id VARCHAR(50) NOT NULL REFERENCES m_robot(robot_id),
    public_key TEXT NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('PENDING','ACTIVE','REVOKED')),
    proof_at TIMESTAMPTZ,
    approved_by VARCHAR(100),
    approved_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_hmi_public_key ON m_hmi_device(public_key);
CREATE UNIQUE INDEX uq_hmi_active_robot ON m_hmi_device(robot_id) WHERE status='ACTIVE';

CREATE TABLE h_hmi_challenge (
    challenge_id UUID PRIMARY KEY,
    device_id UUID NOT NULL REFERENCES m_hmi_device(device_id),
    nonce VARCHAR(80) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ
);
CREATE INDEX idx_hmi_challenge_device_created ON h_hmi_challenge(device_id,created_at);

CREATE TABLE h_hmi_session (
    session_id UUID PRIMARY KEY,
    device_id UUID NOT NULL REFERENCES m_hmi_device(device_id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ
);
CREATE INDEX idx_hmi_session_device ON h_hmi_session(device_id,expires_at);

CREATE TABLE h_hmi_request_nonce (
    session_id UUID NOT NULL REFERENCES h_hmi_session(session_id),
    nonce VARCHAR(80) NOT NULL,
    used_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY(session_id,nonce)
);

CREATE TABLE h_hmi_bedside_event (
    event_id UUID PRIMARY KEY,
    device_id UUID NOT NULL REFERENCES m_hmi_device(device_id),
    session_id UUID NOT NULL REFERENCES h_hmi_session(session_id),
    stop_mission_id UUID NOT NULL REFERENCES t_mission(id),
    event_type VARCHAR(40) NOT NULL CHECK (event_type IN ('PRESENT_DONE','HMI_REPORT','HMI_PICKUP_TIMEOUT')),
    context_version VARCHAR(80) NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    decision VARCHAR(16) NOT NULL CHECK (decision IN ('RECORDED','REJECTED')),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_hmi_event_stop ON h_hmi_bedside_event(stop_mission_id,recorded_at);
