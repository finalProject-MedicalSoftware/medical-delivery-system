-- One mission is one patient/bed/tray stop. Every clinical request remains distinct.
ALTER TABLE t_mission ALTER COLUMN request_code TYPE VARCHAR(160);
CREATE TABLE t_mission_delivery_request (
    mission_id UUID NOT NULL REFERENCES t_mission(id) ON DELETE CASCADE,
    request_code VARCHAR(160) NOT NULL,
    patient_mrn VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (mission_id, request_code)
);
CREATE INDEX idx_t_mission_delivery_request_code ON t_mission_delivery_request(request_code);

-- Preserve legacy single-request missions without changing their identity.
INSERT INTO t_mission_delivery_request(mission_id,request_code,patient_mrn)
SELECT id,request_code,COALESCE(patient_mrn,'') FROM t_mission
WHERE request_code IS NOT NULL AND request_code <> ''
ON CONFLICT DO NOTHING;

-- V15 allowed one mock handoff per stop; multiple requests need one evidence per request.
ALTER TABLE h_mission_mock_handoff_evidence
    DROP CONSTRAINT IF EXISTS h_mission_mock_handoff_evidence_mission_id_key;
ALTER TABLE h_mission_mock_handoff_evidence
    ADD CONSTRAINT uq_mock_handoff_mission_request UNIQUE (mission_id,request_code);
