package com.javaagentharness;

import com.javaagentharness.feishu.FeishuBot;
import com.javaagentharness.scheduler.ConflictPolicy;
import com.javaagentharness.scheduler.WorkspaceTaskScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 飞书 Bot 入口：薄适配器，装配委托 {@link Harness#boot}。
 */
public final class FeishuApplication {

    private static final Logger log = LoggerFactory.getLogger(FeishuApplication.class);

    private FeishuApplication() {
    }

    public static void main(String[] args) throws Exception {
        String apiKey = System.getenv("ZHIPU_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            log.error("请先导出 ZHIPU_API_KEY 环境变量");
            System.exit(1);
        }

        Path workDir = resolveWorkDir();
        Files.createDirectories(workDir);

        Harness.BootResult boot = Harness.boot(Harness.feishuOptions(false));
        WorkspaceTaskScheduler scheduler = new WorkspaceTaskScheduler(
                ConflictPolicy.REJECT_IF_BUSY, boot.factory());
        FeishuBot bot = new FeishuBot(scheduler, workDir.toString());

        log.info("🚀 java-agent-harness 飞书服务端已启动（长连接模式），workDir={} model={}",
                workDir, boot.modelName());
        bot.startLongConnection();
    }

    private static Path resolveWorkDir() {
        String override = System.getenv("JAVA_AGENT_HARNESS_WORKDIR");
        if (override != null && !override.isBlank()) {
            return Path.of(override).toAbsolutePath().normalize();
        }
        return Path.of("").toAbsolutePath().normalize().resolve("workspace");
    }
}
