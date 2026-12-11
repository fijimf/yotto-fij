package com.yotto.basketball.controller;

import com.yotto.basketball.rules.BacktestService;
import com.yotto.basketball.rules.RuleExplorerService;
import com.yotto.basketball.rules.RuleSet;
import com.yotto.basketball.rules.RuleSetParser;
import com.yotto.basketball.rules.RuleSetRenderer;
import com.yotto.basketball.rules.RuleTemplates;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON API behind the rule builder. Everything here is anonymous and
 * side-effect free: the backtest is a POST only because it carries a document
 * body — it computes and returns, and stores nothing (SecurityConfig exempts it
 * from the ADMIN-only rule and CSRF for that reason).
 */
@RestController
@RequestMapping("/api/rules")
public class RuleApiController {

    private final BacktestService backtestService;
    private final RuleExplorerService explorerService;

    public RuleApiController(BacktestService backtestService, RuleExplorerService explorerService) {
        this.backtestService = backtestService;
        this.explorerService = explorerService;
    }

    /** Everything the builder needs up front: the input vocabulary, starter templates, seasons on file. */
    @GetMapping("/bootstrap")
    public Map<String, Object> bootstrap() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("seasons", backtestService.seasons());
        body.put("inputs", explorerService.summaries());
        body.put("templates", RuleTemplates.all());
        body.put("maxRules", RuleSet.MAX_RULES);
        return body;
    }

    @GetMapping("/inputs/{name}")
    public RuleExplorerService.InputDetail input(@PathVariable String name) {
        return explorerService.detail(name);
    }

    /**
     * Validates a rule set and, when valid, runs it against every tournament on
     * file. Invalid documents come back 200 with {@code ok:false} and the full
     * error list — the builder treats that as form feedback, not a failure.
     */
    @PostMapping("/backtest")
    public ResponseEntity<Map<String, Object>> backtest(@RequestBody(required = false) String json) {
        RuleSetParser.Result parsed = RuleSetParser.parse(json);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", parsed.ok());
        body.put("errors", parsed.errors());
        body.put("warnings", parsed.warnings());
        if (parsed.ok()) {
            body.put("normalized", RuleSetParser.toMap(parsed.ruleSet()));
            body.put("canonical", RuleSetRenderer.canonical(parsed.ruleSet()));
            body.put("hash", RuleSetParser.hash(parsed.ruleSet()));
            body.put("result", backtestService.run(parsed.ruleSet()));
        } else {
            body.put("normalized", null);
            body.put("canonical", null);
            body.put("result", null);
        }
        return ResponseEntity.ok(body);
    }
}
