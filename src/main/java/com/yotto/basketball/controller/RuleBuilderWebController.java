package com.yotto.basketball.controller;

import com.yotto.basketball.entity.PredictionRule;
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

import java.util.List;
import java.util.Map;

/**
 * The rule builder page plus the signed-in user's saved rule sets. The page is
 * anonymous-identical (drafts live in the browser), so it stays cacheable; the
 * save endpoints sit under /account, which SecurityConfig already restricts to
 * authenticated users and CSRF-protects.
 */
@Controller
public class RuleBuilderWebController {

    private final PredictionRuleService ruleService;

    public RuleBuilderWebController(PredictionRuleService ruleService) {
        this.ruleService = ruleService;
    }

    @GetMapping("/rules/builder")
    public String builder(Model model) {
        model.addAttribute("currentSection", "models");
        return "pages/rule-builder";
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
