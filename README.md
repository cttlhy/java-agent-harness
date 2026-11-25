# java-agent-harness

> **一支笔，一张不断变长的工具清单，一个循环。**

> 用 Java 17 剥开 Claude Code 与 Codex 类 Agent 运行时的外壳，把真正决定生死的骨架拆给你看。

---

## 为什么又要造一个轮子？

Agent 的内核其实很简单：**工具、上下文、环境反馈，外面套一个循环。** Anthropic 在《Building effective agents》中也是这个意思：

> They are typically just LLMs using tools based on environmental feedback in a loop.

图编排、状态机、工作流框架各有价值。但对许多场景，更稳的路是先从这个循环出发，缺什么约束再补什么，而不是一开始就替模型安排好每一步。

`java-agent-harness` 就是这样做的：**不替模型写流程，只收紧它所处的环境。** 路径越界，它碰不到磁盘；工具出错，它拿到明确的错误码，自己修正；该问人的操作，执行权始终在宿主手里。模型负责决定，Runtime 负责边界。

这个项目要回答的是：这些边界怎么做到可测、可回放、可回归。

---

## 项目定位与设计取舍

本项目不以功能数量为目标，而是把重点放在**边界清晰、可以通过测试验证**的 Runtime 能力上：

| 维度 | 我们是什么（What it is） | 我们刻意不做什么（What it isn't） |
| :--- | :--- | :--- |
| **定位** | 一个可运行、可回放、可回归的 **Agent Runtime 实验室** | 不是开箱即用的生产级 Coding Agent 商业产品 |
| **交互** | CLI + 飞书 Bot 两个极薄入口，共用 `Harness.boot()` 内核 | 不堆砌炫酷的终端 UI 与复杂的交互式向导 |
| **重心** | **路径沙箱、文件指纹、错误码、上下文水位**与完整单测 | 不依赖玄学级的巨型 System Prompt 编排或海量工具堆砌 |
| **最佳用法** | 拆解 Harness 架构、验证 Runtime 实验、为 Agent 边界编写回归测试 | 不适合直接拿来替代 Claude Code 处理日常大型商业仓库 |

---

## 一个 Agent 的全部心跳

抛开所有修饰，整个运行时的灵魂浓缩在一组循环里：

```text
调模型 ──▶ 没有工具调用？ ──▶ 检查收尾条件后结束
  ▲                              │
  │                              ▼ (有工具调用)
  └────── 回填环境观察 ◀── 权限裁决与工具执行
```

循环本身并不复杂。为了控制运行成本、减少无效循环并管理任务收尾，Runtime 在循环周围增加了几项确定性控制：

| 运行时失控风险 | 我们的工程答案 | 核心落点 |
| :--- | :--- | :--- |
| **模型会不会反复烧钱？** | `RunBudget` 以费用与 Token 消耗为硬指标触发熔断 | `engine/RunBudget` |
| **循环会不会原地打转？** | `ReminderInjector` 监控连续重复失败，动态注入打断提示 | `engine/ReminderInjector` |
| **Plan 模式怎么保证不烂尾？** | 存在未完成待办时拦截“直接收尾”，待办多轮停滞则复诵原始目标 | `tools/TodoStore` + `ToolGate` |
| **子代理会不会污染主上下文？** | `subagent` 派生一次性受限循环，拥有独立上下文与只读工具集 | `engine/Loop#runSub` |

---

## 六个核心 Runtime 工程边界

### 1. 文件工具限制在工作区内

`read_file`、`write_file`、`edit_file` 的路径都会经过 `WorkspacePaths.resolveInside` 检查。路径逃逸、绝对路径以及指向工作区外的符号链接会返回 `PATH_ESCAPE`，由工具层拒绝访问；该错误码也可以用于 JUnit 测试断言。

* **过期内容检测**：`edit_file` 写入前核对 `read_file` 时记录的内容指纹。若文件在读取后发生变化，则返回 `EDIT_FILE_STALE`，要求模型重新读取后再编辑。这可以降低基于过期内容覆盖外部修改的风险。
* **写后即验**：`write_file` / `edit_file` 落盘后自动回读校验，内容对不上直接返回 `POST_CHECK_FAILED`。
* **大输出旁路**：超大工具输出自动转存至 `.harness/artifacts/`，上下文里只留轻量化引用。

