package com.yotto.basketball.rules;

import com.yotto.basketball.rules.BacktestService.SeasonScore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * "Can You Beat Chalk?" — leaderboard entries and standings.
 *
 * <p>A user enters one rule set per season. Entering copies the document, and
 * the copy can be replaced or withdrawn until the season's NCAA tournament
 * tips off; from then on entries are frozen and their rules become public.
 * Standings always include two benchmark rows, Chalk and the Massey favorite.
 *
 * <p>Two boards: the <b>live</b> board scores the entry season's tournament as
 * games go final, and the <b>tune-up</b> board ranks the same entries on the
 * past tournaments everyone can study in the builder.
 */
@Service
public class BeatChalkService {

    private static final int MAX_NAME = 60;

    private final JdbcTemplate jdbc;
    private final BacktestService backtestService;
    private final Clock clock;
    private final Map<String, Board> boards = new ConcurrentHashMap<>();

    public BeatChalkService(JdbcTemplate jdbc, BacktestService backtestService, Clock clock) {
        this.jdbc = jdbc;
        this.backtestService = backtestService;
        this.clock = clock;
    }

    /**
     * @param seasonYear the season entries are for: the newest season on file (null when there is none)
     * @param lockTime   first NCAA tournament tip of that season, UTC; null until the bracket is scraped
     */
    public record Window(Integer seasonYear, boolean open, LocalDateTime lockTime) {}

    public record Entry(long id, String name, String definition, String hash, String updatedAt) {}

    /**
     * @param benchmark true for the Chalk / Massey rows
     * @param rulesUrl  builder link that loads the entry's rules; null while entries are still hidden
     * @param delta     games right minus Chalk's
     */
    public record Row(int rank, boolean benchmark, long entryId, String name, String username,
                      int games, int correct, double pct, int delta, Integer bracketPoints, String rulesUrl) {}

    /** @param seasons tournament years the board is scored on; empty means nothing to score yet */
    public record Board(int seasonYear, List<Integer> seasons, boolean hasBracketPoints,
                        int entries, boolean revealed, List<Row> rows) {}

    // ── Entry window ──

    @Transactional(readOnly = true)
    public Window window() {
        Integer year = jdbc.queryForObject("SELECT MAX(year) FROM seasons", Integer.class);
        if (year == null) return new Window(null, false, null);
        Timestamp firstTip = jdbc.queryForObject(
                "SELECT MIN(g.game_date) FROM games g JOIN seasons s ON s.id = g.season_id "
                        + "WHERE s.year = ? AND g.tournament_type = 'NCAA_TOURNAMENT'", Timestamp.class, year);
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (firstTip == null) {
            // Fail closed: the real lock comes from scraped bracket data, so if that data is
            // missing (scrape down, games untagged) entries must not stay open into the
            // tournament. Past the backstop the window is shut, with no lock time to show.
            return new Window(year, now.isBefore(backstopLock(year)), null);
        }
        LocalDateTime lock = firstTip.toLocalDateTime();   // game dates are stored as UTC
        return new Window(year, now.isBefore(lock), lock);
    }

