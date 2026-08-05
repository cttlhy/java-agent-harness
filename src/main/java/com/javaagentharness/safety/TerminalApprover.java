package com.javaagentharness.safety;

import com.javaagentharness.context.RequestContext;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 终端 y/n 审批：本地 CLI {@link PermissionMode#ASK} 时使用。
 */
public final class TerminalApprover implements Approver {

    public static final TerminalApprover INSTANCE = new TerminalApprover();

    private TerminalApprover() {
    }

    @Override
    public Outcome ask(String taskId, String toolName, String args, RequestContext context) {
        System.out.printf("%n\033[31m[需要审批 TaskID: %s]\033[0m 工具=%s 参数=%s%n",
                taskId, toolName, args);
        System.out.print("是否批准？(y/n): ");
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            if (line != null && line.trim().equalsIgnoreCase("y")) {
                return Outcome.approved();
            }
            return Outcome.rejected("终端用户拒绝操作。");
        } catch (Exception e) {
            return Outcome.rejected("读取终端输入失败: " + e.getMessage());
        }
    }
}
