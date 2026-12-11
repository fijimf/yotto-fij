package com.yotto.basketball.rules;

import com.yotto.basketball.rules.RuleSet.FallbackStep;
import com.yotto.basketball.rules.RuleSet.Round;
import com.yotto.basketball.rules.RuleSet.Rule;
import com.yotto.basketball.rules.RuleSetEvaluator.Decision;
import com.yotto.basketball.rules.RuleSetEvaluator.Matchup;
import com.yotto.basketball.rules.RuleSetEvaluator.Outcome;
import com.yotto.basketball.rules.RuleSetEvaluator.Step;
import com.yotto.basketball.rules.TournamentField.TGame;
import com.yotto.basketball.rules.TournamentField.TeamRef;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Runs a rule set against every completed tournament on file, both ways a
 * pool can be scored:
 * <ul>
 *   <li><b>Game accuracy</b> — the rule set picks each game that was actually
 *       played (Round of 64 on); one point per correct pick.</li>
 *   <li><b>Bracket</b> — the rule set fills out a bracket from the Round of 64
 *       field, its own picks advancing; a slot scores 1-2-4-8-16-32 when the
 *       picked winner is the team that really won that slot.</li>
 * </ul>
 * Pure computation over cached frames and fields: ~400 decisions per rule set.
 */
@Service
public class BacktestService {

    public static final int BRACKET_MAX = 192;

    private final TournamentFieldService fieldService;
    private final StatFrameService frameService;

    public BacktestService(TournamentFieldService fieldService, StatFrameService frameService) {
        this.fieldService = fieldService;
        this.frameService = frameService;
    }

    // ── Result model (serialized as the /api/rules/backtest payload) ──

    public record Result(Totals totals, List<Benchmark> benchmarks, List<RuleStat> rules,
                         List<FallbackStat> fallback, List<RoundStat> rounds, List<SeasonResult> seasons) {}

    public record Totals(int seasons, int games, int correct, int bracketPoints, int bracketMax,
                         int decidedByRules, int decidedByCoin, int championsCorrect) {}

    public record Benchmark(String key, String label, int games, int correct, int bracketPoints,
                            List<Integer> seasonCorrect, List<Integer> seasonPoints) {}

    /** How one rule behaved over the actual games. {@code reached} = games no earlier rule decided. */
    public record RuleStat(String id, int reached, int guardSkipped, int missing, int noFire,
                           int unbound, int fired, int correct) {}

    public record FallbackStat(String step, int decided, int correct) {}

    public record RoundStat(String round, String label, int games, int correct) {}

    public record SeasonResult(int year, String freezeDate, int games, int correct, int bracketPoints,
                               Map<Long, TeamRef> teams, TeamPick champion, List<TeamPick> finalFour,
                               List<GameResult> gameResults, List<SlotResult> bracket) {}

    public record TeamPick(long team, long actual, boolean correct) {}

    /** One actually-played game. {@code by} is the deciding rule id, or "F:STEP" for a fallback step. */
    public record GameResult(int index, String round, String region, long a, long b,
                             Integer scoreA, Integer scoreB, long winner, long pick, String by,
                             boolean correct, boolean walkover, List<StepView> steps) {}

    public record StepView(String rule, String outcome, Long leader, Double leaderValue,
                           Double trailerValue, Double advantage) {}

    /** One bracket slot as the rule set filled it. */
    public record SlotResult(int index, String round, String region, long a, long b, long pick,
                             String by, long actual, boolean correct, boolean walkover) {}

    // ── Benchmarks ──

    public static final RuleSet CHALK = new RuleSet(1, List.of(),
            List.of(FallbackStep.BETTER_SEED, FallbackStep.FAVORITE, FallbackStep.COIN_FLIP));
    public static final RuleSet FAVORITE = new RuleSet(1, List.of(),
            List.of(FallbackStep.FAVORITE, FallbackStep.COIN_FLIP));
    private static final RuleSet COIN = new RuleSet(1, List.of(), List.of(FallbackStep.COIN_FLIP));

    public List<Integer> seasons() {
        return fieldService.completeYears().stream()
                .filter(y -> frameService.forTournament(y).isPresent())
                .toList();
    }

