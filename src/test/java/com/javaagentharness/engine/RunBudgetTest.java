package com.javaagentharness.engine;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunBudgetTest {

    @Test
    void defaultsPreferCostAndTokenWithoutTurnCap() {
        RunBudget budget = RunBudget.defaults();
        assertThat(budget.turnLimited()).isFalse();
        assertThat(budget.tokenLimited()).isTrue();
        assertThat(budget.costLimited()).isTrue();
        assertThat(budget.maxTotalTokens()).isEqualTo(RunBudget.DEFAULT_MAX_TOTAL_TOKENS);
        assertThat(budget.maxCostUsd()).isEqualTo(RunBudget.DEFAULT_MAX_COST_USD);
        assertThat(RunBudget.DEFAULT_MAX_TOTAL_TOKENS).isEqualTo(1_000_000);
        assertThat(RunBudget.DEFAULT_MAX_COST_USD).isEqualTo(2.0);
    }

    @Test
    void ofMaxTurnsKeepsTokenAndCostDefaults() {
        RunBudget budget = RunBudget.ofMaxTurns(12);
        assertThat(budget.maxTurns()).isEqualTo(12);
        assertThat(budget.turnLimited()).isTrue();
        assertThat(budget.maxTotalTokens()).isEqualTo(RunBudget.DEFAULT_MAX_TOTAL_TOKENS);
        assertThat(budget.maxCostUsd()).isEqualTo(RunBudget.DEFAULT_MAX_COST_USD);
    }

    @Test
    void turnsOnlyDisablesTokenAndCostLimits() {
        RunBudget budget = RunBudget.turnsOnly(12);
        assertThat(budget.maxTurns()).isEqualTo(12);
        assertThat(budget.tokenLimited()).isFalse();
        assertThat(budget.costLimited()).isFalse();
    }

    @Test
    void ofMaxTurnsRejectsNonPositive() {
        assertThatThrownBy(() -> RunBudget.ofMaxTurns(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunBudget.turnsOnly(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
