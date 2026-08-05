package com.javaagentharness.engine;

import com.javaagentharness.context.RecoveryManager;
import com.javaagentharness.memory.Compactor;
import com.javaagentharness.memory.ModelProfile;
import com.javaagentharness.provider.LLMProvider;

import java.util.Objects;

/**
 * {@link Loop} 构造参数；收敛原先多个重载构造器。
 */
public record LoopConfig(
        LLMProvider provider,
        WorkDirRegistry registryLookup,
        boolean planMode,
        Compactor compactor,
        ModelProfile modelProfile,
        RecoveryManager recovery,
        RunBudget runBudget) {

    public LoopConfig {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(registryLookup, "registryLookup");
        Objects.requireNonNull(compactor, "compactor");
        Objects.requireNonNull(modelProfile, "modelProfile");
        Objects.requireNonNull(runBudget, "runBudget");
        if (recovery == null) {
            recovery = new RecoveryManager();
        }
    }

    public static LoopConfig of(LLMProvider provider, WorkDirRegistry registryLookup) {
        return new LoopConfig(
                provider,
                registryLookup,
                false,
                Compactor.withDefaults(),
                ModelProfile.forModel(provider == null ? null : provider.modelId()),
                new RecoveryManager(),
                RunBudget.defaults());
    }

    public LoopConfig withPlanMode(boolean planMode) {
        return new LoopConfig(provider, registryLookup, planMode, compactor, modelProfile, recovery, runBudget);
    }

    public LoopConfig withCompactor(Compactor compactor) {
        return new LoopConfig(provider, registryLookup, planMode, compactor, modelProfile, recovery, runBudget);
    }

    public LoopConfig withModelProfile(ModelProfile modelProfile) {
        return new LoopConfig(provider, registryLookup, planMode, compactor, modelProfile, recovery, runBudget);
    }

    public LoopConfig withRecovery(RecoveryManager recovery) {
        return new LoopConfig(provider, registryLookup, planMode, compactor, modelProfile, recovery, runBudget);
    }

    public LoopConfig withRunBudget(RunBudget runBudget) {
        return new LoopConfig(provider, registryLookup, planMode, compactor, modelProfile, recovery, runBudget);
    }
}
