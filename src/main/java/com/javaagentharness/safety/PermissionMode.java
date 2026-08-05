package com.javaagentharness.safety;

/**
 * 渠道对「需审批」操作的处置模式。
 * <p>
 * 策略文件对 ALLOW / ASK / DENY 的判定在 {@link PermissionEngine} 中统一；
 * 本枚举仅影响 ASK 态如何落地（自动放行、阻塞等人、或硬拒）。
 */
public enum PermissionMode {

    /** 命中 ASK 规则时自动放行（CLI YOLO） */
    AUTO,

    /** 命中 ASK 规则时委托 {@link Approver} 阻塞等待 */
    ASK,

    /** 命中 ASK 规则时等同于 DENY */
    DENY;

    /**
     * 解析 CLI / 环境变量中的模式字符串；无法识别时返回 {@link #AUTO}。
     */
    public static PermissionMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return AUTO;
        }
        return switch (raw.trim().toLowerCase()) {
            case "ask", "approval", "approve" -> ASK;
            case "deny", "denied", "block" -> DENY;
            case "auto", "yolo", "allow" -> AUTO;
            default -> AUTO;
        };
    }
}
