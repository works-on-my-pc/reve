-- A human decision authorizes a specific checkpoint chain. A separate
-- workflow receipt verifies local manifests and changes no listing state.
ALTER TABLE reconstruction_runs
    ADD COLUMN release_status text NOT NULL DEFAULT '' CHECK (release_status IN ('','processing','blocked','verified')),
    ADD COLUMN release_finding text NOT NULL DEFAULT '',
    ADD COLUMN release_run text,
    ADD COLUMN release_checkpoint text,
    ADD COLUMN release_lease bytea,
    ADD COLUMN release_expires timestamptz,
    ADD CHECK ((release_status='verified')=(release_run IS NOT NULL AND release_checkpoint IS NOT NULL)),
    ADD CHECK ((release_status='processing')=(release_lease IS NOT NULL AND release_expires IS NOT NULL));

CREATE UNIQUE INDEX onboarding_release_decision
    ON onboarding_decisions(assignment,revision,note) WHERE action='approve';
