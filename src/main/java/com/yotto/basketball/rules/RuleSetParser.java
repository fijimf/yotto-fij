package com.yotto.basketball.rules;

import com.yotto.basketball.rules.RuleSet.Comparison;
import com.yotto.basketball.rules.RuleSet.Direction;
import com.yotto.basketball.rules.RuleSet.FallbackStep;
import com.yotto.basketball.rules.RuleSet.Guard;
import com.yotto.basketball.rules.RuleSet.Pick;
import com.yotto.basketball.rules.RuleSet.Role;
import com.yotto.basketball.rules.RuleSet.Round;
import com.yotto.basketball.rules.RuleSet.Rule;
import com.yotto.basketball.rules.RuleSet.Unit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Parses, validates and normalizes a rule-set document (§3, §13). Hand-written
 * over the JSON tree rather than data-bound so that every problem is reported
 * at once with a code and a JSON path, and unknown properties are errors.
 */
public final class RuleSetParser {

    private RuleSetParser() {}

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Pattern RULE_ID = Pattern.compile("^[a-z0-9]{1,8}$");
    private static final int MAX_LABEL = 60;

    public record Issue(String code, String path, String message) {}

    /** {@code ruleSet} is null exactly when {@code errors} is non-empty. */
    public record Result(RuleSet ruleSet, List<Issue> errors, List<Issue> warnings) {
        public boolean ok() { return errors.isEmpty(); }
    }

    public static Result parse(String json) {
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > RuleSet.MAX_DOC_BYTES) {
            return fail("DOC_TOO_LARGE", "$", "Rule set is missing or larger than 8 KB");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (Exception e) {
            return fail("MALFORMED_JSON", "$", "Not valid JSON");
        }
        return parse(root);
    }

    private static Result fail(String code, String path, String message) {
        return new Result(null, List.of(new Issue(code, path, message)), List.of());
    }

    public static Result parse(JsonNode root) {
        Ctx ctx = new Ctx();
        if (root == null || !root.isObject()) {
            return fail("MALFORMED_JSON", "$", "Rule set must be a JSON object");
        }
        ctx.onlyFields(root, "$", "schemaVersion", "rules", "fallback");

        JsonNode version = root.get("schemaVersion");
        if (version == null || !version.isIntegralNumber() || version.intValue() != RuleSet.SCHEMA_VERSION) {
            ctx.error("UNSUPPORTED_VERSION", "$.schemaVersion", "schemaVersion must be " + RuleSet.SCHEMA_VERSION);
        }

        List<Rule> rules = new ArrayList<>();
        JsonNode rulesNode = root.get("rules");
        if (rulesNode == null || !rulesNode.isArray()) {
            ctx.error("MALFORMED_JSON", "$.rules", "rules must be an array");
        } else {
            if (rulesNode.size() > RuleSet.MAX_RULES) {
                ctx.error("TOO_MANY_RULES", "$.rules", "A rule set can hold at most " + RuleSet.MAX_RULES + " rules");
            }
            Set<String> ids = new HashSet<>();
            for (int i = 0; i < rulesNode.size(); i++) {
                Rule r = parseRule(rulesNode.get(i), "$.rules[" + i + "]", ids, ctx);
                if (r != null) rules.add(r);
            }
        }

        List<FallbackStep> fallback = parseFallback(root.get("fallback"), ctx);

        if (!ctx.errors.isEmpty()) return new Result(null, List.copyOf(ctx.errors), List.of());
        RuleSet ruleSet = new RuleSet(RuleSet.SCHEMA_VERSION, List.copyOf(rules), List.copyOf(fallback));
        return new Result(ruleSet, List.of(), warnings(ruleSet));
    }

    // ── Rules ──

