-- Metadata only. SDP, ICE candidates and audio are never persisted here.
CREATE TABLE h_voice_call (
    call_id UUID PRIMARY KEY,
    robot_id VARCHAR(50) NOT NULL REFERENCES m_robot(robot_id),
    device_id UUID NOT NULL REFERENCES m_hmi_device(device_id),
    stop_mission_id UUID NOT NULL REFERENCES t_mission(id),
    caller_username VARCHAR(64) NOT NULL,
    state VARCHAR(20) NOT NULL CHECK (state IN
        ('REQUESTED','CONNECTING','CONNECTED','ENDED','DECLINED','FAILED','TIMED_OUT')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    accepted_at TIMESTAMPTZ,
    connected_at TIMESTAMPTZ,
    ended_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    end_reason VARCHAR(40)
);
CREATE UNIQUE INDEX uq_voice_active_robot ON h_voice_call(robot_id)
    WHERE state IN ('REQUESTED','CONNECTING','CONNECTED');
CREATE INDEX idx_voice_recent ON h_voice_call(created_at DESC);
CREATE INDEX idx_voice_caller_recent ON h_voice_call(caller_username,created_at DESC);
