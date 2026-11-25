package com.javaagentharness.schema;

/**
 * 工具执行失败的标准化错误码。
 * <p>
 * 企业级落地时，恢复策略必须基于稳定的 Error Code 分发，
 * 禁止依赖脆弱的自然语言关键字匹配。
 */
public enum ToolErrorCode {

    /** edit_file：old_text 在文件中未找到 */
    EDIT_OLD_TEXT_NOT_FOUND,

    /** edit_file：old_text 命中多处，不具备唯一性 */
    EDIT_OLD_TEXT_AMBIGUOUS,

    /** edit_file：编辑前未调用 read_file */
    EDIT_FILE_NOT_READ,

    /** edit_file：自上次 read_file 后文件内容已变更 */
    EDIT_FILE_STALE,

    /** read_file / write_file：目标路径不存在 */
    FILE_NOT_FOUND,

    /** read_file / write_file：无权限访问 */
    PERMISSION_DENIED,

    /** 文件工具：路径解析后越出工作区沙箱 */
    PATH_ESCAPE,

    /** 审批等待超时（人批未在时限内应答） */
    APPROVAL_TIMEOUT,

    /** bash：命令不存在 */
    BASH_COMMAND_NOT_FOUND,

    /** bash：执行超时被强杀 */
    BASH_TIMEOUT,

    /** bash：语法错误 */
    BASH_SYNTAX_ERROR,

    /** write_file / edit_file：写后回读与预期不符 */
    POST_CHECK_FAILED,

    /** 未识别的错误，不做救援增强 */
    UNKNOWN
}