    private static Rule parseRule(JsonNode n, String path, Set<String> ids, Ctx ctx) {
        if (n == null || !n.isObject()) {
            ctx.error("MALFORMED_JSON", path, "Rule must be an object");
            return null;
        }
        ctx.onlyFields(n, path, "id", "label", "guard", "compare", "pick");

        String id = ctx.string(n.get("id"));
        if (id == null || !RULE_ID.matcher(id).matches()) {
            ctx.error("BAD_RULE_ID", path + ".id", "Rule id must be 1–8 lowercase letters or digits");
        } else if (!ids.add(id)) {
            ctx.error("DUPLICATE_RULE_ID", path + ".id", "Rule id '" + id + "' is used twice");
        }

        String label = null;
        if (n.has("label") && !n.get("label").isNull()) {
            label = ctx.string(n.get("label"));
            if (label == null || label.length() > MAX_LABEL || label.chars().anyMatch(Character::isISOControl)) {
                ctx.error("LABEL_TOO_LONG", path + ".label", "Label must be plain text of at most " + MAX_LABEL + " characters");
            } else {
                label = label.strip();
                if (label.isEmpty()) label = null;
            }
        }

        Guard guard = n.has("guard") && !n.get("guard").isNull() ? parseGuard(n.get("guard"), path + ".guard", ctx) : null;
        boolean hasCompare = n.has("compare") && !n.get("compare").isNull();
        Comparison compare = hasCompare ? parseCompare(n.get("compare"), path + ".compare", ctx) : null;
        boolean hasGuard = n.has("guard") && !n.get("guard").isNull();

        if (!hasGuard && !hasCompare) {
            ctx.error("EMPTY_RULE", path, "A rule needs a condition — use the fallback for \"always\"");
        }

        Pick pick = null;
        if (n.has("pick") && !n.get("pick").isNull()) {
            pick = ctx.enumValue(Pick.class, n.get("pick"));
            if (pick == null) {
                ctx.error("PICK_REQUIRED", path + ".pick", "Unknown pick");
            } else if (pick.needsComparison() && !hasCompare) {
                ctx.error("PICK_NEEDS_COMPARE", path + ".pick", pick + " needs a comparison in the same rule");
            }
        } else if (hasCompare) {
            pick = Pick.LEADER;
        } else if (hasGuard) {
            ctx.error("PICK_REQUIRED", path + ".pick", "A rule without a comparison must say which team to pick");
        }
        return new Rule(id, label, guard, compare, pick);
    }

    private static Guard parseGuard(JsonNode n, String path, Ctx ctx) {
        if (!n.isObject()) {
            ctx.error("MALFORMED_JSON", path, "guard must be an object");
            return null;
        }
        ctx.onlyFields(n, path, "seedMatchup", "seedGap", "rounds");
        if (n.isEmpty()) {
            ctx.error("EMPTY_GUARD", path, "guard has no conditions");
            return null;
        }

        int[] seedMatchup = null;
        JsonNode sm = n.get("seedMatchup");
        if (sm != null) {
            if (!sm.isArray() || sm.size() != 2 || !ctx.isSeed(sm.get(0)) || !ctx.isSeed(sm.get(1))
                    || sm.get(0).intValue() == sm.get(1).intValue()) {
                ctx.error("BAD_SEED", path + ".seedMatchup", "seedMatchup must be two different seeds from 1 to 16");
            } else {
                int a = sm.get(0).intValue(), b = sm.get(1).intValue();
                seedMatchup = new int[]{Math.min(a, b), Math.max(a, b)};
            }
        }

        Integer gapMin = null, gapMax = null;
        JsonNode gap = n.get("seedGap");
        if (gap != null) {
            if (!gap.isObject()) {
                ctx.error("BAD_SEED_GAP", path + ".seedGap", "seedGap must be an object");
            } else {
                ctx.onlyFields(gap, path + ".seedGap", "min", "max");
                gapMin = ctx.gapBound(gap.get("min"), path + ".seedGap.min");
                gapMax = ctx.gapBound(gap.get("max"), path + ".seedGap.max");
                if (gapMin == null && gapMax == null) {
                    ctx.error("BAD_SEED_GAP", path + ".seedGap", "seedGap needs a min or a max");
                } else if (gapMin != null && gapMax != null && gapMin > gapMax) {
                    ctx.error("BAD_SEED_GAP", path + ".seedGap", "seedGap min is greater than max");
                }
            }
        }

        List<Round> rounds = null;
        JsonNode rn = n.get("rounds");
        if (rn != null) {
            EnumSet<Round> set = EnumSet.noneOf(Round.class);
            boolean bad = !rn.isArray() || rn.isEmpty();
            if (!bad) {
                for (JsonNode r : rn) {
                    Round round = ctx.enumValue(Round.class, r);
                    if (round == null || !set.add(round)) { bad = true; break; }
                }
            }
            if (bad) ctx.error("BAD_ROUNDS", path + ".rounds", "rounds must list one or more distinct rounds");
            else rounds = List.copyOf(set);   // EnumSet iterates in bracket order
        }
        return new Guard(seedMatchup, gapMin, gapMax, rounds);
    }

