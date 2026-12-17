-- Provisional version. Recheck the target branch and Flyway history before applying.
-- Capture only server-owned catalogue codes. Legacy purchases have no trusted snapshot.
CREATE TABLE plan_purchase_assessment_scopes (
    purchase_id bigint PRIMARY KEY REFERENCES plan_purchases(id) ON DELETE CASCADE,
    form_version integer NOT NULL CHECK (form_version > 0),
    services jsonb NOT NULL CHECK (jsonb_typeof(services) = 'array'),
    features jsonb NOT NULL CHECK (jsonb_typeof(features) = 'array')
);

-- Only the current revision is stored. A non-null submitted_at means the user
-- explicitly agreed to share this revision with this subscription's coach.
CREATE TABLE subscription_assessments (
    subscription_id bigint PRIMARY KEY REFERENCES plan_subscriptions(id) ON DELETE CASCADE,
    revision integer NOT NULL CHECK (revision > 0),
    answers jsonb NOT NULL CHECK (jsonb_typeof(answers) = 'object'),
    submitted_at timestamptz,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
REVOKE ALL ON TABLE plan_purchase_assessment_scopes, subscription_assessments FROM PUBLIC;
