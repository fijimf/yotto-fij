package com.yotto.basketball.controller;

import com.yotto.basketball.BaseIntegrationTest;
import com.yotto.basketball.entity.Role;
import com.yotto.basketball.entity.User;
import com.yotto.basketball.repository.PredictionRuleRepository;
import com.yotto.basketball.repository.UserRepository;
import com.yotto.basketball.rules.BacktestService;
import com.yotto.basketball.rules.RuleSetParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.context.support.TestExecutionEvent;
import org.springframework.security.test.context.support.WithUserDetails;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Rule builder end to end against a generated, perfectly chalky 64-team
 * tournament: the better seed wins every game, and among equal seeds the team
 * with the higher Massey rating does. So "chalk" must score a perfect bracket,
 * and its mirror image must score nothing — both are exact expectations.
 */
@AutoConfigureMockMvc
class RuleBuilderIntegrationTest extends BaseIntegrationTest {

    static final String USERNAME = "rules-user";
    static final String OTHER = "rules-other";
    static final String CHALK = "{\"schemaVersion\":1,\"rules\":[],\"fallback\":[\"BETTER_SEED\",\"FAVORITE\",\"COIN_FLIP\"]}";
    static final int[] SEED_ORDER = {1, 16, 8, 9, 5, 12, 4, 13, 6, 11, 3, 14, 7, 10, 2, 15};
    static final String[] REGIONS = {"East", "West", "South", "Midwest"};

    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper objectMapper;
    @Autowired UserRepository userRepository;
    @Autowired PredictionRuleRepository ruleRepository;
    @Autowired BacktestService backtestService;
    @Autowired org.springframework.context.ApplicationContext applicationContext;

    long seasonId;

    @BeforeEach
    void setUp() {
        user(USERNAME);
        user(OTHER);
    }

    private void user(String name) {
        User u = new User();
        u.setUsername(name);
        u.setEmail(name + "@example.com");
        u.setPasswordHash("{noop}x");
        u.setRole(Role.USER);
        u.setEnabled(true);
        userRepository.save(u);
    }

    private record Entrant(long teamId, int seed, double massey) {}

    /** Builds the season, 64 teams, their frozen stats, and all 63 games. */
    private void seedTournament() {
        seasonId = jdbc.queryForObject("INSERT INTO seasons (year) VALUES (2026) RETURNING id", Long.class);
        Date freeze = Date.valueOf(LocalDate.of(2026, 3, 15));
        List<List<Entrant>> regionFields = new ArrayList<>();
        for (int r = 0; r < 4; r++) {
            List<Entrant> field = new ArrayList<>();
            for (int seed : SEED_ORDER) {
                long teamId = jdbc.queryForObject("INSERT INTO teams (name, abbreviation, espn_id) VALUES (?, ?, ?) RETURNING id",
                        Long.class, REGIONS[r] + " " + seed, REGIONS[r].charAt(0) + "" + seed, "t" + r + "-" + seed);
                double massey = 20 - seed - r * 0.01;   // strictly ordered, so equal seeds still have a favorite
                jdbc.update("INSERT INTO team_power_rating_snapshots (team_id, season_id, model_type, snapshot_date, rating, calculated_at) "
                        + "VALUES (?, ?, 'MASSEY', ?, ?, now())", teamId, seasonId, freeze, massey);
                jdbc.update("INSERT INTO team_stat_snapshots (team_id, season_id, snapshot_date, stat_name, value) VALUES (?, ?, ?, 'wp', ?)",
                        teamId, seasonId, freeze, 0.95 - seed * 0.04 - r * 0.001);
                field.add(new Entrant(teamId, seed, massey));
            }
            regionFields.add(field);
        }

        String[] rounds = {"1st Round", "2nd Round", "Sweet 16", "Elite 8"};
        List<Entrant> champs = new ArrayList<>();
        for (int r = 0; r < 4; r++) {
            List<Entrant> alive = regionFields.get(r);
            for (int round = 0; round < 4; round++) {
                List<Entrant> next = new ArrayList<>();
                for (int i = 0; i < alive.size(); i += 2) {
                    next.add(game(alive.get(i), alive.get(i + 1), rounds[round], REGIONS[r], 19 + round * 2));
                }
                alive = next;
            }
            champs.add(alive.get(0));
        }
        Entrant left = game(champs.get(0), champs.get(1), "Final Four", null, 28);
        Entrant right = game(champs.get(2), champs.get(3), "Final Four", null, 28);
        game(left, right, "National Championship", null, 30);
    }

