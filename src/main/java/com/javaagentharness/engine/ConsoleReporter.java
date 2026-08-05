package com.javaagentharness.engine;

import com.javaagentharness.context.RequestContext;

/**
 * 终端 (CLI) 展现层：将引擎回调直接打印到标准输出；支持流式增量打印。
 */
public class ConsoleReporter implements Reporter {

    private boolean streaming;

    @Override
    public void onThinking(RequestContext context) {
        System.out.println("💭 思考中...");
    }

    @Override
    public void onToolCall(RequestContext context, String toolName, String args) {
        System.out.printf("[🛠️ 调用工具] %s%n", toolName);
        // 截断过长的参数显示，保持终端清爽
        String displayArgs = args == null ? "" : args.replace("\n", "\\n").replace("\r", "\\r");
        if (displayArgs.length() > 150) {
            displayArgs = displayArgs.substring(0, 150) + "... (已截断)";
        }
        System.out.printf("   参数: %s%n", displayArgs);
    }

    @Override
    public void onToolResult(RequestContext context, String toolName, String result, boolean isError) {
        if (isError) {
            System.out.printf("❌ 工具 %s 报错: %s%n", toolName, result);
        } else {
            System.out.printf("✅ 工具 %s 完成 (返回 %d 字节)%n", toolName, result == null ? 0 : result.length());
        }
    }

    @Override
    public void onMessageStart(RequestContext context) {
        System.out.print("🤖 模型: ");
        System.out.flush();
        streaming = true;
    }

    @Override
    public void onMessageDelta(RequestContext context, String delta) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        System.out.print(delta);
        System.out.flush();
    }

    @Override
    public void onMessageEnd(RequestContext context) {
        System.out.println();
        streaming = false;
    }

    @Override
    public void onMessage(RequestContext context, String content) {
        // 已流式打印过则跳过，避免重复
        if (streaming) {
            return;
        }
        System.out.printf("🤖 模型: %s%n", content);
    }
}
