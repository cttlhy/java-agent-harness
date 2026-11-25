package com.javaagentharness.context;

import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.schema.ToolResult;
import org.junit.jupiter.api.Test;

import java.nio.file.NoSuchFileException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecoveryManagerTest {

    private final RecoveryManager recoveryManager = new RecoveryManager();

    @Test
    void injectsHintByErrorCodeSwitch() {
        String enhanced = recoveryManager.analyzeAndInject(
                ToolErrorCode.EDIT_OLD_TEXT_NOT_FOUND,
                "在文件中未找到 old_text");

        assertTrue(enhanced.contains("在文件中未找到 old_text"));
        assertTrue(enhanced.contains("[系统救援指南]:"));
        assertTrue(enhanced.contains("read_file"));
    }

    @Test
    void unknownCodeReturnsRawError() {
        String raw = "某种未知错误";
        assertEquals(raw, recoveryManager.analyzeAndInject(ToolErrorCode.UNKNOWN, raw));
    }

    @Test
    void analyzesToolExceptionViaClassifier() {
        ToolException ex = new ToolException(
                ToolErrorCode.EDIT_OLD_TEXT_AMBIGUOUS,
                "old_text 匹配到了 3 处");

        String enhanced = recoveryManager.analyzeAndInject(ex);
        assertTrue(enhanced.contains("唯一性"));
    }

    @Test
    void classifiesNoSuchFileException() {
        ToolErrorCode code = ToolErrorClassifier.fromThrowable(
                new ToolException(
                        ToolErrorClassifier.fromThrowable(new NoSuchFileException("missing.txt")),
                        "打开文件失败: missing.txt",
                        new NoSuchFileException("missing.txt")));

        assertEquals(ToolErrorCode.FILE_NOT_FOUND, code);

        String enhanced = recoveryManager.analyzeAndInject(code, "打开文件失败: missing.txt");
        assertTrue(enhanced.contains("ls -la"));
    }

    @Test
    void classifiesBashCommandNotFound() {
        String output = "执行报错: 进程退出码 127\n输出:\nfoo: command not found\n";
        assertEquals(ToolErrorCode.BASH_COMMAND_NOT_FOUND, ToolErrorClassifier.fromBashOutput(output));

        String enhanced = recoveryManager.analyzeAndInjectBashOutput(output);
        assertTrue(enhanced.contains("替代命令"));
        assertFalse(enhanced.equals(output));
    }

    @Test
    void classifiesBashTimeout() {
        String output = "[警告: 命令执行超时(30s)，已被系统强制终止。]";
        assertEquals(ToolErrorCode.BASH_TIMEOUT, ToolErrorClassifier.fromBashOutput(output));

        String enhanced = recoveryManager.analyzeAndInject(
                ToolErrorCode.BASH_TIMEOUT, output);
        assertTrue(enhanced.contains("禁止原样重试"));
        assertTrue(enhanced.contains("只读"));
    }

    @Test
    void unknownOutcomeDoesNotAskBlindRetry() {
        ToolResult unknown = ToolResult.unknown(
                "call-timeout",
                "[警告: 命令执行超时]",
                ToolErrorCode.BASH_TIMEOUT);
        String enhanced = recoveryManager.analyzeAndInject(unknown);
        assertTrue(unknown.isError());
        assertTrue(unknown.isUnknown());
        assertTrue(enhanced.contains("禁止原样重试"));
        assertFalse(enhanced.contains("不要阻塞主线程"));
    }

    @Test
    void injectsFromToolResultInEnginePath() {
        ToolResult failed = ToolResult.error(
                "call-1",
                "Error executing edit_file: 在文件中未找到 old_text",
                ToolErrorCode.EDIT_OLD_TEXT_NOT_FOUND);

        String enhanced = recoveryManager.analyzeAndInject(failed);
        assertTrue(enhanced.contains("[系统救援指南]:"));
        assertTrue(enhanced.contains("read_file"));
    }
}