    public Result run(RuleSet ruleSet) {
        List<Integer> years = seasons();
        Map<String, int[]> ruleCounts = new LinkedHashMap<>();   // reached, guard, missing, noFire, unbound, fired, correct
        for (Rule r : ruleSet.rules()) ruleCounts.put(r.id(), new int[7]);
        Map<FallbackStep, int[]> fallbackCounts = new LinkedHashMap<>();
        for (FallbackStep s : ruleSet.fallback()) fallbackCounts.put(s, new int[2]);
        Map<Round, int[]> roundCounts = new LinkedHashMap<>();
        for (Round r : Round.values()) if (r != Round.FIRST_FOUR) roundCounts.put(r, new int[2]);

        List<SeasonResult> seasons = new ArrayList<>();
        int games = 0, correct = 0, points = 0, byRules = 0, byCoin = 0, champs = 0;

        for (int year : years) {
            TournamentField field = fieldService.forYear(year).orElseThrow();
            StatFrame frame = frameService.forTournament(year).orElseThrow();
            String coin = "backtest:" + year;

            List<GameResult> gameResults = new ArrayList<>(field.games().size());
            int seasonGames = 0, seasonCorrect = 0;
            for (TGame g : field.games()) {
                Decision d = decide(ruleSet, field, frame, g.teamA(), g.teamB(), g.round(), coin);
                boolean right = d.winnerTeamId() == g.winner();
                List<StepView> steps = new ArrayList<>(d.steps().size());
                for (Step s : d.steps()) {
                    steps.add(new StepView(s.ruleId(), s.outcome().name(), s.leaderTeamId(),
                            s.leaderValue(), s.trailerValue(), finite(s.advantage())));
                }
                gameResults.add(new GameResult(g.index(), g.round().name(), g.region(), g.teamA(), g.teamB(),
                        g.scoreA(), g.scoreB(), g.winner(), d.winnerTeamId(), by(d), right, g.walkover(), steps));
                if (g.walkover()) continue;

                seasonGames++;
                if (right) seasonCorrect++;
                int[] rc = roundCounts.get(g.round());
                rc[0]++;
                if (right) rc[1]++;
                for (Step s : d.steps()) {
                    int[] c = ruleCounts.get(s.ruleId());
                    c[0]++;
                    c[1 + s.outcome().ordinal()]++;   // Outcome order matches the count layout
                    if (s.outcome() == Outcome.FIRED && right) c[6]++;
                }
                if (d.byRule()) {
                    byRules++;
                } else {
                    int[] c = fallbackCounts.get(d.fallbackStep());
                    c[0]++;
                    if (right) c[1]++;
                    if (d.fallbackStep() == FallbackStep.COIN_FLIP) byCoin++;
                }
            }

            Bracket bracket = fillBracket(ruleSet, field, frame, coin);
            TGame title = field.championship();
            long champPick = bracket.picks[title.index()];
            List<TeamPick> finalFour = new ArrayList<>();
            for (TGame g : field.games()) {
                if (g.round() != Round.ELITE_8) continue;
                long pick = bracket.picks[g.index()];
                finalFour.add(new TeamPick(pick, g.winner(), pick == g.winner()));
            }
            if (champPick == title.winner()) champs++;

            seasons.add(new SeasonResult(year, frame.freezeDate().toString(), seasonGames, seasonCorrect,
                    bracket.points, field.teams(), new TeamPick(champPick, title.winner(), champPick == title.winner()),
                    finalFour, gameResults, bracket.slots));
            games += seasonGames;
            correct += seasonCorrect;
            points += bracket.points;
        }

        List<RuleStat> ruleStats = new ArrayList<>();
        ruleCounts.forEach((id, c) -> ruleStats.add(new RuleStat(id, c[0], c[1], c[2], c[3], c[4], c[5], c[6])));
        List<FallbackStat> fallbackStats = new ArrayList<>();
        fallbackCounts.forEach((s, c) -> fallbackStats.add(new FallbackStat(s.name(), c[0], c[1])));
        List<RoundStat> roundStats = new ArrayList<>();
        roundCounts.forEach((r, c) -> roundStats.add(new RoundStat(r.name(), r.label(), c[0], c[1])));

        return new Result(
                new Totals(years.size(), games, correct, points, BRACKET_MAX * years.size(), byRules, byCoin, champs),
                List.of(benchmark("chalk", "Chalk", CHALK, years),
                        benchmark("favorite", "Massey favorite", FAVORITE, years),
                        benchmark("coin", "Coin flip", COIN, years)),
                ruleStats, fallbackStats, roundStats, seasons);
    }

    /** One rule set's score over one tournament. {@code bracketPoints} is null until the bracket is complete. */
    public record SeasonScore(int games, int correct, Integer bracketPoints) {}

