package com.yotto.basketball.rules;

import com.yotto.basketball.rules.RuleSet.Direction;
import com.yotto.basketball.rules.RuleSet.Unit;
import com.yotto.basketball.rules.RuleSetEvaluator.LeadValue;
import com.yotto.basketball.rules.TournamentField.TGame;
import com.yotto.basketball.rules.TournamentField.TeamRef;
import com.yotto.basketball.service.StatMath;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Read models for the rule builder's stat explorer: for every input, how often
 * the team that led it won a tournament game, and — per input on demand — the
 * Division I distribution, where the tournament field sits in it, and every
 * historical tournament matchup's lead in each unit (the raw material for the
 * "how big a lead should I require?" curve).
 *
 * <p>All leads use the evaluator's own arithmetic, so what the explorer shows
 * is exactly what a one-rule rule set would do.
 */
@Service
public class RuleExplorerService {

    private final BacktestService backtestService;
    private final TournamentFieldService fieldService;
    private final StatFrameService frameService;

    private volatile List<InputSummary> summaries;
    private final Map<String, InputDetail> details = new ConcurrentHashMap<>();

    public RuleExplorerService(BacktestService backtestService, TournamentFieldService fieldService,
                               StatFrameService frameService) {
        this.backtestService = backtestService;
        this.fieldService = fieldService;
        this.frameService = frameService;
    }

    /**
     * @param leaderWins games where the team leading this input (catalog direction, any margin) won
     * @param stddev     Division I standard deviation in the most recent tournament frame (null for seed)
     */
    public record InputSummary(RuleInput input, int games, int leaderWins, Double mean, Double stddev) {}

    /**
     * @param field  the most recent tournament's teams and their values, for the distribution overlay
     * @param leads  one row per historical tournament game where both teams had a value and one led
     */
    public record InputDetail(RuleInput input, int season, Double mean, Double stddev,
                              double[] binEdges, int[] binCounts, List<FieldTeam> field, List<LeadRow> leads) {}

    public record FieldTeam(String name, String abbr, int seed, double value) {}

    /**
     * @param abs/sd/pct the leader's advantage in each unit (pct null when undefined or infinite)
     * @param won        whether the leader won the game
     */
    public record LeadRow(int year, String round, String leader, int leaderSeed, String trailer,
                          int trailerSeed, double abs, Double sd, Double pct, boolean won) {}

    public List<InputSummary> summaries() {
        List<InputSummary> s = summaries;
        if (s == null) {
            s = RuleInputCatalog.all().stream().map(this::summarize).toList();
            summaries = s;
        }
        return s;
    }

    public InputDetail detail(String name) {
        RuleInput input = RuleInputCatalog.get(name);
        if (input == null) throw new jakarta.persistence.EntityNotFoundException("Unknown statistic: " + name);
        return details.computeIfAbsent(name, k -> buildDetail(input));
    }

    public void clearCache() {
        summaries = null;
        details.clear();
    }

    private InputSummary summarize(RuleInput input) {
        int games = 0, wins = 0;
        for (LeadRow row : leads(input)) {
            games++;
            if (row.won()) wins++;
        }
        List<Integer> years = backtestService.seasons();
        StatFrame latest = years.isEmpty() ? null
                : frameService.forTournament(years.get(years.size() - 1)).orElse(null);
        return new InputSummary(input, games, wins,
                latest == null ? null : nullIfNaN(latest.mean(input.name())),
                latest == null ? null : nullIfNaN(latest.stddev(input.name())));
    }

    private InputDetail buildDetail(RuleInput input) {
        List<Integer> years = backtestService.seasons();
        List<LeadRow> leads = leads(input);
        if (years.isEmpty()) {
            return new InputDetail(input, 0, null, null, new double[0], new int[0], List.of(), leads);
        }
        int latest = years.get(years.size() - 1);
        StatFrame frame = frameService.forTournament(latest).orElseThrow();
        TournamentField field = fieldService.forYear(latest).orElseThrow();

        List<FieldTeam> fieldTeams = new ArrayList<>();
        for (TeamRef t : field.teams().values()) {
            double v = value(input, frame, t);
            if (Double.isFinite(v)) fieldTeams.add(new FieldTeam(t.name(), t.abbr(), t.seed(), v));
        }
        fieldTeams.sort(Comparator.comparingDouble(FieldTeam::value));

        if (input.kind() == RuleInput.Kind.SEED) {
            return new InputDetail(input, latest, null, null, new double[0], new int[0], fieldTeams, leads);
        }
        double[] all = frame.teamIds().stream()
                .mapToDouble(id -> frame.value(id, input.name()))
                .filter(Double::isFinite)
                .toArray();
        StatMath.Histogram h = StatMath.histogram(all);
        return new InputDetail(input, latest, nullIfNaN(frame.mean(input.name())), nullIfNaN(frame.stddev(input.name())),
                h.binEdges(), h.binCounts(), fieldTeams, leads);
    }

    private List<LeadRow> leads(RuleInput input) {
        List<LeadRow> rows = new ArrayList<>();
        Direction dir = input.defaultDirection();
        for (int year : backtestService.seasons()) {
            TournamentField field = fieldService.forYear(year).orElseThrow();
            StatFrame frame = frameService.forTournament(year).orElseThrow();
            double sigma = frame.stddev(input.name());
            for (TGame g : field.games()) {
                if (g.walkover()) continue;
                TeamRef ta = field.teams().get(g.teamA()), tb = field.teams().get(g.teamB());
                double a = value(input, frame, ta), b = value(input, frame, tb);
                LeadValue abs = RuleSetEvaluator.leadValue(a, b, Unit.ABSOLUTE, dir, input.ratioScale(), sigma);
                if (abs == null) continue;
                LeadValue sd = input.allows(Unit.STD_DEV)
                        ? RuleSetEvaluator.leadValue(a, b, Unit.STD_DEV, dir, input.ratioScale(), sigma) : null;
                LeadValue pct = input.allows(Unit.PERCENT)
                        ? RuleSetEvaluator.leadValue(a, b, Unit.PERCENT, dir, input.ratioScale(), sigma) : null;
                TeamRef leader = abs.aLeads() ? ta : tb, trailer = abs.aLeads() ? tb : ta;
                rows.add(new LeadRow(year, g.round().name(), leader.abbr(), leader.seed(), trailer.abbr(),
                        trailer.seed(), abs.advantage(),
                        sd == null ? null : sd.advantage(),
                        pct == null || !Double.isFinite(pct.advantage()) ? null : pct.advantage(),
                        g.winner() == leader.id()));
            }
        }
        return rows;
    }

    private static double value(RuleInput input, StatFrame frame, TeamRef team) {
        if (input.kind() == RuleInput.Kind.SEED) return team.seed() > 0 ? team.seed() : Double.NaN;
        return frame.value(team.id(), input.name());
    }

    private static Double nullIfNaN(double v) { return Double.isFinite(v) ? v : null; }
}
