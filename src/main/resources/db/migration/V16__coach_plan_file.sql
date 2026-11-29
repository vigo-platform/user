-- A plan may have one private program document attached (workout/nutrition file).
-- The bytes live in Storage; User stores only the reference.
ALTER TABLE coach_plans ADD COLUMN file_id UUID;

CREATE INDEX coach_plans_file ON coach_plans (file_id) WHERE file_id IS NOT NULL;
