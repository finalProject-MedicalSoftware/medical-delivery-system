-- HMI gesture intent is separate from a PERAWAT-initiated WebRTC call.
-- Robot/stop context is selected by the server; no patient identifier or media is stored.
CREATE TABLE h_patient_communication_request (
    request_id UUID PRIMARY KEY,
    robot_id VARCHAR(50) NOT NULL REFERENCES m_robot(robot_id),
    device_id UUID NOT NULL REFERENCES m_hmi_device(device_id),
    stop_mission_id UUID NOT NULL REFERENCES t_mission(id),
    state VARCHAR(16) NOT NULL CHECK (state IN ('PENDING','ACKNOWLEDGED','EXPIRED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    acknowledged_at TIMESTAMPTZ,
    acknowledged_by VARCHAR(64)
);
CREATE UNIQUE INDEX uq_patient_communication_pending_robot
    ON h_patient_communication_request(robot_id) WHERE state='PENDING';
CREATE INDEX idx_patient_communication_recent
    ON h_patient_communication_request(created_at DESC);
