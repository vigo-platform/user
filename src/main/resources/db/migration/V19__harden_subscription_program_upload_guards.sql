-- V19: harden upload guards without changing the reviewed V17/V18 migration files.
-- Precondition: the User/Flyway tables are in schema public, as in the reviewed
-- project configuration. For another deployment schema, adapt ALL qualified
-- names consistently before applying this previously-unreleased migration.
-- Functions intentionally remain SECURITY INVOKER, with a fixed trusted search_path.

-- V18 cannot distinguish a definitive rejection from an ambiguous RPC failure.
UPDATE public.subscription_program_uploads
SET state = 'OPEN', finished_at = NULL
WHERE state = 'REJECTED';

-- Trusted Storage evidence only. The DB/application operators must enforce that
-- untrusted writers cannot INSERT/UPDATE/DELETE these rows. Table constraints
-- alone do NOT authenticate source metadata or make it immutable.
CREATE TABLE public.subscription_program_storage_evidence (
    file_id UUID PRIMARY KEY,
    coach_id BIGINT NOT NULL,
    size_bytes BIGINT NOT NULL CHECK (size_bytes > 0),
    checksum_sha256 VARCHAR(64) NOT NULL CHECK (checksum_sha256 ~ '^[0-9a-f]{64}$')
);

-- Public privileges are unnecessary for this trusted-evidence table.
-- Explicit per-role grants, if any, must be reviewed separately before rollout.
REVOKE ALL ON TABLE public.subscription_program_storage_evidence FROM PUBLIC;

CREATE FUNCTION public.lock_subscription_program_coach(owner_id BIGINT) RETURNS void
LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF pg_catalog.current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE check_violation USING
            CONSTRAINT = 'program_file_read_committed_required',
            MESSAGE = 'Program file writes require READ COMMITTED isolation';
    END IF;
    PERFORM id FROM public.users WHERE id = owner_id FOR UPDATE;
END;
$$;

-- Called after taking the coach lock. VOLATILE gives each query a fresh
-- READ COMMITTED snapshot. The evidence table is a trusted input, not an
-- authorization claim that callers may supply in arbitrary SQL.
CREATE FUNCTION public.program_file_may_match_unidentified_upload(candidate_id UUID, owner_id BIGINT)
RETURNS BOOLEAN LANGUAGE plpgsql VOLATILE SECURITY INVOKER
SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    RETURN EXISTS (
        SELECT 1 FROM public.subscription_program_uploads AS upload
        WHERE upload.coach_id = owner_id AND upload.state = 'OPEN' AND upload.file_id IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM public.subscription_program_storage_evidence AS evidence
              WHERE evidence.file_id = candidate_id AND evidence.coach_id = owner_id
                AND (evidence.size_bytes <> upload.size_bytes OR evidence.checksum_sha256 <> upload.checksum_sha256)
          )
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.reserve_coach_plan_shared_file() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NEW.file_id IS NULL OR (TG_OP = 'UPDATE' AND NEW.file_id IS NOT DISTINCT FROM OLD.file_id) THEN
        RETURN NEW;
    END IF;

    PERFORM public.lock_subscription_program_coach(NEW.coach_user_id);

    -- Do not treat an unbound plan_file_assignments row as proof of trusted
    -- legacy provenance. A writer with INSERT rights could have created that
    -- row directly. An unidentified OPEN upload requires trustworthy Storage
    -- evidence that this specific file does not match it; otherwise fail closed.
    IF EXISTS (SELECT 1 FROM public.subscription_program_uploads WHERE file_id = NEW.file_id)
       OR public.program_file_may_match_unidentified_upload(NEW.file_id, NEW.coach_user_id) THEN
        RAISE check_violation USING
            CONSTRAINT = 'plan_file_assignments_upload_scope_check',
            MESSAGE = 'Unbound file requires upload reconciliation';
    END IF;

    INSERT INTO public.plan_file_assignments AS reservation (file_id) VALUES (NEW.file_id)
    ON CONFLICT (file_id) DO UPDATE SET file_id = EXCLUDED.file_id
        WHERE reservation.subscription_id IS NULL
          AND reservation.upload_subscription_id IS NULL;

    IF NOT FOUND THEN
        RAISE check_violation USING
            CONSTRAINT = 'plan_file_assignments_shared_scope_check',
            MESSAGE = 'Shared file violates check constraint "plan_file_assignments_shared_scope_check"';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION public.check_subscription_program_upload_scope() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    owner_id BIGINT;
    upload public.subscription_program_uploads%ROWTYPE;
BEGIN
    -- An unbound reservation is NOT trusted provenance for bypassing an OPEN
    -- upload. This branch only preserves legacy reservation storage; both
    -- guarded assignment and shared-file attachment must separately validate
    -- candidate UUIDs under the same trusted evidence rules.
    IF NEW.subscription_id IS NULL THEN
        RETURN NEW;
    END IF;

    SELECT coach_id INTO owner_id FROM public.plan_subscriptions WHERE id = NEW.subscription_id;
    PERFORM public.lock_subscription_program_coach(owner_id);
    SELECT * INTO upload FROM public.subscription_program_uploads WHERE file_id = NEW.file_id;
    IF FOUND THEN
        IF upload.state = 'READY' AND upload.subscription_id = NEW.subscription_id AND upload.coach_id = owner_id THEN
            RETURN NEW;
        END IF;
    ELSIF NOT public.program_file_may_match_unidentified_upload(NEW.file_id, owner_id) THEN
        RETURN NEW;
    END IF;

    RAISE check_violation USING
        CONSTRAINT = 'plan_file_assignments_upload_scope_check',
        MESSAGE = 'Program file is unavailable for this subscription';
END;
$$;
