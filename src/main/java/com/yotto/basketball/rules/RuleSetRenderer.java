package com.yotto.basketball.rules;

import com.yotto.basketball.rules.RuleSet.Comparison;
import com.yotto.basketball.rules.RuleSet.Guard;
import com.yotto.basketball.rules.RuleSet.Rule;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** The canonical text form of a rule set (§12). Output only — there is no parser. */
public final class RuleSetRenderer {

    private RuleSetRenderer() {}

    public static String canonical(RuleSet rs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rs.rules().size(); i++) {
            sb.append(i + 1).append(": ").append(ruleLine(rs.rules().get(i))).append('\n');
        }
        sb.append("ELSE ").append(rs.fallback().stream().map(Enum::name).collect(Collectors.joining(", ")));
        return sb.toString();
    }

    static String ruleLine(Rule r) {
        List<String> conditions = new ArrayList<>();
        Guard g = r.guard();
        if (g != null) {
            if (g.seedMatchup() != null) {
                conditions.add("SEEDS(" + g.seedMatchup()[0] + "," + g.seedMatchup()[1] + ")");
            }
            if (g.hasSeedGap()) {
                conditions.add("SEED_GAP(" + (g.seedGapMin() == null ? "" : g.seedGapMin()) + ".."
                        + (g.seedGapMax() == null ? "" : g.seedGapMax()) + ")");
            }
            if (g.rounds() != null) {
                conditions.add("ROUND(" + g.rounds().stream().map(Enum::name).collect(Collectors.joining(", ")) + ")");
            }
        }
        Comparison c = r.compare();
        if (c != null) {
            String fn = c.prefer() == null ? "LEAD" : c.prefer() == RuleSet.Direction.HIGHER ? "LEAD_HIGH" : "LEAD_LOW";
            String unit = switch (c.unit()) {
                case PERCENT -> "%";
                case STD_DEV -> " SD";
                case ABSOLUTE -> "";
            };
            conditions.add((c.leaderMustBe() != null ? c.leaderMustBe() + " " : "")
                    + fn + "(" + c.stat() + ") > " + RuleSetParser.stripZeros(c.by()) + unit);
        }
        String line = "IF " + String.join(" AND ", conditions) + " THEN " + r.pick();
        return r.label() != null ? line + "   # " + r.label() : line;
    }
}
