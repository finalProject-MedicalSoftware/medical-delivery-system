-- Voice-test identity is separate from physical robot registration.
CREATE TABLE h_simulator_voice_attestation (
    attestation_id UUID PRIMARY KEY,
    robot_id VARCHAR(50) NOT NULL REFERENCES m_robot(robot_id),
    instance_id UUID NOT NULL,
    environment_id VARCHAR(100) NOT NULL,
    public_key_sha256 CHAR(64) NOT NULL,
    issued_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    approved_by VARCHAR(100) NOT NULL,
    revoked_by VARCHAR(100),
    CONSTRAINT ck_sim_attestation_expiry CHECK (expires_at > issued_at)
);
CREATE UNIQUE INDEX uq_sim_voice_active_robot ON h_simulator_voice_attestation(robot_id)
    WHERE revoked_at IS NULL;

ALTER TABLE m_hmi_device
    ADD COLUMN pairing_scope VARCHAR(32) NOT NULL DEFAULT 'PHYSICAL',
    ADD COLUMN simulator_attestation_id UUID REFERENCES h_simulator_voice_attestation(attestation_id),
    ADD CONSTRAINT ck_hmi_pairing_scope CHECK (
        (pairing_scope='PHYSICAL' AND simulator_attestation_id IS NULL) OR
        (pairing_scope='SIMULATOR_VOICE_TEST' AND simulator_attestation_id IS NOT NULL));