    /**
     * Latest moment entries may stay open when no bracket is on file: noon Eastern on the
     * Tuesday after Selection Sunday, hours before the First Four tips. Selection Sunday
     * has been the Sunday falling on March 11–17 every year on file. Returned in UTC.
     */
    static LocalDateTime backstopLock(int seasonYear) {
        java.time.LocalDate sunday = java.time.LocalDate.of(seasonYear, 3, 11)
                .with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.SUNDAY));
        return sunday.plusDays(2).atTime(12, 0).atZone(java.time.ZoneId.of("America/New_York"))
                .withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    // ── Entries ──

    @Transactional(readOnly = true)
    public Optional<Entry> myEntry(long userId) {
        Window w = window();
        if (w.seasonYear() == null) return Optional.empty();
        return jdbc.query("SELECT id, name, definition::text, definition_hash, updated_at FROM rule_entries "
                        + "WHERE user_id = ? AND season_year = ?",
                (rs, i) -> new Entry(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getTimestamp(5).toLocalDateTime().toString()),
                userId, w.seasonYear()).stream().findFirst();
    }

    /** Enters (or replaces the user's entry for) the current season. */
    @Transactional
    public Entry enter(long userId, String name, String definitionJson) {
        Window w = requireOpen();
        String cleanName = name == null ? "" : name.strip();
        if (cleanName.isEmpty() || cleanName.length() > MAX_NAME || cleanName.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Give your entry a name of 1 to " + MAX_NAME + " characters");
        }
        RuleSetParser.Result parsed = RuleSetParser.parse(definitionJson);
        if (!parsed.ok()) {
            throw new IllegalArgumentException("Rule set is not valid: " + parsed.errors().get(0).message());
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now(clock));
        jdbc.update("INSERT INTO rule_entries (user_id, season_year, name, definition, definition_hash, entered_at, updated_at) "
                        + "VALUES (?, ?, ?, ?::jsonb, ?, ?, ?) "
                        + "ON CONFLICT (user_id, season_year) DO UPDATE SET name = EXCLUDED.name, "
                        + "definition = EXCLUDED.definition, definition_hash = EXCLUDED.definition_hash, updated_at = EXCLUDED.updated_at",
                userId, w.seasonYear(), cleanName, RuleSetParser.toJson(parsed.ruleSet()),
                RuleSetParser.hash(parsed.ruleSet()), now, now);
        clearCache();
        return myEntry(userId).orElseThrow();
    }

    @Transactional
    public void withdraw(long userId) {
        Window w = requireOpen();
        jdbc.update("DELETE FROM rule_entries WHERE user_id = ? AND season_year = ?", userId, w.seasonYear());
        clearCache();
    }

    private Window requireOpen() {
        Window w = window();
        if (w.seasonYear() == null) throw new IllegalArgumentException("There is no season to enter yet");
        if (!w.open()) {
            throw new IllegalArgumentException("Entries for the " + w.seasonYear()
                    + " tournament are locked — it has already tipped off");
        }
        return w;
    }

    // ── Standings ──

    /** The entry season's own tournament, scored as far as it has been played. */
    public Board live() {
        Window w = window();
        if (w.seasonYear() == null) return new Board(0, List.of(), false, 0, false, List.of());
        return boards.computeIfAbsent("live:" + w.seasonYear() + ":" + w.open(),
                k -> build(w, List.of(w.seasonYear()), true));
    }

    /** The same entries on every completed tournament before the entry season. */
    public Board tuneUp() {
        Window w = window();
        if (w.seasonYear() == null) return new Board(0, List.of(), false, 0, false, List.of());
        List<Integer> past = backtestService.seasons().stream().filter(y -> y < w.seasonYear()).toList();
        return boards.computeIfAbsent("tune:" + w.seasonYear() + ":" + w.open(), k -> build(w, past, false));
    }

    public void clearCache() {
        boards.clear();
    }

    private record Scored(boolean benchmark, long entryId, String name, String username, String definition,
                          LocalDateTime enteredAt, int games, int correct, Integer points) {}

    private Board build(Window w, List<Integer> years, boolean live) {
        boolean revealed = !w.open();
        List<Map<String, Object>> entries = jdbc.queryForList(
                "SELECT e.id, e.name, e.definition::text AS definition, e.entered_at, u.username "
                        + "FROM rule_entries e JOIN users u ON u.id = e.user_id WHERE e.season_year = ?", w.seasonYear());

        List<Scored> scored = new ArrayList<>();
        Map<String, RuleSet> benchmarks = new LinkedHashMap<>();
        benchmarks.put("Chalk", BacktestService.CHALK);
        benchmarks.put("Massey favorite", BacktestService.FAVORITE);
        List<Integer> scoredYears = new ArrayList<>();
        boolean allHavePoints = true;

        int chalkCorrect = 0;
        for (Map.Entry<String, RuleSet> b : benchmarks.entrySet()) {
            int games = 0, correct = 0, points = 0;
            for (int year : years) {
                // Live boards flip coins per entry; tune-up boards share the builder's coin so
                // an entrant sees exactly the number the builder showed them.
                SeasonScore s = backtestService.scoreSeason(b.getValue(), year, "backtest:" + year).orElse(null);
                if (s == null) continue;
                if (b.getKey().equals("Chalk")) {
                    scoredYears.add(year);
                    if (s.bracketPoints() == null) allHavePoints = false;
                }
                games += s.games();
                correct += s.correct();
                points += s.bracketPoints() == null ? 0 : s.bracketPoints();
            }
            if (b.getKey().equals("Chalk")) chalkCorrect = correct;
            scored.add(new Scored(true, 0, b.getKey(), null, null, LocalDateTime.MIN, games, correct, points));
        }
        boolean hasPoints = allHavePoints && !scoredYears.isEmpty();

        for (Map<String, Object> e : entries) {
            RuleSetParser.Result parsed = RuleSetParser.parse((String) e.get("definition"));
            if (!parsed.ok()) continue;   // cannot happen for documents this service stored
            long id = ((Number) e.get("id")).longValue();
            int games = 0, correct = 0, points = 0;
            for (int year : scoredYears) {
                String coin = live ? "entry:" + id : "backtest:" + year;
                SeasonScore s = backtestService.scoreSeason(parsed.ruleSet(), year, coin).orElse(null);
                if (s == null) continue;
                games += s.games();
                correct += s.correct();
                points += s.bracketPoints() == null ? 0 : s.bracketPoints();
            }
            scored.add(new Scored(false, id, (String) e.get("name"), (String) e.get("username"),
                    RuleSetParser.toJson(parsed.ruleSet()), ((Timestamp) e.get("entered_at")).toLocalDateTime(),
                    games, correct, points));
        }

        // Most games right first; bracket points break ties, then benchmarks (the bar to clear), then earliest entry
        scored.sort(Comparator.comparingInt(Scored::correct).reversed()
                .thenComparing(Comparator.comparingInt((Scored s) -> s.points() == null ? 0 : s.points()).reversed())
                .thenComparing(s -> !s.benchmark())
                .thenComparing(Scored::enteredAt));

        List<Row> rows = new ArrayList<>(scored.size());
        int rank = 0;
        Scored prev = null;
        for (int i = 0; i < scored.size(); i++) {
            Scored s = scored.get(i);
            boolean tie = prev != null && prev.correct() == s.correct()
                    && (!hasPoints || prev.points().equals(s.points()));
            if (!tie) rank = i + 1;
            prev = s;
            rows.add(new Row(rank, s.benchmark(), s.entryId(), s.name(), s.username(), s.games(), s.correct(),
                    s.games() == 0 ? 0 : Math.round(1000.0 * s.correct() / s.games()) / 10.0,
                    s.correct() - chalkCorrect, hasPoints ? s.points() : null,
                    revealed && !s.benchmark() ? rulesUrl(s.name(), s.definition()) : null));
        }
        return new Board(w.seasonYear(), List.copyOf(scoredYears), hasPoints, entries.size(), revealed, List.copyOf(rows));
    }

    /** A builder share link ("#r=" + base64url of {n, d}) — the same format js/rule-builder.js writes. */
    static String rulesUrl(String name, String definitionJson) {
        String payload = "{\"n\":" + tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(name)
                + ",\"d\":" + definitionJson + "}";
        return "/beat-chalk#r=" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }
}