    /** Inserts a FINAL game won by the stronger entrant and returns the winner. */
    private Entrant game(Entrant a, Entrant b, String round, String region, int marchDay) {
        Entrant winner = a.massey() > b.massey() ? a : b;
        jdbc.update("INSERT INTO games (home_team_id, away_team_id, game_date, home_score, away_score, status, neutral_site, "
                        + "season_id, tournament_type, tournament_round, tournament_region, home_seed, away_seed) "
                        + "VALUES (?, ?, ?, ?, ?, 'FINAL', true, ?, 'NCAA_TOURNAMENT', ?, ?, ?, ?)",
                a.teamId(), b.teamId(), Timestamp.valueOf(LocalDateTime.of(2026, 3, marchDay, 18, 0)),
                winner == a ? 80 : 70, winner == a ? 70 : 80, seasonId, round, region, a.seed(), b.seed());
        return winner;
    }

    private JsonNode backtest(String doc) throws Exception {
        String body = mockMvc.perform(post("/api/rules/backtest").contentType(MediaType.APPLICATION_JSON).content(doc))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    // ── Page + public API ──

    @Test
    void builderPage_rendersForAnonymousVisitors() throws Exception {
        mockMvc.perform(get("/rules/builder"))
                .andExpect(status().isMovedPermanently())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl("/beat-chalk"));
        mockMvc.perform(get("/beat-chalk"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Can You Beat Chalk?")))
                .andExpect(content().string(containsString("rule-builder")))
                .andExpect(content().string(containsString("Log in to save")));
    }

    @Test
    @WithUserDetails(value = USERNAME, setupBefore = TestExecutionEvent.TEST_EXECUTION)
    void builderPage_offersSaveWhenSignedIn() throws Exception {
        mockMvc.perform(get("/beat-chalk"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"rb-enter\"")))
                .andExpect(content().string(containsString("id=\"rb-save\"")))
                .andExpect(content().string(containsString("id=\"rb-csrf\"")));
    }

    @Test
    void bootstrap_withNoTournaments_isEmptyButWellFormed() throws Exception {
        mockMvc.perform(get("/api/rules/bootstrap"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.seasons").isEmpty())
                .andExpect(jsonPath("$.inputs.length()").value(com.yotto.basketball.rules.RuleInputCatalog.all().size()))
                .andExpect(jsonPath("$.templates.length()").value(5));
        JsonNode body = backtest(CHALK);
        assertThat(body.get("ok").asBoolean()).isTrue();
        assertThat(body.at("/result/totals/games").asInt()).isZero();
    }

    @Test
    void backtest_isOpenToAnonymousCallersWithoutCsrf_andReportsEveryError() throws Exception {
        JsonNode body = backtest("{\"schemaVersion\":1,\"rules\":[{\"id\":\"a\",\"compare\":{\"stat\":\"nope\",\"by\":-1,\"unit\":\"PERCENT\"}}],"
                + "\"fallback\":[\"BETTER_SEED\"]}");
        assertThat(body.get("ok").asBoolean()).isFalse();
        assertThat(body.get("result").isNull()).isTrue();
        List<String> codes = new ArrayList<>();
        body.get("errors").forEach(e -> codes.add(e.get("code").asString()));
        assertThat(codes).contains("UNKNOWN_STAT", "BAD_THRESHOLD", "BAD_FALLBACK");
        assertThat(body.at("/errors/0/path").asString()).startsWith("$.rules[0]");
    }

    @Test
    void otherApiWrites_stayAdminOnly() throws Exception {
        mockMvc.perform(post("/api/rules/anything-else").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void chalk_scoresAPerfectBracket_onAChalkTournament() throws Exception {
        seedTournament();
        assertThat(backtestService.seasons()).containsExactly(2026);

        JsonNode r = backtest(CHALK).get("result");
        assertThat(r.at("/totals/games").asInt()).isEqualTo(63);
        assertThat(r.at("/totals/correct").asInt()).isEqualTo(63);
        assertThat(r.at("/totals/bracketPoints").asInt()).isEqualTo(192);
        assertThat(r.at("/totals/championsCorrect").asInt()).isEqualTo(1);
        assertThat(r.at("/seasons/0/freezeDate").asString()).isEqualTo("2026-03-15");
        assertThat(r.at("/seasons/0/gameResults").size()).isEqualTo(63);
        assertThat(r.at("/seasons/0/bracket").size()).isEqualTo(63);
        // Equal seeds in the Final Four and title game: BETTER_SEED cannot decide, FAVORITE does
        assertThat(r.at("/fallback/0/decided").asInt()).isEqualTo(60);
        assertThat(r.at("/fallback/1/step").asString()).isEqualTo("FAVORITE");
        assertThat(r.at("/fallback/1/decided").asInt()).isEqualTo(3);
        assertThat(r.at("/totals/decidedByCoin").asInt()).isZero();
    }

    @Test
    void firstRoundUpsetRule_missesItsGamesAndWrecksItsBracket() throws Exception {
        seedTournament();
        JsonNode body = backtest("{\"schemaVersion\":1,\"rules\":[{\"id\":\"up\",\"guard\":{\"rounds\":[\"ROUND_OF_64\"]},\"pick\":\"WORSE_SEED\"}],"
                + "\"fallback\":[\"BETTER_SEED\",\"FAVORITE\",\"COIN_FLIP\"]}");
        JsonNode r = body.get("result");
        assertThat(body.get("canonical").asString()).isEqualTo("1: IF ROUND(ROUND_OF_64) THEN WORSE_SEED\nELSE BETTER_SEED, FAVORITE, COIN_FLIP");
        // As played: all 32 first-round picks wrong, the other 31 games fall to chalk and are right
        assertThat(r.at("/rules/0/fired").asInt()).isEqualTo(32);
        assertThat(r.at("/rules/0/correct").asInt()).isZero();
        assertThat(r.at("/rules/0/guardSkipped").asInt()).isEqualTo(31);
        assertThat(r.at("/totals/correct").asInt()).isEqualTo(31);
        // As a bracket: none of the teams it advanced were still alive, so no slot can score
        assertThat(r.at("/totals/bracketPoints").asInt()).isZero();
        assertThat(r.at("/totals/championsCorrect").asInt()).isZero();
    }

    @Test
    void statRule_tracesItsReasoning() throws Exception {
        seedTournament();
        JsonNode r = backtest("{\"schemaVersion\":1,\"rules\":[{\"id\":\"wp\",\"compare\":{\"stat\":\"wp\",\"by\":50,\"unit\":\"PERCENT\"}}],"
                + "\"fallback\":[\"COIN_FLIP\"]}").get("result");
        JsonNode oneVsSixteen = r.at("/seasons/0/gameResults/0");
        assertThat(oneVsSixteen.get("by").asString()).isEqualTo("wp");
        assertThat(oneVsSixteen.get("correct").asBoolean()).isTrue();
        assertThat(oneVsSixteen.at("/steps/0/outcome").asString()).isEqualTo("FIRED");
        assertThat(oneVsSixteen.at("/steps/0/leaderValue").asDouble()).isGreaterThan(oneVsSixteen.at("/steps/0/trailerValue").asDouble());
        assertThat(r.at("/rules/0/fired").asInt()).isBetween(1, 62);          // close games fall through to the coin
        assertThat(r.at("/rules/0/correct").asInt()).isEqualTo(r.at("/rules/0/fired").asInt());
    }

    @Test
    void explorer_reportsHowOftenTheLeaderWon() throws Exception {
        seedTournament();
        mockMvc.perform(get("/api/rules/bootstrap"))
                .andExpect(jsonPath("$.seasons[0]").value(2026))
                .andExpect(jsonPath("$.inputs[?(@.input.name=='wp')].games").value(63))
                .andExpect(jsonPath("$.inputs[?(@.input.name=='wp')].leaderWins").value(63))
                .andExpect(jsonPath("$.inputs[?(@.input.name=='seed')].games").value(60))
                .andExpect(jsonPath("$.inputs[?(@.input.name=='efg_pct')].games").value(0));
        mockMvc.perform(get("/api/rules/inputs/wp"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.season").value(2026))
                .andExpect(jsonPath("$.leads.length()").value(63))
                .andExpect(jsonPath("$.field.length()").value(64))
                .andExpect(jsonPath("$.leads[0].won").value(true));
        mockMvc.perform(get("/api/rules/inputs/not-a-stat")).andExpect(status().isNotFound());
    }

    // ── Saved rule sets ──

    @Test
    void savedRules_requireAuthentication() throws Exception {
        mockMvc.perform(get("/account/rules")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/account/rules").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\",\"definition\":\"{}\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithUserDetails(value = USERNAME, setupBefore = TestExecutionEvent.TEST_EXECUTION)
    void save_normalizesListsUpdatesAndDeletes() throws Exception {
        String definition = "{\"schemaVersion\":1,\"rules\":[{\"id\":\"a\",\"guard\":{\"seedMatchup\":[12,5]},\"pick\":\"WORSE_SEED\"}],"
                + "\"fallback\":[\"COIN_FLIP\"]}";
        String request = objectMapper.writeValueAsString(java.util.Map.of("name", "  Twelve over five ", "definition", definition));

        String created = mockMvc.perform(post("/account/rules").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Twelve over five"))
                .andReturn().getResponse().getContentAsString();
        long id = objectMapper.readTree(created).get("id").asLong();
        String stored = ruleRepository.findById(id).orElseThrow().getDefinition();
        assertThat(RuleSetParser.parse(stored).ruleSet().rules().get(0).guard().seedMatchup()).containsExactly(5, 12);

        mockMvc.perform(get("/account/rules"))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(id));

        String rename = objectMapper.writeValueAsString(java.util.Map.of("id", id, "name", "Renamed", "definition", CHALK));
        mockMvc.perform(post("/account/rules").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(rename))
                .andExpect(status().isOk());
        assertThat(ruleRepository.count()).isEqualTo(1);
        assertThat(ruleRepository.findById(id).orElseThrow().getName()).isEqualTo("Renamed");

        // CSRF is enforced on the account endpoints
        mockMvc.perform(delete("/account/rules/{id}", id)).andExpect(status().isForbidden());
        mockMvc.perform(delete("/account/rules/{id}", id).with(csrf())).andExpect(status().isNoContent());
        assertThat(ruleRepository.count()).isZero();
    }

    @Test
    @WithUserDetails(value = USERNAME, setupBefore = TestExecutionEvent.TEST_EXECUTION)
    void save_rejectsInvalidDocumentsAndBlankNames() throws Exception {
        String bad = objectMapper.writeValueAsString(java.util.Map.of("name", "Bad", "definition", "{\"schemaVersion\":1}"));
        mockMvc.perform(post("/account/rules").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(bad))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("not valid")));
        String unnamed = objectMapper.writeValueAsString(java.util.Map.of("name", "  ", "definition", CHALK));
        mockMvc.perform(post("/account/rules").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(unnamed))
                .andExpect(status().isBadRequest());
        assertThat(ruleRepository.count()).isZero();
    }

    @Test
    @WithUserDetails(value = OTHER, setupBefore = TestExecutionEvent.TEST_EXECUTION)
    void rules_arePrivateToTheirOwner() throws Exception {
        long ownerId = userRepository.findAll().stream().filter(u -> u.getUsername().equals(USERNAME)).findFirst().orElseThrow().getId();
        long ruleId = jdbc.queryForObject("INSERT INTO prediction_rules (user_id, name, definition, definition_hash) "
                + "VALUES (?, 'Mine', ?::jsonb, 'h') RETURNING id", Long.class, ownerId, CHALK);

        mockMvc.perform(get("/account/rules")).andExpect(jsonPath("$.length()").value(0));
        mockMvc.perform(delete("/account/rules/{id}", ruleId).with(csrf())).andExpect(status().isNotFound());
        String hijack = objectMapper.writeValueAsString(java.util.Map.of("id", ruleId, "name", "Stolen", "definition", CHALK));
        mockMvc.perform(post("/account/rules").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(hijack))
                .andExpect(status().isNotFound());
        assertThat(ruleRepository.findById(ruleId).orElseThrow().getName()).isEqualTo("Mine");
    }

    // ── Leaderboard entries + standings ──

    static final String UPSETS = "{\"schemaVersion\":1,\"rules\":[{\"id\":\"up\",\"guard\":{\"rounds\":[\"ROUND_OF_64\"]},\"pick\":\"WORSE_SEED\"}],"
            + "\"fallback\":[\"BETTER_SEED\",\"FAVORITE\",\"COIN_FLIP\"]}";

    private String entryRequest(String name, String definition) throws Exception {
        return objectMapper.writeValueAsString(java.util.Map.of("name", name, "definition", definition));
    }

    private long userId(String username) {
        return userRepository.findAll().stream().filter(u -> u.getUsername().equals(username)).findFirst().orElseThrow().getId();
    }

    @Test
    void entryEndpoints_requireAuthentication() throws Exception {
        mockMvc.perform(get("/account/rules/entry")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/account/rules/entry").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(entryRequest("x", CHALK))).andExpect(status().isUnauthorized());
    }

    @Test
    @WithUserDetails(value = USERNAME, setupBefore = TestExecutionEvent.TEST_EXECUTION)
    void entry_isOnePerSeason_replaceableAndWithdrawableWhileOpen() throws Exception {
        jdbc.update("INSERT INTO seasons (year) VALUES (2031)");   // newest season, no bracket yet: entries open

        mockMvc.perform(get("/account/rules/entry"))
                .andExpect(jsonPath("$.seasonYear").value(2031))
                .andExpect(jsonPath("$.open").value(true))
                .andExpect(jsonPath("$.entry").isEmpty());

        mockMvc.perform(post("/account/rules/entry").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(entryRequest("First try", CHALK)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entry.name").value("First try"));
        mockMvc.perform(post("/account/rules/entry").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(entryRequest("Second try", UPSETS)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entry.name").value("Second try"))
                .andExpect(jsonPath("$.entry.hash").value(RuleSetParser.hash(RuleSetParser.parse(UPSETS).ruleSet())));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rule_entries", Integer.class)).isEqualTo(1);

        mockMvc.perform(post("/account/rules/entry").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(entryRequest("Broken", "{\"schemaVersion\":1}")))
                .andExpect(status().isBadRequest());

        // Rules stay hidden on the public board while entries are open
        mockMvc.perform(get("/beat-chalk/leaderboard"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("1 entry")))
                .andExpect(content().string(containsString("The games haven")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("see the rules"))));

        mockMvc.perform(delete("/account/rules/entry").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entry").isEmpty());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rule_entries", Integer.class)).isZero();
    }

    @Test
    @WithUserDetails(value = USERNAME, setupBefore = TestExecutionEvent.TEST_EXECUTION)
    void entry_isLockedOnceTheTournamentHasTippedOff() throws Exception {
        seedTournament();   // 2026 is the newest season and its tournament was played in March
        jdbc.update("INSERT INTO rule_entries (user_id, season_year, name, definition, definition_hash) VALUES (?, 2026, 'Locked in', ?::jsonb, 'h')",
                userId(USERNAME), CHALK);

        mockMvc.perform(get("/account/rules/entry"))
                .andExpect(jsonPath("$.open").value(false))
                .andExpect(jsonPath("$.entry.name").value("Locked in"));
        mockMvc.perform(post("/account/rules/entry").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(entryRequest("Too late", UPSETS)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("locked")));
        mockMvc.perform(delete("/account/rules/entry").with(csrf())).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT name FROM rule_entries", String.class)).isEqualTo("Locked in");
    }

    @Test
    void liveBoard_ranksEntriesAgainstChalkAndMassey_andRevealsRulesAfterLock() throws Exception {
        seedTournament();
        jdbc.update("INSERT INTO rule_entries (user_id, season_year, name, definition, definition_hash, entered_at) "
                + "VALUES (?, 2026, 'Upset city', ?::jsonb, 'a', '2026-03-01')", userId(USERNAME), UPSETS);
        jdbc.update("INSERT INTO rule_entries (user_id, season_year, name, definition, definition_hash, entered_at) "
                + "VALUES (?, 2026, 'Me too chalk', ?::jsonb, 'b', '2026-03-02')", userId(OTHER), CHALK);

        com.yotto.basketball.rules.BeatChalkService.Board board =
                applicationContext.getBean(com.yotto.basketball.rules.BeatChalkService.class).live();
        assertThat(board.seasons()).containsExactly(2026);
        assertThat(board.hasBracketPoints()).isTrue();
        assertThat(board.revealed()).isTrue();
        // Chalk, the Massey favorite and the chalk-copy entry are all perfect; benchmarks list first among ties
        assertThat(board.rows()).extracting(r -> r.name()).containsExactly("Chalk", "Massey favorite", "Me too chalk", "Upset city");
        assertThat(board.rows()).extracting(r -> r.rank()).containsExactly(1, 1, 1, 4);
        assertThat(board.rows()).extracting(r -> r.correct()).containsExactly(63, 63, 63, 31);
        assertThat(board.rows()).extracting(r -> r.bracketPoints()).containsExactly(192, 192, 192, 0);
        assertThat(board.rows().get(3).delta()).isEqualTo(-32);
        assertThat(board.rows().get(0).rulesUrl()).isNull();
        assertThat(board.rows().get(3).rulesUrl()).startsWith("/beat-chalk#r=");

        mockMvc.perform(get("/beat-chalk/leaderboard"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Upset city")))
                .andExpect(content().string(containsString(USERNAME)))
                .andExpect(content().string(containsString("Massey favorite")))
                .andExpect(content().string(containsString("see the rules")))
                .andExpect(content().string(containsString("are locked")));
        // No tournament before 2026 on file, so the tune-up board has nothing to score
        mockMvc.perform(get("/beat-chalk/leaderboard/tune-up"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("No past tournaments on file")));
    }

    @Test
    void tuneUpBoard_scoresOpenEntriesOnPastTournaments_withoutRevealingRules() throws Exception {
        seedTournament();
        // A far-future open season (the calendar backstop would close a near one); 2026 is now history
        jdbc.update("INSERT INTO seasons (year) VALUES (2031)");
        jdbc.update("INSERT INTO rule_entries (user_id, season_year, name, definition, definition_hash) VALUES (?, 2031, 'Upset city', ?::jsonb, 'a')",
                userId(USERNAME), UPSETS);

        mockMvc.perform(get("/beat-chalk/leaderboard/tune-up"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Upset city")))
                .andExpect(content().string(containsString("31/63")))
                .andExpect(content().string(containsString("-32")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("see the rules"))));
        mockMvc.perform(get("/beat-chalk/leaderboard"))
                .andExpect(content().string(containsString("The games haven")));
    }

    @Test
    @WithUserDetails(value = USERNAME, setupBefore = TestExecutionEvent.TEST_EXECUTION)
    void entry_failsClosed_whenTheBracketWasNeverScraped() throws Exception {
        // A season whose tournament is long past but has no NCAA games on file: the lock cannot
        // come from game data, so the calendar backstop must shut the window.
        jdbc.update("INSERT INTO seasons (year) VALUES (2024)");
        mockMvc.perform(get("/account/rules/entry"))
                .andExpect(jsonPath("$.seasonYear").value(2024))
                .andExpect(jsonPath("$.open").value(false));
        mockMvc.perform(post("/account/rules/entry").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(entryRequest("Hindsight", CHALK)))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rule_entries", Integer.class)).isZero();
    }
}
