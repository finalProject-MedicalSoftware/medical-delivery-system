-- Preserve account identity, password hashes, active flags, and historical actor names.
ALTER TYPE user_role RENAME TO user_role_before_imp07;
CREATE TYPE user_role AS ENUM ('OPERATOR', 'FARMASI');
ALTER TABLE m_user ALTER COLUMN role TYPE user_role USING
    (CASE WHEN role::text = 'ADMIN' THEN 'OPERATOR' ELSE role::text END)::user_role;
DROP TYPE user_role_before_imp07;

-- Incremented whenever credentials, role, or active state change. Existing
-- sessions without a version must log in again after deployment.
ALTER TABLE m_user ADD COLUMN session_version BIGINT NOT NULL DEFAULT 0;

-- Authority freshness is checked on every authenticated request. A role change is
-- therefore effective on the next request without relying on a single JVM session map.
CREATE TABLE h_access_audit (
    id BIGSERIAL PRIMARY KEY,
    actor VARCHAR(100) NOT NULL,
    action VARCHAR(80) NOT NULL,
    target_type VARCHAR(40),
    target_id VARCHAR(160),
    outcome VARCHAR(24) NOT NULL CHECK (outcome IN ('ACCEPTED','REJECTED','FAILED')),
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_h_access_audit_recent ON h_access_audit(occurred_at DESC, id DESC);
