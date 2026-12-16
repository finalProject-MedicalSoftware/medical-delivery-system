-- Technical simulator return-home trips remain distinguishable from medication deliveries.
ALTER TABLE t_mission DROP CONSTRAINT t_mission_source_check;
ALTER TABLE t_mission ADD CONSTRAINT t_mission_source_check
    CHECK (mission_source IN ('LEGACY', 'SIMRS_REQUEST', 'MANUAL_SIMRS', 'RETURN_HOME'));
