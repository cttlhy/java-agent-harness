
# java-agent-harness 系统设计文档（精简版）


## 1. 快速事实

| 项 | 值 |
|---|---|
| 语言/构建 | Java 17 + Maven 3.9；Spring Boot 3.2.12 仅用于依赖管理/打包，装配为纯手写 |
| 规模 | main 124 个 Java 文件；test 51 个测试类 |
| 测试 | `mvn -o test`：216 通过，0 失败，0 错误，1 跳过 |
| 模型 | 智谱 OpenAI 兼容端点为主（glm 系列），Anthropic Claude 作 fallback |
| 渠道 | CLI、飞书 Bot、Benchmark（三个薄适配器） |
| 核心抽象 | `LLMProvider` / `BaseTool` / `Registry` / `Reporter` / `Approver` / `RequestContext` |
| 成熟度 | 机制已跑通、可单测回归；E2E 依赖真实 API Key，**尚非生产就绪**（见第 5 节） |

## 2. 定位与核心理念

**目标**：构建模型无关、渠道无关、可被驾驭的 Agent 运行时。模型负责推理决策，Runtime 提供有边界、有反馈、可度量的执行环境，让模型的概率性冲动不能直接改变物理世界。

**Harness 与 Workflow 的区别**：Workflow 规定「先 A 再 B」，由开发者预先编排；Harness 规定「你能碰什么、碰错了怎么办」，控制流由模型自主决定，错误被转成反馈信号，状态外部化（JSONL/JSON/MD）而非隐式状态机。

**适用边界**：「框架层正在被 Harness 吸收」是本项目的判断，并非普适结论。对固定流程、强合规审计的场景，显式编排的 Workflow 仍有价值；本项目面向的是模型能力足够强、路径不可预知的开放式任务。

**职责边界**

| 归模型 | 归 Runtime |
|---|---|
| 理解意图、拆解任务、选工具、填参数 | 上下文装配与预算、工具可见性门控（ToolGate） |
| 决定何时停止、读错误自我修正 | 硬熔断（回合/Token/费用/deadline）、标准化 ErrorCode |
| 生成代码与文本 | 路径沙箱、写后校验、新鲜度校验 |

**六条理念**

1. 机制 > 要求：靠指纹硬停而非求模型别死循环；靠 ToolGate 隐藏工具而非求模型别乱写。
2. 确定性边界包裹概率核心：模型提议，确定性代码裁决。
3. 状态外部化：会话、待办、摘要、artifact 全部落盘。
4. 上下文是 RAM 不是硬盘：闭环估算 + 三级水位 + 分级降级 + 稳定前缀。
5. 异常不等于未发生：超时/强杀标 `UNKNOWN`，禁止盲目重试，先只读查证。
6. 可度量才有进步：成本追踪、Trace 甘特图、OTLP、Eval 基线回归。

## 3. 整体架构

**分层**：渠道层（CLI / 飞书 / Benchmark，只提供 prompt + Reporter + Approver）→ `Harness.boot(BootOptions)` 统一装配（`Harness.java:106`）→ `AgentEngineFactory` 按 workDir 缓存 Registry，每次 create 组装带 CostTracker 的 Loop（`AgentEngineFactory.java:49,120-139`）→ 引擎层 / Provider 装饰器链 / 工具层 / 安全层 / 可观测层。状态落盘到 `.harness/`（sessions、state、artifacts、traces、board）。

**Provider 装饰器链**：`CostTracker → RetryingProvider → RoutingProvider → OpenAI/ClaudeProvider`，每层实现同一 `LLMProvider`，路由、重试、计费正交可组合，主循环无感知。

