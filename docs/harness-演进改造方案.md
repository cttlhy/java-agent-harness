# java-agent-harness Harness 演进改造方案

> 设计主线：**The Framework Layer is Collapsing into the Harness**
>
> 本文是一份只读评审后产出的改造清单，不含已实施的代码变更。

---

## 一、判断标准

"框架层塌缩进 harness" 的核心论断是：过去以 LangChain 为代表的 Chain / Agent / Prompt Template 编排抽象，价值正在归零；真正沉淀价值的只剩两样——模型本身，以及包裹模型的那层运行时（harness）。而 harness 的质量，等于**它为模型提供的环境质量**：工具的返回形状、沙箱边界、上下文装配与丢弃策略、错误反馈通路、权限裁决、以及可测量性。

据此，本文对 java-agent-harness 中每一处设计只问一个问题：

> **它是在为模型编排流程，还是在为模型约束环境？**

- **编排流程** → 框架残留。随模型能力增强而贬值，最终变成负资产（延迟、成本、维护面）。典型信号：用自然语言 prompt 规定模型该按什么顺序做事。
- **约束环境** → harness 资产。模型越强越值钱，因为它保证的是模型"不可能做错"而非"希望模型别做错"。典型信号：用工具签名、退出码、文件系统、权限门来表达约束。

java-agent-harness 的现状：harness 骨架相当完整（ReAct 主循环、水位线自适应压缩、Trace/Span、RecoveryManager、ReminderInjector、审批 Middleware 均已具备，扎实程度高于多数同类项目），但仍存在两类问题——**一批编排型抽象尚未塌缩**，以及 **harness 应当兜底的环境边界存在漏洞**。

---

## 二、优先级总览

工作量单位为人日，按"熟悉本代码库的开发者、含单元测试"估算。

| 编号 | 事项 | 类别 | 优先级 | 工作量 |
|------|------|------|--------|--------|
| A1 | 闭合文件工具的路径沙箱 | 地基 | P0 | 0.5 |
| A2 | 修正 AGENTS.md 加载路径并支持层级发现 | 地基 | P0 | 0.5 |
| A3 | eval 复用生产装配 + 用例外部化 + 回归基线 | 可测量性 | P0 | 2.0 |
| B1 | 缓存友好的稳定前缀 + 大跳压缩 | 成本 | P1 | 3.0 |
| B2 | 统一 PermissionEngine（allow / ask / deny） | 环境 | P1 | 2.0 |
| B3 | Registry 动态工具集 + 接上子 agent / 黑板工具 | 环境 | P1 | 2.0 |
| B4 | Plan Mode 塌缩为 `todo_write` 工具 + 每轮重注入 | 环境 | P1 | 1.5 |
| B5 | 工具输出溢出到 artifacts，截断非破坏化 | 环境 | P1 | 1.0 |
| C1 | Provider 重试退避 + 模型路由 / fallback | 韧性 | P2 | 1.5 |
| C2 | Session 磁盘回填 + Compactor 引入 LLM 摘要 | 记忆 | P2 | 2.5 |
| C3 | `edit_file` 改为 read-before-edit 新鲜度校验 | 环境 | P2 | 1.0 |
| C4 | 统一两套 token 估算器 | 一致性 | P2 | 0.5 |
| C5 | `ToolResult` 升级为结构化内容块 | 环境 | P2 | 2.0 |
| D1 | 处理 Spring Boot 空壳 | 清理 | P3 | 0.5 |
| D2 | `Loop` 七个构造器收敛为 `LoopConfig` | 清理 | P3 | 0.5 |
| D3 | 删除双阶段 Thinking 与 deprecated 常量 | 清理 | P3 | 0.5 |
| D4 | 三入口统一为 `Harness.boot` + 薄适配器 | 清理 | P3 | 1.5 |
| D5 | `ClaudeProvider` 接线或删除 | 清理 | P3 | 0.5 |
| D6 | `RequestContext` 增加 deadline | 韧性 | P3 | 0.5 |
| D7 | Trace 增加 OTLP 导出实现 | 观测 | P3 | 2.0 |

