-- Existing User events keep their original topic, key, payload and relay behavior.
ALTER TABLE outbox ADD COLUMN topic TEXT NOT NULL DEFAULT 'user.events';
ALTER TABLE outbox ADD COLUMN notification_signature VARCHAR(64);
ALTER TABLE outbox ADD CONSTRAINT outbox_topic_signature CHECK (
    (topic = 'user.events' AND notification_signature IS NULL)
    OR (topic = 'notification.commands.v2' AND notification_signature IS NOT NULL
        AND char_length(notification_signature) = 64 AND aggregate_id = CAST(event_id AS TEXT)
        AND aggregate_version = 1)
);
