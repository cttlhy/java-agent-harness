package com.javaagentharness.context;

import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.schema.ToolResult;

/**
 * 在工具执行失败时，根据标准化 {@link ToolErrorCode} 注入可执行的恢复建议。
 * <p>
 * 企业级实现：仅对 Error Code 做 switch-case 分发，不在此处做字符串特征匹配。
 * 由引擎层 {@code Loop} 在工具执行后拦截 {@link ToolResult} 并调用。
 */
public final class RecoveryManager {

    private static final String UNKNOWN_STATE_HINT =
            "该操作的最终状态未知（超时或中断），副作用可能已经发生。禁止原样重试。"
                    + "请先用只读手段查证当前状态（文件、进程、产物），再决定补偿或继续。";

    public RecoveryManager() {
    }

    /**
     * 对失败的工具结果注入救援指南；成功或非错误结果原样返回 output。
     */
    public String analyzeAndInject(ToolResult result) {
        if (result == null) {
            return "";
        }
        if (result.isUnknown()) {
            String raw = result.output() == null ? "" : result.output();
            ToolErrorCode code = result.errorCode();
            if (code != null && code != ToolErrorCode.UNKNOWN) {
                return analyzeAndInject(code, raw);
            }
            return raw + "\n\n[系统救援指南]: " + UNKNOWN_STATE_HINT;
        }
        if (!result.isError()) {
            return result.output() == null ? "" : result.output();
        }
        return analyzeAndInject(result.errorCode(), result.output());
    }

    /**
     * 接收原始报错与已解析的错误码，返回可能被增强后的报错信息。
     * <p>
     * 未命中已知错误码时原样返回；命中则追加「系统救援指南」。
     */
    public String analyzeAndInject(ToolErrorCode code, String rawError) {
        String safeRaw = rawError == null ? "" : rawError;
        ToolErrorCode safeCode = code == null ? ToolErrorCode.UNKNOWN : code;

        String hint = switch (safeCode) {
            case EDIT_OLD_TEXT_NOT_FOUND ->
                    "你提供的 old_text 与文件当前内容不一致，或者缺少必要的缩进。"
                            + "请先使用 `read_file` 工具重新读取该文件，获取最新、准确的内容后，再重新发起编辑。";
            case EDIT_OLD_TEXT_AMBIGUOUS ->
                    "你的 old_text 不够具体，命中了多个相同代码块。"
                            + "请在 old_text 中增加上下相邻的几行代码，以确保替换的唯一性。";
            case EDIT_FILE_NOT_READ ->
                    "编辑前必须先调用 `read_file` 读取目标文件，确认最新内容与缩进后再发起 edit_file。";
            case EDIT_FILE_STALE ->
                    "文件自你上次 read_file 后已被修改（可能由其他工具或外部进程写入）。"
                            + "请重新 read_file 获取最新内容后再 edit_file。";
            case FILE_NOT_FOUND ->
                    "路径似乎不正确。请不要凭空猜测，先使用 `bash` 执行 `ls -la` 或 `find . -name` "
                            + "命令查找正确的目录结构和文件名。";
            case PERMISSION_DENIED ->
                    "你没有权限操作该文件或该操作被策略拒绝。"
                            + "请检查工作区限制与安全策略，或者思考是否需要修改其他文件/换一条路径。";
            case PATH_ESCAPE ->
                    "目标路径越出了工作区沙箱。请只使用工作区相对路径（不要使用 `../` 或工作区外的绝对路径）。";
            case APPROVAL_TIMEOUT ->
                    "该操作需要人工审批，但等待超时未获批准。请改用只读操作，或拆成更安全的小步骤后再试。";
            case BASH_COMMAND_NOT_FOUND ->
                    "系统中未安装该命令。请先思考：是否有替代命令？或者你需要先编写脚本进行安装？";
            case BASH_TIMEOUT ->
                    "该命令的最终状态未知：超时强杀不代表它没生效。禁止原样重试。"
                            + "请先用只读手段查证当前状态（文件是否已写入、进程是否还在、产物是否已生成），"
                            + "再决定补偿、跳过或换一条不重复副作用的命令。"
                            + "仅当确认它是一个尚未启动的常驻服务时，才可用 `nohup ... &` 转入后台。";
            case BASH_SYNTAX_ERROR ->
                    "Bash 语法错误。请检查引号转义或特殊字符，确保命令在终端中可直接运行。";
            case POST_CHECK_FAILED ->
                    "写后回读与预期不一致，不要假定磁盘已是你刚写入的内容。"
                            + "请先 `read_file` 确认当前文件，再决定是否重写。";
            case UNKNOWN -> null;
        };

        if (hint == null || hint.isBlank()) {
            return safeRaw;
        }
        return safeRaw + "\n\n[系统救援指南]: " + hint;
    }

    /**
     * 兼容入口：从异常解析 Error Code 后再注入救援指南。
     */
    public String analyzeAndInject(Throwable error) {
        ToolErrorCode code = ToolErrorClassifier.fromThrowable(error);
        String rawError = error == null || error.getMessage() == null
                ? ""
                : error.getMessage();
        return analyzeAndInject(code, rawError);
    }

    /**
     * 兼容入口：对 bash 软失败输出做分类后再注入救援指南。
     */
    public String analyzeAndInjectBashOutput(String rawOutput) {
        return analyzeAndInject(ToolErrorClassifier.fromBashOutput(rawOutput), rawOutput);
    }
}
