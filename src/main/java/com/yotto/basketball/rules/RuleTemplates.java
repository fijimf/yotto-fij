package com.yotto.basketball.rules;

import java.util.List;

/**
 * Starter rule sets offered by the builder. Each is a complete, valid document
 * (a test parses them all) chosen to teach one idea about the language.
 */
public final class RuleTemplates {

    private RuleTemplates() {}

    public record Template(String key, String name, String blurb, String json) {}

    public static List<Template> all() { return TEMPLATES; }

    private static final List<Template> TEMPLATES = List.of(
            new Template("record-margin", "Record, then margin",
                    "Take the team with the clearly better record. Too close? Look at scoring margin.",
                    """
                    {"schemaVersion":1,"rules":[
                      {"id":"r1","compare":{"stat":"wp","by":10,"unit":"PERCENT"}},
                      {"id":"r2","compare":{"stat":"scoring_margin","by":0.25,"unit":"STD_DEV"}}],
                     "fallback":["BETTER_SEED","COIN_FLIP"]}"""),
            new Template("efficiency", "Efficiency first",
                    "Trust opponent-adjusted efficiency when the gap is real, and the seed line when it is not.",
                    """
                    {"schemaVersion":1,"rules":[
                      {"id":"r1","compare":{"stat":"adj_net","by":0.4,"unit":"STD_DEV"}},
                      {"id":"r2","compare":{"stat":"seed","by":2,"unit":"ABSOLUTE"}},
                      {"id":"r3","compare":{"stat":"adj_def","by":0,"unit":"STD_DEV"}}],
                     "fallback":["FAVORITE","COIN_FLIP"]}"""),
            new Template("upset-hunter", "Upset hunter",
                    "Chalk for the blowouts, but back a double-digit seed that forces turnovers.",
                    """
                    {"schemaVersion":1,"rules":[
                      {"id":"r1","label":"Never pick a 16","guard":{"seedMatchup":[1,16]},"pick":"BETTER_SEED"},
                      {"id":"r2","label":"Pressure upsets","guard":{"seedGap":{"min":5},"rounds":["ROUND_OF_64"]},
                       "compare":{"stat":"opp_tov_rate","by":1,"unit":"STD_DEV","leaderMustBe":"WORSE_SEED"}},
                      {"id":"r3","label":"Toss-ups go to efficiency","guard":{"seedGap":{"max":3}},
                       "compare":{"stat":"adj_net","by":0.3,"unit":"STD_DEV"}}],
                     "fallback":["BETTER_SEED","FAVORITE","COIN_FLIP"]}"""),
            new Template("four-factors", "Four Factors",
                    "Shoot it, keep it, rebound it: decide on the box-score fundamentals in order.",
                    """
                    {"schemaVersion":1,"rules":[
                      {"id":"r1","compare":{"stat":"efg_pct","by":1,"unit":"STD_DEV"}},
                      {"id":"r2","compare":{"stat":"tov_rate","by":1,"unit":"STD_DEV"}},
                      {"id":"r3","compare":{"stat":"orb_pct","by":1,"unit":"STD_DEV"}}],
                     "fallback":["BETTER_SEED","FAVORITE","COIN_FLIP"]}"""),
            new Template("chalk", "Pure chalk",
                    "No rules at all: the better seed always wins. This is the bar to beat.",
                    """
                    {"schemaVersion":1,"rules":[],"fallback":["BETTER_SEED","FAVORITE","COIN_FLIP"]}"""));
}
