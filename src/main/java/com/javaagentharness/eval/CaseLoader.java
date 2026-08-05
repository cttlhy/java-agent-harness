package com.javaagentharness.eval;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 从 {@code eval/cases/*.yaml} 加载外部化评测用例。
 */
public final class CaseLoader {

    private static final Logger log = LoggerFactory.getLogger(CaseLoader.class);

    private CaseLoader() {
    }

    public static List<TestCase> loadDirectory(Path casesDir) throws IOException {
        Objects.requireNonNull(casesDir, "casesDir");
        if (!Files.isDirectory(casesDir)) {
            throw new IOException("用例目录不存在: " + casesDir);
        }
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(casesDir, "*.{yml,yaml}")) {
            for (Path p : stream) {
                if (Files.isRegularFile(p)) {
                    files.add(p);
                }
            }
        }
        files.sort(Comparator.comparing(p -> p.getFileName().toString()));
        List<TestCase> cases = new ArrayList<>(files.size());
        for (Path file : files) {
            cases.add(loadFile(file));
        }
        log.info("[Eval] 从 {} 加载了 {} 个用例", casesDir, cases.size());
        return cases;
    }

    public static TestCase loadFile(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return parse(in, file.getFileName().toString());
        }
    }

    @SuppressWarnings("unchecked")
    static TestCase parse(InputStream in, String sourceName) {
        Yaml yaml = new Yaml();
        Object raw = yaml.load(in);
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("用例 YAML 根节点必须是 map: " + sourceName);
        }
        String id = stringOf(map.get("id"));
        String name = stringOf(map.get("name"));
        String setup = stringOf(map.get("setupScript"));
        String task = stringOf(map.get("taskPrompt"));
        String validate = stringOf(map.get("validateScript"));
        int maxTurns = 0;
        Object mt = map.get("maxTurns");
        if (mt instanceof Number n) {
            maxTurns = n.intValue();
        } else if (mt != null && !mt.toString().isBlank()) {
            maxTurns = Integer.parseInt(mt.toString().trim());
        }
        if (id.isBlank()) {
            throw new IllegalArgumentException("用例缺少 id: " + sourceName);
        }
        if (task.isBlank()) {
            throw new IllegalArgumentException("用例缺少 taskPrompt: " + sourceName);
        }
        if (validate.isBlank()) {
            throw new IllegalArgumentException("用例缺少 validateScript: " + sourceName);
        }
        return new TestCase(id, name.isBlank() ? id : name, setup, task, validate, maxTurns);
    }

    private static String stringOf(Object value) {
        return value == null ? "" : value.toString();
    }
}
