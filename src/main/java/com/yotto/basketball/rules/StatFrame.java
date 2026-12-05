package com.yotto.basketball.rules;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * The frozen table of input values a rule set is evaluated against (§5.5): one
 * value per (team, input) plus each input's Division I mean and standard
 * deviation, all as of the freeze date. Immutable; missing values are NaN.
 * {@code seed} is not in the frame — it travels with the matchup.
 */
public final class StatFrame {

    private final int seasonYear;
    private final LocalDate freezeDate;
    private final Map<String, Integer> columns;
    private final Map<Long, double[]> rows;
    private final double[] mean;
    private final double[] stddev;

    public StatFrame(int seasonYear, LocalDate freezeDate, List<String> inputNames, Map<Long, double[]> rows) {
        this.seasonYear = seasonYear;
        this.freezeDate = freezeDate;
        Map<String, Integer> cols = new java.util.HashMap<>();
        for (int i = 0; i < inputNames.size(); i++) cols.put(inputNames.get(i), i);
        this.columns = Map.copyOf(cols);
        this.rows = Map.copyOf(rows);
        int n = inputNames.size();
        this.mean = new double[n];
        this.stddev = new double[n];
        for (int c = 0; c < n; c++) {
            double sum = 0;
            int count = 0;
            for (double[] row : rows.values()) {
                if (Double.isFinite(row[c])) { sum += row[c]; count++; }
            }
            if (count == 0) { mean[c] = Double.NaN; stddev[c] = Double.NaN; continue; }
            double mu = sum / count;
            double ss = 0;
            for (double[] row : rows.values()) {
                if (Double.isFinite(row[c])) ss += (row[c] - mu) * (row[c] - mu);
            }
            mean[c] = mu;
            stddev[c] = Math.sqrt(ss / count);   // population σ, matching the site's z-scores
        }
    }

    public int seasonYear() { return seasonYear; }

    public LocalDate freezeDate() { return freezeDate; }

    /** The team's value for an input, or NaN when the team or input is absent. */
    public double value(long teamId, String input) {
        Integer c = columns.get(input);
        double[] row = rows.get(teamId);
        return c == null || row == null ? Double.NaN : row[c];
    }

    public double mean(String input) {
        Integer c = columns.get(input);
        return c == null ? Double.NaN : mean[c];
    }

    public double stddev(String input) {
        Integer c = columns.get(input);
        return c == null ? Double.NaN : stddev[c];
    }

    public java.util.Set<Long> teamIds() { return rows.keySet(); }
}
