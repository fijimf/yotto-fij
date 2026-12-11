# Prediction Rule Language — Specification

Status: **APPROVED — built as "Can You Beat Chalk?"; the pool idea is retired (see §17)** · Owner: web/pools · Last updated: 2026-12-04

> **Implementation (2026-12-04):** the language lives in `com.yotto.basketball.rules`
> and is exercised by the rule builder at `/rules/builder` — see §16 for what was
> built and the few places it refines this text.
>
> Scope of this document: the *language* only — what a rule set is, how it is
> stored, validated, evaluated and rendered. Pools, entries, scoring, the builder
> UI and backtesting get their own spec and only appear here where they constrain
> the language. Assumptions I made without an explicit answer are collected in
> §15; everything else reflects decisions from the design conversation.

## 1. Goals and non-goals

A **rule set** is an ordered list of if-then rules written by a user. Given two
teams, the first rule that *fires* names the winner; if none fires, a fallback
chain does. It is a decision list, not a formula.

Goals:

- **Legible.** A rule set reads as a short story a fan can argue with.
- **Symmetric.** The pick never depends on which team is listed first or "home".
- **Total and deterministic.** Every matchup gets exactly one winner, and the
  same inputs always give the same winner — including "random" picks.
- **Safe.** User input is data. Nothing a user writes is parsed as code, SQL or
  an expression; there is no arithmetic, no loops, no user-defined names.
- **Explainable.** Every decision carries a trace: which rule fired and why the
  earlier ones did not.

Non-goals (v1): arithmetic expressions or weighted sums; probabilities or
margins as output; rules that reference specific teams or conferences;
player-level or in-game data; a typed-text editor (text is a rendering, §12).

## 2. Concepts

| Term | Meaning |
|---|---|
| **Matchup** | An unordered pair of teams, plus optional seeds and round. |
| **Input** | A named per-team number: a stat, a power rating, or `seed` (§5). |
| **Stat frame** | The frozen table of input values, one per team per input, plus the league mean and standard deviation of each input, taken at the freeze date (Selection Sunday for pools). Rules only ever see a stat frame, never live data. |
| **Role** | A way to name one of the two teams without saying "home": `BETTER_SEED`, `WORSE_SEED`, `FAVORITE`, `UNDERDOG`, and — inside a rule that has a comparison — `LEADER` and `TRAILER` (§6). |
| **Guard** | An optional precondition on the matchup itself: which seeds, which round (§7). |
| **Comparison** | A test that one team leads the other in one input by more than a threshold (§8). |
| **Rule** | Optional guard + optional comparison + a pick. |
| **Fallback** | An ordered chain of always-available pickers ending in a coin flip (§10). |

## 3. Document format

A rule set is one JSON document stored in a `jsonb` column and mapped to Java
records. It is always read and written whole.

```json
{
  "schemaVersion": 1,
  "rules": [
    { "id": "r1",
      "compare": { "stat": "wp", "by": 10, "unit": "PERCENT" } },

    { "id": "r2",
      "label": "12-over-5 special",
      "guard": { "seedMatchup": [5, 12], "rounds": ["ROUND_OF_64"] },
      "compare": { "stat": "efg_pct", "by": 0.02, "unit": "ABSOLUTE",
                   "leaderMustBe": "WORSE_SEED" },
      "pick": "LEADER" },

    { "id": "r3",
      "compare": { "stat": "scoring_margin", "by": 0.5, "unit": "STD_DEV" } },

    { "id": "r4",
      "guard": { "rounds": ["FINAL_FOUR", "CHAMPIONSHIP"] },
      "pick": "FAVORITE" }
  ],
  "fallback": ["BETTER_SEED", "COIN_FLIP"]
}
```

### 3.1 Field reference

**Rule set**

| Field | Type | Required | Notes |
|---|---|---|---|
| `schemaVersion` | int | yes | `1`. Unknown versions are rejected (§13). |
| `rules` | array of Rule | yes | 0–10 entries, evaluated in array order. Empty is legal: the set is then pure fallback (e.g. "always chalk"). |
| `fallback` | array of FallbackStep | yes | 1–4 entries, last must be `COIN_FLIP` (§10). |

**Rule**

| Field | Type | Required | Notes |
|---|---|---|---|
| `id` | string | yes | `^[a-z0-9]{1,8}$`, unique within the set. Stable across edits and reordering — picks and per-rule statistics key on it. Assigned by the builder, never typed. |
| `label` | string | no | ≤ 60 chars, plain text, user-supplied. Display only; always HTML-escaped. |
| `guard` | Guard | no* | §7. |
| `compare` | Comparison | no* | §8. |
| `pick` | Pick | see §9 | Defaults to `LEADER` when `compare` is present. Required when it is not. |

