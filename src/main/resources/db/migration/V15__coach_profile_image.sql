-- The profile image lives in Storage; User keeps only the file reference.
-- PUBLIC visibility is required before this value is set, so the card can show it.
ALTER TABLE coach_profiles ADD COLUMN profile_image_file_id UUID;
