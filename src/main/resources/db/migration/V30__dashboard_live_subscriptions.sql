-- Scope live-term scans by owner and end time. Time itself cannot be an index predicate.
-- Existing roster, coach history and (subscription_id, revision, service_code)
-- indexes support the other dashboard lookups.
CREATE INDEX subscriptions_coach_active_end_idx
    ON plan_subscriptions (coach_id, ends_at) INCLUDE (id, starts_at)
    WHERE status = 'ACTIVE';

CREATE INDEX subscriptions_athlete_active_end_idx
    ON plan_subscriptions (athlete_id, ends_at) INCLUDE (id, starts_at)
    WHERE status = 'ACTIVE' AND athlete_id IS NOT NULL;
