-- Hasil interaksi pasien di tablet, satu baris per misi (tujuan). Tanpa nama, MRN, atau isi resep.
-- HANDED_OVER berarti dikonfirmasi di tablet, bukan bukti fisik obat diterima.
CREATE TABLE h_hmi_report (
    mission_id UUID PRIMARY KEY REFERENCES t_mission(id) ON DELETE CASCADE,
    robot_id VARCHAR(50) NOT NULL,
    revision INTEGER NOT NULL,
    is_final BOOLEAN NOT NULL,
    outcome VARCHAR(20) NOT NULL CHECK (outcome IN
        ('IN_PROGRESS','IDENTITY_BLOCKED','HANDED_OVER','NOT_COLLECTED','ABORTED')),
    arrived_at TIMESTAMPTZ,
    present_done_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    pickup_method VARCHAR(20),
    identity_required BOOLEAN NOT NULL,
    identity_verified BOOLEAN NOT NULL,
    identity_method VARCHAR(20),
    identity_mismatches INTEGER NOT NULL,
    allergy_shown BOOLEAN NOT NULL,
    replays INTEGER NOT NULL,
    nurse_called BOOLEAN NOT NULL,
    teachback_asked BOOLEAN NOT NULL,
    teachback_correct BOOLEAN,
    schedule_qr_shown BOOLEAN NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_hmi_report_recent ON h_hmi_report(created_at DESC);
