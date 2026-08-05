# java-agent-harness

轻量级 AI Agent **Harness**（运行时），用 Java 17 编写。核心理念是：不为模型编排流程，而为模型**约束环境**——通过工具签名、沙箱边界、上下文策略、权限裁决与可观测性，让模型在受控的工作区内可靠地完成任务。

支持 **CLI 命令行**、**飞书 Bot** 两种交互渠道，并内置 **Eval 跑分** 体系用于回归验证。

## 特性

- **ReAct 主循环** — `Loop` 驱动多轮「推理 → 工具调用 → 观察」直到任务完成或触发熔断
- **内置工具集** — `read_file` / `write_file` / `edit_file` / `bash` / `todo_write`，以及子智能体 `subagent` / `parallel_subagent`、协作黑板 `read_board` / `post_board`
- **上下文管理** — 按模型 Token 水位自适应压缩（`Compactor`），支持稳定前缀缓存以降低重复成本
- **安全与审批** — YAML 策略（`safety-policy.yml`）+ 三种权限模式（`auto` / `ask` / `deny`），飞书渠道支持高危操作人工审批
- **可观测性** — 每次任务导出 Trace JSON + HTML 甘特图回放，追踪 Token 消耗与费用
- **Skills 扩展** — 在 `.harness/skills/` 放置 `SKILL.md`，Agent 按需 `read_file` 加载
- **多入口统一装配** — `Harness.boot()` 统一 Provider / Registry / Middleware 装配，渠道只做薄适配

## 架构概览

```
┌─────────────────────────────────────────────────────────────┐
│  渠道适配层                                                  │
│  JavaAgentHarnessApplication (CLI)  │  FeishuApplication (飞书)   │
└─────────────────────────────┬───────────────────────────────┘
                              │ Harness.boot()
┌─────────────────────────────▼───────────────────────────────┐
│  Harness 装配层                                              │
│  Provider (OpenAI/Claude) → PermissionEngine → Middleware   │
└─────────────────────────────┬───────────────────────────────┘
                              │ AgentEngineFactory
┌─────────────────────────────▼───────────────────────────────┐
│  Loop 引擎                                                   │
│  PromptComposer → LLM → Tool Registry → RecoveryManager     │
│  Compactor / TokenBudget / ReminderInjector / Trace         │
└─────────────────────────────────────────────────────────────┘
```

## 环境要求

| 依赖 | 版本 |
|------|------|
| JDK | 17+ |
| Maven | 3.6+ |
| 智谱 API Key | 必需（`ZHIPU_API_KEY`） |

## 快速开始

### 1. 克隆并构建

```bash
git clone <repo-url> java-agent-harness
cd java-agent-harness
mvn -q package -DskipTests
```

### 2. 配置 API Key

```bash
# Linux / macOS
export ZHIPU_API_KEY="your-api-key"

# Windows PowerShell
$env:ZHIPU_API_KEY = "your-api-key"
```

### 3. CLI 运行

```bash
mvn spring-boot:run -Dspring-boot.run.arguments="-prompt \"列出当前目录下的文件\""
```

或指定工作区与模型：

```bash
mvn spring-boot:run -Dspring-boot.run.arguments="-prompt \"修复 README 中的拼写错误\" -dir ./workspace -model glm-5.2 -permission-mode ask"
```

任务结束后，Trace 文件会写入 `{workDir}/.harness/traces/`，可用浏览器打开 `.html` 文件查看甘特图回放。

## CLI 参数

```
用法: java-agent-harness -prompt "你的任务描述" [-dir /path/to/workdir] [-session session_id]
                [-plan] [-permission-mode auto|ask|deny] [-model name] [-fallback-model name]
```

| 参数 | 说明 | 默认值 |
|------|------|--------|
| `-prompt` | 任务描述（必填） | — |
| `-dir` | 工作区目录 | `.`（当前目录） |
| `-session` | 会话 ID，用于多轮上下文复用 | `cli_default_session` |
| `-plan` | 启用 Plan Mode（`todo_write` 工具 + 工具门控） | 关闭 |
| `-permission-mode` | 权限模式：`auto` 自动放行 / `ask` 终端确认 / `deny` 全部拒绝 | `auto` |
| `-model` | 主模型 | `glm-5.2` |
| `-fallback-model` | 备用模型（Claude 兼容接口） | 见环境变量 |
| `-no-fallback` | 禁用 fallback | — |

## 飞书 Bot

### 环境变量

| 变量 | 说明 |
|------|------|
| `ZHIPU_API_KEY` | 智谱 API Key（必需） |
| `FEISHU_APP_ID` | 飞书应用 App ID |
| `FEISHU_APP_SECRET` | 飞书应用 App Secret |
| `FEISHU_BOT_OPEN_ID` | 机器人 open_id（群聊多 bot 时用于精确匹配 @，可选） |
| `JAVA_AGENT_HARNESS_WORKDIR` | 默认工作区路径（默认 `./workspace`） |

### 启动

```bash
mvn spring-boot:run -Dspring-boot.run.main-class=com.javaagentharness.FeishuApplication
```

飞书渠道固定使用 `permission-mode=ask`，高危操作通过飞书消息审批。群内发送 `/cancel` 可中止当前任务；`approve <taskId>` / `reject <taskId>` 可处理挂起的审批。

