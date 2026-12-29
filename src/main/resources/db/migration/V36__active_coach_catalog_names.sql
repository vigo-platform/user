-- Deleted personal items retain their IDs for historical references. Their names
-- may be reused by creating a new item; never reactivate an archived row.
DROP INDEX exercise_catalog_coach_name_key;
CREATE UNIQUE INDEX exercise_catalog_coach_name_key
    ON exercise_catalog (coach_id, lower(name)) WHERE scope = 'COACH' AND is_active;
DROP INDEX food_catalog_coach_name_key;
CREATE UNIQUE INDEX food_catalog_coach_name_key
    ON food_catalog (coach_id, lower(name_fa)) WHERE scope = 'COACH' AND is_active;
DROP INDEX supplement_catalog_coach_name_key;
CREATE UNIQUE INDEX supplement_catalog_coach_name_key
    ON supplement_catalog (coach_id, lower(name_fa)) WHERE scope = 'COACH' AND is_active;
