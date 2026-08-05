package com.javaagentharness.safety;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 外置高危命令策略：从 YAML 加载，按文件 mtime 热加载。
 * <p>
 * 默认路径为进程工作目录下 {@code .harness/safety-policy.yml}，
 * 可用环境变量 {@code JAVA_AGENT_HARNESS_SAFETY_POLICY} 覆盖。文件不存在时回退到 classpath 内置默认。
 */
public final class SafetyPolicy {

    private static final Logger log = LoggerFactory.getLogger(SafetyPolicy.class);

    public static final String ENV_POLICY_PATH = "JAVA_AGENT_HARNESS_SAFETY_POLICY";
    public static final String CLASSPATH_DEFAULT = "safety-policy.yml";
    public static final long DEFAULT_TIMEOUT_MINUTES = 5;

    private final Path policyFile;
    private final AtomicReference<CompiledPolicy> compiled = new AtomicReference<>();
    private volatile long lastLoadedMtime = Long.MIN_VALUE;
    private volatile boolean usingClasspathFallback;

    private SafetyPolicy(Path policyFile) {
        this.policyFile = policyFile;
        reload(true);
    }

    /**
     * 按环境变量 / 默认路径创建策略实例，并立即加载一次。
     */
    public static SafetyPolicy loadDefault() {
        String override = System.getenv(ENV_POLICY_PATH);
        Path path = (override != null && !override.isBlank())
                ? Path.of(override).toAbsolutePath().normalize()
                : Path.of("").toAbsolutePath().normalize().resolve(".harness").resolve("safety-policy.yml");
        return new SafetyPolicy(path);
    }

    /** 测试或显式指定路径时使用。 */
    public static SafetyPolicy load(Path policyFile) {
        return new SafetyPolicy(Objects.requireNonNull(policyFile, "policyFile"));
    }

    public Path policyFile() {
        return policyFile;
    }

    public boolean isUsingClasspathFallback() {
        ensureFresh();
        return usingClasspathFallback;
    }

    public long approvalTimeoutMinutes() {
        ensureFresh();
        return compiled.get().timeoutMinutes();
    }

    public boolean requiresApproval(String toolName, String args) {
        ensureFresh();
        return matchesToolRules(compiled.get(), toolName, args, RuleKind.ASK);
    }

    public boolean requiresApproval(String toolName, JsonNode args) {
        return requiresApproval(toolName, PolicyArgsNormalizer.normalize(args));
    }

    public boolean requiresApproval(String toolName, Map<String, ?> args) {
        return requiresApproval(toolName, PolicyArgsNormalizer.normalize(args));
    }

    public boolean isDenied(String toolName, String args) {
        ensureFresh();
        return matchesToolRules(compiled.get(), toolName, args, RuleKind.DENY);
    }

    public boolean isDenied(String toolName, JsonNode args) {
        return isDenied(toolName, PolicyArgsNormalizer.normalize(args));
    }

    public boolean isDenied(String toolName, Map<String, ?> args) {
        return isDenied(toolName, PolicyArgsNormalizer.normalize(args));
    }

    /** 当前已编译规则摘要，供启动日志使用。 */
    public String summary() {
        ensureFresh();
        CompiledPolicy p = compiled.get();
        int askPatternCount = p.askPatternsByTool().values().stream().mapToInt(List::size).sum();
        int denyPatternCount = p.denyPatternsByTool().values().stream().mapToInt(List::size).sum();
        String source = usingClasspathFallback
                ? "classpath:" + CLASSPATH_DEFAULT
                : policyFile.toString();
        return String.format(
                "source=%s, timeout=%dm, always_require=%d, dangerous_patterns=%d, deny_patterns=%d",
                source, p.timeoutMinutes(), p.alwaysRequire().size(), askPatternCount, denyPatternCount);
    }

    private void ensureFresh() {
        if (!Files.isRegularFile(policyFile)) {
            if (!usingClasspathFallback || compiled.get() == null) {
                reload(true);
            }
            return;
        }
        try {
            long mtime = Files.getLastModifiedTime(policyFile).toMillis();
            if (mtime != lastLoadedMtime || compiled.get() == null) {
                reload(false);
            }
        } catch (IOException e) {
            log.warn("[SafetyPolicy] 读取策略文件 mtime 失败，沿用已加载规则: {}", e.getMessage());
        }
    }

    private synchronized void reload(boolean allowClasspathFallback) {
        if (Files.isRegularFile(policyFile)) {
            try (InputStream in = Files.newInputStream(policyFile)) {
                CompiledPolicy next = parse(in);
                compiled.set(next);
                lastLoadedMtime = Files.getLastModifiedTime(policyFile).toMillis();
                usingClasspathFallback = false;
                log.info("[SafetyPolicy] 已加载策略文件: {} ({})", policyFile, summaryUnlocked(next, false));
                return;
            } catch (IOException e) {
                log.warn("[SafetyPolicy] 读取策略文件失败: {} — {}", policyFile, e.getMessage());
            }
        } else if (!allowClasspathFallback && !usingClasspathFallback) {
            log.warn("[SafetyPolicy] 策略文件不存在或已删除: {}，回退 classpath 默认", policyFile);
        }

        CompiledPolicy fallback = loadClasspathDefault();
        compiled.set(fallback);
        lastLoadedMtime = Long.MIN_VALUE;
        usingClasspathFallback = true;
        if (allowClasspathFallback && !Files.isRegularFile(policyFile)) {
            log.warn("[SafetyPolicy] 未找到 {}，已使用 classpath 内置默认。可通过环境变量 {} 指定路径。",
                    policyFile, ENV_POLICY_PATH);
        }
    }

