ALTER TABLE t_mission ADD COLUMN dispatch_command_id uuid;
ALTER TABLE t_mission ADD COLUMN dispatch_map_id uuid;
ALTER TABLE t_mission ADD COLUMN controller_session_epoch varchar(128);
ALTER TABLE t_mission ADD COLUMN controller_sequence bigint;

CREATE UNIQUE INDEX uq_mission_dispatch_stop
    ON t_mission(dispatch_command_id, manifest_sequence)
    WHERE dispatch_command_id IS NOT NULL;

CREATE INDEX ix_mission_real_reconciliation
    ON t_mission(updated_at)
    WHERE NOT simulated AND status IN ('BACKEND_ACCEPTED','ROBOT_ACKNOWLEDGED','EXECUTING');


ALTER TABLE t_simrs_outbound_sync DROP CONSTRAINT t_simrs_outbound_sync_source_check;
ALTER TABLE t_simrs_outbound_sync DROP CONSTRAINT t_simrs_outbound_sync_to_status_check;
ALTER TABLE t_simrs_outbound_sync ADD CONSTRAINT t_simrs_outbound_sync_source_check
    CHECK (source IN ('SIMULATED','REAL'));
ALTER TABLE t_simrs_outbound_sync ADD CONSTRAINT t_simrs_outbound_sync_to_status_check
    CHECK ((source='SIMULATED' AND to_status IN ('PENDING_INTEGRATION','MOCK_IN_TRANSIT','MOCK_ARRIVED_AT_ROOM','CANCELLED'))
        OR (source='REAL' AND to_status IN ('PENDING_INTEGRATION','IN_TRANSIT','ARRIVED_AT_ROOM','NOT_COLLECTED')));