    private static Comparison parseCompare(JsonNode n, String path, Ctx ctx) {
        if (!n.isObject()) {
            ctx.error("MALFORMED_JSON", path, "compare must be an object");
            return null;
        }
        ctx.onlyFields(n, path, "stat", "by", "unit", "prefer", "leaderMustBe");

        String stat = ctx.string(n.get("stat"));
        RuleInput input = stat == null ? null : RuleInputCatalog.get(stat);
        if (input == null) ctx.error("UNKNOWN_STAT", path + ".stat", "Unknown statistic");

        Unit unit = ctx.enumValue(Unit.class, n.get("unit"));
        if (unit == null) {
            ctx.error("UNIT_NOT_ALLOWED", path + ".unit", "unit must be PERCENT, ABSOLUTE or STD_DEV");
        } else if (input != null && !input.allows(unit)) {
            ctx.error("UNIT_NOT_ALLOWED", path + ".unit", unit + " cannot be used with " + input.shortTitle());
        }

        double by = 0;
        JsonNode byNode = n.get("by");
        if (byNode == null || !byNode.isNumber() || !Double.isFinite(byNode.doubleValue())
                || byNode.doubleValue() < 0 || (unit != null && byNode.doubleValue() > maxThreshold(unit))) {
            ctx.error("BAD_THRESHOLD", path + ".by", "Threshold must be a number from 0 to "
                    + (unit == null ? "the unit's limit" : stripZeros(maxThreshold(unit))));
        } else if (unit != null) {
            by = roundThreshold(byNode.doubleValue(), unit);
        }

        Direction prefer = null;
        if (n.has("prefer") && !n.get("prefer").isNull()) {
            prefer = ctx.enumValue(Direction.class, n.get("prefer"));
            if (prefer == null) ctx.error("MALFORMED_JSON", path + ".prefer", "prefer must be HIGHER or LOWER");
            else if (input != null && prefer == input.defaultDirection()) prefer = null;   // normalization
        }

        Role must = null;
        if (n.has("leaderMustBe") && !n.get("leaderMustBe").isNull()) {
            must = ctx.enumValue(Role.class, n.get("leaderMustBe"));
            if (must == null) ctx.error("MALFORMED_JSON", path + ".leaderMustBe", "Unknown role");
        }
        return new Comparison(stat, by, unit, prefer, must);
    }

    private static List<FallbackStep> parseFallback(JsonNode n, Ctx ctx) {
        List<FallbackStep> steps = new ArrayList<>();
        boolean bad = n == null || !n.isArray() || n.isEmpty() || n.size() > 4;
        if (!bad) {
            for (JsonNode s : n) {
                FallbackStep step = ctx.enumValue(FallbackStep.class, s);
                if (step == null || steps.contains(step)) { bad = true; break; }
                steps.add(step);
            }
        }
        if (!bad && steps.get(steps.size() - 1) != FallbackStep.COIN_FLIP) bad = true;
        if (bad) ctx.error("BAD_FALLBACK", "$.fallback", "fallback must be 1–4 distinct steps ending in COIN_FLIP");
        return steps;
    }

    // ── Threshold bounds (§8.4) ──

    public static double maxThreshold(Unit unit) {
        return switch (unit) {
            case PERCENT -> 1000;
            case STD_DEV -> 10;
            case ABSOLUTE -> 1_000_000;
        };
    }

    static double roundThreshold(double v, Unit unit) {
        if (v == 0) return 0;
        BigDecimal d = BigDecimal.valueOf(v);
        return (unit == Unit.ABSOLUTE ? d.round(new MathContext(6, RoundingMode.HALF_UP))
                : d.setScale(2, RoundingMode.HALF_UP)).doubleValue();
    }

