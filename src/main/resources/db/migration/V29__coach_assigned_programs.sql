-- A manual term belongs to one roster entry even before an account exists.
ALTER TABLE coach_plans ADD COLUMN private_only boolean NOT NULL DEFAULT false;
ALTER TABLE coach_athletes ADD UNIQUE (id, coach_id);
ALTER TABLE plan_subscriptions
    ALTER COLUMN athlete_id DROP NOT NULL,
    ADD COLUMN roster_athlete_id bigint,
    ADD COLUMN assignment_key uuid,
    ADD COLUMN assignment_fingerprint varchar(64),
    ADD COLUMN coach_note varchar(2000),
    ADD COLUMN assessment_required boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT subscription_roster_fk FOREIGN KEY (roster_athlete_id, coach_id)
        REFERENCES coach_athletes(id, coach_id),
    ADD CONSTRAINT subscription_recipient_check CHECK (
        (roster_athlete_id IS NULL AND athlete_id IS NOT NULL AND assignment_key IS NULL AND assignment_fingerprint IS NULL)
        OR (roster_athlete_id IS NOT NULL AND assignment_key IS NOT NULL AND assignment_fingerprint IS NOT NULL AND order_id IS NULL)),
    ADD CONSTRAINT subscription_assignment_key UNIQUE (coach_id, assignment_key);
CREATE INDEX subscription_roster_idx ON plan_subscriptions (roster_athlete_id, plan_id);
CREATE INDEX coach_athletes_unlinked_email_idx ON coach_athletes (email) WHERE user_id IS NULL;

-- Roster writes already lock the entry. All link paths (invitation, checkout,
-- existing account and verified signup) transfer the same terms, in-place.
CREATE FUNCTION link_roster_subscriptions() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    UPDATE public.plan_subscriptions SET athlete_id = NEW.user_id, updated_at = clock_timestamp()
      WHERE roster_athlete_id = NEW.id AND coach_id = NEW.coach_id AND athlete_id IS NULL;
    RETURN NEW;
END;
$$;
CREATE TRIGGER roster_subscription_link AFTER UPDATE OF user_id ON coach_athletes
    FOR EACH ROW WHEN (OLD.user_id IS NULL AND NEW.user_id IS NOT NULL)
    EXECUTE FUNCTION link_roster_subscriptions();

-- Keep one scope store. A snapshot belongs to either checkout or manual assignment.
ALTER TABLE plan_purchase_assessment_scopes DROP CONSTRAINT plan_purchase_assessment_scopes_pkey;
ALTER TABLE plan_purchase_assessment_scopes ALTER COLUMN purchase_id DROP NOT NULL,
    ADD UNIQUE (purchase_id),
    ADD COLUMN subscription_id bigint UNIQUE REFERENCES plan_subscriptions(id) ON DELETE CASCADE,
    ADD CONSTRAINT assessment_scope_owner CHECK ((purchase_id IS NULL) <> (subscription_id IS NULL));

-- All files of a publication have the same revision. Legacy single files remain readable.
ALTER TABLE plan_file_assignments DROP CONSTRAINT plan_file_assignments_subscription_revision_key,
    ADD COLUMN service_code varchar(64) NOT NULL DEFAULT 'PROGRAM',
    ADD CONSTRAINT program_service_revision UNIQUE (subscription_id, revision, service_code);
ALTER TABLE plan_include_catalog ADD COLUMN requires_program_file boolean NOT NULL DEFAULT false;
UPDATE plan_include_catalog SET requires_program_file = true WHERE code IN ('WORKOUT','NUTRITION','SUPPLEMENT');

CREATE OR REPLACE VIEW subscription_program_status AS
SELECT s.id AS subscription_id, latest.revision, latest.assigned_at,
       CASE
         WHEN s.roster_athlete_id IS NOT NULL AND NOT s.assessment_required THEN 'NOT_REQUIRED'
         WHEN s.roster_athlete_id IS NULL AND p.id IS NULL AND s.order_id IS NULL THEN 'NOT_REQUIRED'
         WHEN scope.form_version IS NULL OR scope.form_version <> 1
              OR jsonb_array_length(scope.services) = 0 THEN 'SCOPE_UNAVAILABLE'
         WHEN a.submitted_at IS NULL THEN 'REQUIRED'
         ELSE 'SUBMITTED'
       END AS assessment_status,
       CASE WHEN s.roster_athlete_id IS NOT NULL THEN 'COACH_ASSIGNED'
            WHEN s.order_id IS NOT NULL OR p.id IS NOT NULL THEN 'SITE_PURCHASE'
            ELSE 'LEGACY' END AS source,
       (SELECT string_agg(c.code, ',' ORDER BY c.display_order, c.id)
          FROM plan_include_catalog c
          WHERE c.requires_program_file AND
          (CASE WHEN scope.form_version = 1 THEN jsonb_exists(scope.services, c.code::text)
                ELSE EXISTS (SELECT 1 FROM coach_plan_includes i WHERE i.plan_id = s.plan_id AND i.include_id = c.id) END)
       ) AS required_services,
       (SELECT string_agg(DISTINCT f.service_code, ',' ORDER BY f.service_code)
          FROM plan_file_assignments f JOIN subscription_program_uploads u ON u.file_id = f.file_id
          WHERE f.upload_subscription_id = s.id AND f.subscription_id IS NULL AND u.state = 'READY'
       ) AS draft_services,
       (SELECT string_agg(f.service_code, ',' ORDER BY f.service_code)
          FROM plan_file_assignments f WHERE f.subscription_id = s.id AND f.revision = latest.revision
       ) AS published_services
FROM plan_subscriptions s
LEFT JOIN plan_purchases p ON p.subscription_id = s.id
LEFT JOIN plan_purchase_assessment_scopes scope ON
    (scope.purchase_id = p.id AND s.roster_athlete_id IS NULL
     AND p.order_id = s.order_id AND p.athlete_id = s.athlete_id
     AND p.coach_id = s.coach_id AND p.plan_id = s.plan_id)
    OR (scope.subscription_id = s.id AND s.roster_athlete_id IS NOT NULL)
LEFT JOIN subscription_assessments a ON a.subscription_id = s.id
LEFT JOIN plan_file_assignments latest ON latest.file_id = (
    SELECT v.file_id FROM plan_file_assignments v WHERE v.subscription_id = s.id
    ORDER BY v.revision DESC, v.service_code DESC LIMIT 1
);

CREATE OR REPLACE VIEW subscription_program_files AS
SELECT s.id AS subscription_id, s.coach_id, f.file_id,
       u.original_filename, u.content_type, u.size_bytes, u.finished_at AS uploaded_at,
       f.revision, f.assigned_at,
       CASE WHEN u.state = 'DELETING' THEN 'DELETING'
            WHEN f.revision IS NULL THEN 'DRAFT'
            WHEN f.revision = st.revision THEN 'CURRENT'
            ELSE 'SUPERSEDED' END AS file_status,
       f.service_code
FROM plan_subscriptions s
JOIN subscription_program_status st ON st.subscription_id = s.id
JOIN plan_file_assignments f ON (f.subscription_id = s.id OR
    (f.subscription_id IS NULL AND f.upload_subscription_id = s.id))
LEFT JOIN subscription_program_uploads u ON u.file_id = f.file_id AND u.subscription_id = s.id AND u.coach_id = s.coach_id
WHERE (f.subscription_id IS NOT NULL AND f.upload_subscription_id IS NULL)
   OR u.state IN ('READY','DELETING');