| 包 | 职责 | 核心类 |
|---|---|---|
| `engine` | ReAct 主循环、Session、预算、死循环干预 | `Loop` `Session` `ReminderInjector` `RunBudget` |
| `provider` | 模型抽象、路由、重试、流式、计费 | `LLMProvider` `RoutingProvider` `RetryingProvider` |
| `memory` | Token 估算/预算/选窗/压缩/持久化 | `TokenMeter` `WorkingMemory` `Compactor` |
| `tools` | 注册/门控/工具实现/沙箱/新鲜度/溢出 | `DefaultRegistry` `ToolGate` `WorkspacePaths` `ArtifactStore` |
| `context` | Prompt 组装、Skills、错误自愈 | `PromptComposer` `RecoveryManager` |
| `safety` | 外置策略、三态裁决、审批器 | `SafetyPolicy` `PermissionEngine` `Approver` |
| `observability` | Span 树、导出、成本/耗时 | `Trace` `CostTracker` |
| `feishu` / `scheduler` / `collab` / `eval` | IM 渠道与审批、按 workDir 分片调度、共享黑板、基线回归 | `FeishuBot` `WorkspaceTaskScheduler` `Blackboard` `BenchmarkRunner` |

**唯一数据契约**：`schema.Message` 是全系统唯一「货币」，Provider 翻译、Registry 消费、Session 存储、Compactor 裁剪、Trace 记录都围绕它。代价是它同时承载了 Usage/Outcome/ErrorCode，职责略重。

**渠道接入**：CLI 默认 `PermissionMode.AUTO`（本地全权信任），可切 `ask`；飞书固定 `ASK` + `FeishuApprover`，经 `WorkspaceTaskScheduler(REJECT_IF_BUSY)` 调度，`/cancel`、`approve <id>`、`reject <id>` 在入口拦截。

## 4. 核心流程与六大设计

### 4.1 主循环（`Loop.run`，`Loop.java:254-431`）

每个 Turn：检查 cancel/deadline/maxTurns/Token/费用熔断 → 构建上下文（稳定前缀 + hard 水位大跳压缩）→ 流式调用模型 → 无 tool_calls 则完成（Plan 模式有未完成待办时拦截一次）；有则并行执行工具、写回观察、由 ReminderInjector 串行检查。HALT/BUDGET 后强制无工具收尾，丢弃 tool_calls 只留文本（`Loop.java:443-477`）。**循环内无业务分支**。

### 4.2 模型驱动、Runtime 约束

- **问题**：写死 DAG 遇意外极脆；完全放手则可能 `rm -rf`、死循环烧钱。
- **机制**：Loop 只做「熔断 → 装配 → 调模型 → 执行工具 → 写回」；边界全外置：ToolGate 控可见工具、PermissionEngine 控准入、RunBudget 控资源。
- **理由**：模型越强，越应从「替它编排」退到「为它兜底」。

### 4.3 风险分级的权限治理

- **机制**：`PermissionEngine` 对 `(toolName, args, ctx)` 返回 ALLOW/ASK/DENY（`PermissionEngine.java:39-52`）；PermissionMode 决定 ASK 走向（AUTO 放行 / ASK 阻塞等审批 / DENY 拒绝）。策略为外置 YAML，按 mtime 热加载，缺失回退内置默认（`SafetyPolicy.java:118-197`）；参数 JSON 按 key 排序后再匹配，消除字段顺序敏感。`ApprovalMiddleware` 挂在 Registry 链上，执行前拦截。
- **审批流程（飞书）**：引擎线程以 `CompletableFuture` 阻塞，向群发送审批消息，用户回复口令唤醒；超时（默认 5 分钟）按拒绝处理，避免工作区永久 busy（`ApprovalManager.java:62-125`）。
- **理由**：权限是 harness 属性而非渠道属性，同一策略在 CLI 与飞书裁决一致，差异只在「谁应答 ASK」。

### 4.4 文件操作安全约束

原则：**把正确性交给环境保证，而不是靠匹配算法猜。**

1. **路径沙箱**：`resolve → normalize → toRealPath → startsWith(workDirReal)`，越界抛 `PATH_ESCAPE`（`WorkspacePaths.java:28-84`）。
2. **读取前置 + 变化检测**：`read_file` 记 `{SHA-256, mtime}`；`edit_file` 要求先读（否则 `EDIT_FILE_NOT_READ`）且未变化（否则 `EDIT_FILE_STALE`）。
3. **轻量匹配**：精确匹配，仅做换行符归一；0 匹配 → `EDIT_OLD_TEXT_NOT_FOUND`，多匹配 → `EDIT_OLD_TEXT_AMBIGUOUS`。
4. **写后回读**：写后读盘精确比对，不一致抛 `POST_CHECK_FAILED`（`WritebackVerifier.java:26-58`）。