合计约 **25.5 人日**。P0 段 3 人日，P1 段 9.5 人日。

---

## 三、P0：地基与可测量性

### A1 · 闭合文件工具的路径沙箱

**现状**：`ReadFileTool`、`WriteFileTool`、`EditFileTool` 均采用 `Paths.get(workDir).resolve(path).normalize()` 解析目标路径，但**没有校验 normalize 之后的结果是否仍位于 workDir 之内**。

**问题**：`../../etc/passwd` 一类相对路径可直接逃逸工作区。harness 对模型的最核心承诺就是"你在一个有边界的世界里活动"，这个缺口让承诺整体失效。更严重的是 CLI 入口明确处于 YOLO 模式、不挂任何审批 Middleware，因此没有第二道兜底。

**方案**：

1. 在 `tools` 包内新增 `WorkspacePaths.resolveInside(String workDir, String rawPath)`，内部完成 `resolve → normalize → toRealPath(NOFOLLOW 兜底) → startsWith(workDirReal)` 校验，越界时抛 `ToolException(ToolErrorCode.PATH_ESCAPE)`。
2. 三个文件工具全部改走该入口，禁止各自拼路径。
3. 新增 `ToolErrorCode.PATH_ESCAPE`，并在 `RecoveryManager` 中为其配一条救援文案（提示模型使用工作区相对路径）。
4. 符号链接需一并考虑：`toRealPath` 之后再校验，避免通过 workDir 内的软链指向外部。

**验收**：新增单测覆盖 `../` 逃逸、绝对路径逃逸、软链逃逸三类；三者均返回结构化错误而非成功执行。

**工作量**：0.5 人日。

---

### A2 · 修正 AGENTS.md 加载路径并支持层级发现

**现状**：

```85:88:src/main/java/com/javaagentharness/context/PromptComposer.java
        // 3. 外部化状态：加载项目专属规范 (AGENTS.md)
        Path agentsMdPath = Paths.get(workDir, "AGENTS.md");
        try {
            String content = Files.readString(agentsMdPath, StandardCharsets.UTF_8);
```

而仓库中的实际文件位于 `{workDir}/.harness/AGENTS.md`。

**问题**：项目专属规范从未真正进入 system prompt，`catch (IOException ignored)` 让这个失败完全静默。这属于"以为已经生效、实际零效果"的隐性缺陷，危害大于显式报错。

**方案**：

1. 按优先级依次查找并拼接（后者不覆盖前者，而是追加）：`~/.harness/AGENTS.md`（用户级） → `{workDir}/.harness/AGENTS.md`（项目级） → `{workDir}/AGENTS.md`（兼容旧约定）。
2. 一条命中即可，全部缺失时打一条 `debug` 日志而非完全静默。
3. 顺带补齐 system prompt 中缺失的**环境信息块**：cwd、操作系统、当前日期、是否 git 仓库及当前分支、工作区顶层目录清单。当前 `CORE_PROMPT` 完全没有这些事实，模型只能靠 `ls` 试探，白白浪费首轮。

**验收**：单测断言三种放置位置均能被加载；断言环境块包含 cwd 与日期。

**工作量**：0.5 人日。

---

### A3 · eval 复用生产装配 + 用例外部化 + 回归基线

**现状**：`BenchmarkApplication.main` 里硬编码了两个用例；`BenchmarkRunner` 绕过 `AgentEngineFactory`，自己重新注册四件套工具、自己包 `CostTracker`；判卷方式是 `validateScript` 的 bash 退出码；无基线文件、无历史对比、无 CI 门禁。

**问题**：这是本方案中优先级最容易被低估的一项。**框架层消失之后，判断一次 harness 改动是变好还是变坏的唯一手段就是 eval。** 本文 B、C 两段的全部改动——tool gating、todo 工具化、输出溢出、缓存友好压缩——收益都无法被证明，只能凭感觉。而且当前 runner 测的并不是生产路径（缺 `ToolLatencyTracker`、缺 Middleware），即便有数字也不可信。

**方案**：

