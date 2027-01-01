-- A coach assignment is an accounting event, not evidence that cash was received.
-- Read it from the original subscription instead of creating a second ledger row.
-- This includes historical assignments and preserves their identity across edits,
-- account linking, cancellations, expiry and soft deletion.
CREATE INDEX plan_subscriptions_coach_finance_idx
    ON plan_subscriptions(coach_id, created_at DESC, id DESC)
    WHERE roster_athlete_id IS NOT NULL AND quote_currency = 'IRR' AND quote_amount IS NOT NULL;

CREATE VIEW coach_finance_records AS
SELECT p.*, CASE WHEN p.source = 'MANUAL' THEN 'MANUAL_ENTRY' END AS manual_type,
       NULL::bigint AS subscription_id
FROM coach_finance_payments p
UNION ALL
SELECT s.coach_id, s.id, 'MANUAL', a.id, a.user_id,
       coalesce(u.display_name, nullif(trim(concat(a.first_name, ' ', a.last_name)), '')),
       s.quote_amount, s.quote_currency, 'ASSIGNMENT', s.created_at, 'ASSIGNED',
       s.created_at, s.coach_note, NULL::timestamptz, NULL::varchar,
       NULL::text, s.plan_id, s.quote_title, NULL::text,
       'PLAN_ASSIGNMENT', s.id
FROM plan_subscriptions s
JOIN coach_athletes a ON a.id = s.roster_athlete_id AND a.coach_id = s.coach_id
LEFT JOIN users u ON u.id = a.user_id
WHERE s.roster_athlete_id IS NOT NULL AND s.quote_currency = 'IRR'
    AND s.quote_amount IS NOT NULL;
