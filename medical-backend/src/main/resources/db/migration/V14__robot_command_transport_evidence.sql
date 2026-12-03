-- Transport observations only. A row here never proves robot/controller execution.
CREATE TABLE t_robot_command_transport_event (
    event_id UUID PRIMARY KEY,
    command_id UUID NOT NULL REFERENCES t_robot_command(command_id),
    robot_id TEXT NOT NULL REFERENCES m_robot(robot_id),
    event_type TEXT NOT NULL CHECK (event_type IN ('GATEWAY_SENT_UNCONFIRMED','GATEWAY_REJECTED')),
    payload JSONB NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_robot_command_transport_event_command
    ON t_robot_command_transport_event(command_id, received_at);