1. `BenchmarkRunner` 改为通过与生产完全相同的装配入口构建引擎（A3 与 D4 有协同，若 D4 先行则直接复用 `Harness.boot`）。
2. 用例外部化到 `eval/cases/*.yaml`，字段沿用现有 `TestCase` record（`id / name / setupScript / taskPrompt / validateScript / maxTurns`），由 runner 扫描目录加载。
3. 每次运行产出 `eval/results/<timestamp>.json`，记录逐用例的 pass/fail、turnCount、toolErrorCount、tokens、cost。
4. 新增 `eval/baseline.json`，runner 支持 `--compare-baseline`：成功率下降或平均 turn/cost 超阈值上浮时以非零码退出，可直接挂 CI 门禁。
5. 用例数量从 2 扩到 10~15 个，覆盖各主要工具路径与失败恢复路径。

**验收**：`--compare-baseline` 在人为制造回归（例如临时调低 maxTurns）时能正确失败退出。

**工作量**：2 人日。

---

## 四、P1：真正体现"塌缩"的环境设计

### B1 · 缓存友好的稳定前缀 + 大跳压缩

**现状**：`Loop.buildContextHistory` 每一轮都重新计算预算、重新选窗、并可能对不同的历史消息做降级：

```606:613:src/main/java/com/javaagentharness/engine/Loop.java
    private List<Message> buildContextHistory(
            Message systemMsg,
            Session session,
            List<ToolDefinition> tools,
            boolean aggressive) {
        int systemCost = tokenMeter.estimateMessage(systemMsg);
        int toolsCost = tokenMeter.estimateTools(tools);
        int workingBudget = Math.max(64, tokenBudget.softLimit() - systemCost - toolsCost);
```

**问题**：发给 API 的 prompt 前缀因此**每轮都在变化**，prompt caching 命中率接近零。对于长会话，稳定前缀能省下的费用通常远大于压缩本身省下的。当前设计等于用一笔小钱换掉了一笔大钱。次要问题：`PromptComposer.build()` 每次 run 重建 system prompt，虽然内容通常稳定，但技能目录与 AGENTS.md 的读取时机使其存在漂移可能。

**方案**：

1. 将上下文视为 **append-only 前缀 + 尾部增量**。常规回合只在尾部追加，绝不改写既有消息。
2. 压缩改为**低频大跳**：仅当估算 token 触及 hard 水位时触发一次，一次性压到 target 以下，形成新的稳定前缀；此后继续 append-only，直到下一次触顶。
3. system prompt 在一次 run 内构建一次并缓存，避免中途漂移。
4. `TokenMeter` 增加缓存命中率相关埋点（对比 `Usage` 中的 cached tokens 字段，若 provider 提供），写入 Span 以便观测收益。
5. 保留现有 `compactAggressive` 作为超窗兜底路径不变。

**风险**：需要重新验证 `LoopContextLengthTest`、`CompactorTest` 的既有断言语义。

**验收**：同一多轮任务下，连续回合的 prompt 前缀哈希保持不变（新增测试断言）；eval 上的 cost 指标下降。

**工作量**：3 人日。

---

### B2 · 统一 PermissionEngine

**现状**：权限逻辑分散在四处——`SafetyPolicy`（YAML 正则，只能回答"要不要人批"）、`ApprovalManager`（飞书阻塞审批）、`ApprovalMiddleware`（Registry 拦截点）、以及各文件工具内部隐式的路径处理。CLI 明确不挂审批（YOLO），飞书才挂。

**问题**：**权限当前是渠道属性，而非 harness 属性。** 同一份 `safety-policy.yml` 在 CLI 与飞书下语义完全不同，这违背了 harness "环境规则唯一"的基本要求。此外策略只有"放行"与"人批"两档，缺少硬阻断；Middleware 拒绝统一返回 `ToolErrorCode.UNKNOWN`，模型无法区分"被策略拒绝"与"工具本身出错"。

**方案**：

