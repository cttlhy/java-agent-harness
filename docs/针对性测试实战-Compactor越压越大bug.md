# 针对性测试实战：一个 Compactor "越压越大" bug 的完整生命周期

> 一个**真实、隐蔽**的 bug，完整走一遍
> **发现 bug → 写红灯回归测试 → 修复 → 变绿** 的工程闭环。
> 所有代码、命令、测试输出都在本仓库真机跑通，可复现。

---

## 0. 为什么"针对性测试"是核心技术点

在 Agent 这类项目里，测试不只是"验证对错"，它额外扛三件事：

1. **对抗不确定性**：LLM 输出是概率性的，断言不能压在"模型说了什么"上，要压在**系统行为/契约**上。
2. **锁死血泪教训**：Agent 的很多代码是踩坑踩出来的。每个坑都必须变成一个**回归测试**，否则下次重构必然复发。
3. **可度量演进**：换模型、改 prompt、改压缩策略后，靠 eval 指标（成功率/成本/轮数）判断变好还是变坏。

本期聚焦第 2 点——**回归测试**，也是"修 bug"场景下最该练的硬功夫。

---

## 1. 主角：记忆压缩器 Compactor

`Compactor` 负责在 Token 逼近上限时给对话历史"瘦身"。它按水位线分级降级（见类注释）：

- `< soft`：原样返回（热路径）
- `≥ soft`：远期工具输出**掩码**、保护区内超长工具输出**掐头去尾**、远期思考**折叠**
- `≥ hard`：收紧保护区再降级，仍超则**裁剪**最旧消息压向 target
- 铁律：**绝不改动 System 内容与 ToolCalls 结构**

我们盯住"保护区内超长工具输出掐头去尾"这段（`degrade` 方法的近端分支）：

```204:234:src/main/java/com/javaagentharness/memory/Compactor.java
    private static Message degrade(Message msg, boolean inWorkingMemory) {
        if (isToolResult(msg)) {
            String content = msg.getContent() == null ? "" : msg.getContent();
            if (!inWorkingMemory) {
                if (content.length() > FAR_MASK_THRESHOLD) {
                    // ... 远端：整块掩码 ...
                }
            } else if (content.length() > NEAR_HEAD_TAIL_THRESHOLD) {
                // 近端：保留头 500 + 尾 500，中间塞一段提示语
                String head = content.substring(0, HEAD_CHARS);
                String tail = content.substring(content.length() - TAIL_CHARS);
                ...
            }
```

关键常量：

```30:33:src/main/java/com/javaagentharness/memory/Compactor.java
    private static final int FAR_MASK_THRESHOLD = 200;
    private static final int NEAR_HEAD_TAIL_THRESHOLD = 1_000;
    private static final int HEAD_CHARS = 500;
    private static final int TAIL_CHARS = 500;
```

---

## 2. 发现 bug：用"契约"去审视，而非用"用例"去撞

普通用例测试喂个大对象、断言变短了，就过了——现有测试正是如此，body 长达 2018 字符：

```59:79:src/test/java/com/javaagentharness/memory/CompactorTest.java
    void headTailTruncatesLongToolResultInWorkingMemory() {
        String body = "HEADSTART" + "M".repeat(2_000) + "TAILEND!!";
        ...
        assertThat(truncated.getContent().length()).isLessThan(body.length());
    }
```

它永远是绿的。但只要换一个视角，用**契约/不变量**去问：

> "头尾截断"是一种**压缩**。那么它是否保证 **产物长度 ≤ 原文长度**？

顺着阈值算一笔账（触发条件是 `length > 1000`，取边界值 `length = 1001`）：

| 组成 | 长度 |
|---|---|
| 头部 `HEAD_CHARS` | 500 |
| 尾部 `TAIL_CHARS` | 500 |
| 中间提示语 `\n\n…[内容过长，中间 1 字节已被系统截断]…\n\n` | ≈ 26 |
| **合计** | **≈ 1026** |

