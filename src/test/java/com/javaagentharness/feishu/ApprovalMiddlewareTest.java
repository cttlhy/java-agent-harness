package com.javaagentharness.feishu;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lark.oapi.Client;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.safety.Approver;
import com.javaagentharness.safety.PermissionEngine;
import com.javaagentharness.safety.PermissionMode;
import com.javaagentharness.safety.SafetyPolicy;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.tools.MiddlewareFunc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApprovalMiddlewareTest {

    @AfterEach
    void tearDown() {
        // 避免污染其它用例的 ThreadLocal
        FeishuReporter unbound = FeishuReporter.current();
        if (unbound != null) {
            unbound.unbind();
        }
    }

    @Test
    void allowsSafeToolWithoutBlocking(@TempDir Path dir) throws Exception {
        ApprovalManager manager = managerWithPolicy(dir, """
                approval_timeout_minutes: 1
                always_require_approval: []
                dangerous_patterns: {}
                """);
        MiddlewareFunc mw = ApprovalMiddleware.create(manager);

        MiddlewareFunc.Decision decision = mw.apply(
                BackgroundRequestContext.INSTANCE,
                new ToolCall("t-safe", "bash",
                        JsonNodeFactory.instance.objectNode().put("command", "echo hi")));

        assertTrue(decision.allowed());
    }

    @Test
    void rejectsWhenHumanRejects(@TempDir Path dir) throws Exception {
        ApprovalManager manager = managerWithPolicy(dir, """
                approval_timeout_minutes: 1
                always_require_approval:
                  - write_file
                dangerous_patterns: {}
                """);
        MiddlewareFunc mw = ApprovalMiddleware.create(manager);

        CompletableFuture.runAsync(() -> resolveWhenPending(manager, "t-reject", false, "人类拒绝"));

        MiddlewareFunc.Decision decision = mw.apply(
                BackgroundRequestContext.INSTANCE,
                new ToolCall("t-reject", "write_file",
                        JsonNodeFactory.instance.objectNode().put("path", "a.txt")));

        assertFalse(decision.allowed());
        assertEquals("人类拒绝", decision.rejectReason());
    }

    @Test
    void allowsWhenHumanApproves(@TempDir Path dir) throws Exception {
        ApprovalManager manager = managerWithPolicy(dir, """
                approval_timeout_minutes: 1
                always_require_approval:
                  - write_file
                dangerous_patterns: {}
                """);
        MiddlewareFunc mw = ApprovalMiddleware.create(manager);

        CompletableFuture.runAsync(() -> resolveWhenPending(manager, "t-ok", true, "ok"));

        MiddlewareFunc.Decision decision = mw.apply(
                BackgroundRequestContext.INSTANCE,
                new ToolCall("t-ok", "write_file",
                        JsonNodeFactory.instance.objectNode().put("path", "a.txt")));

        assertTrue(decision.allowed());
    }

    @Test
    void pushesApprovalNoticeViaBoundReporter(@TempDir Path dir) throws Exception {
        ApprovalManager manager = managerWithPolicy(dir, """
                approval_timeout_minutes: 1
                always_require_approval:
                  - write_file
                dangerous_patterns: {}
                """);
        CapturingReporter reporter = new CapturingReporter();
        reporter.bind();
        MiddlewareFunc mw = ApprovalMiddleware.create(manager);

        CompletableFuture.runAsync(() -> resolveWhenPending(manager, "t-push", true, "ok"));

        MiddlewareFunc.Decision decision = mw.apply(
                BackgroundRequestContext.INSTANCE,
                new ToolCall("t-push", "write_file",
                        JsonNodeFactory.instance.objectNode().put("path", "a.txt")));

        assertTrue(decision.allowed());
        assertFalse(reporter.messages.isEmpty());
        assertTrue(reporter.messages.get(0).contains("高危操作审批请求"));
        assertTrue(reporter.messages.get(0).contains("t-push"));
    }

    @Test
    void rejectsWithApprovalTimeoutErrorCode(@TempDir Path dir) throws Exception {
        ApprovalManager manager = managerWithPolicy(dir, """
                approval_timeout_minutes: 1
                always_require_approval:
                  - write_file
                dangerous_patterns: {}
                """);
        PermissionEngine engine = new PermissionEngine(manager.safetyPolicy(), PermissionMode.ASK);
        Approver timeoutApprover = (taskId, toolName, args, ctx) ->
                Approver.Outcome.timedOut("审批超时（1 分钟内未收到回复），已自动拒绝。");
        MiddlewareFunc mw = ApprovalMiddleware.create(engine, timeoutApprover);

        MiddlewareFunc.Decision decision = mw.apply(
                BackgroundRequestContext.INSTANCE,
                new ToolCall("t-timeout", "write_file",
                        JsonNodeFactory.instance.objectNode().put("path", "a.txt")));

        assertFalse(decision.allowed());
        assertEquals(ToolErrorCode.APPROVAL_TIMEOUT, decision.errorCode());
    }

    @Test
    void rejectsDeniedPatternWithoutBlocking(@TempDir Path dir) throws Exception {
        ApprovalManager manager = managerWithPolicy(dir, """
                approval_timeout_minutes: 1
                always_require_approval: []
                dangerous_patterns: {}
                deny_patterns:
                  bash:
                    - "rm\\\\s+-rf\\\\s+/"
                """);
        MiddlewareFunc mw = ApprovalMiddleware.create(manager);

        MiddlewareFunc.Decision decision = mw.apply(
                BackgroundRequestContext.INSTANCE,
                new ToolCall("t-deny", "bash",
                        JsonNodeFactory.instance.objectNode().put("command", "rm -rf /")));

        assertFalse(decision.allowed());
        assertEquals(ToolErrorCode.PERMISSION_DENIED, decision.errorCode());
    }

    @Test
    void bindExposesCurrentOnSameThread() {
        CapturingReporter reporter = new CapturingReporter();
        assertNull(FeishuReporter.current());
        reporter.bind();
        assertSame(reporter, FeishuReporter.current());
        reporter.unbind();
        assertNull(FeishuReporter.current());
    }

    private static ApprovalManager managerWithPolicy(Path dir, String yaml) throws Exception {
        Path policy = dir.resolve("safety-policy.yml");
        Files.writeString(policy, yaml);
        return new ApprovalManager(SafetyPolicy.load(policy));
    }

    private static void resolveWhenPending(
            ApprovalManager manager, String taskId, boolean allowed, String reason) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (manager.hasPending(taskId)) {
                manager.resolveApproval(taskId, allowed, reason);
                return;
            }
            sleepQuietly(20);
        }
        throw new IllegalStateException("审批任务未挂起: " + taskId);
    }

    private static void sleepQuietly(long millis) {
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 不真正调用飞书 API，只捕获审批通知文案。 */
    private static final class CapturingReporter extends FeishuReporter {
        final List<String> messages = new ArrayList<>();

        CapturingReporter() {
            super(Client.newBuilder("cli_test", "secret_test").build(), "chat_test");
        }

        @Override
        public void sendMsg(String text) {
            messages.add(text);
        }
    }
}