1. 新增 `safety.PermissionEngine`，对 `(toolName, args, RequestContext)` 返回三态：`ALLOW` / `ASK` / `DENY`。
2. 它成为沙箱边界的**唯一知情者**——A1 的路径校验收编进来，`Registry.isReadOnly` 的语义判断也归它。
3. 渠道只提供 `Approver` 实现：终端 y/n、飞书口令、CI 环境恒为 DENY。CLI 的 YOLO 变成一个显式的 `--permission-mode=auto` 开关，而非硬编码的代码分支。
4. `safety-policy.yml` 扩展 `deny_patterns` 段，支持硬阻断。
5. 新增 `ToolErrorCode.PERMISSION_DENIED` 与 `ToolErrorCode.APPROVAL_TIMEOUT`，配套 `RecoveryManager` 文案，让模型知道该换路而不是重试。
6. 参数匹配从 `call.arguments().toString()` 改为按字段规范化后匹配，消除 JSON 字段顺序敏感性。

**验收**：同一策略文件在 CLI 与飞书下产生一致的裁决结果（差异仅在 ASK 由谁应答）。

**工作量**：2 人日。

---

### B3 · Registry 动态工具集 + 接上子 agent / 黑板工具

**现状**：`DefaultRegistry.getAvailableTools()` 无条件返回全部已注册工具，没有 `toolsFor(context)` 之类的按上下文裁剪能力；隔离只能靠创建不同的 Registry 实例，且 Factory 未提供官方的 `buildReadOnlyRegistry(workDir)`。

更关键的是：`SubagentTool`、`ParallelSubagentTool`、`PostBoardTool`、`ReadBoardTool` **四个工具已完整实现并有单测，但从未注册进 `AgentEngineFactory.createRegistry` 或 `JavaAgentHarnessApplication`**。生产装配只有 read/write/bash/edit 四件套。子 agent 的 system prompt 里还写着"若可用 post_board / read_board：先 read_board 查看同伴是否已有线索"，而主 agent 根本调不动它们——这块能力目前完全是黑的。

**方案**：

1. `Registry` 接口增加 `List<ToolDefinition> toolsFor(RequestContext ctx)`，默认实现等价于当前 `getAvailableTools()`。
2. 引入 `ToolGate` 概念，按维度裁剪：Plan 模式隐藏 `write_file` / `bash`（改由 prompt 求模型自律是不可靠的）；`spawnDepth > 0` 隐藏一切 spawn 类工具；权限模式为只读时隐藏全部副作用工具。
3. `AgentEngineFactory` 正式注册 `spawn_subagent`、`spawn_parallel_subagents`、`post_board`、`read_board`，并提供官方的只读 Registry 构建方法供 `runSub` 使用。
4. 修正 `PostBoardTool.isReadOnly()` 的语义错位——它会写 Blackboard 却标记为只读（当前是为了搭上并行执行分支）。正确做法是在并行调度上区分"对工作区无副作用"与"只读"两个概念，而非污染 `isReadOnly`。
5. `Blackboard` 目前纯内存、进程重启即丢，与 Session 的 JSONL 持久化策略不一致；接线时一并决定是否落盘（建议先落 `.harness/board/<topic>.jsonl`）。

**验收**：eval 中新增一个需要并行探索的用例，确认 spawn 与 board 工具被实际调用。

**工作量**：2 人日。

---

### B4 · Plan Mode 塌缩为 `todo_write` 工具

**现状**：`PromptComposer.PLAN_MODE_PROMPT` 是一段 22 行的自然语言 SOP，要求模型自己 `ls -la` 嗅探、自己 `write_file` 创建 PLAN.md / TODO.md、每完成一步必须立即回来把 `- [ ]` 改成 `- [x]`。引擎侧**零保障**：没有任何 Java 代码创建、校验或强制这些文件。

**问题**：这是本文档中最典型的框架层思维——**用 prompt 编排流程，替代用环境约束行为**。它的可靠性完全等于"模型是否记得遵守一段长指令"，而这会随上下文增长快速衰减。

**方案**：