\* At least one of `guard` / `compare` must be present. A rule with neither
would fire on every matchup and make everything after it dead code; that job
belongs to `fallback`.

**Guard** (all present fields must hold — logical AND)

| Field | Type | Notes |
|---|---|---|
| `seedMatchup` | `[int, int]` | Each 1–16, must differ. Unordered: `[12, 5]` normalizes to `[5, 12]`. |
| `seedGap` | `{ "min": int, "max": int }` | Either bound optional, 0–15, `min ≤ max`. Gap = worse seed number − better seed number. |
| `rounds` | array of Round | 1–7 distinct values of §7.3. Holds if the matchup's round is in the list. |

**Comparison**

| Field | Type | Required | Notes |
|---|---|---|---|
| `stat` | string | yes | An input name from §5. |
| `by` | number | yes | Threshold, finite, `≥ 0`, upper bound per unit (§8.4). |
| `unit` | `PERCENT` \| `ABSOLUTE` \| `STD_DEV` | yes | Must be allowed for that input (§5). |
| `prefer` | `HIGHER` \| `LOWER` | no | Which direction counts as leading. Defaults to the input's catalog polarity. |
| `leaderMustBe` | Role | no | One of `BETTER_SEED`, `WORSE_SEED`, `FAVORITE`, `UNDERDOG`. Restricts the comparison to fire only when that team is the leader. |

## 4. Evaluation model

```
decide(ruleSet, matchup, statFrame, coinContext) -> Decision

for rule in ruleSet.rules, in order:
    1. bind roles for this matchup                        (§6)
    2. if rule.guard exists and does not hold  -> SKIPPED_GUARD, next rule
    3. if rule.compare exists:
         evaluate it                                      (§8)
         if input missing                      -> SKIPPED_MISSING, next rule
         if no team leads by more than `by`    -> NO_FIRE, next rule
         bind LEADER / TRAILER
    4. resolve rule.pick to a team                        (§9)
         if the role is unbound                -> SKIPPED_UNBOUND, next rule
    5. FIRED -> return that team
no rule fired:
    walk ruleSet.fallback in order, first step that resolves wins (§10)
```

Properties the evaluator must guarantee, each backed by a test (§14):

- **P1 Totality.** `decide` returns a winner for every valid rule set and every
  matchup, even with an empty stat frame. `COIN_FLIP` always resolves.
- **P2 Symmetry.** `decide(rs, (A,B), …) == decide(rs, (B,A), …)`. Nothing in
  the language can observe listing order or home/away.
- **P3 Determinism.** Same arguments, same result, on any JVM, forever.
- **P4 Purity.** No I/O, no clock, no RNG state. All data arrives in the stat
  frame; all randomness derives from `coinContext` (§10.2).
- **P5 Never throws on data.** Missing, null, NaN or infinite inputs skip the
  rule; they never raise.

Explicitly **not** guaranteed: transitivity. A rule set may say A beats B, B
beats C and C beats A. Filling a bracket only needs pairwise decisions, so this
is harmless, but nothing may assume a rule set induces a ranking of teams.

## 5. Inputs

An input is a named per-team number with metadata. The catalog below is the
whole vocabulary; rules cannot define new inputs.

### 5.1 Input metadata

| Property | Meaning |
|---|---|
| `name` | The key stored in `compare.stat`. Flat namespace, lowercase snake case. |
| `higherIsBetter` | Catalog polarity; the default for `prefer`. |
| `neutral` | Style stats with no real "better" (pace, three-point attempt rate). Polarity still exists as a default, but the builder always shows the direction explicitly. |
| `ratioScale` | True when the value is strictly non-negative with a meaningful zero, so "10% more" is a sensible statement. Gates the `PERCENT` unit. |
| `displayScale` | Multiplier from stored value to displayed value (e.g. 100 for stats stored as fractions and shown as percentages). Thresholds are **stored in stored units**; the builder converts. |
| `absStep`, `absDefault` | UI hints for the `ABSOLUTE` threshold control. Not part of validation. |

### 5.2 Team statistics

Exactly the entries of `StatCatalog` (33 today). Values come from the long-format
stat snapshots. Adding a stat to the catalog makes it available to rules; no
language change.

