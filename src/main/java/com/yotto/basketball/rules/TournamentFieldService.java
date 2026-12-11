package com.yotto.basketball.rules;

import com.yotto.basketball.entity.Game;
import com.yotto.basketball.entity.Season;
import com.yotto.basketball.entity.Team;
import com.yotto.basketball.repository.GameRepository;
import com.yotto.basketball.repository.SeasonRepository;
import com.yotto.basketball.rules.RuleSet.Round;
import com.yotto.basketball.rules.TournamentField.TGame;
import com.yotto.basketball.rules.TournamentField.TeamRef;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Loads completed NCAA tournaments as {@link TournamentField}s. The bracket
 * tree is derived from the results themselves (a game's feeders are the two
 * previous-round games its teams won), so no seeding or region-pairing
 * convention has to be assumed. A tournament that is unfinished, or whose tree
 * cannot be fully linked, yields empty — the backtest only uses whole brackets.
 */
@Service
public class TournamentFieldService {

    private final SeasonRepository seasonRepository;
    private final GameRepository gameRepository;
    private final Map<Integer, Optional<TournamentField>> cache = new ConcurrentHashMap<>();

    public TournamentFieldService(SeasonRepository seasonRepository, GameRepository gameRepository) {
        this.seasonRepository = seasonRepository;
        this.gameRepository = gameRepository;
    }

    @Transactional(readOnly = true)
    public Optional<TournamentField> forYear(int year) {
        Optional<TournamentField> cached = cache.get(year);
        if (cached != null) return cached;
        Optional<TournamentField> built = seasonRepository.findByYear(year).flatMap(s -> build(year, s));
        cache.put(year, built);
        return built;
    }

    /** Seasons with a complete tournament, oldest first. */
    @Transactional(readOnly = true)
    public List<Integer> completeYears() {
        return gameRepository.findSeasonYearsByTournamentType(Game.TournamentType.NCAA_TOURNAMENT).stream()
                .sorted()
                .filter(y -> forYear(y).isPresent())
                .toList();
    }

    /**
     * The tournament as it stands right now: every Round-of-64-or-later game that
     * has gone final, complete bracket or not. Games carry no feeders (the tree is
     * only derivable once the bracket is finished), so this supports game-by-game
     * scoring but not bracket scoring. Empty when no such game has been played.
     */
    @Transactional(readOnly = true)
    public Optional<TournamentField> playedSoFar(int year) {
        Season season = seasonRepository.findByYear(year).orElse(null);
        if (season == null) return Optional.empty();
        Map<Long, TeamRef> teams = new HashMap<>();
        List<TGame> games = new ArrayList<>();
        for (Game g : gameRepository.findBySeasonIdAndTournamentTypeWithDetails(
                season.getId(), Game.TournamentType.NCAA_TOURNAMENT)) {
            Round round = roundOf(g.getTournamentRound());
            if (round == null || round == Round.FIRST_FOUR) continue;
            long home = g.getHomeTeam().getId(), away = g.getAwayTeam().getId();
            teams.putIfAbsent(home, teamRef(g.getHomeTeam(), g.getHomeSeed()));
            teams.putIfAbsent(away, teamRef(g.getAwayTeam(), g.getAwaySeed()));
            if (g.getStatus() != Game.GameStatus.FINAL || g.getHomeScore() == null || g.getAwayScore() == null
                    || g.getHomeScore().equals(g.getAwayScore())) {
                continue;
            }
            boolean homeWon = g.getHomeScore() > g.getAwayScore();
            games.add(new TGame(games.size(), round, g.getTournamentRegion(), home, away, homeWon ? home : away,
                    g.getHomeScore(), g.getAwayScore(), g.getHomeScore() + g.getAwayScore() < 10, -1, -1));
        }
        return games.isEmpty() ? Optional.empty() : Optional.of(new TournamentField(year, List.copyOf(games), Map.copyOf(teams)));
    }

    public void clearCache() {
        cache.clear();
    }

