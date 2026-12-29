-- Existing subscriptions/orders remain usable; no fabricated measurements/backfill.
ALTER TABLE plan_purchases
    ADD COLUMN basic_age_years integer,
    ADD COLUMN basic_height_cm numeric(5,2),
    ADD COLUMN basic_weight_kg numeric(5,2),
    ADD CONSTRAINT purchase_basic_info_valid CHECK (
        (basic_age_years IS NULL AND basic_height_cm IS NULL AND basic_weight_kg IS NULL)
        OR (basic_age_years IS NOT NULL AND basic_height_cm IS NOT NULL AND basic_weight_kg IS NOT NULL
            AND basic_age_years BETWEEN 1 AND 120 AND basic_height_cm BETWEEN 30 AND 300
            AND basic_weight_kg BETWEEN 1 AND 700));

ALTER TABLE plan_subscriptions
    ADD COLUMN basic_info_required boolean NOT NULL DEFAULT false,
    ADD COLUMN basic_age_years integer,
    ADD COLUMN basic_height_cm numeric(5,2),
    ADD COLUMN basic_weight_kg numeric(5,2),
    ADD CONSTRAINT subscription_basic_info_valid CHECK (
        (basic_age_years IS NULL AND basic_height_cm IS NULL AND basic_weight_kg IS NULL)
        OR (basic_age_years IS NOT NULL AND basic_height_cm IS NOT NULL AND basic_weight_kg IS NOT NULL
            AND basic_age_years BETWEEN 1 AND 120 AND basic_height_cm BETWEEN 30 AND 300
            AND basic_weight_kg BETWEEN 1 AND 700)),
    ADD CONSTRAINT subscription_basic_info_on_creation CHECK (
        NOT basic_info_required OR basic_age_years IS NOT NULL
        OR (roster_athlete_id IS NOT NULL AND assessment_required));
