package com.javaagentharness;

import com.javaagentharness.safety.PermissionMode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class HarnessTest {

    @Test
    void resolveFallbackBlankDisables() {
        assertNull(Harness.resolveFallback(""));
    }

    @Test
    void defaultApproverMatchesMode() {
        assertNotNull(Harness.defaultApprover(PermissionMode.AUTO));
        assertNotNull(Harness.defaultApprover(PermissionMode.ASK));
        assertNotNull(Harness.defaultApprover(PermissionMode.DENY));
    }

    @Test
    void bootOptionsFluent() {
        Harness.BootOptions opts = Harness.BootOptions.defaults()
                .withModel("glm-4.7")
                .withPlanMode(true)
                .withPermissionMode(PermissionMode.DENY)
                .withFallbackModel("");
        assertEquals("glm-4.7", opts.model());
        assertEquals(true, opts.planMode());
        assertEquals(PermissionMode.DENY, opts.permissionMode());
        assertEquals("", opts.fallbackModel());
    }
}
