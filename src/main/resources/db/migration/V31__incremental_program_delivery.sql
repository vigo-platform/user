-- Each publication is a delta. The immutable ledger keeps original revisions;
-- current files are selected independently for each service. Old generic PROGRAM
-- deliveries remain readable until superseded by a newer typed publication.
CREATE INDEX program_service_latest_idx ON plan_file_assignments (subscription_id, service_code, revision DESC);

CREATE VIEW subscription_current_program_files AS
SELECT f.file_id, f.subscription_id, f.service_code, f.revision, f.assigned_at
FROM plan_file_assignments f
WHERE f.subscription_id IS NOT NULL AND f.revision IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM plan_file_assignments newer
      WHERE newer.subscription_id = f.subscription_id AND newer.revision > f.revision
        AND (newer.service_code = f.service_code OR
             (f.service_code = 'PROGRAM' AND newer.service_code <> 'PROGRAM')));

-- Keep revision as the latest publication number even when delivery is incomplete.
-- Append the delivered column without changing existing view column types/order.
CREATE OR REPLACE VIEW subscription_program_status AS
SELECT progress.*,
       CASE WHEN progress.revision IS NULL THEN false
            WHEN progress.required_services IS NULL THEN EXISTS (
                SELECT 1 FROM subscription_current_program_files f
                 WHERE f.subscription_id = progress.subscription_id AND f.service_code = 'PROGRAM')
            ELSE NOT EXISTS (
                SELECT 1 FROM plan_include_catalog c
                 WHERE c.requires_program_file
                   AND position(',' || c.code || ',' in ',' || progress.required_services || ',') > 0
                   AND NOT EXISTS (SELECT 1 FROM subscription_current_program_files f
                       WHERE f.subscription_id = progress.subscription_id AND f.service_code = c.code))
       END AS delivered
FROM (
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
          FROM subscription_current_program_files f WHERE f.subscription_id = s.id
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
)
) progress;

CREATE OR REPLACE VIEW subscription_program_files AS
SELECT s.id AS subscription_id, s.coach_id, f.file_id,
       u.original_filename, u.content_type, u.size_bytes, u.finished_at AS uploaded_at,
       f.revision, f.assigned_at,
       CASE WHEN u.state = 'DELETING' THEN 'DELETING'
            WHEN f.revision IS NULL THEN 'DRAFT'
            WHEN EXISTS (SELECT 1 FROM subscription_current_program_files current_file
                         WHERE current_file.file_id = f.file_id) THEN 'CURRENT'
            ELSE 'SUPERSEDED' END AS file_status,
       f.service_code
FROM plan_subscriptions s
JOIN plan_file_assignments f ON (f.subscription_id = s.id OR
    (f.subscription_id IS NULL AND f.upload_subscription_id = s.id))
LEFT JOIN subscription_program_uploads u ON u.file_id = f.file_id AND u.subscription_id = s.id AND u.coach_id = s.coach_id
WHERE (f.subscription_id IS NOT NULL AND f.upload_subscription_id IS NULL)
   OR u.state IN ('READY','DELETING');
