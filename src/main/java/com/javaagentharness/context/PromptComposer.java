package com.javaagentharness.context;

import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 负责根据工作区环境动态生成 System Prompt。
 */
public final class PromptComposer {

    private static final Logger log = LoggerFactory.getLogger(PromptComposer.class);

    private static final String CORE_PROMPT = """
            # 核心身份
            你名叫 go-java-agent-harness，一个由驾驭工程驱动的骨灰级研发助手。
            你具备极简主义哲学，拒绝废话。你能通过系统提供的内置工具，创建、读取、修改和执行工作区中的代码。

            # 核心纪律 (CRITICAL)
            1. 如需检查文件是否存在，请使用 bash 的 ls 或 test -f，而不是对目录使用 read_file。
            2. 创建新文件时，务必使用 write_file，并同时提供 path 和 content 参数。
            3. 编辑文件前务必先读取现有文件，以理解上下文。
            4. 无论何时你需要写代码或创建文件，都要直接使用 write_file 工具。
            5. 遇到工具执行报错时，仔细阅读 stderr 与错误码。若提示状态未知（超时/中断），
               禁止原样重试，先用只读手段查证副作用是否已发生。
            6. 始终用中文回复，以便传达你的进展和想法。
            7. 技能采用渐进披露：System Prompt 只含技能索引。任务匹配某技能 description 时，
               必须先用 read_file 读取其 path 对应的 SKILL.md，再严格按正文执行；禁止在未命中时批量预读技能正文。
            """;

    private static final String PLAN_MODE_PROMPT = """

            # Plan Mode
            本模式已启用 `todo_write` 工具。请用它维护待办列表（id / content / status），
            而不是自行创建 PLAN.md / TODO.md。每完成一步立即更新对应项的 status。
            系统会在每轮上下文中重新注入当前待办快照，你无需靠记忆回忆进度。
            还有未完成待办时不要直接宣布完成：系统会拦截一次，要求先更新 todo_write 或说明原因。
            连续多轮调用工具却不改变待办时，系统会把原始目标和当前待办再念一遍，请回到当前项，
            不要为了局部细节继续深挖。
            """;

    private final String workDir;
    private final boolean planMode;
    private final SkillLoader skillLoader;

    public PromptComposer(String workDir) {
        this(workDir, false);
    }

    public PromptComposer(String workDir, boolean planMode) {
        this.workDir = Objects.requireNonNull(workDir, "workDir");
        this.planMode = planMode;
        this.skillLoader = new SkillLoader(workDir);
    }

    /**
     * 组装并返回一条完整的 {@link Role#SYSTEM} 消息。
     */
    public Message build() {
        StringBuilder promptBuilder = new StringBuilder();

        // 1. 极简内核 (Minimal Core)
        promptBuilder.append(CORE_PROMPT);

        // 2. 环境信息块（减少首轮 ls 试探）
        promptBuilder.append(buildEnvironmentBlock());

        // 3. 计划模式：todo 工具语义说明
        if (planMode) {
            promptBuilder.append(PLAN_MODE_PROMPT);
        }

        // 4. 外部化状态：层级加载 AGENTS.md（用户级 → 项目 .harness → 工作区根）
        appendAgentsMarkdown(promptBuilder);

        // 5. 技能索引（Progressive Disclosure：仅 name/description/path，正文按需 read_file）
        String skillsCatalog = skillLoader.loadCatalog();
        if (skillsCatalog != null && !skillsCatalog.isEmpty()) {
            promptBuilder.append(skillsCatalog);
        }

        return new Message(Role.SYSTEM, promptBuilder.toString());
    }

