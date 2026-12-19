-- Existing invitations keep their email-bound HMAC and remain usable until expiry.
-- New codes are independently searchable and unique across all invitation rows.
ALTER TABLE athlete_invitations ADD COLUMN code_lookup_hmac VARCHAR(64);
CREATE UNIQUE INDEX athlete_invitation_code_lookup ON athlete_invitations (code_lookup_hmac);
CREATE INDEX athlete_invitation_legacy_lookup ON athlete_invitations (code_lookup_hmac, status, expires_at);