放弃多级模糊匹配的理由：那是在补模型短板，随模型变强而贬值，且有静默改错位置的风险。

### 4.5 长任务上下文工程

- **估**：`TokenMeter` 用 chars 估算，再以真实 `Usage.promptTokens` 做 EMA 校准（α=0.35，clamp[0.5,2.0]），无需 tiktoken。
- **划**：水位 soft 70% / hard 85% / target 55%，由 `contextWindow - maxOutput - 5%余量` 派生。
- **降**：`WorkingMemory` 从尾向头按预算选窗，钉住最早用户锚点并裁掉首部孤儿 ToolResult；`Compactor` 分级降级：远期 ToolResult 掩码 → 保护区掐头去尾（越压越大则还原）→ 远期 Assistant 折叠 → 仍超则 trim 到 target（LLM 摘要或结构化摘要，落 `summary.md`）。
- **溢出**：工具输出超 8000 字节写入 `.harness/artifacts/`，只返回头尾各 3500 + 路径，模型可再检索（`ArtifactStore.java:64-190`）。
- **前缀稳定**：常规回合只追加，仅触 hard 才一次性大跳压缩，以换取 Prompt Cache 命中。
- **五条铁律**：不动 System/ToolCalls 结构；失败/UNKNOWN 结果不可被摘要吞；越压越大护栏；Session 永远全量，压缩只作用于临时 Context；「Excluded」一节由程序填写。
- **兜底**：API 报超窗时 `compactAggressive` 重试一次（`Loop.java:488-508`）。

### 4.6 工具副作用的执行可靠性

- **三态终态** `ToolOutcome`：SUCCEEDED / FAILED / UNKNOWN，`ToolResult` 构造器强制与 isError 一致。
- **UNKNOWN**：bash 超时/取消返回 UNKNOWN，并提示「禁止原样重试，先只读查证」（`BashTool.java:154-167`）。
- **良性 exit 1**：`grep/diff/test` 的 exit 1 视为成功（`BashExitSemantics.java:107-134`）。
- **稳定错误码**：13 个 `ToolErrorCode`，`RecoveryManager` 纯 switch 分发救援指南，不做文案匹配。
- **死循环干预**：`ReminderInjector` 对 `(tool+args)` MD5 精确指纹与 bash 粗指纹累计，≥3 次失败注入一次 NUDGE，≥5 次 HALT 收尾（`ReminderInjector.java:153-220`）。
- **LLM 重试**：仅对 429/5xx/超时指数退避，最多 3 次；工具副作用**不自动重试**。

### 4.7 多 Provider 与资源预算

- **Fallback**：主模型连续失败 2 次切备用（`RoutingProvider.java:100-114`）。
- **RunBudget**：`maxTurns`（默认不限）/ `maxTotalTokens`（默认 1M）/ `maxCostUsd`（默认 $2.0）；每轮前后查账，触发后无工具优雅收尾（`Loop.java:563-578`）。默认以费用为主熔断，因其直接对应账单，回合数仅作可选上限。
- **计费**：`CostTracker` 按价目表累加到 Session 并写 Span。

## 5. 已知局限（唯一汇总处）

| 类别 | 局限 | 影响 |
|---|---|---|
| 副作用 | 幂等仍在提示层：无幂等键、无服务端去重、无回执核对；无「未查证前禁止再调同类工具」的硬闸门 | 无法保证 exactly-once，UNKNOWN 后仍依赖模型听话 |
| 权限 | 危险判定为正则匹配，可被路径归一/变量拼接绕过；无参数级配额、无 DLP 出站；无审批疲劳防护 | 安全边界偏弱 |
| 扩展性 | Session/Registry/ApprovalManager/调度分片均为进程内单例，审批为阻塞 Future | 不能多实例水平扩展，长审批占住分片线程 |
| 文件 | 新鲜度缓存为进程内；bash 无路径沙箱，仅靠命令规则；未做缩进补齐 | 多写者可能漏判，缩进丢失仍会失败（但失败明确） |
| 上下文 | Token 为字符估算；是否命中 provider prompt cache 未校验；摘要失败回退结构化，信息密度低 | 极端分布下估算失真 |
| 预算 | `maxCostUsd` 按 Session 累计而非单 run；无动态/里程碑预算 | 可能误熔断或漏熔断 |
| Provider | `COMPACT` 路由已定义未使用；Claude 流式未 override；无熔断器半开恢复 | 压缩未走便宜模型，fallback 走非流式 |
| 可观测 | 只记「做了什么」，缺「为什么」的意图溯源与漂移检测 | 难做决策归因 |
| 验证 | 216 个单测覆盖机制，但 E2E/Benchmark 依赖真实 API Key，CI 未完全闭环；缺少压缩节省量、缓存命中率、死循环拦截率等量化数据 | 「有效」的证据偏弱 |

