-- Keep the whole-draft optimistic lock, but track the last content change
-- of each publishable section independently. NULL means no publishable content.
ALTER TABLE subscription_program_drafts
    ADD COLUMN workout_changed_version INTEGER CHECK (workout_changed_version BETWEEN 1 AND draft_version);
ALTER TABLE subscription_program_drafts
    ADD COLUMN nutrition_changed_version INTEGER CHECK (nutrition_changed_version BETWEEN 1 AND draft_version);
ALTER TABLE subscription_program_drafts
    ADD COLUMN supplement_changed_version INTEGER CHECK (supplement_changed_version BETWEEN 1 AND draft_version);

-- Older releases tracked only the global draft version. Preserve that conservative
-- baseline for existing nonempty sections without changing drafts or publications.
UPDATE subscription_program_drafts d
SET workout_changed_version = CASE WHEN EXISTS (
        SELECT 1 FROM program_draft_days dd
        JOIN program_draft_exercises ex ON ex.day_id = dd.id
        WHERE dd.subscription_id = d.subscription_id AND dd.kind = 'WORKOUT'
    ) THEN d.draft_version END,
    nutrition_changed_version = CASE WHEN EXISTS (
        SELECT 1 FROM program_draft_days dd
        JOIN program_draft_meals m ON m.day_id = dd.id
        JOIN program_draft_meal_items i ON i.meal_id = m.id
        WHERE dd.subscription_id = d.subscription_id AND dd.kind = 'NUTRITION'
    ) THEN d.draft_version END,
    supplement_changed_version = CASE WHEN EXISTS (
        SELECT 1 FROM program_draft_supplements s WHERE s.subscription_id = d.subscription_id
    ) THEN d.draft_version END;