1. 新增 `todo_write` 工具：接收完整的 todo 列表（每项含 `id / content / status`），由 harness 持有状态并落盘到 `.harness/state/<sessionId>/todos.json`。
2. **每轮向上下文尾部重新注入当前待办快照**（复用 `ReminderInjector` 的注入通道）。差别在于：前者是"希望模型记得"，后者是"模型不可能忘"。
3. Plan Mode 从"一段 prompt"降级为"是否启用 todo 工具 + 是否收紧工具集"的开关，`PLAN_MODE_PROMPT` 缩减到 3~4 行说明工具语义即可。
4. 断点续传天然获得：新 run 启动时若 todos.json 存在，直接注入，无需模型自己嗅探。

**验收**：eval 中构造一个多步骤任务，断言 todos.json 被创建且状态随执行推进；断言即使在长上下文下待办快照仍存在于最后一轮 prompt 中。

**工作量**：1.5 人日。

---

### B5 · 工具输出溢出到 artifacts

**现状**：`BashTool` 与 `ReadFileTool` 在输出超过 8000 字节时直接截断，超出部分永久丢失。

**问题**：截断是**破坏性**的。模型拿到半截输出后只能重跑命令再赌一次，或者直接基于不完整信息做判断。

**方案**：

1. 超限时将完整输出写入 `.harness/artifacts/<sessionId>/<toolCallId>.txt`。
2. 返回内容改为 `head(N) + 省略说明（含总字节数与总行数） + tail(M) + artifact 绝对路径`。
3. 说明文字明确告知模型可以用 `bash grep/sed` 对该路径做二次检索。
4. `.harness/artifacts` 纳入清理策略（按 session TTL），避免无限增长。

这个改动很小，但它把截断从破坏性操作变成了非破坏性操作——信息仍在环境中，只是不在上下文里，这正是 harness 该做的事。

**验收**：单测断言超限输出产生 artifact 文件且返回内容含可用路径。

**工作量**：1 人日。

---

## 五、P2：韧性、记忆与结构化

### C1 · Provider 重试退避 + 模型路由 / fallback

**现状**：`OpenAIProvider` / `ClaudeProvider` 均无重试；API 失败直接抛 `IllegalStateException`，整个 run 挂掉。`Loop.generateWithRetry` 只处理"上下文超窗"一种情况，不是通用重试。模型名在三个入口硬编码；`ModelProfile.forModel` 只做上下文窗口画像，不参与选路。

**方案**：新增 `RetryingProvider` 装饰器（对齐现有 `CostTracker` 的装饰器风格），对 429 / 5xx / 网络超时做指数退避 + 抖动，最多 3 次，且每次重试前检查 `context.isCancelled()`。在其之上再加 `RoutingProvider`：按任务类型（主循环 / 子 agent / 压缩摘要）选择不同模型，主模型连续失败时 fallback 到备用模型。

**工作量**：1.5 人日。

---

### C2 · Session 磁盘回填 + Compactor 引入 LLM 摘要

**现状**：`Session` 内存只保留最近 200 条（`MEMORY_SOFT_LIMIT`），淘汰出内存的历史虽然仍在 JSONL 里，但 `WorkingMemory` 永远选不到，且现有代码不做磁盘回填。`Compactor` 是纯结构化降级（掩码、折叠、掐头去尾、删除最旧消息），无语义摘要，丢掉的信息不可逆。

**问题**：长会话会**静默失忆**——既没有报错，也没有摘要留痕。

**方案**：

1. `WorkingMemory` 选窗前若发现内存不足以覆盖 anchor 区间，从 `SessionStore` 按需回填。
2. `Compactor` 的 `trimToTarget` 在删除消息前，先用一次廉价模型调用生成结构化摘要（已完成的事 / 关键结论 / 未决问题 / 触及文件），以单条 SYSTEM 消息替代被删区段。
3. 摘要同时落盘到 `.harness/state/<sessionId>/summary.md`，与 B4 的 todos.json 共同构成外化状态。
4. 注意与 B1 的协同：摘要生成必须发生在"大跳压缩"时刻，这样它同时也是新稳定前缀的一部分，不会反复失效。

**工作量**：2.5 人日。

---

### C3 · `edit_file` 改为 read-before-edit 新鲜度校验

