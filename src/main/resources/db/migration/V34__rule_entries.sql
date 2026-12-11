-- "Can You Beat Chalk?" leaderboard entries: one rule set per user per season.
-- The definition is a COPY taken when the user enters (not a reference to
-- prediction_rules), so later edits to a saved rule set never change an entry,
-- and the entry is immutable once the tournament tips off (enforced in the
-- service by comparing the clock to the season's first NCAA tournament game).
CREATE TABLE rule_entries (
    id              BIGSERIAL PRIMARY KEY,
    user_id         BIGINT       NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    season_year     INT          NOT NULL,
    name            VARCHAR(60)  NOT NULL,
    definition      JSONB        NOT NULL,
    definition_hash VARCHAR(64)  NOT NULL,
    entered_at      TIMESTAMP    NOT NULL DEFAULT now(),
    updated_at      TIMESTAMP    NOT NULL DEFAULT now(),
    CONSTRAINT uq_rule_entry_user_season UNIQUE (user_id, season_year)
);

CREATE INDEX idx_rule_entries_season ON rule_entries (season_year);