> **边界说明**：上述路径隔离仅约束三个文件工具。`bash` 的工作目录设置为 `workDir`，但没有内核级文件系统沙箱，命令仍可能访问工作区外的资源。它依靠 `safety-policy.yml` 中的命令规则进行限制；这些规则不是完整的 Shell 沙箱。

### 2. 上下文达到 hard 水位后才压缩

上下文不是越长越好。历史信息会增加输入 Token 和推理成本，低相关内容也可能干扰模型对关键指令与状态的关注。因此，本项目采用较为克制的策略：**能不压就不压，达到阈值后再压缩。**

* **协议级裁剪**：`WorkingMemory` 从最新消息往前按 Token 预算截取窗口，始终把最早的用户请求锚定在最前；尾部截断后自动剔除开头缺少对应调用的孤立 `ToolResult`，确保发出的历史严格符合 API 协议。
* **减少前缀变动**：`Compactor` 仅在估算达到 `hard` 水位时才触发压缩；未触发前不主动改写历史前缀，以尽量保持 Prompt Cache 所需的前缀稳定性。
* **摘要有上限**：压下去的历史追加写入 `.harness/state/<session>/summary.md`，重新注入窗口时最多携带 **2000 字**，防止摘要本身反噬上下文。

### 3. 工具失败通过错误码处理

每一次工具失败，都必须携带明确的 `ToolErrorCode`。`RecoveryManager` 严格依据错误码生成恢复指令，绝不去解析不可靠的自然语言报错文本。

* **“状态未知”处理**：超时与中断意味着操作结果可能尚未确认，操作也可能已经生效。因此不应直接原样重试；`RecoveryManager` 根据错误码提示模型先通过只读操作核实当前状态，再决定后续动作。

### 4. 权限裁决由宿主执行

`safety-policy.yml` 将工具调用分为三种处理结果：**直接放行**、**需要审批**和**直接拒绝**。权限裁决位于 `Registry.execute()` 的中间件链路中；策略文件更新后，后续工具调用会按重新加载的策略进行裁决。

| 权限模式 (`-permission-mode`) | 命中审批规则的调用 (`always_require_approval` / `dangerous_patterns`) | 命中拒绝规则的调用 (`deny_patterns`) |
| :------------------------ | :----------------------------------------------------------- | :-------------------------- |
| `auto`（CLI 默认）            | 自动放行                                                         | **拒绝**                      |
| `ask`（飞书渠道固定使用）           | 需要人工确认（CLI 走终端输入，飞书走消息审批）                                    | **拒绝**                      |
| `deny`                    | **拒绝**                                                       | **拒绝**                      |

注：未命中任何规则的调用默认放行。

### 5. 同一目录的任务按序执行

飞书消息的调度链路为 `Dispatcher → WorkspaceTaskScheduler → Loop`。调度器按 `workDir` 分组：**同目录任务串行，不同目录任务可以并行**；`Loop` 本身不负责队列调度。

* 默认策略为 `REJECT_IF_BUSY`：当目录正在执行任务时，直接拒绝新指令，防止一条过期的命令在代码现场已经面目全非后才滞后执行。对于可排队串行的场景，可按需切换为 `QUEUE`。

### 6. 每次运行都有 Trace 与回归记录

为了便于分析和回归，本工程会为每次运行产出 **Trace JSON**、由 `HtmlGanttExporter` 生成的交互式 **HTML 甘特图**，以及本地 `.otlp.json` 文件。

* 浏览器打开 `trace-replay.html`，可以按错误码过滤并展开单步入参，查看模型调用与工具调用的记录及耗时。配置 `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` 或 `OTEL_EXPORTER_OTLP_ENDPOINT` 后，Trace 还会发送到远端采集端；未配置时仍可查看本地记录。
* **自动化回归**：`eval/cases/` 下内置 12 个 YAML 用例。执行 `--compare-baseline` 时，会与 `eval/baseline.json` 进行比较；检测到基线定义的回归时，进程以非零状态码退出。

---

## 架构一览

入口只做最薄的协议适配。无论指令来自命令行、飞书群聊还是 Eval 评测集，全部汇入 `Harness.boot()` 统一装配的同一套确定性 Runtime（统一初始化 `Provider` / `PermissionEngine` / `AgentEngineFactory` / `Middleware`）。

