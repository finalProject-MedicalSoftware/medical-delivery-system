-- Forward-only role rename. Account IDs, usernames, password hashes and audit history stay intact.
ALTER TYPE user_role RENAME TO user_role_before_imp_vc;
CREATE TYPE user_role AS ENUM ('OPERATOR', 'PERAWAT');
ALTER TABLE m_user ALTER COLUMN role TYPE user_role USING
    (CASE WHEN role::text = 'FARMASI' THEN 'PERAWAT' ELSE role::text END)::user_role;
DROP TYPE user_role_before_imp_vc;

-- Old ROLE_FARMASI sessions are already rejected by SessionAuthorityFilter; revoke them
-- explicitly so a cached principal cannot survive the deployment boundary.
UPDATE m_user SET session_version = session_version + 1, updated_at = now()
WHERE role = 'PERAWAT';