| Category | Inputs | Units allowed |
|---|---|---|
| Results | `wp`, `owp`, `oowp` | all three |
| Scoring | `ppg`, `opp_ppg`↓, `margin_volatility`↓ | all three |
| Scoring | `scoring_margin` | ABSOLUTE, STD_DEV (can be negative) |
| Efficiency | `off_efficiency`, `def_efficiency`↓, `pace`° | all three |
| Four Factors | `efg_pct`, `opp_efg_pct`↓, `tov_rate`↓, `opp_tov_rate`, `orb_pct`, `drb_pct`, `ft_rate`, `opp_ft_rate`↓ | all three |
| Shooting | `ts_pct`, `fg_pct`, `fg3_pct`, `ft_pct`, `fg3_rate`° | all three |
| Rebounding | `trb_pct`, `rpg`, `orpg`, `drpg` | all three |
| Playmaking | `apg`, `ast_to_ratio`, `assisted_fg_pct` | all three |
| Defense | `stl_rate`, `blk_pct`, `pf_per_game`↓ | all three |

↓ lower is better · ° neutral

### 5.3 Power ratings

Values come from the power-rating snapshots at the freeze date.

| Input | Source | Polarity | Units allowed |
|---|---|---|---|
| `massey` | MASSEY rating | higher | ABSOLUTE, STD_DEV |
| `bradley_terry` | BRADLEY_TERRY | higher | ABSOLUTE, STD_DEV |
| `bradley_terry_w` | BRADLEY_TERRY_W | higher | ABSOLUTE, STD_DEV |
| `adj_off` | ADJ_OFF | higher | ABSOLUTE, STD_DEV |
| `adj_def` | ADJ_DEF (centered; higher = stronger defense) | higher | ABSOLUTE, STD_DEV |
| `adj_net` | `adj_off + adj_def`, computed when the frame is built | higher | ABSOLUTE, STD_DEV |
| `adj_tempo` | ADJ_TEMPO | neutral | ABSOLUTE, STD_DEV |
| `rpi` | RPI | higher | all three |

Ratings are centered or log-scaled, so `PERCENT` is not offered. Excluded on
purpose: `MASSEY_TOTALS` (a totals model, not a team-strength number) and every
ML model output — a rule that says "do what the site's model says" defeats the
point of the pool.

### 5.4 Seed

`seed` is usable as a comparison input: lower is better, `ABSOLUTE` only, unit
is seed lines. `{"stat":"seed","by":3,"unit":"ABSOLUTE"}` reads "a team is more
than three seed lines better". It is missing (§8.5) when the matchup has no
seeds.

### 5.5 The stat frame

Built once per season at the freeze date and persisted, so results can always
be recomputed and never drift when stats are recalculated later.

- Per (team, input): `value` (nullable).
- Per input: `mean` and `stddev` over **all Division I teams** with a value on
  the freeze date — not just the tournament field. This matches the z-scores
  shown elsewhere on the site.
- Mean and stddev are computed from the frame's own values when it is built
  (population σ over the teams with a value), for stats and ratings alike. For
  stats this reproduces the league-wide population rows already on the site.

## 6. Roles

Roles are bound per matchup before any rule runs.

| Role | Bound to | Unbound when |
|---|---|---|
| `BETTER_SEED` / `WORSE_SEED` | Lower / higher seed number | Seeds are absent or equal (First Four, most Final Fours, any non-tournament game) |
| `FAVORITE` / `UNDERDOG` | Higher / lower value of the **reference rating** in the stat frame | Either value is missing, or they are exactly equal |
| `LEADER` / `TRAILER` | Set by the rule's own comparison (§8) | The rule has no comparison (then using them is a validation error, not a runtime state) |

The reference rating for `FAVORITE` is a single site-wide choice recorded in the
stat frame (`massey` proposed, §15). It is not selectable per rule: "favorite"
should mean one thing to everyone in a pool.

**Unbound roles never guess.** A guard on seeds does not hold, a
`leaderMustBe` on an unbound role does not fire, a `pick` of an unbound role
skips the rule, and a fallback step on an unbound role passes to the next step.

## 7. Guards

A guard restricts *which matchups a rule applies to*. It looks only at seeds
and round — never at stats (stat-threshold guards are reserved, §13.3).

### 7.1 `seedMatchup`

Holds when the two seeds, as an unordered pair, equal the given pair. Does not
hold when seeds are absent. Pairs with equal seeds are not expressible; use
`seedGap: {"max": 0}` for "same seed".

### 7.2 `seedGap`

`gap = |seedA − seedB|`. Holds when `min ≤ gap ≤ max` (missing bound = open).
Does not hold when seeds are absent. `{"min": 8}` is "a big mismatch";
`{"max": 2}` is "a near pick-'em on the seed line".

### 7.3 `rounds`

