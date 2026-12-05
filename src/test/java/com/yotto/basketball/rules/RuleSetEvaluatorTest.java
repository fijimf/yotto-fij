package com.yotto.basketball.rules;

import com.yotto.basketball.rules.RuleSet.Direction;
import com.yotto.basketball.rules.RuleSet.FallbackStep;
import com.yotto.basketball.rules.RuleSet.Round;
import com.yotto.basketball.rules.RuleSet.Unit;
import com.yotto.basketball.rules.RuleSetEvaluator.Decision;
import com.yotto.basketball.rules.RuleSetEvaluator.LeadValue;
import com.yotto.basketball.rules.RuleSetEvaluator.Matchup;
import com.yotto.basketball.rules.RuleSetEvaluator.Outcome;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class RuleSetEvaluatorTest {

    private static final List<String> INPUTS = inputs();

    private static List<String> inputs() {
        List<String> names = RuleInputCatalog.names();
        names.remove(RuleInputCatalog.SEED);
        return names;
    }

    /** A frame from (teamId -> (input -> value)); unspecified values are missing. */
    @SafeVarargs
    private static StatFrame frame(Map.Entry<Long, Map<String, Double>>... teams) {
        Map<Long, double[]> rows = new HashMap<>();
        for (Map.Entry<Long, Map<String, Double>> t : teams) {
            double[] row = new double[INPUTS.size()];
            Arrays.fill(row, Double.NaN);
            t.getValue().forEach((k, v) -> row[INPUTS.indexOf(k)] = v);
            rows.put(t.getKey(), row);
        }
        return new StatFrame(2026, LocalDate.of(2026, 3, 15), INPUTS, rows);
    }

    private static RuleSet parse(String rules, String fallback) {
        RuleSetParser.Result r = RuleSetParser.parse(
                "{\"schemaVersion\":1,\"rules\":[" + rules + "],\"fallback\":" + fallback + "}");
        assertThat(r.errors()).isEmpty();
        return r.ruleSet();
    }

    private static Decision decide(RuleSet rs, StatFrame f, Integer seedA, Integer seedB) {
        return RuleSetEvaluator.decide(rs, new Matchup(1, 2, seedA, seedB, Round.ROUND_OF_64), f, "t");
    }

    // ── Unit semantics (§8.2) ──

    @Test
    void percent_usesTheSmallerValueAsBase_inBothDirections() {
        // HIGHER: 0.88 vs 0.80 is a 10% lead
        LeadValue hi = RuleSetEvaluator.leadValue(0.88, 0.80, Unit.PERCENT, Direction.HIGHER, true, 1);
        assertThat(hi.aLeads()).isTrue();
        assertThat(hi.advantage()).isCloseTo(10.0, within(1e-9));
        // LOWER: allowing 60 vs 66 — the leader is the lower one, and 66 exceeds 60 by 10%
        LeadValue lo = RuleSetEvaluator.leadValue(66, 60, Unit.PERCENT, Direction.LOWER, true, 1);
        assertThat(lo.aLeads()).isFalse();
        assertThat(lo.advantage()).isCloseTo(10.0, within(1e-9));
    }

    @Test
    void percent_zeroBaseIsAnInfiniteLead_andNegativesAreMissing() {
        assertThat(RuleSetEvaluator.leadValue(0.5, 0, Unit.PERCENT, Direction.HIGHER, true, 1).advantage())
                .isEqualTo(Double.POSITIVE_INFINITY);
        assertThat(RuleSetEvaluator.leadValue(0.5, -0.1, Unit.PERCENT, Direction.HIGHER, true, 1)).isNull();
        assertThat(RuleSetEvaluator.leadValue(5, 3, Unit.PERCENT, Direction.HIGHER, false, 1)).isNull();
    }

    @Test
    void stdDev_dividesBySigma_andIsUndefinedWithoutSpread() {
        assertThat(RuleSetEvaluator.leadValue(9.4, 6.1, Unit.STD_DEV, Direction.HIGHER, false, 7.9).advantage())
                .isCloseTo(0.4177, within(1e-4));
        assertThat(RuleSetEvaluator.leadValue(9.4, 6.1, Unit.STD_DEV, Direction.HIGHER, false, 0)).isNull();
        assertThat(RuleSetEvaluator.leadValue(9.4, 6.1, Unit.STD_DEV, Direction.HIGHER, false, Double.NaN)).isNull();
    }

    @Test
    void equalValues_haveNoLeader_evenAtZeroThreshold() {
        assertThat(RuleSetEvaluator.leadValue(3, 3, Unit.ABSOLUTE, Direction.HIGHER, true, 1)).isNull();
        RuleSet rs = parse("{\"id\":\"a\",\"compare\":{\"stat\":\"wp\",\"by\":0,\"unit\":\"ABSOLUTE\"}}", "[\"COIN_FLIP\"]");
        Decision d = decide(rs, frame(Map.entry(1L, Map.of("wp", 0.7)), Map.entry(2L, Map.of("wp", 0.7))), null, null);
        assertThat(d.byRule()).isFalse();
        assertThat(d.steps().get(0).outcome()).isEqualTo(Outcome.NO_FIRE);
    }

    // ── Decision list behaviour ──

    @Test
    void specWorkedExample_fallsThroughRuleOneAndFiresRuleTwo() {
        // §A.1: wp lead 5.26% (< 10), scoring margin lead 0.418 SD (> 0.25)
        RuleSet rs = parse("""
                {"id":"r1","compare":{"stat":"wp","by":10,"unit":"PERCENT"}},
                {"id":"r2","compare":{"stat":"scoring_margin","by":0.25,"unit":"STD_DEV"}}""", "[\"COIN_FLIP\"]");
        // Two filler teams give scoring_margin a spread; x and y are the matchup
        StatFrame f = frame(
                Map.entry(1L, Map.of("wp", 0.781, "scoring_margin", 9.4)),
                Map.entry(2L, Map.of("wp", 0.742, "scoring_margin", 6.1)),
                Map.entry(3L, Map.of("scoring_margin", 20.0)),
                Map.entry(4L, Map.of("scoring_margin", -5.0)));
        Decision d = decide(rs, f, null, null);
        assertThat(d.winnerTeamId()).isEqualTo(1);
        assertThat(d.ruleId()).isEqualTo("r2");
        assertThat(d.steps()).extracting(RuleSetEvaluator.Step::outcome)
                .containsExactly(Outcome.NO_FIRE, Outcome.FIRED);
        assertThat(d.steps().get(0).advantage()).isCloseTo(5.256, within(1e-3));
    }

    @Test
    void lowerIsBetterStat_leaderIsTheLowerValue() {
        RuleSet rs = parse("{\"id\":\"a\",\"compare\":{\"stat\":\"tov_rate\",\"by\":0.01,\"unit\":\"ABSOLUTE\"}}", "[\"COIN_FLIP\"]");
        StatFrame f = frame(Map.entry(1L, Map.of("tov_rate", 0.20)), Map.entry(2L, Map.of("tov_rate", 0.15)));
        assertThat(decide(rs, f, null, null).winnerTeamId()).isEqualTo(2);
    }

    @Test
    void leaderMustBe_blocksTheRuleWhenTheOtherTeamLeads() {
        RuleSet rs = parse("{\"id\":\"a\",\"compare\":{\"stat\":\"efg_pct\",\"by\":0.01,\"unit\":\"ABSOLUTE\",\"leaderMustBe\":\"WORSE_SEED\"}}",
                "[\"BETTER_SEED\",\"COIN_FLIP\"]");
        StatFrame worseLeads = frame(Map.entry(1L, Map.of("efg_pct", 0.50)), Map.entry(2L, Map.of("efg_pct", 0.56)));
        Decision fired = decide(rs, worseLeads, 5, 12);
        assertThat(fired.ruleId()).isEqualTo("a");
        assertThat(fired.winnerTeamId()).isEqualTo(2);

        StatFrame betterLeads = frame(Map.entry(1L, Map.of("efg_pct", 0.56)), Map.entry(2L, Map.of("efg_pct", 0.50)));
        Decision blocked = decide(rs, betterLeads, 5, 12);
        assertThat(blocked.byRule()).isFalse();
        assertThat(blocked.fallbackStep()).isEqualTo(FallbackStep.BETTER_SEED);
        assertThat(blocked.winnerTeamId()).isEqualTo(1);
    }

    @Test
    void trailerPick_takesTheOtherTeam() {
        RuleSet rs = parse("{\"id\":\"a\",\"compare\":{\"stat\":\"pace\",\"by\":1,\"unit\":\"ABSOLUTE\"},\"pick\":\"TRAILER\"}", "[\"COIN_FLIP\"]");
        StatFrame f = frame(Map.entry(1L, Map.of("pace", 74.0)), Map.entry(2L, Map.of("pace", 66.0)));
        assertThat(decide(rs, f, null, null).winnerTeamId()).isEqualTo(2);
    }

    @Test
    void guards_matchSeedsAndRounds() {
        RuleSet rs = parse("""
                {"id":"a","guard":{"seedMatchup":[5,12],"rounds":["ROUND_OF_64"]},"pick":"WORSE_SEED"},
                {"id":"b","guard":{"seedGap":{"min":8}},"pick":"BETTER_SEED"}""", "[\"COIN_FLIP\"]");
        StatFrame f = frame();
        assertThat(decide(rs, f, 12, 5).ruleId()).isEqualTo("a");
        assertThat(decide(rs, f, 12, 5).winnerTeamId()).isEqualTo(1);
        assertThat(decide(rs, f, 1, 16).ruleId()).isEqualTo("b");
        assertThat(decide(rs, f, 4, 13).ruleId()).isEqualTo("b");
        assertThat(decide(rs, f, 6, 11).byRule()).isFalse();
        // wrong round
        Decision sweet16 = RuleSetEvaluator.decide(rs, new Matchup(1, 2, 12, 5, Round.SWEET_16), f, "t");
        assertThat(sweet16.steps().get(0).outcome()).isEqualTo(Outcome.SKIPPED_GUARD);
    }

    @Test
    void unboundRoles_skipInsteadOfGuessing() {
        RuleSet rs = parse("{\"id\":\"a\",\"guard\":{\"rounds\":[\"ROUND_OF_64\"]},\"pick\":\"BETTER_SEED\"}",
                "[\"BETTER_SEED\",\"FAVORITE\",\"COIN_FLIP\"]");
        // Equal seeds: no better seed. Massey decides the fallback.
        StatFrame f = frame(Map.entry(1L, Map.of("massey", 3.0)), Map.entry(2L, Map.of("massey", 9.0)));
        Decision d = decide(rs, f, 1, 1);
        assertThat(d.steps().get(0).outcome()).isEqualTo(Outcome.SKIPPED_UNBOUND);
        assertThat(d.fallbackStep()).isEqualTo(FallbackStep.FAVORITE);
        assertThat(d.winnerTeamId()).isEqualTo(2);
        // No seeds and no ratings at all: only the coin is left, and it still answers (totality)
        Decision coin = decide(rs, frame(), null, null);
        assertThat(coin.fallbackStep()).isEqualTo(FallbackStep.COIN_FLIP);
        assertThat(coin.winnerTeamId()).isIn(1L, 2L);
    }

    @Test
    void missingData_skipsTheRule() {
        RuleSet rs = parse("{\"id\":\"a\",\"compare\":{\"stat\":\"wp\",\"by\":1,\"unit\":\"PERCENT\"}}", "[\"COIN_FLIP\"]");
        Decision d = decide(rs, frame(Map.entry(1L, Map.of("wp", 0.7))), null, null);
        assertThat(d.steps().get(0).outcome()).isEqualTo(Outcome.SKIPPED_MISSING);
    }

    @Test
    void seedComparison_lowerSeedLeads_andIsMissingWithoutSeeds() {
        RuleSet rs = parse("{\"id\":\"a\",\"compare\":{\"stat\":\"seed\",\"by\":3,\"unit\":\"ABSOLUTE\"}}", "[\"COIN_FLIP\"]");
        assertThat(decide(rs, frame(), 8, 4).winnerTeamId()).isEqualTo(2);
        assertThat(decide(rs, frame(), 7, 4).byRule()).isFalse();      // gap of exactly 3 is not "more than 3"
        assertThat(decide(rs, frame(), null, null).steps().get(0).outcome()).isEqualTo(Outcome.SKIPPED_MISSING);
    }

    // ── Coin (§10.2) ──

    @Test
    void coin_isOrderIndependentStableAndContextDependent() {
        long ab = RuleSetEvaluator.coinFlip("pool:7", 11, 42);
        assertThat(RuleSetEvaluator.coinFlip("pool:7", 42, 11)).isEqualTo(ab);
        assertThat(RuleSetEvaluator.coinFlip("pool:7", 11, 42)).isEqualTo(ab);
        // Golden values: a change here would silently re-decide every stored coin flip
        assertThat(RuleSetEvaluator.coinFlip("backtest:2026", 1, 2)).isEqualTo(GOLDEN_1_2);
        assertThat(RuleSetEvaluator.coinFlip("backtest:2026", 100, 250)).isEqualTo(GOLDEN_100_250);
        int lows = 0;
        for (int i = 0; i < 400; i++) if (RuleSetEvaluator.coinFlip("ctx" + i, 5, 9) == 5) lows++;
        assertThat(lows).isBetween(150, 250);
    }

    private static final long GOLDEN_1_2 = 1L;
    private static final long GOLDEN_100_250 = 250L;

    // ── Properties (§4): symmetry and totality over generated rule sets ──

    @Test
    void decide_isSymmetricAndTotal_forRandomRuleSetsAndFrames() {
        Random rnd = new Random(20261204);
        List<RuleInput> catalog = RuleInputCatalog.all();
        String[] roles = {"BETTER_SEED", "WORSE_SEED", "FAVORITE", "UNDERDOG"};
        String[] rounds = {"ROUND_OF_64", "ROUND_OF_32", "SWEET_16", "ELITE_8", "FINAL_FOUR", "CHAMPIONSHIP"};

        for (int trial = 0; trial < 400; trial++) {
            StringBuilder rules = new StringBuilder();
            int n = rnd.nextInt(6);
            for (int i = 0; i < n; i++) {
                RuleInput in = catalog.get(rnd.nextInt(catalog.size()));
                Unit unit = List.copyOf(in.units()).get(rnd.nextInt(in.units().size()));
                boolean guard = rnd.nextInt(3) == 0, compare = !guard || rnd.nextBoolean();
                if (i > 0) rules.append(',');
                rules.append("{\"id\":\"r").append(i).append('"');
                if (guard) {
                    rules.append(rnd.nextBoolean()
                            ? ",\"guard\":{\"seedGap\":{\"min\":" + rnd.nextInt(6) + "}}"
                            : ",\"guard\":{\"rounds\":[\"" + rounds[rnd.nextInt(rounds.length)] + "\"]}");
                }
                if (compare) {
                    rules.append(",\"compare\":{\"stat\":\"").append(in.name()).append("\",\"by\":")
                            .append(rnd.nextInt(4) == 0 ? 0 : rnd.nextDouble() * 2).append(",\"unit\":\"").append(unit).append('"');
                    if (rnd.nextInt(4) == 0) rules.append(",\"prefer\":\"").append(rnd.nextBoolean() ? "HIGHER" : "LOWER").append('"');
                    if (rnd.nextInt(4) == 0) rules.append(",\"leaderMustBe\":\"").append(roles[rnd.nextInt(4)]).append('"');
                    rules.append('}');
                    if (rnd.nextInt(3) == 0) rules.append(",\"pick\":\"").append(rnd.nextBoolean() ? "TRAILER" : roles[rnd.nextInt(4)]).append('"');
                } else {
                    rules.append(",\"pick\":\"").append(roles[rnd.nextInt(4)]).append('"');
                }
                rules.append('}');
            }
            RuleSet rs = parse(rules.toString(), rnd.nextBoolean() ? "[\"BETTER_SEED\",\"FAVORITE\",\"COIN_FLIP\"]" : "[\"COIN_FLIP\"]");

            Map<Long, double[]> rows = new HashMap<>();
            for (long team = 1; team <= 6; team++) {
                double[] row = new double[INPUTS.size()];
                for (int c = 0; c < row.length; c++) {
                    int kind = rnd.nextInt(12);
                    row[c] = kind == 0 ? Double.NaN : kind == 1 ? 0 : kind == 2 ? 1 : rnd.nextGaussian() * 5 + 3;
                }
                rows.put(team, row);
            }
            StatFrame f = new StatFrame(2026, LocalDate.of(2026, 3, 15), INPUTS, rows);

            long a = 1 + rnd.nextInt(6), b = 1 + rnd.nextInt(5);
            if (b >= a) b++;
            Integer sa = rnd.nextInt(5) == 0 ? null : 1 + rnd.nextInt(16);
            Integer sb = sa == null ? null : 1 + rnd.nextInt(16);
            Round round = Round.valueOf(rounds[rnd.nextInt(rounds.length)]);

            Decision ab = RuleSetEvaluator.decide(rs, new Matchup(a, b, sa, sb, round), f, "prop");
            Decision ba = RuleSetEvaluator.decide(rs, new Matchup(b, a, sb, sa, round), f, "prop");
            assertThat(ab.winnerTeamId()).as("total: %s", rules).isIn(a, b);
            assertThat(ba.winnerTeamId()).as("symmetric: %s", rules).isEqualTo(ab.winnerTeamId());
            assertThat(ba.ruleId()).isEqualTo(ab.ruleId());
            assertThat(ba.fallbackStep()).isEqualTo(ab.fallbackStep());
        }
    }

    // ── Catalog guard (§14) ──

    @Test
    void inputCatalog_coversEveryStat_withMatchingPolarity() {
        for (com.yotto.basketball.service.StatCatalog.StatInfo s : com.yotto.basketball.service.StatCatalog.all()) {
            RuleInput in = RuleInputCatalog.get(s.name());
            assertThat(in).as(s.name()).isNotNull();
            assertThat(in.kind()).isEqualTo(RuleInput.Kind.STAT);
            assertThat(in.higherIsBetter()).as(s.name()).isEqualTo(s.higherIsBetter());
        }
        assertThat(RuleInputCatalog.names()).doesNotHaveDuplicates();
        assertThat(RuleInputCatalog.get(RuleInputCatalog.REFERENCE_RATING)).isNotNull();
        assertThat(RuleInputCatalog.get("scoring_margin").allows(Unit.PERCENT)).isFalse();
        assertThat(RuleInputCatalog.get("seed").units()).containsExactly(Unit.ABSOLUTE);
    }
}
