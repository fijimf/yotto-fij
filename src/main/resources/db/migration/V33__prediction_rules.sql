-- User-authored prediction rule sets (docs/RULE_LANGUAGE_SPEC.md). The definition
-- is one normalized JSON document, always read and written whole; definition_hash
-- is the SHA-256 of that normalized form (equal rule sets hash equal).
CREATE TABLE prediction_rules (
    id              BIGSERIAL PRIMARY KEY,
    user_id         BIGINT       NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name            VARCHAR(60)  NOT NULL,
    definition      JSONB        NOT NULL,
    definition_hash VARCHAR(64)  NOT NULL,
    created_at      TIMESTAMP    NOT NULL DEFAULT now(),
    updated_at      TIMESTAMP    NOT NULL DEFAULT now()
);

CREATE INDEX idx_prediction_rules_user ON prediction_rules (user_id, updated_at DESC);