`FIRST_FOUR`, `ROUND_OF_64`, `ROUND_OF_32`, `SWEET_16`, `ELITE_8`,
`FINAL_FOUR`, `CHAMPIONSHIP`. The evaluator receives the round as an enum; the
mapping from the scraped round text ("Sweet 16", "National Championship", …) is
the caller's job and lives with the bracket code. A matchup with no round (a
regular-season game, if rules are ever run on those) satisfies no `rounds`
guard.

When a rule set fills its own bracket, later-round matchups are hypothetical —
the round is the bracket slot's round and the seeds are the two advancing
teams' seeds.

## 8. Comparisons

A comparison asks: *does one team lead the other in this input by more than the
threshold?* If so that team is `LEADER`, the other `TRAILER`.

### 8.1 Who leads

Let `a`, `b` be the two teams' values and `dir` be `prefer` (or the catalog
polarity when absent).

- `dir = HIGHER`: the team with the larger value is the candidate leader.
- `dir = LOWER`: the team with the smaller value is.
- `a == b`: nobody leads; the comparison does not fire, even with `by = 0`.

Write `L` for the candidate leader's value and `T` for the other's.

### 8.2 Advantage, by unit

| Unit | Advantage | Reads as |
|---|---|---|
| `ABSOLUTE` | `|L − T|` in stored units | "leads by more than 2.5 points per game" |
| `STD_DEV` | `|L − T| / σ`, σ = the input's league stddev in the stat frame | "leads by more than half a standard deviation" |
| `PERCENT` | `100 × |L − T| / min(L, T)` | "is more than 10% better" |

The comparison **fires when `advantage > by`** — strictly greater, plain
`double` arithmetic, no epsilon. `by = 0` means "any lead at all".

Notes per unit:

- **ABSOLUTE.** Always defined. The unit is whatever the stat is measured in,
  which is why it is the least portable threshold: 2.0 is huge for `efg_pct`
  and nothing for `ppg`. The builder shows display units and a sensible step.
- **STD_DEV.** Identical to "difference of z-scores exceeds `by`". Defined for
  every input, comparable across inputs, and the recommended default in the
  builder. Not defined when σ is null or `≤ 0` (§8.5).
- **PERCENT.** Only for `ratioScale` inputs. The base is the *smaller* of the
  two values, so the statement is always "the bigger number exceeds the smaller
  by more than `by` percent" regardless of polarity:
  - `HIGHER`: `L > T × (1 + by/100)` — the author's original
    `WP_A > 1.1 × WP_B`.
  - `LOWER`: `T > L × (1 + by/100)` — "allows 10% fewer points" is expressed as
    the opponent allowing more than 10% *more*. The rendered text says it this
    way (§12) so there is no ambiguity.
  - `min(L, T) == 0` and the other value `> 0`: advantage is `+∞`, so the
    comparison fires for every finite `by` (a team with a win beats a winless
    team "by any percent").
  - A negative value on a `ratioScale` input is a data error: treated as
    missing.

### 8.3 `leaderMustBe`

After a leader is established and the threshold is met, if `leaderMustBe` is
present and the named role is unbound or is not the leader, the comparison does
not fire. This is how "the *underdog* shoots better" differs from "*someone*
shoots better".

### 8.4 Threshold bounds

| Unit | `by` range | Stored precision |
|---|---|---|
| `PERCENT` | 0 – 1000 | 2 decimals |
| `STD_DEV` | 0 – 10 | 2 decimals |
| `ABSOLUTE` | 0 – 1 000 000 | 6 significant digits |

Out-of-range, negative, NaN or infinite thresholds are validation errors.

### 8.5 Missing data

The comparison is `SKIPPED_MISSING` — the rule does not fire and evaluation
moves on — when either team's value is null/NaN/infinite, when the input is
absent from the frame, when `STD_DEV` is used and σ is null or `≤ 0`, or when
`stat` is `seed` and seeds are absent. Skipping is recorded in the trace and
surfaced in per-rule statistics, so an author can see a rule that never had
data.

## 9. Picks

| `pick` | Requires | Resolves to |
|---|---|---|
| `LEADER` | `compare` | The comparison's leader. Default when `compare` is present. |
| `TRAILER` | `compare` | The other team. For contrarian rules: "when a team leads pace by 1 SD, take the slower team". |
| `BETTER_SEED`, `WORSE_SEED`, `FAVORITE`, `UNDERDOG` | — | That role, if bound; otherwise the rule is `SKIPPED_UNBOUND`. |

A guard-only rule must name a non-comparison role:
`{"guard":{"seedMatchup":[1,16]}, "pick":"BETTER_SEED"}`.

A rule may combine all three parts, and the pick need not be the leader:
"in a 5-v-12 game, if the 5 seed leads turnover rate by 1 SD, take the 5" and
"…take the 12 anyway" are both expressible.

