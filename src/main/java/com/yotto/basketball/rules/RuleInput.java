package com.yotto.basketball.rules;

import java.util.Set;

/**
 * One entry of the rule-language input vocabulary (§5): a named per-team number
 * and the metadata the validator, evaluator and builder UI need.
 *
 * @param displayScale stored value × displayScale = what a human reads (100 for
 *                     stats stored as fractions and shown as percentages).
 *                     Thresholds are stored in stored units.
 * @param displayUnit  short suffix for an ABSOLUTE threshold in display units
 *                     ("pts", "%", "" …)
 */
public record RuleInput(String name,
                        String title,
                        String shortTitle,
                        String category,
                        Kind kind,
                        boolean higherIsBetter,
                        boolean neutral,
                        boolean ratioScale,
                        double displayScale,
                        int decimals,
                        String displayUnit,
                        String description,
                        String mechanics,
                        Set<RuleSet.Unit> units) {

    public enum Kind { STAT, RATING, SEED }

    public boolean allows(RuleSet.Unit unit) { return units.contains(unit); }

    public RuleSet.Direction defaultDirection() {
        return higherIsBetter ? RuleSet.Direction.HIGHER : RuleSet.Direction.LOWER;
    }
}