    private Optional<TournamentField> build(int year, Season season) {
        List<Game> all = gameRepository.findBySeasonIdAndTournamentTypeWithDetails(
                season.getId(), Game.TournamentType.NCAA_TOURNAMENT);

        Map<Round, List<Game>> byRound = new HashMap<>();
        for (Game g : all) {
            Round round = roundOf(g.getTournamentRound());
            if (round == null || round == Round.FIRST_FOUR) continue;
            if (g.getStatus() != Game.GameStatus.FINAL || g.getHomeScore() == null || g.getAwayScore() == null
                    || g.getHomeScore().equals(g.getAwayScore())) {
                return Optional.empty();
            }
            byRound.computeIfAbsent(round, k -> new ArrayList<>()).add(g);
        }
        int expected = 32;
        for (Round r : List.of(Round.ROUND_OF_64, Round.ROUND_OF_32, Round.SWEET_16, Round.ELITE_8,
                Round.FINAL_FOUR, Round.CHAMPIONSHIP)) {
            if (byRound.getOrDefault(r, List.of()).size() != expected) return Optional.empty();
            expected /= 2;
        }

        Map<Long, TeamRef> teams = new HashMap<>();
        Map<Long, String> regionOf = new HashMap<>();
        List<Game> first = byRound.get(Round.ROUND_OF_64);
        first.sort(Comparator.comparing((Game g) -> g.getTournamentRegion() == null ? "" : g.getTournamentRegion())
                .thenComparingInt(g -> bracketPosition(Math.min(seed(g.getHomeSeed()), seed(g.getAwaySeed())))));
        for (Game g : first) {
            teams.put(g.getHomeTeam().getId(), teamRef(g.getHomeTeam(), g.getHomeSeed()));
            teams.put(g.getAwayTeam().getId(), teamRef(g.getAwayTeam(), g.getAwaySeed()));
            regionOf.put(g.getHomeTeam().getId(), g.getTournamentRegion());
            regionOf.put(g.getAwayTeam().getId(), g.getTournamentRegion());
        }

        List<TGame> games = new ArrayList<>(63);
        Map<Long, Integer> lastWonIn = new HashMap<>();   // team id -> index of the game it most recently won
        for (Round r : List.of(Round.ROUND_OF_64, Round.ROUND_OF_32, Round.SWEET_16, Round.ELITE_8,
                Round.FINAL_FOUR, Round.CHAMPIONSHIP)) {
            List<Game> round = byRound.get(r);
            if (r != Round.ROUND_OF_64) {
                // Keep each round in the order of its feeders so the list reads top-to-bottom like a bracket
                Map<Long, Integer> order = lastWonIn;
                round.sort(Comparator.comparingInt(g -> Math.min(
                        order.getOrDefault(g.getHomeTeam().getId(), Integer.MAX_VALUE),
                        order.getOrDefault(g.getAwayTeam().getId(), Integer.MAX_VALUE))));
            }
            Map<Long, Integer> wonThisRound = new HashMap<>();
            for (Game g : round) {
                long home = g.getHomeTeam().getId(), away = g.getAwayTeam().getId();
                if (!teams.containsKey(home) || !teams.containsKey(away)) return Optional.empty();
                int feedA = -1, feedB = -1;
                if (r != Round.ROUND_OF_64) {
                    Integer fa = lastWonIn.get(home), fb = lastWonIn.get(away);
                    if (fa == null || fb == null || fa.equals(fb)) return Optional.empty();
                    feedA = fa;
                    feedB = fb;
                }
                boolean homeWon = g.getHomeScore() > g.getAwayScore();
                boolean walkover = g.getHomeScore() + g.getAwayScore() < 10;
                String region = g.getTournamentRegion() != null ? g.getTournamentRegion()
                        : (r == Round.ELITE_8 ? regionOf.get(home) : null);
                int index = games.size();
                games.add(new TGame(index, r, region, home, away, homeWon ? home : away,
                        g.getHomeScore(), g.getAwayScore(), walkover, feedA, feedB));
                wonThisRound.put(homeWon ? home : away, index);
            }
            lastWonIn = wonThisRound;
        }
        return Optional.of(new TournamentField(year, List.copyOf(games), Map.copyOf(teams)));
    }

    private static int seed(Integer seed) { return seed == null ? 99 : seed; }

    /** Top-to-bottom position of a first-round game in a region, keyed by its better seed. */
    private static int bracketPosition(int betterSeed) {
        int[] order = {1, 8, 5, 4, 6, 3, 7, 2};
        for (int i = 0; i < order.length; i++) if (order[i] == betterSeed) return i;
        return order.length;
    }

    private static TeamRef teamRef(Team t, Integer seed) {
        String abbr = t.getAbbreviation() != null && !t.getAbbreviation().isBlank() ? t.getAbbreviation() : t.getName();
        return new TeamRef(t.getId(), t.getName(), abbr, t.getLogoUrl(), seed == null ? 0 : seed);
    }

    /** Maps the scraped round text ("1st Round", "Sweet 16", …) to the language's rounds. */
    static Round roundOf(String text) {
        if (text == null) return null;
        String t = text.trim().toLowerCase(java.util.Locale.ROOT);
        if (t.startsWith("first four")) return Round.FIRST_FOUR;
        if (t.startsWith("1st round") || t.startsWith("first round")) return Round.ROUND_OF_64;
        if (t.startsWith("2nd round") || t.startsWith("second round")) return Round.ROUND_OF_32;
        if (t.startsWith("sweet 16") || t.startsWith("sweet sixteen")) return Round.SWEET_16;
        if (t.startsWith("elite 8") || t.startsWith("elite eight")) return Round.ELITE_8;
        if (t.startsWith("final four")) return Round.FINAL_FOUR;
        if (t.startsWith("national championship") || t.startsWith("championship")) return Round.CHAMPIONSHIP;
        return null;
    }
}