原文 1001 → "压缩"后 **1026**。**越压越大！** 这段代码在内容长度落在 `(1000, ~1026]` 区间时，会让上下文不降反增，直接违背它自己的职责。

> 心法：**审视契约比堆用例更能抓住隐蔽 bug。** 现有用例用超大输入"绕开"了边界，bug 就藏在没人踩的边界带里。

---

## 3. 写红灯回归测试（Red）

先把 bug 钉成一个会失败的测试。它断言的是**不变量**，而不是某个具体文案：

```src/test/java/com/javaagentharness/memory/CompactorTest.java
@Test
void nearTruncationNeverGrowsContentAtBoundary() {
    // 内容长度刚刚越过 1000 字符阈值：截断后拼上提示语，极易“越压越大”
    String body = "H".repeat(1001);
    List<Message> msgs = List.of(
            new Message(Role.SYSTEM, "sys"),
            new Message(Role.USER, "读日志"),
            new Message(Role.USER, body, null, "call_near"),
            new Message(Role.ASSISTANT, "看完了"));

    Compactor compactor = new Compactor(10);
    TokenBudget budget = new TokenBudget(50, 50_000, 20, 60_000);
    List<Message> out = compactor.compact(msgs, budget, new TokenMeter(ModelProfile.defaults()));

    Message truncated = out.stream()
            .filter(m -> "call_near".equals(m.getToolCallId()))
            .findFirst()
            .orElseThrow();

    // 不变量：任何“压缩”步骤都不应让内容变得更长
    assertThat(truncated.getContent().length())
            .as("边界处头尾截断不应让内容反而变长")
            .isLessThanOrEqualTo(body.length());
}
```

**为什么这样构造（逐条对应"逼系统进特定状态"的技巧）**：

- `body = "H".repeat(1001)`：卡在阈值 1000 的正上方——这是撞出 bug 的关键，不是随便一个大数。
- `Compactor(10)` + 4 条消息：保护区 10 > 消息数，确保目标消息落在**近端保护区**（走"头尾截断"而非"整块掩码"）。
- `TokenBudget(50, 50_000, 20, ...)`：`soft=50` 极低，保证一定触发压缩；`hard=50_000` 抬高，隔离掉"硬水位裁剪"路径，让测试**只测这一条策略**。
- 断言用 `isLessThanOrEqualTo(body.length())`：这是**不随实现细节改变的契约**，比断言具体截断文案更稳。

跑起来（离线、单测方法）：

```powershell
$env:JAVA_HOME="D:\Program Files (x86)\java17"
.\.tools\apache-maven-3.9.6\bin\mvn.cmd -q -o test `
  "-Dtest=CompactorTest#nearTruncationNeverGrowsContentAtBoundary"
```

真实输出（红灯 ✅ 符合预期）：

```text
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0
[ERROR]   CompactorTest.nearTruncationNeverGrowsContentAtBoundary:103
           [边界处头尾截断不应让内容反而变长]
```

红灯有两层意义：① 证明 bug 真实存在；② 证明这个测试**确实能抓到它**——一个从没红过的测试是不可信的。

---

## 4. 修复（Green）

最小修复，两个改动：

1. 拼好截断串后，**只在确实更短时才替换**，否则原样返回——这是防"越压越大"的通用护栏，也顺手覆盖了将来有人改动提示语长度的情况。
2. 把"被截断字节数"从 `length - NEAR_HEAD_TAIL_THRESHOLD` 改成语义精确的 `length - HEAD_CHARS - TAIL_CHARS`（当前二者相等，但解耦后更抗改）。

```204:222:src/main/java/com/javaagentharness/memory/Compactor.java
            } else if (content.length() > NEAR_HEAD_TAIL_THRESHOLD) {
                String head = content.substring(0, HEAD_CHARS);
                String tail = content.substring(content.length() - TAIL_CHARS);
                int removed = content.length() - HEAD_CHARS - TAIL_CHARS;
                String folded = head
                        + "\n\n…[内容过长，中间 " + removed + " 字节已被系统截断]…\n\n"
                        + tail;
                // 边界处（内容仅略超阈值）拼接提示语后可能反而更长，此时保持原样，避免“越压越大”
                return folded.length() < content.length() ? copyWithContent(msg, folded) : msg;
            }
