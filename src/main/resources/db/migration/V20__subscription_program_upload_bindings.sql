ALTER TABLE plan_subscriptions ADD CONSTRAINT plan_subscriptions_id_coach_key UNIQUE (id, coach_id);

CREATE TABLE subscription_program_uploads (
    correlation_id UUID PRIMARY KEY,
    subscription_id BIGINT NOT NULL,
    coach_id BIGINT NOT NULL,
    size_bytes BIGINT NOT NULL CHECK (size_bytes BETWEEN 1 AND 20971520),
    checksum_sha256 VARCHAR(64) NOT NULL CHECK (checksum_sha256 ~ '^[0-9a-f]{64}$'),
    started_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    finished_at TIMESTAMPTZ,
    state VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    file_id UUID UNIQUE,
    CONSTRAINT subscription_program_uploads_coach_fk
        FOREIGN KEY (subscription_id, coach_id) REFERENCES plan_subscriptions (id, coach_id),
    CONSTRAINT subscription_program_uploads_file_subscription_key UNIQUE (file_id, subscription_id),
    CONSTRAINT subscription_program_uploads_state_check CHECK (
        (state = 'OPEN' AND finished_at IS NULL)
        OR (state = 'REJECTED' AND file_id IS NULL AND finished_at IS NOT NULL)
        OR (state IN ('READY', 'QUARANTINED') AND file_id IS NOT NULL AND finished_at IS NOT NULL)
    )
);

CREATE INDEX subscription_program_uploads_open_coach_idx
    ON subscription_program_uploads (coach_id) WHERE state = 'OPEN';

-- Reserve a known upload using the same UUID key as existing assignments and shared files.
ALTER TABLE plan_file_assignments ADD COLUMN upload_subscription_id BIGINT;
ALTER TABLE plan_file_assignments ADD CONSTRAINT plan_file_assignments_upload_origin_fk
    FOREIGN KEY (file_id, upload_subscription_id)
    REFERENCES subscription_program_uploads (file_id, subscription_id);
ALTER TABLE plan_file_assignments ADD CONSTRAINT plan_file_assignments_upload_scope_check
    CHECK (upload_subscription_id IS NULL OR subscription_id IS NULL OR subscription_id = upload_subscription_id);

CREATE OR REPLACE FUNCTION reserve_coach_plan_shared_file() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.file_id IS NULL OR (TG_OP = 'UPDATE' AND NEW.file_id IS NOT DISTINCT FROM OLD.file_id) THEN
        RETURN NEW;
    END IF;

    PERFORM id FROM users WHERE id = NEW.coach_user_id FOR UPDATE;
    IF EXISTS (SELECT 1 FROM subscription_program_uploads WHERE file_id = NEW.file_id)
       OR (EXISTS (SELECT 1 FROM subscription_program_uploads WHERE coach_id = NEW.coach_user_id AND state = 'OPEN')
       AND NOT EXISTS (
           SELECT 1 FROM plan_file_assignments
           WHERE file_id = NEW.file_id AND subscription_id IS NULL AND upload_subscription_id IS NULL
       )) THEN
        RAISE check_violation USING
            CONSTRAINT = 'plan_file_assignments_upload_scope_check',
            MESSAGE = 'Unbound file requires upload reconciliation';
    END IF;

    INSERT INTO plan_file_assignments (file_id) VALUES (NEW.file_id)
    ON CONFLICT (file_id) DO UPDATE SET file_id = EXCLUDED.file_id
        WHERE plan_file_assignments.subscription_id IS NULL
          AND plan_file_assignments.upload_subscription_id IS NULL;

    IF NOT FOUND THEN
        RAISE check_violation USING
            CONSTRAINT = 'plan_file_assignments_shared_scope_check',
            MESSAGE = 'Shared file violates check constraint "plan_file_assignments_shared_scope_check"';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION check_subscription_program_upload_scope() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    owner_id BIGINT;
    upload subscription_program_uploads%ROWTYPE;
BEGIN
    IF NEW.subscription_id IS NULL THEN
        RETURN NEW;
    END IF;

    SELECT coach_id INTO owner_id FROM plan_subscriptions WHERE id = NEW.subscription_id;
    -- Upload admission/finalization takes the same account lock in a short transaction.
    PERFORM id FROM users WHERE id = owner_id FOR UPDATE;
    SELECT * INTO upload FROM subscription_program_uploads WHERE file_id = NEW.file_id;
    IF FOUND THEN
        IF upload.state = 'READY' AND upload.subscription_id = NEW.subscription_id AND upload.coach_id = owner_id THEN
            RETURN NEW;
        END IF;
    ELSIF NOT EXISTS (SELECT 1 FROM subscription_program_uploads WHERE coach_id = owner_id AND state = 'OPEN') THEN
        RETURN NEW;
    END IF;

    RAISE check_violation USING
        CONSTRAINT = 'plan_file_assignments_upload_scope_check',
        MESSAGE = 'Program file is unavailable for this subscription';
END;
$$;

CREATE TRIGGER plan_file_assignments_enforce_upload_scope
BEFORE INSERT OR UPDATE OF file_id, subscription_id, upload_subscription_id ON plan_file_assignments
FOR EACH ROW EXECUTE FUNCTION check_subscription_program_upload_scope();
