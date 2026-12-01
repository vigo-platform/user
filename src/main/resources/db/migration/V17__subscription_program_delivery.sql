-- A file UUID is reserved for shared-plan use or for one subscription revision.
CREATE TABLE plan_file_assignments (
    file_id UUID PRIMARY KEY,
    subscription_id BIGINT REFERENCES plan_subscriptions (id),
    revision INTEGER,
    assigned_at TIMESTAMPTZ,
    CONSTRAINT plan_file_assignments_scope_check CHECK (
        (subscription_id IS NULL AND revision IS NULL AND assigned_at IS NULL)
        OR (subscription_id IS NOT NULL AND revision IS NOT NULL AND revision > 0 AND assigned_at IS NOT NULL)
    ),
    CONSTRAINT plan_file_assignments_subscription_revision_key UNIQUE (subscription_id, revision)
);

CREATE FUNCTION reserve_coach_plan_shared_file() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.file_id IS NULL OR (TG_OP = 'UPDATE' AND NEW.file_id IS NOT DISTINCT FROM OLD.file_id) THEN
        RETURN NEW;
    END IF;

    -- The same unique key arbitrates legacy writes and individual assignments.
    INSERT INTO plan_file_assignments (file_id) VALUES (NEW.file_id)
    ON CONFLICT (file_id) DO UPDATE SET file_id = EXCLUDED.file_id
        WHERE plan_file_assignments.subscription_id IS NULL;

    IF NOT FOUND THEN
        RAISE check_violation USING
            CONSTRAINT = 'plan_file_assignments_shared_scope_check',
            MESSAGE = 'Shared file violates check constraint "plan_file_assignments_shared_scope_check"';
    END IF;
    RETURN NEW;
END;
$$;

-- CREATE TRIGGER blocks plan writes through commit, including during backfill.
CREATE TRIGGER coach_plans_reserve_shared_file
BEFORE INSERT OR UPDATE OF file_id ON coach_plans
FOR EACH ROW EXECUTE FUNCTION reserve_coach_plan_shared_file();

-- Reserve existing shared UUIDs without creating any subscription deliveries.
INSERT INTO plan_file_assignments (file_id)
SELECT DISTINCT file_id FROM coach_plans WHERE file_id IS NOT NULL;

-- Earlier detached shared files cannot be identified from User data.
CREATE TABLE subscription_program_rollout (
    singleton BOOLEAN PRIMARY KEY CHECK (singleton),
    files_created_after TIMESTAMPTZ NOT NULL
);
INSERT INTO subscription_program_rollout (singleton, files_created_after) VALUES (TRUE, clock_timestamp());

CREATE INDEX plan_subscriptions_coach_created_idx
    ON plan_subscriptions (coach_id, created_at DESC, id DESC);