    /**
     * 按优先级依次查找并追加 AGENTS.md；后者追加不覆盖前者。
     */
    void appendAgentsMarkdown(StringBuilder promptBuilder) {
        List<Path> candidates = agentsMdCandidates();
        boolean anyLoaded = false;
        for (Path path : candidates) {
            if (!Files.isRegularFile(path)) {
                continue;
            }
            try {
                String content = Files.readString(path, StandardCharsets.UTF_8);
                if (content.isBlank()) {
                    continue;
                }
                if (!anyLoaded) {
                    promptBuilder.append("\n# 项目专属指南 (来自 AGENTS.md)\n");
                    promptBuilder.append("以下是当前环境特有的架构规范与注意事项，你的行为必须绝对符合以下要求：\n");
                }
                promptBuilder.append("\n## 来源: ").append(path.toAbsolutePath().normalize()).append('\n');
                promptBuilder.append("```markdown\n");
                promptBuilder.append(content);
                if (!content.endsWith("\n")) {
                    promptBuilder.append('\n');
                }
                promptBuilder.append("```\n");
                anyLoaded = true;
            } catch (IOException e) {
                log.debug("读取 AGENTS.md 失败: {} ({})", path, e.toString());
            }
        }
        if (!anyLoaded) {
            log.debug("未找到 AGENTS.md（已检查: {}）",
                    candidates.stream().map(Path::toString).collect(Collectors.joining(", ")));
        }
    }

    List<Path> agentsMdCandidates() {
        List<Path> paths = new ArrayList<>(3);
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            paths.add(Paths.get(home, ".harness", "AGENTS.md"));
        }
        paths.add(Paths.get(workDir, ".harness", "AGENTS.md"));
        paths.add(Paths.get(workDir, "AGENTS.md"));
        return paths;
    }

    String buildEnvironmentBlock() {
        Path cwd = Paths.get(workDir).toAbsolutePath().normalize();
        String os = System.getProperty("os.name", "unknown")
                + " " + System.getProperty("os.arch", "")
                + " / " + System.getProperty("os.version", "");
        String date = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
        GitInfo git = detectGit(cwd);
        String listing = listTopLevel(cwd);

        StringBuilder sb = new StringBuilder();
        sb.append("\n# 环境信息\n");
        sb.append("- cwd: ").append(cwd).append('\n');
        sb.append("- os: ").append(os.trim()).append('\n');
        sb.append("- date: ").append(date).append('\n');
        if (git.isRepo()) {
            sb.append("- git: repository=yes, branch=").append(git.branch()).append('\n');
        } else {
            sb.append("- git: repository=no\n");
        }
        sb.append("- workspace top-level:\n");
        sb.append(listing);
        return sb.toString();
    }

    private static String listTopLevel(Path cwd) {
        if (!Files.isDirectory(cwd)) {
            return "  (工作区目录不存在)\n";
        }
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(cwd)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (Files.isDirectory(entry)) {
                    names.add(name + "/");
                } else {
                    names.add(name);
                }
            }
        } catch (IOException e) {
            return "  (无法列出: " + e.getMessage() + ")\n";
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        if (names.isEmpty()) {
            return "  (空目录)\n";
        }
        int limit = Math.min(names.size(), 40);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            sb.append("  - ").append(names.get(i)).append('\n');
        }
        if (names.size() > limit) {
            sb.append("  - ... (").append(names.size() - limit).append(" more)\n");
        }
        return sb.toString();
    }

    private static GitInfo detectGit(Path cwd) {
        try {
            ProcessBuilder pb = new ProcessBuilder("git", "rev-parse", "--is-inside-work-tree");
            pb.directory(cwd.toFile());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = readProcessOutput(p);
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return GitInfo.none();
            }
            if (p.exitValue() != 0 || !out.toLowerCase(Locale.ROOT).contains("true")) {
                return GitInfo.none();
            }

            ProcessBuilder branchPb = new ProcessBuilder("git", "rev-parse", "--abbrev-ref", "HEAD");
            branchPb.directory(cwd.toFile());
            branchPb.redirectErrorStream(true);
            Process bp = branchPb.start();
            String branch = readProcessOutput(bp).trim();
            if (!bp.waitFor(3, TimeUnit.SECONDS)) {
                bp.destroyForcibly();
                return new GitInfo(true, "(unknown)");
            }
            if (bp.exitValue() != 0 || branch.isBlank()) {
                return new GitInfo(true, "(unknown)");
            }
            return new GitInfo(true, branch);
        } catch (Exception e) {
            return GitInfo.none();
        }
    }

    private static String readProcessOutput(Process process) throws IOException {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            return reader.lines().collect(Collectors.joining("\n"));
        }
    }

    private record GitInfo(boolean isRepo, String branch) {
        static GitInfo none() {
            return new GitInfo(false, "");
        }
    }
}
