package com.yotto.basketball.rules;

import com.yotto.basketball.rules.RuleSet.Unit;
import com.yotto.basketball.service.StatCatalog;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The whole vocabulary a rule may compare on (§5): every {@link StatCatalog}
 * stat, the classical power ratings, and seed. Inputs are append-only — never
 * rename one or flip its polarity, stored rule sets depend on both.
 */
public final class RuleInputCatalog {

    private RuleInputCatalog() {}

    public static final String SEED = "seed";
    /** Rating that defines FAVORITE / UNDERDOG (§6). */
    public static final String REFERENCE_RATING = "massey";

    private static final Set<Unit> ALL_UNITS = EnumSet.allOf(Unit.class);
    private static final Set<Unit> NO_PERCENT = EnumSet.of(Unit.ABSOLUTE, Unit.STD_DEV);

    /** Stats that can be negative (no meaningful "10% more"). */
    private static final Set<String> NOT_RATIO_SCALE = Set.of("scoring_margin");
    /** Style stats with no real "better" direction. */
    private static final Set<String> NEUTRAL = Set.of("pace", "fg3_rate", "adj_tempo");

    private static final Map<String, String> SHORT_TITLES = Map.ofEntries(
            Map.entry("wp", "Win %"), Map.entry("owp", "Opp. Win %"), Map.entry("oowp", "Opp. Opp. Win %"),
            Map.entry("ppg", "Points/Game"), Map.entry("opp_ppg", "Opp. Points/Game"),
            Map.entry("scoring_margin", "Scoring Margin"), Map.entry("margin_volatility", "Volatility"),
            Map.entry("off_efficiency", "Off. Efficiency"), Map.entry("def_efficiency", "Def. Efficiency"),
            Map.entry("efg_pct", "eFG%"), Map.entry("opp_efg_pct", "Opp. eFG%"),
            Map.entry("tov_rate", "Turnover Rate"), Map.entry("opp_tov_rate", "Forced TO Rate"),
            Map.entry("orb_pct", "Off. Rebound %"), Map.entry("drb_pct", "Def. Rebound %"),
            Map.entry("ft_rate", "FT Rate"), Map.entry("opp_ft_rate", "Opp. FT Rate"),
            Map.entry("ts_pct", "True Shooting %"), Map.entry("fg_pct", "FG%"),
            Map.entry("fg3_pct", "3P%"), Map.entry("ft_pct", "FT%"), Map.entry("fg3_rate", "3PA Rate"),
            Map.entry("trb_pct", "Rebound %"), Map.entry("rpg", "Rebounds/Game"),
            Map.entry("orpg", "Off. Reb/Game"), Map.entry("drpg", "Def. Reb/Game"),
            Map.entry("apg", "Assists/Game"), Map.entry("ast_to_ratio", "Assist/TO"),
            Map.entry("assisted_fg_pct", "Assisted FG%"), Map.entry("stl_rate", "Steal Rate"),
            Map.entry("blk_pct", "Block %"), Map.entry("pf_per_game", "Fouls/Game"));

    /** Noun for an ABSOLUTE threshold, where the stat has a natural one. */
    private static final Map<String, String> ABS_UNITS = Map.ofEntries(
            Map.entry("ppg", "pts"), Map.entry("opp_ppg", "pts"), Map.entry("scoring_margin", "pts"),
            Map.entry("margin_volatility", "pts"), Map.entry("massey", "pts"),
            Map.entry("off_efficiency", "pts/100"), Map.entry("def_efficiency", "pts/100"),
            Map.entry("adj_off", "pts/100"), Map.entry("adj_def", "pts/100"), Map.entry("adj_net", "pts/100"),
            Map.entry("pace", "poss."), Map.entry("adj_tempo", "poss."),
            Map.entry("rpg", "reb."), Map.entry("orpg", "reb."), Map.entry("drpg", "reb."),
            Map.entry("apg", "ast."), Map.entry("pf_per_game", "fouls"));

    private static final Map<String, RuleInput> BY_NAME = build();

