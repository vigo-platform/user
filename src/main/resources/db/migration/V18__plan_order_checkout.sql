ALTER TABLE plan_subscriptions
    ADD COLUMN purchase_key UUID,
    ADD COLUMN quote_title VARCHAR(100),
    ADD COLUMN quote_amount BIGINT,
    ADD COLUMN quote_currency VARCHAR(3),
    ADD COLUMN quote_duration_days INTEGER,
    ADD COLUMN order_version BIGINT,
    ADD COLUMN order_state VARCHAR(20),
    ADD COLUMN checkout_expires_at TIMESTAMPTZ,
    ADD COLUMN closed_reason VARCHAR(20),
    ADD COLUMN order_check_after TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ADD CONSTRAINT plan_subscription_quote_check CHECK (
        (purchase_key IS NULL AND quote_title IS NULL AND quote_amount IS NULL
            AND quote_currency IS NULL AND quote_duration_days IS NULL)
        OR (purchase_key IS NOT NULL AND quote_title IS NOT NULL AND length(btrim(quote_title)) > 0
            AND quote_amount IS NOT NULL AND quote_amount >= 0
            AND quote_currency IS NOT NULL AND quote_currency ~ '^[A-Z]{3}$'
            AND quote_duration_days IS NOT NULL AND quote_duration_days > 0)
    ),
    ADD CONSTRAINT plan_subscription_order_version_check CHECK (
        (order_version IS NULL AND order_state IS NULL)
        OR (purchase_key IS NOT NULL AND order_id IS NOT NULL AND order_version IS NOT NULL
            AND order_version > 0 AND order_state IS NOT NULL
            AND order_state IN ('PROCESSING', 'CHECKOUT_REQUIRED', 'SETTLED', 'CLOSED_UNPAID'))
    ),
    ADD CONSTRAINT plan_subscription_order_details_check CHECK (
        (checkout_expires_at IS NOT NULL) = COALESCE(order_state = 'CHECKOUT_REQUIRED', FALSE)
        AND (closed_reason IS NOT NULL) = COALESCE(order_state = 'CLOSED_UNPAID', FALSE)
    );

CREATE UNIQUE INDEX plan_subscriptions_purchase_key_idx
    ON plan_subscriptions (athlete_id, purchase_key) WHERE purchase_key IS NOT NULL;
CREATE INDEX plan_subscriptions_athlete_plan_idx
    ON plan_subscriptions (athlete_id, plan_id);
CREATE INDEX plan_subscriptions_order_check_idx
    ON plan_subscriptions (order_check_after, id)
    WHERE purchase_key IS NOT NULL AND status = 'PENDING_PAYMENT';
