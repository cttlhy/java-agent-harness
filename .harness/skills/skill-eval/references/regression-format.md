# 回归用例固化格式

推荐 YAML，一行一条，便于 scripts / eval 框架直接载入。字段固定，不要自创。

```yaml
# skill: skill-eval
# 每次改完 description / 正文后全量跑一遍
cases:
  - query: "帮我评估一下这个 skill 触发准不准"
    expect: trigger          # trigger | no-trigger
    category: typical        # typical | colloquial | distractor | cross-tool
    note: "直说评估，正向基本盘"

  - query: "这个技能是不是老不生效啊，帮我看看"
    expect: trigger
    category: colloquial
    note: "'老不生效'=该触发没触发"

  - query: "帮我优化一下这段 prompt"
    expect: no-trigger
    category: distractor
    note: "纯 prompt 写作，近义干扰"

  - query: "帮我对这个类做个代码评审"
    expect: no-trigger
    category: cross-tool
    note: "跨工具模糊，无 skill 路由"
```

## 回归纪律
1. **只增不删**：历史用例永远保留，防止退化。
2. **每次改动全量跑**：不要只跑受影响的类别。
3. **记录通过率**：每轮回归写下正/负向通过数，退化立即回滚上一次 `description` 改动。
4. **阈值不变**：正向召回 ≥ 90%、负向误触发 ≤ 10%，不得为了“跑绿”下调门槛。