## 6. 关键权衡

| 权衡 | 选择 | 代价 |
|---|---|---|
| 自主性 vs 确定性 | 循环无业务分支，边界外置 | 只保不越界，不保做对，错误靠反馈自愈 |
| 灵活 vs 安全 | AUTO / ASK 由 mode 切换 | 安全是配置项，不是硬编码分支 |
| 完整 vs 成本 | 分级降级 + artifact + 稳定前缀 | 压缩有损，但失败/UNKNOWN 受保护 |
| 自动重试 vs 副作用 | 只重试 LLM 调用，工具标 UNKNOWN | 牺牲部分自动化，换不重复副作用 |
| 审批 vs 连续性 | 阻塞等人，超时按拒绝 | 简单可靠，但占住工作区 |
| 复杂度 vs 收益 | 装饰器链、分层、状态外部化 | 读码成本高，换来可替换、可测、可度量 |

## 7. 演进方向

**优先级**

| 级别 | 事项 | 落点 |
|---|---|---|
| P0 | 副作用幂等闭环：run_id+序号幂等键、危险工具去重/回执查询、「UNKNOWN 未查证禁止再调同类」硬闸门（Session 内记录未决 UNKNOWN 工具类别，查证类只读调用成功后清除） | `BaseTool`/`Registry`/Session |
| P0 | 危险判定结构化：规则 DSL/OPA，覆盖参数上限、配额、组合绕行 | `safety` |
| P1 | CI 纯 mock 门禁：FakeLLM + Trace 回放断言轨迹 | `eval` |
| P1 | 预算语义修正：单 run 增量 + 里程碑预算 | `Loop.budgetHaltMessage` |
| P1 | 补齐量化指标：压缩前后 token、缓存命中率、拦截率、成本对比 | `eval` + `observability` |
| P2 | 意图溯源落盘：promptVersion、召回证据、结构化决策 | `observability` |

**暂不引入**：独立双阶段 Thinking（模型自带 reasoning，只增延迟与 token）；多级模糊匹配 Edit；重型状态图编排；分布式事务/Saga（单进程无必要，先做幂等键）；向量库作主存储（对任务机械真值不可靠）。

**一句话收束**：约束**环境**的机制（沙箱、水位、错误码、UNKNOWN、熔断、装饰器链）随模型变强而升值；约束**流程**的机制（编排 SOP、模糊匹配）已被裁掉。演进只补确定性边界的缺口，不增加「替模型思考」的负担。

## 附录：关键文件索引

- 装配：`Harness.java:106`、`AgentEngineFactory.java:120`
- 主循环：`Loop.java:254`（run）、`:443`（无工具收尾）、`:488`（超窗重试）、`:651`（稳定前缀）、`:805`（并发工具）
- 上下文：`TokenMeter.java:102`、`ModelProfile.java:133`、`WorkingMemory.java:35`、`Compactor.java:188/790`、`ArtifactStore.java:64`
- 自愈与干预：`RecoveryManager.java:51`、`ReminderInjector.java:153`
- 安全：`PermissionEngine.java:39`、`WorkspacePaths.java:28`、`FileFreshnessTracker.java:55`、`WritebackVerifier.java:26`
- 审批：`ApprovalMiddleware.java:38`、`ApprovalManager.java:62`、`FeishuBot.java:204`
- 调度/多 Agent：`WorkspaceTaskScheduler.java:153`、`SubagentTool.java:87`、`Blackboard.java:54`
- 复现：`mvn -o test`，预期 216 通过、BUILD SUCCESS（JAVA_HOME 指向 Java 17）