> **交互式运行时架构与控制流拓扑图**：[`docs/architecture.html`](docs/architecture.html)（本地克隆后可用浏览器打开；也可以托管至 GitHub Pages，查看节点对应的类与不变量）。

---

## 五分钟，让它跑起来

### 环境准备

* **JDK 17+**
* **Maven 3.6+**
* **智谱 API Key**（`ZHIPU_API_KEY`）

### 编译与启动

```bash
git clone <repo-url> java-agent-harness
cd java-agent-harness
mvn -q package -DskipTests
export ZHIPU_API_KEY="your-api-key"                # Linux / macOS
# $env:ZHIPU_API_KEY = "your-api-key"              # Windows PowerShell
# 1. 最简运行
mvn spring-boot:run -Dspring-boot.run.arguments="-prompt \"列出当前目录下的文件\""
# 2. 指定工作区、模型与人工审批模式
mvn spring-boot:run -Dspring-boot.run.arguments="-prompt \"修复 README 中的拼写错误\" -dir ./workspace -model glm-5.2 -permission-mode ask"
```

任务结束后，可以打开 `{workDir}/.harness/traces/` 下生成的 `.html` 文件，在浏览器中查看运行记录。

---

## 三大入口指南

### 1. CLI 命令行参数

```bash
java-agent-harness -prompt "任务描述" [-dir /path/to/workdir] \
                   [-session session_id | -continue] \
                   [-plan] [-permission-mode auto|ask|deny] \
                   [-model name] [-fallback-model name | -no-fallback]
```

| 参数 | 说明 | 默认值 |
| :--- | :--- | :--- |
| `-prompt` | 任务描述（必填） | — |
| `-dir` | 隔离工作区目录 | `.` |
| `-session` | 指定会话 ID 并恢复上下文 | 每次新开 (`cli-<时间>`) |
| `-continue` | 续接本工作区最近一次 CLI 会话 | 关闭 |
| `-plan` | 启用 Plan Mode（激活 `todo_write` 与收尾门控） | 关闭 |
| `-permission-mode` | `auto` 放行审批项；`ask` 终端确认；`deny` 拒绝审批项（`deny_patterns` 全模式拒绝） | `auto` |
| `-model` | 主推理模型 | `glm-5.2` |
| `-fallback-model` | 备用模型（智谱 Claude 兼容接口） | 关闭 |
| `-no-fallback` | 强制关闭 fallback，忽略相关环境变量 | — |

### 2. 飞书 Bot 渠道

```bash
mvn spring-boot:run -Dspring-boot.run.main-class=com.javaagentharness.FeishuApplication
```

需配置 `FEISHU_APP_ID` 与 `FEISHU_APP_SECRET`。飞书渠道固定使用 `ask` 模式：命中审批规则的操作需要群内人工确认，命中拒绝规则的操作会直接拒绝：

* `/cancel`：立即中止当前正在运行的任务
* `approve <taskId>` / `reject <taskId>`：放行或驳回挂起的工具调用

### 3. Eval 自动化回归评测

`eval/cases/` 内置 12 个 YAML 场景，覆盖文件读写、代码生成、Shell 管道与错误恢复：

```bash
# 运行全量基准用例
mvn spring-boot:run \
  -Dspring-boot.run.main-class=com.javaagentharness.BenchmarkApplication \
  -Dspring-boot.run.arguments="--model glm-4.7"
# 与基线对比（出现回归则进程非零退出）
mvn spring-boot:run \
  -Dspring-boot.run.main-class=com.javaagentharness.BenchmarkApplication \
  -Dspring-boot.run.arguments="--compare-baseline --model glm-4.7"
```

| 参数 | 说明 | 默认值 |
| :--- | :--- | :--- |
| `--cases <dir>` | YAML 用例目录 | `eval/cases` |
| `--results <dir>` | 评测结果输出目录 | `eval/results` |
| `--baseline <file>` | 基准对照文件 | `eval/baseline.json` |
| `--compare-baseline` | 开启回归比对，不通过则非零退出 | 关闭 |
| `--model <name>` | 评测指定模型 | `glm-4.7` |

> **为什么 Eval 默认使用** `glm-4.7`**？** `eval/baseline.json` 是基于 `glm-4.7` 生成的。使用相同模型配置可以减少模型差异带来的干扰，更便于观察 Harness 代码变更对评测结果的影响；但模型服务本身的版本或输出仍可能存在波动。

