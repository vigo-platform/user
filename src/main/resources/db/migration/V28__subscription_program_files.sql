-- Keep upload attempts (including unknown RPC outcomes) separate from the durable UUID
-- reservation. A published revision never becomes an unassigned file again.
ALTER TABLE subscription_program_uploads
    ADD COLUMN original_filename VARCHAR(255),
    ADD COLUMN content_type VARCHAR(255),
    DROP CONSTRAINT subscription_program_uploads_state_check,
    ADD CONSTRAINT subscription_program_uploads_state_check CHECK (
        (state = 'OPEN' AND finished_at IS NULL)
        OR (state = 'REJECTED' AND file_id IS NULL AND finished_at IS NOT NULL)
        OR (state IN ('READY','QUARANTINED','DELETING','DELETED') AND file_id IS NOT NULL AND finished_at IS NOT NULL)
    );

CREATE INDEX plan_file_assignments_origin_idx ON plan_file_assignments (upload_subscription_id)
    WHERE upload_subscription_id IS NOT NULL;

-- The purchase, not the athlete's roster source, determines whether an assessment
-- is mandatory. Never project answers, draft activity or any other athlete's form.
CREATE VIEW subscription_program_status AS
SELECT s.id AS subscription_id, latest.revision, latest.assigned_at,
       CASE
         WHEN p.id IS NULL AND s.order_id IS NULL THEN 'NOT_REQUIRED'
         WHEN scope.purchase_id IS NULL OR scope.form_version <> 1
              OR jsonb_array_length(scope.services) = 0 THEN 'SCOPE_UNAVAILABLE'
         WHEN a.submitted_at IS NULL THEN 'REQUIRED'
         ELSE 'SUBMITTED'
       END AS assessment_status
FROM plan_subscriptions s
LEFT JOIN plan_purchases p ON p.subscription_id = s.id
LEFT JOIN plan_purchase_assessment_scopes scope ON scope.purchase_id = p.id
    AND p.order_id = s.order_id AND p.athlete_id = s.athlete_id
    AND p.coach_id = s.coach_id AND p.plan_id = s.plan_id
LEFT JOIN subscription_assessments a ON a.subscription_id = s.id
LEFT JOIN plan_file_assignments latest ON latest.subscription_id = s.id AND latest.revision = (
    SELECT max(v.revision) FROM plan_file_assignments v WHERE v.subscription_id = s.id
);

-- One file listing for drafts, current deliveries and historical revisions,
-- including pre-V20 deliveries that do not have an upload record.
CREATE VIEW subscription_program_files AS
SELECT s.id AS subscription_id, s.coach_id, f.file_id,
       u.original_filename, u.content_type, u.size_bytes, u.finished_at AS uploaded_at,
       f.revision, f.assigned_at,
       CASE WHEN u.state = 'DELETING' THEN 'DELETING'
            WHEN f.revision IS NULL THEN 'DRAFT'
            WHEN f.revision = st.revision THEN 'CURRENT'
            ELSE 'SUPERSEDED' END AS file_status
FROM plan_subscriptions s
JOIN subscription_program_status st ON st.subscription_id = s.id
JOIN plan_file_assignments f ON (f.subscription_id = s.id OR
    (f.subscription_id IS NULL AND f.upload_subscription_id = s.id))
LEFT JOIN subscription_program_uploads u ON u.file_id = f.file_id AND u.subscription_id = s.id AND u.coach_id = s.coach_id
WHERE (f.subscription_id IS NOT NULL AND f.upload_subscription_id IS NULL)
   OR u.state IN ('READY','DELETING');