**现状**：`EditFileTool` 实现了四级模糊替换 + 缩进对齐，用来容忍模型给出的不精确 `old_string`。

**问题**：方向反了。这是在补模型的短板，属于会随模型变强而贬值的逻辑；同时模糊匹配本身引入了"匹配到错误位置"的静默风险。

**方案**：harness 记录每个文件被模型读取时的内容哈希与时间戳；`edit_file` 执行前校验文件自上次读取后未被改动，否则直接拒绝并要求重读。把正确性交给环境保证，而不是靠匹配算法猜。模糊匹配可以保留最外一层（纯空白差异归一化），但去掉激进层级。

**工作量**：1 人日。

---

### C4 · 统一两套 token 估算器

**现状**：`WorkingMemory.estimateTokens` 按 `(chars+3)/4` 粗估，`TokenMeter` 按 `chars/3.5 + perMessageOverhead + toolSchemaTokens` 再乘以 EMA 校准系数。两者结果不一致。

**问题**：选窗与压缩触发不同步——`WorkingMemory` 认为够，`Compactor` 认为超，导致本可避免的降级。

**方案**：`WorkingMemory` 改为依赖注入的 `TokenMeter`，删除自带估算逻辑。单一真相源。

**工作量**：0.5 人日。

---

### C5 · `ToolResult` 升级为结构化内容块

**现状**：`ToolResult.output` 是裸 `String`，所有信息（文件内容、错误、退出码语境、artifact 路径）都被压平成文本。

**方案**：改为内容块列表——文本块、文件引用块、元数据块（后续可扩图像块）。渲染成何种形态由 harness 按 provider 能力决定。这也是 B5 的自然延伸：artifact 路径应当是一个结构化引用而非文本里的一行字。属于较大的接口变更，建议排在 B 段之后。

**工作量**：2 人日。

---

## 六、P3：清理框架残留

这些不影响能力，但会持续拖慢每一次改动。

### D1 · 处理 Spring Boot 空壳

`JavaAgentHarnessApplication` 挂了 `@SpringBootApplication`，但 `main()` 从头到尾手工 `new`，**从不调用 `SpringApplication.run`**；`application.yml` 里的 `javaagentharness.plan-mode`、`javaagentharness.feishu.*` 没有任何代码读取，是死配置；唯一的 Spring 测试是空壳 `contextLoads()`。

两条路：真用它做配置绑定（`@ConfigurationProperties` 驱动装配），或删掉注解与 `spring-boot-starter`、只保留 BOM 与打包插件。**建议后者**——harness 的装配应当显式可读，DI 容器在这里没有带来任何收益。同时把 `application.yml` 替换为真正被读取的 `.harness/config.yml`（与 D4 协同）。

**工作量**：0.5 人日。

### D2 · `Loop` 构造器收敛

`Loop` 从 113 行到 208 行是七个层层委托的重载构造器，典型的框架式过度参数化。收敛为单个构造器 + `LoopConfig` record（provider / registryLookup / planMode / compactor / modelProfile / recovery / runBudget）。

**工作量**：0.5 人日。

### D3 · 删除双阶段 Thinking 与 deprecated 常量

CLI 里的注释已经给它判了死刑：

```86:88:src/main/java/com/javaagentharness/JavaAgentHarnessApplication.java
        // 4. 初始化核心引擎 (Loop 内部会自动加载 Composer, Compactor, Recovery, Reminders)
        // enableThinking = false：glm-4.7 自带推理，外层双阶段 Thinking 只徒增一倍延迟
        // planMode：由 -plan / -plan-mode 控制；开启后强制 PLAN.md / TODO.md 状态外化
```

这是"harness 补模型短板"的活标本——模型自带 reasoning 之后它立刻变成纯成本（延迟翻倍、token 翻倍）。删除 `enableThinking` 参数及 `LLM.Thinking` 分支，同时清掉 `WORKING_MEMORY_TOKEN_BUDGET`、`WORKING_MEMORY_LIMIT` 两个 `@Deprecated` 常量。

**工作量**：0.5 人日。

### D4 · 三入口统一为 `Harness.boot`

