-- A successful completion belongs to exactly one issuance. Store the immutable
-- result on the invitation itself, with digests instead of the request or proof.
ALTER TABLE athlete_invitations ADD COLUMN accepted_user_id BIGINT REFERENCES users(id);
ALTER TABLE athlete_invitations ADD COLUMN accepted_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE athlete_invitations ADD COLUMN acceptance_method VARCHAR(24);
ALTER TABLE athlete_invitations ADD COLUMN account_created BOOLEAN;
ALTER TABLE athlete_invitations ADD COLUMN completion_hash VARCHAR(64) UNIQUE;
ALTER TABLE athlete_invitations ADD COLUMN request_hash VARCHAR(64);
ALTER TABLE athlete_invitations ADD CONSTRAINT athlete_invitation_acceptance_check CHECK (
        (status = 'ACCEPTED' AND accepted_user_id IS NOT NULL AND accepted_at IS NOT NULL
            AND acceptance_method IS NOT NULL AND acceptance_method = 'DIRECT_OTP'
            AND account_created IS NOT NULL AND completion_hash IS NOT NULL AND request_hash IS NOT NULL)
        OR (status <> 'ACCEPTED' AND accepted_user_id IS NULL AND accepted_at IS NULL
            AND acceptance_method IS NULL AND account_created IS NULL
            AND completion_hash IS NULL AND request_hash IS NULL)
    );

ALTER TABLE coach_athletes DROP CONSTRAINT coach_athletes_link_method_check;
ALTER TABLE coach_athletes ADD CONSTRAINT coach_athletes_link_method_check
    CHECK (link_method IN ('EXISTING_ACCOUNT', 'PURCHASE', 'DIRECT_OTP'));
