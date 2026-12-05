package com.yotto.basketball.rules;

import com.yotto.basketball.entity.PredictionRule;
import com.yotto.basketball.repository.PredictionRuleRepository;
import jakarta.persistence.EntityNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

/** Saved rule sets: every write is parsed, validated and stored in normalized form. */
@Service
public class PredictionRuleService {

    public static final int MAX_PER_USER = 25;
    private static final int MAX_NAME = 60;

    private final PredictionRuleRepository repository;
    private final Clock clock;

    public PredictionRuleService(PredictionRuleRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<PredictionRule> list(long userId) {
        return repository.findByUserIdOrderByUpdatedAtDesc(userId);
    }

    /** Creates ({@code id == null}) or updates one of the user's rule sets. */
    @Transactional
    public PredictionRule save(long userId, Long id, String name, String definitionJson) {
        String cleanName = name == null ? "" : name.strip();
        if (cleanName.isEmpty() || cleanName.length() > MAX_NAME
                || cleanName.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Give the rule set a name of 1 to " + MAX_NAME + " characters");
        }
        RuleSetParser.Result parsed = RuleSetParser.parse(definitionJson);
        if (!parsed.ok()) {
            throw new IllegalArgumentException("Rule set is not valid: " + parsed.errors().get(0).message());
        }

        LocalDateTime now = LocalDateTime.now(clock);
        PredictionRule rule;
        if (id == null) {
            if (repository.countByUserId(userId) >= MAX_PER_USER) {
                throw new IllegalArgumentException("You can keep up to " + MAX_PER_USER
                        + " rule sets — delete one to save another");
            }
            rule = new PredictionRule();
            rule.setUserId(userId);
            rule.setCreatedAt(now);
        } else {
            rule = repository.findByIdAndUserId(id, userId)
                    .orElseThrow(() -> new EntityNotFoundException("Rule set not found"));
        }
        rule.setName(cleanName);
        rule.setDefinition(RuleSetParser.toJson(parsed.ruleSet()));
        rule.setDefinitionHash(RuleSetParser.hash(parsed.ruleSet()));
        rule.setUpdatedAt(now);
        return repository.save(rule);
    }

    @Transactional
    public void delete(long userId, long id) {
        PredictionRule rule = repository.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new EntityNotFoundException("Rule set not found"));
        repository.delete(rule);
    }
}