## Eval 跑分

项目内置 12 个 YAML 用例（`eval/cases/`），覆盖文件读写、代码生成、Shell 管道、错误恢复等场景。

```bash
# 跑全套用例
mvn spring-boot:run \
  -Dspring-boot.run.main-class=com.javaagentharness.BenchmarkApplication \
  -Dspring-boot.run.arguments="--model glm-4.7"

# 与基线对比，回归则非零退出
mvn spring-boot:run \
  -Dspring-boot.run.main-class=com.javaagentharness.BenchmarkApplication \
  -Dspring-boot.run.arguments="--compare-baseline --model glm-4.7"
```

| 参数 | 说明 | 默认值 |
|------|------|--------|
| `--cases <dir>` | 用例目录 | `eval/cases` |
| `--results <dir>` | 结果输出目录 | `eval/results` |
| `--baseline <file>` | 基线文件 | `eval/baseline.json` |
| `--compare-baseline` | 与基线对比 | 关闭 |
| `--model <name>` | 评测模型 | `glm-4.7` |

## 配置目录 `.harness/`

工作区下的 `.harness/` 目录存放 Agent 运行时配置与状态：

```
.harness/
├── AGENTS.md              # 项目级 Agent 行为规范（注入 system prompt）
├── safety-policy.yml      # 安全策略：审批规则与硬阻断模式
├── skills/                # 技能目录，每个子目录含 SKILL.md
│   └── git-workflow/
│       └── SKILL.md
├── state/                 # 会话状态（todos、压缩摘要等）
├── traces/                # Trace JSON + HTML 甘特图
├── artifacts/             # 超大工具输出落盘
└── board/                 # 多智能体协作黑板
```

### 安全策略示例

编辑 `.harness/safety-policy.yml` 即可热更新（无需重启）：

```yaml
approval_timeout_minutes: 5

always_require_approval:
  - write_file
  - edit_file

dangerous_patterns:
  bash:
    - "rm\\s+-r"
    - "sudo\\s+"

deny_patterns:
  bash:
    - "rm\\s+-rf\\s+/"
```

也可通过环境变量 `JAVA_AGENT_HARNESS_SAFETY_POLICY` 指定策略文件路径。

## 环境变量一览

| 变量 | 说明 |
|------|------|
| `ZHIPU_API_KEY` | 智谱 API Key |
| `JAVA_AGENT_HARNESS_FALLBACK_PROVIDER` | 设为 `claude` 启用默认 Claude fallback |
| `JAVA_AGENT_HARNESS_FALLBACK_MODEL` | 自定义 fallback 模型名 |
| `JAVA_AGENT_HARNESS_WORKDIR` | 飞书 Bot 默认工作区 |
| `JAVA_AGENT_HARNESS_SAFETY_POLICY` | 安全策略文件路径 |
| `FEISHU_APP_ID` / `FEISHU_APP_SECRET` | 飞书应用凭证 |

## 项目结构

```
java-agent-harness/
├── src/main/java/com/javaagentharness/
│   ├── Harness.java              # 统一装配入口
│   ├── JavaAgentHarnessApplication.java  # CLI 入口
│   ├── FeishuApplication.java    # 飞书入口
│   ├── BenchmarkApplication.java # Eval 入口
│   ├── engine/                   # Loop、Session、RunBudget
│   ├── tools/                    # 工具实现与 Registry
│   ├── provider/                 # LLM Provider（OpenAI / Claude）
│   ├── memory/                   # Compactor、Token 预算
│   ├── safety/                   # 权限引擎与审批
│   ├── observability/            # Trace、Span、费用追踪
│   ├── context/                  # Prompt 组装、Skill 加载、错误恢复
│   ├── feishu/                   # 飞书 Bot 与审批
│   ├── collab/                   # 多智能体黑板
│   └── eval/                     # 跑分框架
├── eval/
│   ├── cases/                    # YAML 测试用例
│   └── baseline.json             # 回归基线
├── .harness/                        # 示例配置（AGENTS.md、skills、safety-policy）
└── docs/                         # 设计文档
```

## 开发与测试

```bash
# 运行全部单元测试
mvn test

# 仅运行某个测试类
mvn test -Dtest=HarnessTest

# 打包可执行 JAR
mvn package -DskipTests
java -jar target/java-agent-harness-0.1.0-SNAPSHOT.jar -prompt "hello"
```

## 内置工具

| 工具 | 说明 |
|------|------|
| `read_file` | 读取工作区内文件 |
| `write_file` | 写入文件 |
| `edit_file` | 按片段编辑文件 |
| `bash` | 在工作区内执行 Shell 命令 |
| `todo_write` | Plan Mode 待办管理 |
| `subagent` | 派生只读子智能体做深度探索 |
| `parallel_subagent` | 并行派生多个子智能体 |
| `read_board` / `post_board` | 多智能体协作黑板 |

## 设计文档

- [Harness 演进改造方案](docs/harness-演进改造方案.md) — 架构评审与改造清单
- [Compactor 越压越大 Bug 实战](docs/加餐-针对性测试实战-Compactor越压越大bug.md) — 针对性测试案例

## License

暂未指定开源协议。