    private static CompiledPolicy loadClasspathDefault() {
        try (InputStream in = SafetyPolicy.class.getClassLoader().getResourceAsStream(CLASSPATH_DEFAULT)) {
            if (in == null) {
                log.error("[SafetyPolicy] classpath 缺少内置默认 {}，使用空策略", CLASSPATH_DEFAULT);
                return CompiledPolicy.empty();
            }
            return parse(in);
        } catch (IOException e) {
            log.error("[SafetyPolicy] 加载 classpath 默认失败: {}", e.getMessage());
            return CompiledPolicy.empty();
        }
    }

    @SuppressWarnings("unchecked")
    private static CompiledPolicy parse(InputStream in) {
        Yaml yaml = new Yaml();
        Object raw = yaml.load(in);
        if (!(raw instanceof Map<?, ?> root)) {
            log.warn("[SafetyPolicy] YAML 根节点不是 map，使用空策略");
            return CompiledPolicy.empty();
        }

        long timeout = DEFAULT_TIMEOUT_MINUTES;
        Object timeoutObj = root.get("approval_timeout_minutes");
        if (timeoutObj instanceof Number n) {
            long v = n.longValue();
            if (v > 0) {
                timeout = v;
            }
        }

        Set<String> always = parseAlwaysRequire(root.get("always_require_approval"));
        Map<String, List<Pattern>> askPatterns = parsePatternsByTool(root.get("dangerous_patterns"), "dangerous_patterns");
        Map<String, List<Pattern>> denyPatterns = parsePatternsByTool(root.get("deny_patterns"), "deny_patterns");

        return new CompiledPolicy(timeout, Set.copyOf(always), Map.copyOf(askPatterns), Map.copyOf(denyPatterns));
    }

    private static Set<String> parseAlwaysRequire(Object alwaysObj) {
        Set<String> always = new HashSet<>();
        if (alwaysObj instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    String name = item.toString().trim();
                    if (!name.isEmpty()) {
                        always.add(name);
                    }
                }
            }
        }
        return always;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<Pattern>> parsePatternsByTool(Object patternsObj, String sectionName) {
        Map<String, List<Pattern>> patterns = new HashMap<>();
        if (!(patternsObj instanceof Map<?, ?> byTool)) {
            return patterns;
        }
        for (Map.Entry<?, ?> e : byTool.entrySet()) {
            if (e.getKey() == null) {
                continue;
            }
            String tool = e.getKey().toString().trim();
            if (tool.isEmpty() || !(e.getValue() instanceof List<?> regexList)) {
                continue;
            }
            List<Pattern> compiledList = new ArrayList<>();
            for (Object regexObj : regexList) {
                if (regexObj == null) {
                    continue;
                }
                String regex = regexObj.toString();
                try {
                    compiledList.add(Pattern.compile(regex));
                } catch (PatternSyntaxException ex) {
                    log.warn("[SafetyPolicy] 非法正则已跳过 (section={}, tool={}): {} — {}",
                            sectionName, tool, regex, ex.getMessage());
                }
            }
            if (!compiledList.isEmpty()) {
                patterns.put(tool, List.copyOf(compiledList));
            }
        }
        return patterns;
    }

    private enum RuleKind {
        ASK, DENY
    }

    private static boolean matchesToolRules(CompiledPolicy policy, String toolName, String args, RuleKind kind) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        if (kind == RuleKind.ASK && policy.alwaysRequire().contains(toolName)) {
            return true;
        }
        Map<String, List<Pattern>> patterns = kind == RuleKind.DENY
                ? policy.denyPatternsByTool()
                : policy.askPatternsByTool();
        List<Pattern> toolPatterns = patterns.get(toolName);
        if (toolPatterns == null || toolPatterns.isEmpty()) {
            return false;
        }
        String haystack = args == null ? "" : args;
        for (Pattern p : toolPatterns) {
            if (p.matcher(haystack).find()) {
                return true;
            }
        }
        return false;
    }

    private String summaryUnlocked(CompiledPolicy p, boolean classpath) {
        int askPatternCount = p.askPatternsByTool().values().stream().mapToInt(List::size).sum();
        int denyPatternCount = p.denyPatternsByTool().values().stream().mapToInt(List::size).sum();
        String source = classpath ? "classpath:" + CLASSPATH_DEFAULT : policyFile.toString();
        return String.format(
                "source=%s, timeout=%dm, always_require=%d, dangerous_patterns=%d, deny_patterns=%d",
                source, p.timeoutMinutes(), p.alwaysRequire().size(), askPatternCount, denyPatternCount);
    }

    private record CompiledPolicy(
            long timeoutMinutes,
            Set<String> alwaysRequire,
            Map<String, List<Pattern>> askPatternsByTool,
            Map<String, List<Pattern>> denyPatternsByTool) {

        static CompiledPolicy empty() {
            return new CompiledPolicy(
                    DEFAULT_TIMEOUT_MINUTES,
                    Collections.emptySet(),
                    Collections.emptyMap(),
                    Collections.emptyMap());
        }
    }
}
