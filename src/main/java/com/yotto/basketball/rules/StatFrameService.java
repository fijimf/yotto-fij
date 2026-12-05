package com.yotto.basketball.rules;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Builds the frozen {@link StatFrame} for a season's NCAA tournament: every
 * input's value for every Division I team at the last snapshot strictly before
 * the tournament's first game (First Four included), so nothing a rule sees
 * can contain a tournament result.
 *
 * <p>Read straight from the snapshot tables with slim JDBC queries (a frame is
 * ~360 teams × ~40 inputs) and cached per season; cleared with the page caches.
 */
@Service
public class StatFrameService {

    private static final Map<String, String> RATING_MODELS = Map.of(
            "MASSEY", "massey",
            "BRADLEY_TERRY", "bradley_terry",
            "BRADLEY_TERRY_W", "bradley_terry_w",
            "ADJ_OFF", "adj_off",
            "ADJ_DEF", "adj_def",
            "ADJ_TEMPO", "adj_tempo");

    private final JdbcTemplate jdbc;
    private final Map<Integer, Optional<StatFrame>> cache = new ConcurrentHashMap<>();

    public StatFrameService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The tournament frame for a season, empty when the season has no tournament games or no stats. */
    public Optional<StatFrame> forTournament(int year) {
        return cache.computeIfAbsent(year, this::build);
    }

    public void clearCache() {
        cache.clear();
    }

    private Optional<StatFrame> build(int year) {
        List<Long> seasonIds = jdbc.queryForList("SELECT id FROM seasons WHERE year = ?", Long.class, year);
        if (seasonIds.isEmpty()) return Optional.empty();
        long seasonId = seasonIds.get(0);

        Timestamp firstTip = jdbc.queryForObject(
                "SELECT MIN(game_date) FROM games WHERE season_id = ? AND tournament_type = 'NCAA_TOURNAMENT'",
                Timestamp.class, seasonId);
        if (firstTip == null) return Optional.empty();
        LocalDate firstDay = firstTip.toLocalDateTime().toLocalDate();

        Date statDate = jdbc.queryForObject(
                "SELECT MAX(snapshot_date) FROM team_stat_snapshots WHERE season_id = ? AND snapshot_date < ?",
                Date.class, seasonId, Date.valueOf(firstDay));
        if (statDate == null) return Optional.empty();

        List<String> names = RuleInputCatalog.names();
        names.remove(RuleInputCatalog.SEED);
        Map<String, Integer> col = new HashMap<>();
        for (int i = 0; i < names.size(); i++) col.put(names.get(i), i);
        Map<Long, double[]> rows = new HashMap<>();

        jdbc.query("SELECT team_id, stat_name, value FROM team_stat_snapshots WHERE season_id = ? AND snapshot_date = ?",
                rs -> {
                    Integer c = col.get(rs.getString(2));
                    if (c != null) row(rows, rs.getLong(1), names.size())[c] = rs.getDouble(3);
                }, seasonId, statDate);

        jdbc.query("SELECT team_id, model_type, rating FROM team_power_rating_snapshots "
                        + "WHERE season_id = ? AND snapshot_date = (SELECT MAX(snapshot_date) "
                        + "FROM team_power_rating_snapshots WHERE season_id = ? AND snapshot_date < ?)",
                rs -> {
                    String input = RATING_MODELS.get(rs.getString(2));
                    double rating = rs.getDouble(3);
                    if (input != null && !rs.wasNull()) row(rows, rs.getLong(1), names.size())[col.get(input)] = rating;
                }, seasonId, seasonId, Date.valueOf(firstDay));

        jdbc.query("SELECT team_id, rpi FROM team_season_stat_snapshots "
                        + "WHERE season_id = ? AND snapshot_date = (SELECT MAX(snapshot_date) "
                        + "FROM team_season_stat_snapshots WHERE season_id = ? AND snapshot_date < ?)",
                rs -> {
                    double rpi = rs.getDouble(2);
                    if (!rs.wasNull()) row(rows, rs.getLong(1), names.size())[col.get("rpi")] = rpi;
                }, seasonId, seasonId, Date.valueOf(firstDay));

        // adj_net = adj_off + adj_def (both centered, higher = better)
        int off = col.get("adj_off"), def = col.get("adj_def"), net = col.get("adj_net");
        for (double[] r : rows.values()) r[net] = r[off] + r[def];   // NaN propagates when either is missing

        return Optional.of(new StatFrame(year, statDate.toLocalDate(), names, rows));
    }

    private static double[] row(Map<Long, double[]> rows, long teamId, int width) {
        return rows.computeIfAbsent(teamId, k -> {
            double[] r = new double[width];
            Arrays.fill(r, Double.NaN);
            return r;
        });
    }
}