    /**
     * Scores a rule set on one season without building traces — the leaderboard's
     * unit of work. Works mid-tournament: games are counted as they go final, and
     * bracket points appear once the whole bracket has been played. Empty when the
     * season has no frozen stats or no played tournament games yet.
     */
    public Optional<SeasonScore> scoreSeason(RuleSet ruleSet, int year, String coinContext) {
        StatFrame frame = frameService.forTournament(year).orElse(null);
        if (frame == null) return Optional.empty();
        TournamentField complete = fieldService.forYear(year).orElse(null);
        TournamentField field = complete != null ? complete : fieldService.playedSoFar(year).orElse(null);
        if (field == null) return Optional.empty();
        int games = 0, correct = 0;
        for (TGame g : field.games()) {
            if (g.walkover()) continue;
            games++;
            if (decide(ruleSet, field, frame, g.teamA(), g.teamB(), g.round(), coinContext).winnerTeamId() == g.winner()) correct++;
        }
        Integer points = complete != null ? fillBracket(ruleSet, complete, frame, coinContext).points : null;
        return Optional.of(new SeasonScore(games, correct, points));
    }

    private Benchmark benchmark(String key, String label, RuleSet rs, List<Integer> years) {
        int games = 0, correct = 0, points = 0;
        List<Integer> seasonCorrect = new ArrayList<>(), seasonPoints = new ArrayList<>();
        for (int year : years) {
            TournamentField field = fieldService.forYear(year).orElseThrow();
            StatFrame frame = frameService.forTournament(year).orElseThrow();
            String coin = "backtest:" + year;
            int c = 0;
            for (TGame g : field.games()) {
                if (g.walkover()) continue;
                games++;
                if (decide(rs, field, frame, g.teamA(), g.teamB(), g.round(), coin).winnerTeamId() == g.winner()) c++;
            }
            int p = fillBracket(rs, field, frame, coin).points;
            correct += c;
            points += p;
            seasonCorrect.add(c);
            seasonPoints.add(p);
        }
        return new Benchmark(key, label, games, correct, points, seasonCorrect, seasonPoints);
    }

    private record Bracket(long[] picks, int points, List<SlotResult> slots) {}

    private static Bracket fillBracket(RuleSet ruleSet, TournamentField field, StatFrame frame, String coin) {
        long[] picks = new long[field.games().size()];
        List<SlotResult> slots = new ArrayList<>(picks.length);
        int points = 0;
        for (TGame g : field.games()) {   // list order guarantees feeders come first
            long a = g.feedA() < 0 ? g.teamA() : picks[g.feedA()];
            long b = g.feedB() < 0 ? g.teamB() : picks[g.feedB()];
            long pick;
            String by;
            if (g.walkover() && g.feedA() < 0) {
                pick = g.winner();   // nobody could have picked an unplayed game: the bye advances
                by = "BYE";
            } else {
                Decision d = decide(ruleSet, field, frame, a, b, g.round(), coin);
                pick = d.winnerTeamId();
                by = by(d);
            }
            picks[g.index()] = pick;
            boolean right = pick == g.winner();
            if (right && !g.walkover()) points += g.round().bracketPoints();
            slots.add(new SlotResult(g.index(), g.round().name(), g.region(), a, b, pick, by, g.winner(), right, g.walkover()));
        }
        return new Bracket(picks, points, slots);
    }

    private static Decision decide(RuleSet rs, TournamentField field, StatFrame frame,
                                   long a, long b, Round round, String coin) {
        return RuleSetEvaluator.decide(rs,
                new Matchup(a, b, seedOf(field, a), seedOf(field, b), round), frame, coin);
    }

    private static Integer seedOf(TournamentField field, long team) {
        TeamRef t = field.teams().get(team);
        return t == null || t.seed() <= 0 ? null : t.seed();
    }

    private static String by(Decision d) {
        return d.byRule() ? d.ruleId() : "F:" + d.fallbackStep().name();
    }

    /** JSON has no Infinity; an infinite percent lead is reported as null with the outcome still FIRED. */
    private static Double finite(Double v) {
        return v == null || !Double.isFinite(v) ? null : v;
    }

    /** Convenience for callers holding raw JSON. */
    public Optional<Result> run(RuleSetParser.Result parsed) {
        return parsed.ok() ? Optional.of(run(parsed.ruleSet())) : Optional.empty();
    }
}
