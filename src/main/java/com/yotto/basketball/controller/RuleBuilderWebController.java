package com.yotto.basketball.controller;

import com.yotto.basketball.entity.PredictionRule;
import com.yotto.basketball.controller.dto.NavTab;
import com.yotto.basketball.rules.BeatChalkService;
import com.yotto.basketball.rules.PredictionRuleService;
import com.yotto.basketball.security.AppUserDetails;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseBody;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * "Can You Beat Chalk?" — the rule builder page, its leaderboard, and the
 * signed-in user's saved rule sets and leaderboard entry. The builder page is
 * anonymous-identical (drafts live in the browser), so it stays cacheable; the
 * save and entry endpoints sit under /account, which SecurityConfig already
 * restricts to authenticated users and CSRF-protects.
 */
@Controller
public class RuleBuilderWebController {

    private static final DateTimeFormatter LOCK_FMT =
            DateTimeFormatter.ofPattern("EEEE, MMMM d 'at' h:mm a 'ET'", Locale.US);

    private final PredictionRuleService ruleService;
    private final BeatChalkService beatChalkService;

    public RuleBuilderWebController(PredictionRuleService ruleService, BeatChalkService beatChalkService) {
        this.ruleService = ruleService;
        this.beatChalkService = beatChalkService;
    }

    @GetMapping("/beat-chalk")
    public String builder(Model model) {
        model.addAttribute("currentSection", "models");
        model.addAttribute("window", beatChalkService.window());
        return "pages/rule-builder";
    }

    /** The page's first address, live for a week in Dec 2026. */
    @GetMapping("/rules/builder")
    public org.springframework.web.servlet.view.RedirectView oldBuilder() {
        var view = new org.springframework.web.servlet.view.RedirectView("/beat-chalk");
        view.setStatusCode(org.springframework.http.HttpStatus.MOVED_PERMANENTLY);
        return view;
    }

    @GetMapping("/beat-chalk/leaderboard")
    public String leaderboard(@AuthenticationPrincipal AppUserDetails principal, Model model) {
        return board(beatChalkService.live(), true, principal, model);
    }

    @GetMapping("/beat-chalk/leaderboard/tune-up")
    public String tuneUp(@AuthenticationPrincipal AppUserDetails principal, Model model) {
        return board(beatChalkService.tuneUp(), false, principal, model);
    }

    private String board(BeatChalkService.Board board, boolean live, AppUserDetails principal, Model model) {
        BeatChalkService.Window window = beatChalkService.window();
        model.addAttribute("currentSection", "models");
        model.addAttribute("board", board);
        model.addAttribute("live", live);
        model.addAttribute("window", window);
        model.addAttribute("lockText", lockText(window));
        model.addAttribute("myUsername", principal == null ? null : principal.getUsername());
        String year = window.seasonYear() == null ? "This year's" : String.valueOf(window.seasonYear());
        model.addAttribute("tabs", List.of(
                new NavTab(year + " tournament", "/beat-chalk/leaderboard", live),
                new NavTab("Tune-up: past tournaments", "/beat-chalk/leaderboard/tune-up", !live)));
        if (!board.seasons().isEmpty()) {
            List<Integer> ys = board.seasons();
            model.addAttribute("seasonsText", ys.size() == 1 ? String.valueOf(ys.get(0))
                    : ys.get(0) + "\u2013" + ys.get(ys.size() - 1));
        }
        return "pages/beat-chalk-leaderboard";
    }

    private static String lockText(BeatChalkService.Window w) {
        if (w.lockTime() == null) return null;
        return w.lockTime().atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.of("America/New_York")).format(LOCK_FMT);
    }

    // ── Leaderboard entry (one per user per season) ──

    private Map<String, Object> entryState(long userId) {
        BeatChalkService.Window w = beatChalkService.window();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("seasonYear", w.seasonYear());
        body.put("open", w.open());
        body.put("lockText", lockText(w));
        body.put("entry", beatChalkService.myEntry(userId).orElse(null));
        return body;
    }

    @GetMapping("/account/rules/entry")
    @ResponseBody
    public Map<String, Object> entry(@AuthenticationPrincipal AppUserDetails principal) {
        return entryState(principal.getId());
    }

    @PostMapping("/account/rules/entry")
    @ResponseBody
    public ResponseEntity<?> enter(@AuthenticationPrincipal AppUserDetails principal,
                                   @RequestBody SaveRequest request) {
        try {
            beatChalkService.enter(principal.getId(), request.name(), request.definition());
            return ResponseEntity.ok(entryState(principal.getId()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    @DeleteMapping("/account/rules/entry")
    @ResponseBody
    public ResponseEntity<?> withdraw(@AuthenticationPrincipal AppUserDetails principal) {
        try {
            beatChalkService.withdraw(principal.getId());
            return ResponseEntity.ok(entryState(principal.getId()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    public record SavedRule(Long id, String name, String definition, String updatedAt) {
        static SavedRule of(PredictionRule r) {
            return new SavedRule(r.getId(), r.getName(), r.getDefinition(), r.getUpdatedAt().toString());
        }
    }

    public record SaveRequest(Long id, String name, String definition) {}

    @GetMapping("/account/rules")
    @ResponseBody
    public List<SavedRule> list(@AuthenticationPrincipal AppUserDetails principal) {
        return ruleService.list(principal.getId()).stream().map(SavedRule::of).toList();
    }

    @PostMapping("/account/rules")
    @ResponseBody
    public ResponseEntity<?> save(@AuthenticationPrincipal AppUserDetails principal,
                                  @RequestBody SaveRequest request) {
        try {
            return ResponseEntity.ok(SavedRule.of(
                    ruleService.save(principal.getId(), request.id(), request.name(), request.definition())));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    @DeleteMapping("/account/rules/{id}")
    @ResponseBody
    public ResponseEntity<Void> delete(@AuthenticationPrincipal AppUserDetails principal, @PathVariable long id) {
        ruleService.delete(principal.getId(), id);
        return ResponseEntity.noContent().build();
    }
}
