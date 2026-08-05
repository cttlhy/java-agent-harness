package com.javaagentharness;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 冒烟测试：主类仍可加载（不再依赖 Spring Boot 容器）。
 */
class JavaAgentHarnessApplicationTests {

    @Test
    void mainClassIsLoadable() {
        assertNotNull(JavaAgentHarnessApplication.class.getName());
    }
}
