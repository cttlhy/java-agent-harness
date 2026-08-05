package com.javaagentharness.safety;

/**
 * 工具调用权限裁决三态。
 */
public enum PermissionVerdict {

    /** 直接放行 */
    ALLOW,

    /** 需要人工审批 */
    ASK,

    /** 策略硬阻断，不可执行 */
    DENY
}
