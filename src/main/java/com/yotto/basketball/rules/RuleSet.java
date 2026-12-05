package com.yotto.basketball.rules;

import java.util.List;

/**
 * A user-authored prediction rule set: an ordered decision list plus a fallback
 * chain. The language is specified in docs/RULE_LANGUAGE_SPEC.md — section
 * numbers in this package's comments refer to that document.
 *
 * <p>Instances are only ever produced by {@link RuleSetParser}, so a
 * {@code RuleSet} in hand is valid and normalized.
 */
public record RuleSet(int schemaVersion, List<Rule> rules, List<FallbackStep> fallback) {

    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_RULES = 10;
    public static final int MAX_DOC_BYTES = 8 * 1024;

    /** Optional guard + optional comparison + pick (§3.1). {@code pick} is never null after parsing. */
    public record Rule(String id, String label, Guard guard, Comparison compare, Pick pick) {}

    /** Preconditions on the matchup itself; every non-null field must hold (§7). */
    public record Guard(int[] seedMatchup, Integer seedGapMin, Integer seedGapMax, List<Round> rounds) {
        public boolean hasSeedGap() { return seedGapMin != null || seedGapMax != null; }
    }

    /** "One team leads the other in {@code stat} by more than {@code by}" (§8). */
    public record Comparison(String stat, double by, Unit unit, Direction prefer, Role leaderMustBe) {}

    public enum Unit { PERCENT, ABSOLUTE, STD_DEV }

    public enum Direction { HIGHER, LOWER }

    /** Matchup-level roles (§6). LEADER/TRAILER are rule-local and live on {@link Pick}. */
    public enum Role { BETTER_SEED, WORSE_SEED, FAVORITE, UNDERDOG }

    public enum Pick {
        LEADER, TRAILER, BETTER_SEED, WORSE_SEED, FAVORITE, UNDERDOG;

        public boolean needsComparison() { return this == LEADER || this == TRAILER; }

        public Role role() { return needsComparison() ? null : Role.valueOf(name()); }
    }

    /** Declared in bracket order — normalization sorts guards by ordinal. */
    public enum Round {
        FIRST_FOUR("First Four", 0),
        ROUND_OF_64("Round of 64", 1),
        ROUND_OF_32("Round of 32", 2),
        SWEET_16("Sweet 16", 4),
        ELITE_8("Elite 8", 8),
        FINAL_FOUR("Final Four", 16),
        CHAMPIONSHIP("Championship", 32);

        private final String label;
        private final int bracketPoints;

        Round(String label, int bracketPoints) {
            this.label = label;
            this.bracketPoints = bracketPoints;
        }

        public String label() { return label; }

        /** Points for a correct pick in bracket scoring (1-2-4-8-16-32). */
        public int bracketPoints() { return bracketPoints; }
    }

    public enum FallbackStep {
        BETTER_SEED, WORSE_SEED, FAVORITE, UNDERDOG, COIN_FLIP;

        public Role role() { return this == COIN_FLIP ? null : Role.valueOf(name()); }
    }
}
