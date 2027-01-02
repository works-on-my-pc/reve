ALTER TABLE users DROP CONSTRAINT users_role_check,
    ADD CHECK (role IN ('owner','worker','manager','inspector','onboarding'));
ALTER TABLE invitations DROP CONSTRAINT invitations_role_check,
    ADD CHECK (role IN ('owner','worker','manager','inspector','onboarding'));
ALTER TABLE users DROP CONSTRAINT users_login_credentials,
    ADD CONSTRAINT users_login_credentials CHECK (
        (device_property_id IS NULL AND device_issuer_id IS NULL AND device_code_hash IS NULL
            AND device_code_expires_at IS NULL AND (
                (login_id IS NULL AND email IS NOT NULL AND password_hash IS NOT NULL)
                OR (login_id IS NOT NULL AND login_id <> id AND email IS NULL
                    AND password_hash IS NULL AND google_subject IS NULL)))
        OR ((device_property_id IS NOT NULL OR role='onboarding') AND device_issuer_id IS NOT NULL
            AND role IN ('owner','worker','inspector','onboarding') AND login_id IS NULL AND email IS NULL
            AND password_hash IS NULL AND google_subject IS NULL
            AND (device_code_hash IS NULL) = (device_code_expires_at IS NULL))
    );


ALTER TABLE invitations ALTER COLUMN property_id DROP NOT NULL,
    ADD CHECK ((role='onboarding') = (property_id IS NULL)),
    ADD CHECK (role<>'onboarding' OR issued_by IS NOT NULL);

-- A roster entry allows assignment. It never grants property access.
CREATE TABLE onboarding_specialists (
    manager_id uuid NOT NULL REFERENCES users,
    specialist_id uuid NOT NULL REFERENCES users,
    PRIMARY KEY(manager_id,specialist_id)
);