    static String stripZeros(double v) {
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    // ── Warnings (§13.1) ──

    private static List<Issue> warnings(RuleSet rs) {
        List<Issue> out = new ArrayList<>();
        for (int i = 0; i < rs.rules().size(); i++) {
            Rule r = rs.rules().get(i);
            Guard g = r.guard();
            boolean sameSeedOnly = g != null && g.seedGapMax() != null && g.seedGapMax() == 0;
            boolean usesSeedRole = (r.pick() == Pick.BETTER_SEED || r.pick() == Pick.WORSE_SEED)
                    || (r.compare() != null && (r.compare().leaderMustBe() == Role.BETTER_SEED
                    || r.compare().leaderMustBe() == Role.WORSE_SEED));
            if (sameSeedOnly && usesSeedRole) {
                out.add(new Issue("NEVER_FIRES", "$.rules[" + i + "]",
                        "This rule only applies when seeds are equal, but then there is no better or worse seed."));
            }
            if (g != null && g.seedMatchup() != null && g.rounds() != null
                    && g.rounds().stream().noneMatch(rd -> possible(g.seedMatchup(), rd))) {
                out.add(new Issue("NEVER_FIRES", "$.rules[" + i + "]",
                        "A " + g.seedMatchup()[0] + "-versus-" + g.seedMatchup()[1]
                        + " game cannot happen in the selected round."));
            }
            // Shadowing: an earlier unguarded rule on the same stat/unit/direction with a weaker threshold
            if (r.compare() != null) {
                for (int j = 0; j < i; j++) {
                    Rule e = rs.rules().get(j);
                    if (e.guard() == null && e.compare() != null && e.compare().leaderMustBe() == null
                            && e.compare().stat().equals(r.compare().stat())
                            && e.compare().unit() == r.compare().unit()
                            && e.compare().prefer() == r.compare().prefer()
                            && e.compare().by() <= r.compare().by()) {
                        out.add(new Issue("SHADOWED", "$.rules[" + i + "]",
                                "Rule " + (j + 1) + " already decides every game this rule could."));
                        break;
                    }
                }
            }
        }
        return out;
    }

    /** Whether a seed pairing can meet in a round of a standard bracket. */
    static boolean possible(int[] seeds, Round round) {
        if (round == Round.FIRST_FOUR) return false;                      // First Four games pair equal seeds
        if (round == Round.FINAL_FOUR || round == Round.CHAMPIONSHIP) return true;
        // Pod position of each seed in canonical bracket order; two seeds meet in round r
        // when their positions share a block of 2^r but not 2^(r-1).
        int[] order = {1, 16, 8, 9, 5, 12, 4, 13, 6, 11, 3, 14, 7, 10, 2, 15};
        int pa = -1, pb = -1;
        for (int i = 0; i < order.length; i++) {
            if (order[i] == seeds[0]) pa = i;
            if (order[i] == seeds[1]) pb = i;
        }
        int r = round.ordinal();   // ROUND_OF_64 = 1 … ELITE_8 = 4
        return (pa >> r) == (pb >> r) && (pa >> (r - 1)) != (pb >> (r - 1));
    }

    // ── Normalized output (§13.2) ──

    /** The normalized document as an ordered map (keys in §3.1 order, defaults dropped). */
    public static Map<String, Object> toMap(RuleSet rs) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schemaVersion", rs.schemaVersion());
        List<Object> rules = new ArrayList<>();
        for (Rule r : rs.rules()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id());
            if (r.label() != null) m.put("label", r.label());
            if (r.guard() != null) {
                Map<String, Object> g = new LinkedHashMap<>();
                if (r.guard().seedMatchup() != null) {
                    g.put("seedMatchup", List.of(r.guard().seedMatchup()[0], r.guard().seedMatchup()[1]));
                }
                if (r.guard().hasSeedGap()) {
                    Map<String, Object> gap = new LinkedHashMap<>();
                    if (r.guard().seedGapMin() != null) gap.put("min", r.guard().seedGapMin());
                    if (r.guard().seedGapMax() != null) gap.put("max", r.guard().seedGapMax());
                    g.put("seedGap", gap);
                }
                if (r.guard().rounds() != null) g.put("rounds", r.guard().rounds().stream().map(Enum::name).toList());
                m.put("guard", g);
            }
            if (r.compare() != null) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("stat", r.compare().stat());
                c.put("by", r.compare().by());
                c.put("unit", r.compare().unit().name());
                if (r.compare().prefer() != null) c.put("prefer", r.compare().prefer().name());
                if (r.compare().leaderMustBe() != null) c.put("leaderMustBe", r.compare().leaderMustBe().name());
                m.put("compare", c);
            }
            if (!(r.compare() != null && r.pick() == Pick.LEADER)) m.put("pick", r.pick().name());
            rules.add(m);
        }
        root.put("rules", rules);
        root.put("fallback", rs.fallback().stream().map(Enum::name).toList());
        return root;
    }

    public static String toJson(RuleSet rs) {
        return MAPPER.writeValueAsString(toMap(rs));
    }

    /** SHA-256 of the normalized document — equal rule sets hash equal. */
    public static String hash(RuleSet rs) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(toJson(rs).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ── Helpers ──

    private static final class Ctx {
        final List<Issue> errors = new ArrayList<>();

        void error(String code, String path, String message) { errors.add(new Issue(code, path, message)); }

        void onlyFields(JsonNode n, String path, String... allowed) {
            Set<String> ok = Set.of(allowed);
            for (String name : n.propertyNames()) {
                if (!ok.contains(name)) error("UNKNOWN_FIELD", path + "." + name, "Unknown property '" + name + "'");
            }
        }

        String string(JsonNode n) { return n != null && n.isString() ? n.asString() : null; }

        <E extends Enum<E>> E enumValue(Class<E> type, JsonNode n) {
            String s = string(n);
            if (s == null) return null;
            try {
                return Enum.valueOf(type, s);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }

        boolean isSeed(JsonNode n) {
            return n != null && n.isIntegralNumber() && n.intValue() >= 1 && n.intValue() <= 16;
        }

        Integer gapBound(JsonNode n, String path) {
            if (n == null || n.isNull()) return null;
            if (!n.isIntegralNumber() || n.intValue() < 0 || n.intValue() > 15) {
                error("BAD_SEED_GAP", path, "Seed gap bounds must be whole numbers from 0 to 15");
                return null;
            }
            return n.intValue();
        }
    }
}