## 10. Fallback

Runs only when no rule fired. Steps are tried in order; the first that resolves
wins.

| Step | Resolves |
|---|---|
| `BETTER_SEED`, `WORSE_SEED`, `FAVORITE`, `UNDERDOG` | That role, if bound |
| `COIN_FLIP` | Always |

Constraints: 1–4 steps, no duplicates, `COIN_FLIP` required and last. The
builder's default is `["BETTER_SEED", "FAVORITE", "COIN_FLIP"]`: chalk, then
the rating when seeds are equal, then the coin. The author's original sketch
(`RANDOM`) is `["COIN_FLIP"]`.

### 10.1 Why the coin must be deterministic

Results are recomputed (after late score corrections, during backtests, when a
leaderboard is rebuilt). A real RNG would let a recompute change who won a
pool, and would let a user re-save until the coin fell their way.

### 10.2 Coin algorithm

```
lo, hi = the two team ids, ascending
digest = SHA-256( coinContext + "|" + lo + "|" + hi )   // UTF-8, decimal ids
winner = (digest[0] & 1) == 0 ? lo : hi
```

- Keyed on the *team pair*, not a game id, so it works for hypothetical
  later-round matchups in a rule set's own bracket and is symmetric by
  construction.
- `coinContext` is supplied by the caller and fixed for the life of the thing
  being scored: the pool-entry id for a live entry (two entrants with identical
  rule sets still flip independently), and `"backtest:" + ruleId + ":" + year`
  for backtests (stable across page loads).
- The same pair always flips the same way within one context, so a rule set's
  bracket picks and its accuracy-mode picks agree on any game both cover.

## 11. Decision trace

`decide` returns more than a winner:

```
Decision
  winnerTeamId
  source          RULE | FALLBACK
  ruleId          set when source = RULE
  fallbackStep    set when source = FALLBACK
  steps[]         one per rule visited, in order:
     ruleId, outcome (SKIPPED_GUARD | SKIPPED_MISSING | NO_FIRE |
                      SKIPPED_UNBOUND | FIRED),
     and for comparisons: leaderTeamId, L, T, advantage, threshold
```

The trace drives three things: the "why did my rule set pick this team?"
explanation on a game, the materialized `fired rule` column on stored picks,
and the per-rule statistics (applied / fired / correct, plus how often the
fallback and specifically the coin decided). A rule set whose results are
mostly coin flips should be visibly flagged as such.

## 12. Canonical text rendering

Every rule set has exactly one text form, generated from the JSON. It is for
display, sharing and diffs. **There is no parser in v1** — text is output only —
but the grammar is specified so that one can be added without redesign.

```
1: IF LEAD(wp) > 10% THEN LEADER
2: IF SEEDS(5,12) AND ROUND(ROUND_OF_64) AND WORSE_SEED LEAD(efg_pct) > 0.02 THEN LEADER   # 12-over-5 special
3: IF LEAD(scoring_margin) > 0.5 SD THEN LEADER
4: IF ROUND(FINAL_FOUR, CHAMPIONSHIP) THEN FAVORITE
ELSE BETTER_SEED, COIN_FLIP
```

```ebnf
ruleset    = { rule NL } fallback ;
rule       = INT ":" "IF" condition { "AND" condition } "THEN" pick [ "#" label ] ;
condition  = seeds | gap | round | lead ;
seeds      = "SEEDS(" INT "," INT ")" ;
gap        = "SEED_GAP(" [ INT ] ".." [ INT ] ")" ;
round      = "ROUND(" ROUND { "," ROUND } ")" ;
lead       = [ ROLE ] ( "LEAD" | "LEAD_HIGH" | "LEAD_LOW" ) "(" NAME ")" ">" NUMBER unit ;
unit       = "%" | "SD" | (* empty = ABSOLUTE *) ;
pick       = "LEADER" | "TRAILER" | ROLE ;
fallback   = "ELSE" step { "," step } ;
step       = ROLE | "COIN_FLIP" ;
ROLE       = "BETTER_SEED" | "WORSE_SEED" | "FAVORITE" | "UNDERDOG" ;
```

Rendering rules: guard conditions first in the order seeds, gap, round, then
the comparison; `LEAD` when `prefer` is absent, `LEAD_HIGH` / `LEAD_LOW` when it
is set; numbers in stored units with trailing zeros trimmed; rule numbers are
positions, not ids.