    private static Map<String, RuleInput> build() {
        Map<String, RuleInput> m = new LinkedHashMap<>();
        for (StatCatalog.StatInfo s : StatCatalog.all()) {
            boolean fraction = s.format() == StatCatalog.Format.PERCENT || s.format() == StatCatalog.Format.RATE;
            boolean ratio = !NOT_RATIO_SCALE.contains(s.name());
            m.put(s.name(), new RuleInput(
                    s.name(), s.title(), SHORT_TITLES.getOrDefault(s.name(), s.title()), s.category(),
                    RuleInput.Kind.STAT, s.higherIsBetter(), NEUTRAL.contains(s.name()), ratio,
                    fraction ? 100 : 1,
                    s.format() == StatCatalog.Format.RATIO ? 2 : 1,
                    fraction ? "pct. pts" : ABS_UNITS.getOrDefault(s.name(), ""),
                    s.description(), s.mechanics(),
                    ratio ? ALL_UNITS : NO_PERCENT));
        }
        rating(m, "massey", "Massey Rating", "Massey",
                "Points better than an average team, from a least-squares fit of every game's margin.",
                "Each team gets one number such that the difference between two teams' numbers best "
                + "explains the final margins of all games played. Schedule strength is built in: beating "
                + "good teams by a lot moves the rating more than beating weak teams.", NO_PERCENT);
        rating(m, "bradley_terry", "Bradley-Terry Rating", "Bradley-Terry",
                "Strength inferred from wins and losses alone — who you beat, not by how much.",
                "A log-odds strength per team fitted so that the difference between two teams' numbers "
                + "predicts the probability one beats the other. Margin of victory is ignored.", NO_PERCENT);
        rating(m, "bradley_terry_w", "Bradley-Terry Rating (Weighted)", "Bradley-Terry (W)",
                "Bradley-Terry with recent games counting more.",
                "The same win/loss model as Bradley-Terry, but each game is weighted by recency, so a "
                + "team that is hot in March rates higher than its full-season record suggests.", NO_PERCENT);
        rating(m, "adj_off", "Adjusted Offense", "Adj. Offense",
                "Points scored per 100 possessions versus average, adjusted for the defenses faced.",
                "Raw offensive efficiency credits a team for scoring on bad defenses. This rating solves "
                + "for every team's offense and defense at once, so each game's output is judged against "
                + "the quality of the opponent. Zero is an average Division I offense.", NO_PERCENT);
        rating(m, "adj_def", "Adjusted Defense", "Adj. Defense",
                "Points prevented per 100 possessions versus average, adjusted for the offenses faced.",
                "The defensive half of adjusted efficiency. Higher is better here: +5 means the defense "
                + "allows five fewer points per 100 possessions than an average defense would against "
                + "the same opponents.", NO_PERCENT);
        rating(m, "adj_net", "Adjusted Net Efficiency", "Adj. Net",
                "Adjusted offense plus adjusted defense — the single best one-number team rating here.",
                "The expected scoring margin per 100 possessions against an average team on a neutral "
                + "floor. It is the sum of the Adjusted Offense and Adjusted Defense ratings.", NO_PERCENT);
        rating(m, "adj_tempo", "Adjusted Tempo", "Adj. Tempo",
                "Possessions per game versus average, adjusted for the pace opponents prefer.",
                "How fast a team wants to play once the tempo of its opponents is accounted for. A style "
                + "number, not a quality number — neither fast nor slow is better.", NO_PERCENT);
        m.put("rpi", new RuleInput("rpi", "Rating Percentage Index (RPI)", "RPI", "Ratings",
                RuleInput.Kind.RATING, true, false, true, 1, 3, "",
                "The NCAA's old selection formula: 25% your record, 50% your opponents', 25% their opponents'.",
                "0.25 × location-adjusted winning percentage + 0.50 × opponents' winning percentage "
                + "+ 0.25 × opponents' opponents' winning percentage. It never looks at margin of victory.",
                ALL_UNITS));
        m.put(SEED, new RuleInput(SEED, "Tournament Seed", "Seed", "Seed",
                RuleInput.Kind.SEED, false, false, false, 1, 0, "lines",
                "Where the selection committee placed the team, 1 (best) to 16.",
                "Seeds bundle everything the committee knew: record, schedule, injuries and the eye "
                + "test. A threshold here is measured in seed lines — \"better by more than 3\" matches a "
                + "4 seed against an 8 seed or worse.",
                EnumSet.of(Unit.ABSOLUTE)));
        return java.util.Collections.unmodifiableMap(m);
    }

    private static void rating(Map<String, RuleInput> m, String name, String title, String shortTitle,
                               String description, String mechanics, Set<Unit> units) {
        m.put(name, new RuleInput(name, title, shortTitle, "Ratings", RuleInput.Kind.RATING,
                true, NEUTRAL.contains(name), false, 1, name.startsWith("bradley") ? 2 : 1,
                ABS_UNITS.getOrDefault(name, ""),
                description, mechanics, units));
    }

    public static RuleInput get(String name) { return BY_NAME.get(name); }

    public static boolean contains(String name) { return BY_NAME.containsKey(name); }

    /** Every input in display order: stats by catalog order, then ratings, then seed. */
    public static List<RuleInput> all() { return new ArrayList<>(BY_NAME.values()); }

    public static List<String> names() { return new ArrayList<>(BY_NAME.keySet()); }
}