```

再跑**整个** `CompactorTest`（关键：既要新测试变绿，也要证明没打破原有 6 个）：

```powershell
.\.tools\apache-maven-3.9.6\bin\mvn.cmd -q -o test "-Dtest=CompactorTest"
```

真实报告（`target/surefire-reports/…CompactorTest.txt`）：

```text
Tests run: 7, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.509 s
```

7 绿（原 6 + 新 1）。红→绿闭环完成。

---

## 5. 可复用的"针对性测试"清单

无论新功能还是修 bug，按这六个维度过一遍就不会漏：

| 维度 | 问自己 | 本期对应 |
|---|---|---|
| 复现 | 能否用最小输入触发目标行为？ | `"H".repeat(1001)` 卡边界 |
| 边界 | 阈值上下、嵌套、空、超长这些变体呢？ | 1001 而非 2018 |
| 反例 | 什么情况**绝不能**触发，防误伤？ | `folded < content` 才替换 |
| 契约 | 有哪些不随实现变的不变量？ | 压缩产物长度 ≤ 原文 |
| 端到端 | 用户视角这功能算真成了吗？ | eval `validateScript`（见下） |
| 度量 | 改动后好坏如何量化？ | 成功率/成本/turn 数 |

三条铁律：

1. **审契约 > 堆用例**：用不变量审视代码，边界 bug 无处遁形。
2. **一个测试只测一条路径**：用参数（`TokenBudget`/保护区条数）把系统逼进单一状态，隔离其它策略。
3. **能用确定性单测覆盖的，绝不丢给 LLM eval**：把逻辑抽成纯函数（如本例的 `degrade`、或 `Loop.isContextLengthError`），秒级、免费、不抖动。

---

## 6. 延伸：端到端修 bug 的 Eval 模式（SWE-bench 式）

单测覆盖不到"Agent 到底会不会自己修 bug"。这层交给 `BenchmarkRunner`，核心是 `TestCase`：

```8:21:src/main/java/com/javaagentharness/eval/TestCase.java
public record TestCase(
        String id,
        String name,
        String setupScript,      // 【可选】运行前初始化靶机代码
        String taskPrompt,       // 发给 Agent 的任务
        String validateScript,   // 【核心】Agent 结束后跑校验；exit 0 = 成功
        int maxTurns
) {
```

精髓：`validateScript` **只验成果、不验话术**。写一个"修 bug"评测用例的模板：

- `setupScript`：`git checkout <引入bug的commit>`，拉出带 bug 的靶机代码。
- `taskPrompt`："修复 X 模块在边界输入下越压越大的问题。"
- `validateScript`：运行仓库里**原本红、修好后应绿**的那条测试（例如本期这条回归测试）；`exit 0` 即通过。

这样"红变绿"这件事，就从人工操作升级成了**可自动跑分**的 Agent 能力指标。

---

## 附录 · 本期真机命令速查

```powershell
# 指定 JDK17（本机 Maven 默认指向 JDK8，需覆盖）
$env:JAVA_HOME="D:\Program Files (x86)\java17"

# 只跑单个方法，快速看红/绿
.\.tools\apache-maven-3.9.6\bin\mvn.cmd -q -o test `
  "-Dtest=CompactorTest#nearTruncationNeverGrowsContentAtBoundary"

# 跑整个测试类，确认没打破邻居
.\.tools\apache-maven-3.9.6\bin\mvn.cmd -q -o test "-Dtest=CompactorTest"

# 详细摘要在这里
Get-Content .\target\surefire-reports\com.javaagentharness.memory.CompactorTest.txt
```