---

## 内置工具清单与二开

| 工具名 | 职责与边界约束 |
| :--- | :--- |
| `read_file` | 读取工作区内文件，并记录内容指纹 |
| `write_file` | 写入工作区内文件，写完自动回读校验 |
| `edit_file` | 按片段局部编辑；写入前校验指纹，检测文件是否已变化，写完回读校验 |
| `bash` | 在 `workDir` 下执行 Shell 命令（无路径沙箱，受 `safety-policy.yml` 正则约束） |
| `todo_write` | Plan Mode 下的结构化待办状态管理 |
| `subagent` | 派生单个独立上下文、仅具只读工具集的子智能体 |
| `parallel_subagent` | 并行派生多个只读子智能体执行探索任务 |
| `read_board` / `post_board` | 多智能体共享黑板读写协作 |

**想给 Agent 赋予新能力？**

新增工具时，可以创建一个 `BaseTool` 子类，并在 `DefaultRegistry` 中注册。注册完成后，该工具就会进入模型可见的工具清单。这是扩展 Runtime 能力的主要切入点。

---

## 工作区解剖与安全策略

### `.harness/` 目录结构

```text
.harness/
├── AGENTS.md              # 项目级行为规范（自动注入 system prompt）
├── safety-policy.yml      # 安全策略：审批规则与拒绝规则（热加载）
├── skills/                # 领域技能目录，每个子目录包含一个 SKILL.md
│   └── git-workflow/
│       └── SKILL.md
├── state/<session>/       # 会话状态持久化（summary.md、todos.json）
├── traces/                # 每次运行的 Trace JSON、HTML 甘特图、.otlp.json
├── artifacts/             # 超大工具输出旁路转存目录
└── board/                 # 多智能体共享黑板数据
```

### `safety-policy.yml` 热加载配置示例

修改保存即生效，无需重启进程（也可通过 `JAVA_AGENT_HARNESS_SAFETY_POLICY` 指定外部策略路径）：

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

(SnakeYAML 解析后，Java 侧拿到的正则分别为 `rm\s+-r`、`sudo\s+` 与 `rm\s+-rf\s+/`。这些规则仅匹配命令字符串，并非完整的内核级 Shell 沙箱。)

---

## 环境变量一览

| 环境变量 | 说明 |
| :--- | :--- |
| `ZHIPU_API_KEY` | 智谱 API Key（CLI、飞书、Eval 三个入口均需配置） |
| `JAVA_AGENT_HARNESS_FALLBACK_PROVIDER` | 设为 `claude` 时启用备用通道（默认映射至 `claude-sonnet-4`） |
| `JAVA_AGENT_HARNESS_FALLBACK_MODEL` | 指定备用模型名称并启用 fallback |
| `JAVA_AGENT_HARNESS_WORKDIR` | 飞书渠道默认工作区路径（未设置时默认 `./workspace`） |
| `JAVA_AGENT_HARNESS_SAFETY_POLICY` | 自定义安全策略文件路径（默认读取当前工作目录下 `.harness/safety-policy.yml`，不存在则回退至内置默认策略） |
| `FEISHU_APP_ID` / `FEISHU_APP_SECRET` | 飞书自建应用凭证 |
| `FEISHU_BOT_OPEN_ID` | 群聊存在多个机器人时用于精确匹配 `@`（可选） |
| `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` | OTLP Traces 完整上报端点（未设置时仅写本地文件） |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | OTLP 基础地址，运行时自动追加 `/v1/traces` |

注：命令行传入 `-no-fallback` 时，将强制忽略上述两个 fallback 环境变量。

---

## 写在最后

大模型正以惊人的速度奔向 AGI。

Harness 要做的，从来不是替它思考、替它规划、或者用繁琐的规则捆住它的手脚，而是为它提供最纯粹的原子元素——**工具、上下文、环境反馈**。把决定权完整交还给模型；工程师真正的骄傲，在于把四周的每一道边界打磨得**可测、可回放、可修正**。

**代码即课程。** 打开 `docs/` 目录，对照源码逐篇阅读，是理解这一切的最佳方式。

---

## License

本仓库暂未包含开源许可证文件，因此目前没有授予他人使用、修改或分发本项目的开源许可。
