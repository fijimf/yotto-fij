package com.yotto.basketball.rules;

import com.yotto.basketball.rules.RuleSet.Comparison;
import com.yotto.basketball.rules.RuleSet.Direction;
import com.yotto.basketball.rules.RuleSet.FallbackStep;
import com.yotto.basketball.rules.RuleSet.Guard;
import com.yotto.basketball.rules.RuleSet.Pick;
import com.yotto.basketball.rules.RuleSet.Role;
import com.yotto.basketball.rules.RuleSet.Round;
import com.yotto.basketball.rules.RuleSet.Rule;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure evaluator for rule sets (§4). No I/O, no clock, no RNG state: all data
 * arrives in the {@link StatFrame}, all randomness derives from the coin
 * context. Guarantees totality, symmetry in the two teams, and determinism.
 */
public final class RuleSetEvaluator {

    private RuleSetEvaluator() {}

    /** An unordered pair of teams; seeds and round are null outside a seeded bracket. */
    public record Matchup(long teamA, long teamB, Integer seedA, Integer seedB, Round round) {}

    public enum Outcome { SKIPPED_GUARD, SKIPPED_MISSING, NO_FIRE, SKIPPED_UNBOUND, FIRED }

    /**
     * One rule's visit. For comparisons that had data, {@code leaderTeamId} is the
     * candidate leader with values {@code leaderValue}/{@code trailerValue};
     * {@code advantage} is in the comparison's unit.
     */
    public record Step(String ruleId, Outcome outcome, Long leaderTeamId,
                       Double leaderValue, Double trailerValue, Double advantage) {}

    public record Decision(long winnerTeamId, String ruleId, FallbackStep fallbackStep, List<Step> steps) {
        public boolean byRule() { return ruleId != null; }
    }

    public static Decision decide(RuleSet ruleSet, Matchup m, StatFrame frame, String coinContext) {
        Roles roles = Roles.bind(m, frame);
        List<Step> steps = new ArrayList<>(ruleSet.rules().size());

        for (Rule rule : ruleSet.rules()) {
            if (rule.guard() != null && !guardHolds(rule.guard(), m)) {
                steps.add(new Step(rule.id(), Outcome.SKIPPED_GUARD, null, null, null, null));
                continue;
            }
            Long leader = null, trailer = null;
            Lead lead = null;
            if (rule.compare() != null) {
                lead = lead(rule.compare(), m, frame);
                if (lead == null) {
                    steps.add(new Step(rule.id(), Outcome.SKIPPED_MISSING, null, null, null, null));
                    continue;
                }
                boolean fires = lead.leader != null && lead.advantage > rule.compare().by();
                if (fires && rule.compare().leaderMustBe() != null) {
                    Long required = roles.resolve(rule.compare().leaderMustBe());
                    fires = required != null && required.equals(lead.leader);
                }
                if (!fires) {
                    steps.add(lead.step(rule.id(), Outcome.NO_FIRE));
                    continue;
                }
                leader = lead.leader;
                trailer = leader == m.teamA() ? m.teamB() : m.teamA();
            }
            Long winner = switch (rule.pick()) {
                case LEADER -> leader;
                case TRAILER -> trailer;
                default -> roles.resolve(rule.pick().role());
            };
            if (winner == null) {
                steps.add(lead != null ? lead.step(rule.id(), Outcome.SKIPPED_UNBOUND)
                        : new Step(rule.id(), Outcome.SKIPPED_UNBOUND, null, null, null, null));
                continue;
            }
            steps.add(lead != null ? lead.step(rule.id(), Outcome.FIRED)
                    : new Step(rule.id(), Outcome.FIRED, null, null, null, null));
            return new Decision(winner, rule.id(), null, steps);
        }

        for (FallbackStep step : ruleSet.fallback()) {
            Long winner = step == FallbackStep.COIN_FLIP
                    ? Long.valueOf(coinFlip(coinContext, m.teamA(), m.teamB()))
                    : roles.resolve(step.role());
            if (winner != null) return new Decision(winner, null, step, steps);
        }
        // Unreachable for a parsed rule set (fallback always ends in COIN_FLIP); kept for totality.
        return new Decision(coinFlip(coinContext, m.teamA(), m.teamB()), null, FallbackStep.COIN_FLIP, steps);
    }

    // ── Roles (§6) ──

    private record Roles(Long betterSeed, Long worseSeed, Long favorite, Long underdog) {