Alongside the canonical form the UI shows a **plain-English form** built from
catalog titles and display units ("If one team's Win Percentage is more than
10% higher, pick that team."). The English form is presentation and may change
freely; the canonical form is covered by golden tests.

## 13. Validation, normalization, versioning

### 13.1 Validation

Runs on every save and again when an entry is locked. All errors are collected
and returned together, each with a code and a JSON path, so the builder can
mark the offending control.

| Code | Condition |
|---|---|
| `MALFORMED_JSON` | Not JSON, not an object, or a field of the wrong JSON type |
| `UNSUPPORTED_VERSION` | `schemaVersion` is not a known version |
| `UNKNOWN_FIELD` | Any property not in §3.1 (strict — typos must not be silently dropped) |
| `TOO_MANY_RULES` | More than 10 rules |
| `DOC_TOO_LARGE` | Serialized document over 8 KB |
| `BAD_RULE_ID` / `DUPLICATE_RULE_ID` | Id fails the pattern or repeats |
| `LABEL_TOO_LONG` | Label over 60 chars or contains control characters |
| `EMPTY_RULE` | Neither `guard` nor `compare` |
| `EMPTY_GUARD` | `guard` present with no fields |
| `BAD_SEED` / `BAD_SEED_GAP` / `BAD_ROUNDS` | Seed outside 1–16 or pair equal; gap bounds outside 0–15 or `min > max`; unknown or repeated round |
| `UNKNOWN_STAT` | `compare.stat` not in the input catalog |
| `UNIT_NOT_ALLOWED` | Unit not permitted for that input (e.g. `PERCENT` on `scoring_margin`) |
| `BAD_THRESHOLD` | `by` not finite, negative, or over the unit's bound |
| `PICK_REQUIRED` | No `compare` and no `pick` |
| `PICK_NEEDS_COMPARE` | `LEADER` / `TRAILER` without `compare` |
| `BAD_FALLBACK` | Empty, too long, duplicate step, or not ending in `COIN_FLIP` |

Not errors, but **warnings** (codes `NEVER_FIRES`, `SHADOWED`) shown in the builder: a rule that can never fire
because an earlier rule with the same guard and a weaker threshold always fires
first; a `seedMatchup` that cannot occur in the listed `rounds` (5-v-12 in the
Final Four is possible, 1-v-16 in the Sweet 16 is not); a `leaderMustBe` or
pick on seed roles under `seedGap: {"max": 0}`.

### 13.2 Normalization

Applied before storage so equal rule sets are byte-equal: `seedMatchup` sorted
ascending; `rounds` sorted in bracket order; `prefer` dropped when it equals
catalog polarity; `pick: "LEADER"` dropped when `compare` is present; `by`
rounded per §8.4; object keys in the order of §3.1. The SHA-256 of the
normalized document is stored beside it — it detects identical entries in a
pool ("3 entrants submitted this exact rule set") and unchanged saves.

### 13.3 Versioning and reserved features

- `schemaVersion` changes only for a breaking change. New inputs, new rounds and
  new optional fields with a neutral default do not bump it.
- Locked pool entries hold their own frozen copy and are never migrated;
  evaluators for old versions stay in the codebase as long as entries exist.
- Inputs are **append-only**. An input may be marked `deprecated` (hidden from
  the builder, still evaluable) but never removed or renamed, and its polarity
  never flips — a flip would silently reverse every stored rule that omits
  `prefer`.

Reserved, deliberately not in v1, with the shape they would take so v1 doesn't
paint them out:

- **Stat-threshold guards** — `guard.team: [{role, stat, op, value, unit}]`
  ("the favorite's free-throw percentage is below the league mean").
- **Multi-input comparisons** — `compareAll: [Comparison, …]`, firing only when
  the *same* team leads every one.
- **`RANK` unit** — lead measured in national rank positions.
- **Recent-form inputs** — rolling-10 versions of existing stats.

## 14. Implementation notes and test obligations

- Package `com.yotto.basketball.rules`: records `RuleSet`, `Rule`, `Guard`,
  `Comparison`; enums `Unit`, `Direction`, `Pick`, `Role`, `Round`,
  `FallbackStep`; `RuleInputCatalog` (wraps `StatCatalog`, adds ratings, seed
  and the §5.1 metadata); `RuleSetValidator`; `RuleSetEvaluator`;
  `RuleSetRenderer`; `StatFrame`.
- Jackson 3 (`tools.jackson`) with fail-on-unknown-properties for this type.
  The entity maps the column as the JSON string (as `RatingTuningRun` does) and
  the service owns parse/validate/normalize, so a bad document can never reach
  the evaluator.
- The evaluator is a pure function over in-memory maps. A 67-game bracket for
  one entry is 67 `decide` calls; a pool of thousands is still milliseconds.

Required tests:

| Test | Asserts |
|---|---|
| Symmetry property | For generated rule sets and frames, `decide(A,B) == decide(B,A)` (P2) |
| Totality property | Every valid set returns a winner on empty, partial and full frames (P1, P5) |
| Coin stability | Golden values for fixed contexts and pairs; order-independent (P3) |
| Unit semantics | Table-driven cases for each unit × polarity, including zero, equal, negative and null values and σ = 0 |
| Role binding | Equal seeds, absent seeds, tied reference rating |
| Validator | One case per error code; all errors reported together |
| Normalization | Idempotent; equivalent documents hash equal |
| Renderer golden | Canonical text for a fixed corpus of rule sets |
| Catalog guard | Every `StatCatalog` entry has rule metadata; rating input names are disjoint from stat names; polarity matches `StatCatalog` |

## 15. Assumptions and open questions

Assumed, pending confirmation:

1. **Guards are in v1**, limited to seed matchup, seed gap and round.
2. **`FAVORITE` / `UNDERDOG` are in v1**, defined by Massey at the freeze date.
   Alternative: adjusted-efficiency net rating, which is the better predictor
   but needs box scores and so is missing for seasons without them.
3. **Standard deviation is league-wide** (all Division I), not the tournament
   field. Tournament teams are bunched at the top, so one league SD is a large
   gap between two of them; the builder's live "this rule would have fired in
   N% of past tournament games" readout is what calibrates the author.
4. **ML model outputs are not inputs.** Classical ratings are.
5. **Ten rules** maximum.

Open:

- Where `rpi` is read from for the stat frame, and whether it exists for every
  backtest season — to confirm at implementation.
- Whether First Four games are in the pool at all. The language handles them
  either way (seed roles unbound, `FIRST_FOUR` round available).
- Whether a pool commissioner may restrict the input list (e.g. "box-score
  stats only, no ratings"). If so the validator takes an allow-list argument;
  the document format does not change.

## Appendix A. Worked examples

### A.1 The original sketch

```
IF HOME_WP > 1.1*AWAY_WP THEN HOME;   IF AWAY_WP > 1.1*HOME_WP THEN AWAY;
IF HOME_SC_MGN > 1.1*AWAY_SC_MGN THEN HOME;   IF AWAY_SC_MGN > 1.1*HOME_SC_MGN THEN AWAY;
RANDOM
```

becomes two rules. The margin rule uses standard deviations because scoring
margin can be negative, where "1.1 times" has no meaning:

```json
{ "schemaVersion": 1,
  "rules": [
    { "id": "r1", "compare": { "stat": "wp", "by": 10, "unit": "PERCENT" } },
    { "id": "r2", "compare": { "stat": "scoring_margin", "by": 0.25, "unit": "STD_DEV" } }
  ],
  "fallback": ["COIN_FLIP"] }
```

```
1: IF LEAD(wp) > 10% THEN LEADER
2: IF LEAD(scoring_margin) > 0.25 SD THEN LEADER
ELSE COIN_FLIP
```

Trace on an illustrative matchup (numbers invented for the example):
team X `wp` 0.781, `scoring_margin` +9.4; team Y `wp` 0.742,
`scoring_margin` +6.1; league σ of scoring margin 7.9.

| Rule | Computation | Outcome |
|---|---|---|
| r1 | `100 × (0.781 − 0.742) / 0.742 = 5.26` vs 10 | NO_FIRE |
| r2 | `(9.4 − 6.1) / 7.9 = 0.418` vs 0.25 | FIRED → X |

### A.2 Upset hunter

```
1: IF SEEDS(1,16) THEN BETTER_SEED
2: IF SEED_GAP(5..) AND ROUND(ROUND_OF_64) AND WORSE_SEED LEAD(opp_tov_rate) > 1 SD THEN LEADER
3: IF SEED_GAP(..3) AND LEAD(adj_net) > 0.3 SD THEN LEADER
4: IF LEAD_LOW(pace) > 1.5 SD THEN LEADER      # slow teams travel
ELSE BETTER_SEED, FAVORITE, COIN_FLIP
```

Rule 2 only fires when the *worse* seed is the one forcing turnovers; if the
better seed leads, the rule is a NO_FIRE and evaluation continues. Rule 4
overrides the neutral stat's default direction with `prefer: LOWER`.

### A.3 Pure chalk and pure chaos

```json
{ "schemaVersion": 1, "rules": [], "fallback": ["BETTER_SEED", "FAVORITE", "COIN_FLIP"] }
{ "schemaVersion": 1, "rules": [], "fallback": ["COIN_FLIP"] }
```

Both are valid, and both make useful built-in benchmark entries on every
leaderboard: any rule set worth submitting should beat the coin, and beating
chalk is the real bar.

## 16. Implementation record (2026-12-04)

What exists, and where it sharpens the text above.

| Piece | Class / file |
|---|---|
| Document model | `RuleSet` (records + enums; `Round` carries the 1-2-4-8-16-32 bracket points) |
| Input vocabulary | `RuleInputCatalog` / `RuleInput` — wraps `StatCatalog`, adds eight ratings and `seed` |
| Parse + validate + normalize + hash | `RuleSetParser` (hand-written over the JSON tree; all errors at once) |
| Evaluator | `RuleSetEvaluator` — pure; `Decision` carries the trace |
| Canonical text | `RuleSetRenderer` |
| Stat frame | `StatFrame`, built by `StatFrameService` |
| Bracket data | `TournamentField`, built by `TournamentFieldService` |
| Backtest | `BacktestService` — both scoring modes, per-rule statistics, benchmarks |
| Explorer read models | `RuleExplorerService` |
| Saved rule sets | `PredictionRule` (V33 `prediction_rules`), `PredictionRuleService` |
| HTTP | `RuleApiController` (`/api/rules/*`), `RuleBuilderWebController` (`/rules/builder`, `/account/rules`) |
| UI | `pages/rule-builder.html`, `js/rule-builder.js`, the `.rb-*` block in `main.css` |

Decisions made while building:

- **Freeze date** is the last snapshot strictly before the tournament's first
  tip, First Four included. In practice that is Selection Sunday.
- **Stat frames are computed on demand** from the snapshot tables and cached in
  process; they are not persisted yet. Pools must persist the frame they lock
  against (§5.5) — that table belongs to the pool migration.
- **`rpi`** is read from the wide season snapshot table and exists for every
  season on file (resolves the open question in §15).
- **First Four games are not scored.** A tournament field starts at the Round of
  64 with the teams that actually played in it. `FIRST_FOUR` remains a legal
  round value for a future pool that wants those games.
- **The bracket tree is derived from results** (a game's feeders are the two
  earlier games its teams won), so no seeding or region-pairing convention is
  assumed. An unfinished tournament is excluded from backtests entirely.
- **Walkovers** (2021 Oregon–VCU) are never scored; in bracket mode the team
  that advanced is advanced for everyone.
- **Backtest coin context** is `"backtest:" + year` — one coin per season, shared
  by every rule set, so editing a threshold never re-flips unrelated games.
- **The backtest endpoint is anonymous and CSRF-exempt** because it computes and
  returns and stores nothing; saving goes through `/account/rules`, which is
  authenticated and CSRF-protected.

Still open from §15: assumptions 1–5 stand as built and are cheap to change —
the reference rating for `FAVORITE` is one constant, and the standard-deviation
population is one loop in `StatFrame`.

## 17. From pool to challenge (2026-12-11)

The backtest settled the pool question: over 377 tournament games, always taking
the better seed gets 71.1% right and the Massey favorite 72.4%, and almost
nothing a user can write beats either. A pool with a visible dominant strategy
is not a contest, so the feature is now an interactive challenge, **"Can You
Beat Chalk?"**, at `/beat-chalk`. References to pools, pool entries and
commissioners earlier in this document describe the original plan and are
historical.

What replaces the pool:

- **Entries.** A signed-in user enters one rule set per season
  (`rule_entries`, V34). Entering copies the document — the copy-on-lock idea
  from the original design, taken at entry time instead. An entry can be
  replaced or withdrawn until the season's first NCAA tournament tip, then it is
  frozen. The entry season is the newest season on file.
- **Reveal.** Rules are hidden while entries are open and public once they
  lock; the leaderboard then links each entry to the builder.
- **Leaderboard.** `/beat-chalk/leaderboard` scores the entry season's
  tournament as games go final. Chalk and the Massey favorite are ranked as
  benchmark rows among the entries. Order: games right, then bracket points,
  benchmarks ahead of entries on a tie, then earliest entry. Bracket points
  appear when the bracket is complete, because the bracket tree is derived from
  results (§16).
- **Tune-up board.** `/beat-chalk/leaderboard/tune-up` ranks the same entries
  on the completed tournaments before the entry season — in-sample by
  construction, and labelled as practice.
- **Coins.** Live standings flip per entry (`"entry:" + id`); the tune-up board
  uses the builder's `"backtest:" + year` so an entrant sees the number the
  builder showed them.
- **Scoring stays plain.** No upset weighting and no input restrictions: the
  point is to measure rules against chalk on chalk's own terms.

