package com.javaagentharness.memory;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModelProfileTest {

    @Test
    void budgetRespectsSoftHardTargetOrdering() {
        TokenBudget budget = ModelProfile.zhipuGlm("glm-4.7").budget();
        assertThat(budget.targetLimit()).isLessThan(budget.softLimit());
        assertThat(budget.softLimit()).isLessThan(budget.hardLimit());
        assertThat(budget.hardLimit()).isLessThanOrEqualTo(budget.inputBudget());
    }

    @Test
    void forModelPicksGeminiAndLocalProfiles() {
        assertThat(ModelProfile.forModel("gemini-3.1-pro").contextWindow()).isEqualTo(1_000_000);
        assertThat(ModelProfile.forModel("llama-3-8k").contextWindow()).isEqualTo(8_192);
        assertThat(ModelProfile.forModel("glm-4.7").contextWindow()).isEqualTo(128_000);
    }

    @Test
    void rejectsInvalidRatios() {
        assertThatThrownBy(() -> new ModelProfile(
                "x", 1000, 100, 0.9, 0.8, 0.5, 3.5, 4, 0.05))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
