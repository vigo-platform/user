-- A published service has one row per revision across the two sources (V29/V32).
-- Rank the ledger once instead of joining it to itself to look for newer rows.
-- Both windows partition by subscription, so a subscription filter can be pushed
-- below the windows. A newer generic file does not invalidate typed deliveries.
CREATE OR REPLACE VIEW subscription_current_program_deliveries AS
SELECT subscription_id, revision, service_code, source, published_at
FROM (
    SELECT d.*,
           max(revision) OVER (PARTITION BY subscription_id, service_code) AS service_revision,
           max(revision) OVER (PARTITION BY subscription_id) AS latest_revision
    FROM subscription_program_deliveries d
) ranked
WHERE revision = service_revision
  AND (service_code <> 'PROGRAM' OR revision = latest_revision);

-- Aggregate only the requested subscription's rows. Keep delivery and scope as
-- arrays until the final projection so completeness needs no further ledger or
-- catalog lookups. The existing CSV columns are part of the read contract.
CREATE OR REPLACE VIEW subscription_program_status AS
SELECT s.id AS subscription_id, (pub.latest).revision AS revision, (pub.latest).published_at AS assigned_at,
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
       array_to_string(req.codes, ',') AS required_services,
       (SELECT string_agg(DISTINCT f.service_code, ',' ORDER BY f.service_code)
          FROM plan_file_assignments f JOIN subscription_program_uploads u ON u.file_id = f.file_id
          WHERE f.upload_subscription_id = s.id AND f.subscription_id IS NULL AND u.state = 'READY'
       ) AS draft_services,
       array_to_string(pub.codes, ',') AS published_services,
       COALESCE(pub.codes @> COALESCE(req.codes, ARRAY['PROGRAM']), false) AS delivered,
       (pub.latest).source AS program_source
FROM plan_subscriptions s
LEFT JOIN plan_purchases p ON p.subscription_id = s.id
LEFT JOIN plan_purchase_assessment_scopes scope ON
    (scope.purchase_id = p.id AND s.roster_athlete_id IS NULL
     AND p.order_id = s.order_id AND p.athlete_id = s.athlete_id
     AND p.coach_id = s.coach_id AND p.plan_id = s.plan_id)
    OR (scope.subscription_id = s.id AND s.roster_athlete_id IS NOT NULL)
LEFT JOIN subscription_assessments a ON a.subscription_id = s.id
CROSS JOIN LATERAL (
    SELECT array_agg(c.code::text ORDER BY c.display_order, c.id) AS codes
    FROM plan_include_catalog c
    WHERE c.requires_program_file AND
          (CASE WHEN scope.form_version = 1 THEN jsonb_exists(scope.services, c.code::text)
                ELSE EXISTS (SELECT 1 FROM coach_plan_includes i
                             WHERE i.plan_id = s.plan_id AND i.include_id = c.id) END)
) req
CROSS JOIN LATERAL (
    -- The highest revision is always current for at least one service.
    -- Take all metadata from that same row, even if publication dates tie.
    SELECT array_agg(d.service_code::text ORDER BY d.service_code) AS codes,
           (array_agg(d ORDER BY d.revision DESC, d.service_code))[1] AS latest
    FROM subscription_current_program_deliveries d
    WHERE d.subscription_id = s.id
) pub;