        static Roles bind(Matchup m, StatFrame frame) {
            Long better = null, worse = null;
            if (m.seedA() != null && m.seedB() != null && !m.seedA().equals(m.seedB())) {
                boolean aBetter = m.seedA() < m.seedB();
                better = aBetter ? m.teamA() : m.teamB();
                worse = aBetter ? m.teamB() : m.teamA();
            }
            Long fav = null, dog = null;
            double ra = frame.value(m.teamA(), RuleInputCatalog.REFERENCE_RATING);
            double rb = frame.value(m.teamB(), RuleInputCatalog.REFERENCE_RATING);
            if (Double.isFinite(ra) && Double.isFinite(rb) && ra != rb) {
                fav = ra > rb ? m.teamA() : m.teamB();
                dog = ra > rb ? m.teamB() : m.teamA();
            }
            return new Roles(better, worse, fav, dog);
        }

        Long resolve(Role role) {
            return switch (role) {
                case BETTER_SEED -> betterSeed;
                case WORSE_SEED -> worseSeed;
                case FAVORITE -> favorite;
                case UNDERDOG -> underdog;
            };
        }
    }

    // ── Guards (§7) ──

    private static boolean guardHolds(Guard g, Matchup m) {
        boolean seeded = m.seedA() != null && m.seedB() != null;
        if (g.seedMatchup() != null) {
            if (!seeded) return false;
            int lo = Math.min(m.seedA(), m.seedB()), hi = Math.max(m.seedA(), m.seedB());
            if (lo != g.seedMatchup()[0] || hi != g.seedMatchup()[1]) return false;
        }
        if (g.hasSeedGap()) {
            if (!seeded) return false;
            int gap = Math.abs(m.seedA() - m.seedB());
            if (g.seedGapMin() != null && gap < g.seedGapMin()) return false;
            if (g.seedGapMax() != null && gap > g.seedGapMax()) return false;
        }
        if (g.rounds() != null && (m.round() == null || !g.rounds().contains(m.round()))) return false;
        return true;
    }

    // ── Comparisons (§8) ──

    /** {@code leader} is null when the two values are equal (nobody leads). */
    private record Lead(Long leader, double leaderValue, double trailerValue, double advantage) {
        Step step(String ruleId, Outcome outcome) {
            return new Step(ruleId, outcome, leader, leaderValue, trailerValue,
                    Double.isNaN(advantage) ? null : advantage);
        }
    }

    /** The lead for one comparison, or null when data is missing (§8.5). */
    private static Lead lead(Comparison c, Matchup m, StatFrame frame) {
        RuleInput input = RuleInputCatalog.get(c.stat());
        if (input == null) return null;
        double a, b;
        if (input.kind() == RuleInput.Kind.SEED) {
            if (m.seedA() == null || m.seedB() == null) return null;
            a = m.seedA();
            b = m.seedB();
        } else {
            a = frame.value(m.teamA(), c.stat());
            b = frame.value(m.teamB(), c.stat());
        }
        return lead(a, b, m.teamA(), m.teamB(), c.unit(),
                c.prefer() != null ? c.prefer() : input.defaultDirection(),
                input.ratioScale(), frame.stddev(c.stat()));
    }

    /** Shared with the stat explorer so its curves use exactly the evaluator's arithmetic. */
    static Lead lead(double a, double b, long teamA, long teamB, RuleSet.Unit unit,
                     Direction dir, boolean ratioScale, double sigma) {
        if (!Double.isFinite(a) || !Double.isFinite(b)) return null;
        if (a == b) return new Lead(null, a, b, 0);
        boolean aLeads = dir == Direction.HIGHER ? a > b : a < b;
        double l = aLeads ? a : b, t = aLeads ? b : a;
        double diff = Math.abs(l - t);
        double advantage;
        switch (unit) {
            case ABSOLUTE -> advantage = diff;
            case STD_DEV -> {
                if (!Double.isFinite(sigma) || sigma <= 0) return null;
                advantage = diff / sigma;
            }
            case PERCENT -> {
                if (!ratioScale || l < 0 || t < 0) return null;
                double base = Math.min(l, t);
                advantage = base == 0 ? Double.POSITIVE_INFINITY : 100.0 * diff / base;
            }
            default -> throw new IllegalStateException();
        }
        return new Lead(aLeads ? teamA : teamB, l, t, advantage);
    }

    /** Advantage of the leader for (a, b) in a unit, or NaN when undefined; sign-free. Leader side via {@code aLeads}. */
    public record LeadValue(boolean aLeads, double advantage) {}

    public static LeadValue leadValue(double a, double b, RuleSet.Unit unit, Direction dir,
                                      boolean ratioScale, double sigma) {
        Lead l = lead(a, b, 1, 2, unit, dir, ratioScale, sigma);
        if (l == null || l.leader == null) return null;
        return new LeadValue(l.leader == 1L, l.advantage);
    }

    // ── Coin (§10.2) ──

    public static long coinFlip(String coinContext, long teamA, long teamB) {
        long lo = Math.min(teamA, teamB), hi = Math.max(teamA, teamB);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((coinContext + "|" + lo + "|" + hi).getBytes(StandardCharsets.UTF_8));
            return (digest[0] & 1) == 0 ? lo : hi;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
