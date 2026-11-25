package com.javaagentharness.provider;

import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolOutcome;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

class ClaudeProviderTest {

    @Test
    void toolResultIsErrorFollowsOutcome() throws Exception {
        assertThat(isError(observation(ToolOutcome.FAILED))).isTrue();
        assertThat(isError(observation(ToolOutcome.UNKNOWN))).isTrue();
        assertThat(isError(observation(ToolOutcome.SUCCEEDED))).isFalse();
        assertThat(isError(observation(null))).isFalse();
    }

    private static Message observation(ToolOutcome outcome) {
        return new Message(Role.USER, "tool output", null, "call_1", null, outcome, null);
    }

    private static boolean isError(Message message) throws Exception {
        Method method = ClaudeProvider.class.getDeclaredMethod("isFailedObservation", Message.class);
        method.setAccessible(true);
        return (boolean) method.invoke(null, message);
    }
}
