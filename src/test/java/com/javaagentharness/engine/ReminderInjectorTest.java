package com.javaagentharness.engine;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.schema.ToolResult;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ReminderInjectorTest {

    private final ReminderInjector injector = new ReminderInjector();

    @Test
    void successClearsOnlyThatFingerprint() {
        ToolCall a = call("read_file", "a.txt");
        ToolCall b = call("read_file", "b.txt");
        fail(a);
        fail(a);
        fail(b);
        fail(b);

        ReminderInjector.Decision afterSuccess = injector.check(a, ToolResult.ok("1", "ok"));
        assertThat(afterSuccess.kind()).isEqualTo(ReminderInjector.Kind.NONE);

        // a 已清零，需重新累计
        assertThat(injector.check(a, error()).kind()).isEqualTo(ReminderInjector.Kind.NONE);
        assertThat(injector.check(a, error()).kind()).isEqualTo(ReminderInjector.Kind.NONE);
        assertThat(injector.check(a, error()).kind()).isEqualTo(ReminderInjector.Kind.NUDGE);

        // b 仍保留 2 次失败，再失败一次即达阈值 3
        assertThat(injector.check(b, error()).kind()).isEqualTo(ReminderInjector.Kind.NUDGE);
    }

    @Test
    void nudgesOnceAtThresholdThenNoneUntilHalt() {
        ToolCall call = call("read_file", "secret_key.txt");

        assertThat(injector.check(call, error()).kind()).isEqualTo(ReminderInjector.Kind.NONE);
        assertThat(injector.check(call, error()).kind()).isEqualTo(ReminderInjector.Kind.NONE);

        ReminderInjector.Decision nudge = injector.check(call, error());
        assertThat(nudge.kind()).isEqualTo(ReminderInjector.Kind.NUDGE);
        assertThat(nudge.message().getContent()).contains("SYSTEM REMINDER");
        assertThat(nudge.message().getContent()).contains("强制终止");

        // 第 4 次：已注入过，不再重复 nudge
        assertThat(injector.check(call, error()).kind()).isEqualTo(ReminderInjector.Kind.NONE);

        ReminderInjector.Decision halt = injector.check(call, error());
        assertThat(halt.kind()).isEqualTo(ReminderInjector.Kind.HALT);
        assertThat(halt.message().getContent()).contains("SYSTEM HALT");
    }

    @Test
    void differentArgsDoNotShareCounter() {
        ToolCall a = call("read_file", "a.txt");
        ToolCall b = call("read_file", "b.txt");

        fail(a);
        fail(a);
        assertThat(injector.check(b, error()).kind()).isEqualTo(ReminderInjector.Kind.NONE);
        assertThat(injector.check(b, error()).kind()).isEqualTo(ReminderInjector.Kind.NONE);
        // a 第 3 次才 nudge
        assertThat(injector.check(a, error()).kind()).isEqualTo(ReminderInjector.Kind.NUDGE);
    }

    @Test
    void bashCoarseFingerprintSharesFailureAcrossArgVariants() {
        ToolCall mvn1 = bash("cd .. && mvn compile 2>&1 | head -50");
        ToolCall mvn2 = bash("mvn -q test");

        assertThat(ReminderInjector.extractBashVerb("cd .. && mvn compile 2>&1 | head -50"))
                .isEqualTo("mvn");
        assertThat(ReminderInjector.generateCoarseFingerprint("bash", mvn1.arguments()))
                .isEqualTo("bash:mvn");

        fail(mvn1);
        fail(mvn2);
        ReminderInjector.Decision nudge = injector.check(bash("mvn package"), error());
        assertThat(nudge.kind()).isEqualTo(ReminderInjector.Kind.NUDGE);
        assertThat(nudge.message().getContent()).contains("bash:mvn");
    }

    @Test
    void exploratoryBashVerbsDoNotShareCoarseFingerprint() {
        assertThat(ReminderInjector.generateCoarseFingerprint(
                "bash", bash("grep -rn '@Select' src/").arguments())).isNull();
        assertThat(ReminderInjector.generateCoarseFingerprint(
                "bash", bash("grep foo bar").arguments())).isNull();

        // 不同参数的 grep 失败互不影响粗计数；各自精确指纹独立
        fail(bash("grep a a.txt"));
        fail(bash("grep b b.txt"));
        assertThat(injector.check(bash("grep c c.txt"), error()).kind())
                .isEqualTo(ReminderInjector.Kind.NONE);
    }

    @Test
    void semanticSuccessDoesNotCountAsFailure() {
        ToolCall grep = bash("grep -rn pattern src/");
        // exit 1 语义成功：isError=false，应清零而非累计
        assertThat(injector.check(grep, ToolResult.ok("1", "[exit=1，对 grep 属正常结果：未找到匹配]", 1))
                .kind()).isEqualTo(ReminderInjector.Kind.NONE);
        fail(grep);
        fail(grep);
        // 仅累计了 2 次真失败，尚未 nudge
        assertThat(injector.check(grep, error()).kind()).isEqualTo(ReminderInjector.Kind.NUDGE);
    }

    @Test
    void recitesOnceWhenTodoDigestStaysTheSame() {
        String digest = "1\u0001pending\u0001写文件\n";
        String goal = "把 version 改成 v2";
        String snapshot = "当前待办快照\n- [ ] 1: 写文件";

        assertThat(injector.noteTodoProgress(digest, goal, snapshot).kind())
                .isEqualTo(ReminderInjector.Kind.NONE);
        assertThat(injector.noteTodoProgress(digest, goal, snapshot).kind())
                .isEqualTo(ReminderInjector.Kind.NONE);
        assertThat(injector.noteTodoProgress(digest, goal, snapshot).kind())
                .isEqualTo(ReminderInjector.Kind.NONE);

        ReminderInjector.Decision recited = injector.noteTodoProgress(digest, goal, snapshot);
        assertThat(recited.kind()).isEqualTo(ReminderInjector.Kind.NUDGE);
        assertThat(recited.message().getContent()).contains("[PROGRESS RECITATION]");
        assertThat(recited.message().getContent()).contains(goal);
        assertThat(recited.message().getContent()).contains("写文件");

        assertThat(injector.noteTodoProgress(digest, goal, snapshot).kind())
                .isEqualTo(ReminderInjector.Kind.NONE);

        String moved = "1\u0001completed\u0001写文件\n";
        assertThat(injector.noteTodoProgress(moved, goal, snapshot).kind())
                .isEqualTo(ReminderInjector.Kind.NONE);
        injector.noteTodoProgress(moved, goal, snapshot);
        injector.noteTodoProgress(moved, goal, snapshot);
        assertThat(injector.noteTodoProgress(moved, goal, snapshot).kind())
                .isEqualTo(ReminderInjector.Kind.NUDGE);
    }

    @Test
    void blankTodoDigestResetsStagnation() {
        String digest = "1\u0001pending\u0001写文件\n";
        injector.noteTodoProgress(digest, "目标", "快照");
        injector.noteTodoProgress(digest, "目标", "快照");
        injector.noteTodoProgress("", "目标", null);

        assertThat(injector.noteTodoProgress(digest, "目标", "快照").kind())
                .isEqualTo(ReminderInjector.Kind.NONE);
        assertThat(injector.noteTodoProgress(digest, "目标", "快照").kind())
                .isEqualTo(ReminderInjector.Kind.NONE);
        assertThat(injector.noteTodoProgress(digest, "目标", "快照").kind())
                .isEqualTo(ReminderInjector.Kind.NONE);
    }

    private static ToolCall call(String name, String path) {
        return new ToolCall(
                "tc-1",
                name,
                JsonNodeFactory.instance.objectNode().put("path", path));
    }

    private static ToolCall bash(String command) {
        ObjectNode args = JsonNodeFactory.instance.objectNode().put("command", command);
        return new ToolCall("tc-bash", "bash", args);
    }

    private static ToolResult error() {
        return ToolResult.error("tc-1", "File Not Found", ToolErrorCode.FILE_NOT_FOUND);
    }

    private void fail(ToolCall call) {
        assertThat(injector.check(call, error()).kind()).isEqualTo(ReminderInjector.Kind.NONE);
    }
}
