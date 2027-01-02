-- Drafts deliberately have no row in properties until a separate activation.
CREATE TABLE property_onboarding (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    property_id uuid REFERENCES properties,
    manager_id uuid NOT NULL REFERENCES users,
    specialist_id uuid,
    FOREIGN KEY(manager_id,specialist_id) REFERENCES onboarding_specialists,
    visit timestamptz,
    instructions text NOT NULL,
    areas text[] NOT NULL CHECK(cardinality(areas)>0),
    state text NOT NULL CHECK(state IN ('draft','assigned','in_progress','processing','more_evidence_required',
        'correction_required','verified','submitted','returned','accepted','cancelled')),
    version integer NOT NULL DEFAULT 1,
    revision integer NOT NULL DEFAULT 0,
    baseline jsonb,
    profile jsonb NOT NULL,
    requested_at_revision integer,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX onboarding_visits ON property_onboarding(specialist_id,visit);
CREATE TABLE property_profile_revisions (
    assignment uuid NOT NULL REFERENCES property_onboarding,
    version integer NOT NULL,
    profile jsonb NOT NULL,
    actor uuid NOT NULL REFERENCES users,
    PRIMARY KEY(assignment,version)
);
CREATE TABLE onboarding_decisions (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    assignment uuid NOT NULL REFERENCES property_onboarding,
    actor uuid NOT NULL REFERENCES users,
    version integer NOT NULL,
    revision integer NOT NULL,
    action text NOT NULL,
    note text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(assignment,version)
);
CREATE TABLE survey_captures (
    id uuid PRIMARY KEY,
    assignment uuid NOT NULL REFERENCES property_onboarding,
    actor uuid NOT NULL REFERENCES users,
    area text NOT NULL,
    mode text NOT NULL CHECK(mode IN ('photo','sparse','depth')),
    measurements jsonb,
    sha256 text NOT NULL,
    total integer NOT NULL,
    pending bytea,
    object_key text UNIQUE,
    revision integer,
    UNIQUE(assignment,sha256),
    UNIQUE(assignment,revision),
    CHECK ((pending IS NULL) = (object_key IS NOT NULL)),
    CHECK ((revision IS NULL) = (object_key IS NULL))
);
CREATE TABLE reconstruction_runs (
    assignment uuid NOT NULL REFERENCES property_onboarding,
    revision integer NOT NULL,
    lease bytea,
    expires timestamptz,
    stage integer NOT NULL DEFAULT 0 CHECK(stage BETWEEN 0 AND 21),
    run_id text,
    checkpoints text[],
    findings text[] NOT NULL DEFAULT '{}',
    suggestions text[] NOT NULL DEFAULT '{}',
    model_key text UNIQUE,
    model_sha text,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(assignment,revision)
);
-- One phone cannot acknowledge the download made by another device or role.
CREATE TABLE model_inspections (
    assignment uuid NOT NULL,
    revision integer NOT NULL,
    actor uuid NOT NULL REFERENCES users,
    session_hash bytea NOT NULL REFERENCES sessions(token_hash) ON DELETE CASCADE,
    opened_at timestamptz,
    PRIMARY KEY(assignment,revision,actor,session_hash),
    FOREIGN KEY(assignment,revision) REFERENCES reconstruction_runs
);
CREATE INDEX inspections_by_session ON model_inspections(session_hash);

ALTER TABLE notifications ALTER COLUMN property_id DROP NOT NULL,
    DROP CONSTRAINT notifications_kind_check,
    ADD CHECK(kind IN ('income_received','service_completed','chat_message','schedule_changed','stock_assigned',
        'stock_handoff','stock_due','stock_overdue','onboarding')),
    ADD CHECK((property_id IS NULL) = (kind='onboarding'));
ALTER TABLE properties ADD COLUMN onboarding_profile jsonb;
