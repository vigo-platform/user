-- ends_at remains the effective access deadline. Preserve the original deadline
-- only for early endings; existing subscriptions retain their scheduled deadline.
ALTER TABLE plan_subscriptions
    ADD COLUMN scheduled_ends_at timestamp with time zone;

ALTER TABLE plan_subscriptions
    ADD CONSTRAINT subscription_early_end_valid CHECK (
        scheduled_ends_at IS NULL OR (
            starts_at IS NOT NULL AND ends_at IS NOT NULL
            AND starts_at <= ends_at AND ends_at < scheduled_ends_at
            AND (status = 'EXPIRED' OR (status = 'CANCELLED' AND deleted_at IS NOT NULL))
        )
    );
