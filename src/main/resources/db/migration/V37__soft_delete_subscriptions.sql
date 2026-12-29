-- Keep the original subscription, payment, assessment, files and revision ledger.
-- A tombstone is distinct from ordinary cancellation (which remains in history).
ALTER TABLE plan_subscriptions
    ADD COLUMN deleted_at timestamptz,
    ADD CONSTRAINT subscription_deleted_is_cancelled
        CHECK (deleted_at IS NULL OR status = 'CANCELLED');