`JavaAgentHarnessApplication`、`FeishuApplication`、`BenchmarkRunner` 各自 `new OpenAIProvider` + 注册四件套 + 拼 Loop，`DEFAULT_MODEL` 和 Compactor / ModelProfile 参数硬编码三处。CLI 甚至在 Factory 之外又手工包了一层 `CostTracker`（Factory 内部已包一次）。

正确形状是**一个 harness，多个薄适配器**：渠道只提供输入、`Reporter`、`Approver` 三样，其余全归 harness。顺带 `WorkspaceAgentFactory` 是只有一个实现（`AgentEngineFactory`）的接口，可以并掉。

**工作量**：1.5 人日。

### D5 · `ClaudeProvider` 接线或删除

已完整实现（含 Anthropic 消息映射、tool_result block 结构）但从未被任何入口引用，且未实现流式。要么在 C1 的路由中接上作为 fallback，要么删除——未被使用的抽象是纯维护成本。

**工作量**：0.5 人日。

### D6 · `RequestContext` 增加 deadline

当前只有协作取消（`isCancelled()`），没有请求级超时抽象。Bash 有自己的 30 秒硬超时，但 LLM 调用挂住时没有任何上层兜底。为 `RequestContext` 增加 `deadline()`，`Loop` 每个检查点一并判断。

**工作量**：0.5 人日。

### D7 · Trace 增加 OTLP 导出

现有 `Trace`/`Span` 是自研结构，导出为本地 JSON + 内嵌 JS 的 HTML 甘特图，字段非 OTel 标准。`TraceExporter` 接口已预留 OTLP 位置。若需要接入统一观测平台再做，否则本地甘特图已足够好用。另有一个小问题需一并修：`CostTracker` 日志混用 `$` 与 `¥`，而 `Session` 字段名为 `totalCostCny`、实际累加的却是价目表里的美元估算值。

**工作量**：2 人日（币种修正 0.2 人日，可单独提前做）。

---

## 七、实施顺序建议

**第一批（3 人日）— 先把地基和尺子准备好**

A1 → A2 → A3。前两项是纯缺陷修复，不改变任何设计；A3 建立起度量能力，之后每一批改动都能被证明。这一批完成前不建议开始 B 段。

**第二批（9.5 人日）— 塌缩的主体**

B1（成本立竿见影，且越早做省得越多）→ B2 → B3 → B4 → B5。B2 与 B3 存在依赖：`PermissionEngine` 的三态裁决是 tool gating 的判定依据之一，建议 B2 先行。B5 独立，可穿插。

**第三批（7.5 人日）— 韧性与记忆**

C1 → C4 → C2 → C3 → C5。C4 极小且能消除后续调试噪音，建议提到前面。C2 需要 B1 已落地（摘要必须锚定在稳定前缀上）。C5 接口面较大，放最后。

**第四批（5.5 人日）— 清理**

D3 → D2 → D1 → D4 → D5 → D6 →（D7 视需要）。这一批全程可由 eval 回归保护，风险最低，也可以在前三批之间的空档穿插完成。

---

## 八、附：本次评审确认无问题的部分

以下几处在评审中被重点核对过，结论是当前实现正确，不需改动：

- **工具结果的角色映射**：`Loop` 用 `Message(Role.USER, output, null, toolCallId)` 承载 observation，`OpenAIProvider` 在 `toolCallId` 非空时正确映射为 `ChatCompletionToolMessageParam`，不是普通 user 消息。
- **只读并行 / 副作用串行**：`executeToolCallsParallel` 让每个副作用调用成为前后只读批次之间的屏障，避免了 read-after-write 不一致，设计正确。
- **Trace 导出的层级协调**：`outermostTrace` 判定让 CLI 的外层 Span 与 Loop 内层 Span 不会重复落盘。
- **技能的渐进披露**：`SkillLoader.loadCatalog()` 只注入 name/description/path，正文按需 `read_file`，符合 harness 时代的上下文经济学。
- **`ReminderInjector` 的双档设计**：NUDGE（3 次）/ HALT（5 次）加上 bash 粗指纹，是有效的死循环护栏。
