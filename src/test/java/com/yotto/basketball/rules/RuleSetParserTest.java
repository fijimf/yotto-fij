package com.yotto.basketball.rules;

import com.yotto.basketball.rules.RuleSetParser.Result;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RuleSetParserTest {

    private static String doc(String rules, String fallback) {
        return "{\"schemaVersion\":1,\"rules\":[" + rules + "],\"fallback\":" + fallback + "}";
    }

    private static String rule(String body) { return doc(body, "[\"COIN_FLIP\"]"); }

    private static List<String> codes(String json) {
        return RuleSetParser.parse(json).errors().stream().map(RuleSetParser.Issue::code).toList();
    }

    @Test
    void specExample_parsesAndRendersCanonically() {
        Result r = RuleSetParser.parse(doc("""
                {"id":"r1","compare":{"stat":"wp","by":10,"unit":"PERCENT"}},
                {"id":"r2","label":"12-over-5 special","guard":{"seedMatchup":[12,5],"rounds":["ROUND_OF_64"]},
                 "compare":{"stat":"efg_pct","by":0.02,"unit":"ABSOLUTE","leaderMustBe":"WORSE_SEED"},"pick":"LEADER"},
                {"id":"r3","compare":{"stat":"scoring_margin","by":0.5,"unit":"STD_DEV"}},
                {"id":"r4","guard":{"rounds":["CHAMPIONSHIP","FINAL_FOUR"]},"pick":"FAVORITE"}
                """, "[\"BETTER_SEED\",\"COIN_FLIP\"]"));
        assertThat(r.errors()).isEmpty();
        assertThat(RuleSetRenderer.canonical(r.ruleSet())).isEqualTo("""
                1: IF LEAD(wp) > 10% THEN LEADER
                2: IF SEEDS(5,12) AND ROUND(ROUND_OF_64) AND WORSE_SEED LEAD(efg_pct) > 0.02 THEN LEADER   # 12-over-5 special
                3: IF LEAD(scoring_margin) > 0.5 SD THEN LEADER
                4: IF ROUND(FINAL_FOUR, CHAMPIONSHIP) THEN FAVORITE
                ELSE BETTER_SEED, COIN_FLIP""");
    }

    @Test
    void emptyRuleSet_isValid() {
        assertThat(RuleSetParser.parse(doc("", "[\"COIN_FLIP\"]")).ok()).isTrue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "UNKNOWN_FIELD      | {\"id\":\"a\",\"compare\":{\"stat\":\"wp\",\"by\":1,\"unit\":\"PERCENT\"},\"oops\":1}",
            "BAD_RULE_ID        | {\"id\":\"Not Ok\",\"compare\":{\"stat\":\"wp\",\"by\":1,\"unit\":\"PERCENT\"}}",
            "EMPTY_RULE         | {\"id\":\"a\"}",
            "EMPTY_GUARD        | {\"id\":\"a\",\"guard\":{},\"pick\":\"FAVORITE\"}",
            "BAD_SEED           | {\"id\":\"a\",\"guard\":{\"seedMatchup\":[5,5]},\"pick\":\"FAVORITE\"}",
            "BAD_SEED           | {\"id\":\"a\",\"guard\":{\"seedMatchup\":[0,17]},\"pick\":\"FAVORITE\"}",
            "BAD_SEED_GAP       | {\"id\":\"a\",\"guard\":{\"seedGap\":{\"min\":9,\"max\":2}},\"pick\":\"FAVORITE\"}",
            "BAD_ROUNDS         | {\"id\":\"a\",\"guard\":{\"rounds\":[\"SWEET_16\",\"SWEET_16\"]},\"pick\":\"FAVORITE\"}",
            "UNKNOWN_STAT       | {\"id\":\"a\",\"compare\":{\"stat\":\"vibes\",\"by\":1,\"unit\":\"STD_DEV\"}}",
            "UNIT_NOT_ALLOWED   | {\"id\":\"a\",\"compare\":{\"stat\":\"scoring_margin\",\"by\":1,\"unit\":\"PERCENT\"}}",
            "UNIT_NOT_ALLOWED   | {\"id\":\"a\",\"compare\":{\"stat\":\"massey\",\"by\":1,\"unit\":\"PERCENT\"}}",
            "UNIT_NOT_ALLOWED   | {\"id\":\"a\",\"compare\":{\"stat\":\"seed\",\"by\":1,\"unit\":\"STD_DEV\"}}",
            "BAD_THRESHOLD      | {\"id\":\"a\",\"compare\":{\"stat\":\"wp\",\"by\":-1,\"unit\":\"PERCENT\"}}",
            "BAD_THRESHOLD      | {\"id\":\"a\",\"compare\":{\"stat\":\"wp\",\"by\":11,\"unit\":\"STD_DEV\"}}",
            "PICK_REQUIRED      | {\"id\":\"a\",\"guard\":{\"rounds\":[\"SWEET_16\"]}}",
            "PICK_NEEDS_COMPARE | {\"id\":\"a\",\"guard\":{\"rounds\":[\"SWEET_16\"]},\"pick\":\"LEADER\"}"
    })
    void invalidRule_reportsCode(String code, String ruleJson) {
        assertThat(codes(rule(ruleJson))).contains(code.trim());
    }

    @Test
    void documentLevelErrors() {
        assertThat(codes("{\"schemaVersion\":2,\"rules\":[],\"fallback\":[\"COIN_FLIP\"]}")).contains("UNSUPPORTED_VERSION");
        assertThat(codes(doc("", "[\"BETTER_SEED\"]"))).contains("BAD_FALLBACK");
        assertThat(codes(doc("", "[\"COIN_FLIP\",\"BETTER_SEED\"]"))).contains("BAD_FALLBACK");
        assertThat(codes(doc("", "[\"FAVORITE\",\"FAVORITE\",\"COIN_FLIP\"]"))).contains("BAD_FALLBACK");
        assertThat(codes("not json")).containsExactly("MALFORMED_JSON");
        assertThat(codes("x".repeat(RuleSet.MAX_DOC_BYTES + 1))).containsExactly("DOC_TOO_LARGE");

        String dup = "{\"id\":\"a\",\"compare\":{\"stat\":\"wp\",\"by\":1,\"unit\":\"PERCENT\"}}";
        assertThat(codes(doc(dup + "," + dup, "[\"COIN_FLIP\"]"))).contains("DUPLICATE_RULE_ID");

        StringBuilder eleven = new StringBuilder();
        for (int i = 0; i < 11; i++) {
            eleven.append(i == 0 ? "" : ",")
                    .append("{\"id\":\"r").append(i).append("\",\"compare\":{\"stat\":\"wp\",\"by\":1,\"unit\":\"PERCENT\"}}");
        }
        assertThat(codes(doc(eleven.toString(), "[\"COIN_FLIP\"]"))).contains("TOO_MANY_RULES");
    }

    @Test
    void allErrorsAreReportedTogether() {
        assertThat(codes(doc("{\"id\":\"a\",\"compare\":{\"stat\":\"nope\",\"by\":-3,\"unit\":\"PERCENT\"},\"x\":1}",
                "[\"BETTER_SEED\"]")))
                .contains("UNKNOWN_FIELD", "UNKNOWN_STAT", "BAD_THRESHOLD", "BAD_FALLBACK");
    }

    @Test
    void normalization_isIdempotentAndEquivalentDocumentsHashEqual() {
        // Same rule set written two ways: reversed seeds, unsorted rounds, explicit defaults, extra precision
        Result a = RuleSetParser.parse(rule("""
                {"id":"a","guard":{"seedMatchup":[12,5],"rounds":["ELITE_8","ROUND_OF_64"]},
                 "compare":{"stat":"tov_rate","by":0.5001,"unit":"STD_DEV","prefer":"LOWER"},"pick":"LEADER"}"""));
        Result b = RuleSetParser.parse(rule("""
                {"id":"a","guard":{"rounds":["ROUND_OF_64","ELITE_8"],"seedMatchup":[5,12]},
                 "compare":{"unit":"STD_DEV","stat":"tov_rate","by":0.5}}"""));
        assertThat(a.ok()).isTrue();
        assertThat(b.ok()).isTrue();
        assertThat(RuleSetParser.hash(a.ruleSet())).isEqualTo(RuleSetParser.hash(b.ruleSet()));

        String once = RuleSetParser.toJson(a.ruleSet());
        assertThat(RuleSetParser.toJson(RuleSetParser.parse(once).ruleSet())).isEqualTo(once);
        assertThat(once).doesNotContain("prefer").doesNotContain("\"pick\"");
    }

    @Test
    void nonDefaultDirection_survivesNormalization() {
        Result r = RuleSetParser.parse(rule("{\"id\":\"a\",\"compare\":{\"stat\":\"pace\",\"by\":1,\"unit\":\"STD_DEV\",\"prefer\":\"LOWER\"}}"));
        assertThat(RuleSetParser.toJson(r.ruleSet())).contains("\"prefer\":\"LOWER\"");
        assertThat(RuleSetRenderer.canonical(r.ruleSet())).startsWith("1: IF LEAD_LOW(pace) > 1 SD THEN LEADER");
    }

    @Test
    void warnings_flagRulesThatCannotFire() {
        Result impossible = RuleSetParser.parse(rule(
                "{\"id\":\"a\",\"guard\":{\"seedMatchup\":[1,16],\"rounds\":[\"SWEET_16\"]},\"pick\":\"BETTER_SEED\"}"));
        assertThat(impossible.ok()).isTrue();
        assertThat(impossible.warnings()).extracting(RuleSetParser.Issue::code).containsExactly("NEVER_FIRES");

        Result possible = RuleSetParser.parse(rule(
                "{\"id\":\"a\",\"guard\":{\"seedMatchup\":[1,16],\"rounds\":[\"ROUND_OF_64\"]},\"pick\":\"BETTER_SEED\"}"));
        assertThat(possible.warnings()).isEmpty();

        Result shadowed = RuleSetParser.parse(doc("""
                {"id":"a","compare":{"stat":"wp","by":5,"unit":"PERCENT"}},
                {"id":"b","compare":{"stat":"wp","by":10,"unit":"PERCENT"}}""", "[\"COIN_FLIP\"]"));
        assertThat(shadowed.warnings()).extracting(RuleSetParser.Issue::code).containsExactly("SHADOWED");
    }

    @Test
    void seedPairings_matchBracketGeometry() {
        assertThat(RuleSetParser.possible(new int[]{1, 16}, RuleSet.Round.ROUND_OF_64)).isTrue();
        assertThat(RuleSetParser.possible(new int[]{5, 12}, RuleSet.Round.ROUND_OF_64)).isTrue();
        assertThat(RuleSetParser.possible(new int[]{1, 8}, RuleSet.Round.ROUND_OF_32)).isTrue();
        assertThat(RuleSetParser.possible(new int[]{1, 8}, RuleSet.Round.ROUND_OF_64)).isFalse();
        assertThat(RuleSetParser.possible(new int[]{1, 4}, RuleSet.Round.SWEET_16)).isTrue();
        assertThat(RuleSetParser.possible(new int[]{1, 2}, RuleSet.Round.ELITE_8)).isTrue();
        assertThat(RuleSetParser.possible(new int[]{1, 2}, RuleSet.Round.SWEET_16)).isFalse();
        assertThat(RuleSetParser.possible(new int[]{1, 2}, RuleSet.Round.FINAL_FOUR)).isTrue();
    }

    @Test
    void starterTemplates_areAllValid() {
        for (RuleTemplates.Template t : RuleTemplates.all()) {
            Result r = RuleSetParser.parse(t.json());
            assertThat(r.errors()).as(t.key()).isEmpty();
            assertThat(r.warnings()).as(t.key()).isEmpty();
        }
    }
}
