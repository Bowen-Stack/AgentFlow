# 评测分层口径（引擎语义 / 模型任务）

本文是 AgentFlow 评测的单一事实源。任何引用「评测分数」的结论都必须标明属于哪一层；
两层指标**不得相加、不得互相替代、不得写进同一句结论**。

## 1. 两层分工

| 层 | 入口 | provider | 判定方式 | 结论性质 |
| --- | --- | --- | --- | --- |
| 引擎语义 | `python -m app.eval`、`--check-baseline` | `FakeLLMProvider`（确定性，不出网） | `harness.py::_verify` 语义断言 + `baseline.json` 逐字段比对 | 引擎行为回归，可进 CI 硬门禁 |
| 模型任务 | `python -m app.eval --live` | 真实 OpenAI 兼容端点 | `scoring.py` 确定性判分（硬判据）+ judge（仅交叉校验） | 仅代表「该模型在该题集、该次运行」的表现 |

报告自带 `layer` 字段：引擎层为 `engine_semantics`，模型任务层为 `model_task`。
`harness.py` 不含模型任务层字段（`byScoringSource` / `judgeAgreement`），
`live.py` 不含引擎层场景字段，两边结构上互斥。

## 2. 为什么要分

- 引擎语义用 Fake Provider，答案文本是 `[fake-llm:...]` 的确定性输出，任何 LLM judge
  对它打的分都没有意义（模型没有参与）。
- 模型任务层每次跑都会因模型版本、采样、网络而漂移，把它塞进 CI 硬门禁会让主流水线
  频繁红。它归 nightly，结论只描述当次。
- 反过来，把 Fake Provider 的分当成「模型效果」是自欺；把模型输出当「引擎正确性」也是。

## 3. 引擎语义层（不进本文改动）

10 个场景覆盖引擎五个核心语义：节点执行顺序、可重试节点的退避重试、condition 分支选择、
parallel 汇合、checkpoint 中断→续跑。断言在 `_verify`，与基线比对是第二道闸。

`baseline.json` v2 相较 v1 只增加顶层常量 `"layer": "engine_semantics"` 并把 `version`
由 1 改为 2；`scenarios` 内 10 个场景的所有字段**逐字段未变**（更新基线时已用 `diff` 核对，
见 §6）。语义断言 `_verify` 零改动。

## 4. 模型任务层作业纪律

### 4.1 确定性判分是硬判据，judge 只作交叉校验

存在理由：同源 judge（同一模型给自己打分）= 自证。所以：

1. 凡是能机械判定的题（数字、要素、JSON 字段、弃答标记、否定约束），一律用
   `scoring.py` 打分，得分只取 0 / 1；
2. 只有开放题（定义、说理、改写）才用 judge 打分，其分数**不参与门禁**；
3. 每道确定性题同时调一次 judge，只为算一致率；
4. 一致率低于 0.7 时报告标 `judgeAgreement.rate`，但**不因 judge 判负而改变门禁结论**。

门禁：`deterministic 子集 passRate ≥ 0.85`（11 题中 8 题确定性 / 3 题 judge）。

### 4.2 六个维度分开报，不合成单一总分

`instruction`（指令与格式约束）、`numeric`（确定数值）、`structured`（结构化输出）、
`long_context`（长文本抽取）、`abstention`（语料外弃答）、`open_ended`（开放题）。
维度之间失败含义不同，合成总分会把「弃答失败」和「改写质量」混成一件事。

### 4.3 判分规格错误必须硬失败

`scoring.py` 对规格缺字段一律抛 `ScoringError`，由 `live.py` 转成 `EvalRegressionError`。
规格写错不能记成「模型答错」——那会把 harness 缺陷伪装成模型能力数据。

## 5. 已观察到的口径缺陷（如实留档，未修改）

2026-12-14 实跑（`eval-runs/20261214T121442Z-fd96ef4/`，model=qwen-plus）：

| 题 | 确定性 | judge | 谁对 | 说明 |
| --- | --- | --- | --- | --- |
| `structured-json` | 1.0 pass | 0.5 fail | 确定性 | 模型只输出 `{"applicant":"张三","amount":"1200","date":"2026-03-01"}`，字段全中且无多余文字；judge 仍给 0.5，属 judge 噪声（低估） |
| `long-context-rate` | 0.0 fail | 1.0 pass | **judge** | 问「每日违约金比例」，原文「万分之五」，模型答 `0.05%`。两者数值等价（5/10000 = 0.05%），但 `all_of` 只认字面 token，**确定性判分在此题产生假阴性** |

结论：**该题集下的 judge 一致率为 0.75，judge 既会低估也会高估，两种偏差都实测到了。**

处理方式（按停手纪律）：**不改题集、不放宽判分去救这一题**。理由是一改就是在看到结果后
调测试集。若将来要修，只能作为新版本口径（例如把该题改为 `numeric` 且给出换算后的期望值），
并与本次结果并列报出，不得覆盖。已记录在 `docs/known-limitations.md`。

## 6. 原始记录

每次 `--live` 运行落盘 `engine-api/eval-runs/<UTC>Z-<commit7>/`：

- `model-task.json`：完整报告（含逐题答案原文、judge reason、判分理由、token）
- `stdout.log`：当次标准输出

`tokenUsed` 只统计执行链路内 llm 节点的用量；judge 调用是 provider 直连，不计入该字段。

## 7. 变更记录

| 日期 | 变更 | 证据 |
| --- | --- | --- |
| 2026-12-14 | 建立分层口径；模型任务层由 3 题 judge-only 扩为 11 题（8 确定性 + 3 judge），门禁改挂确定性判分；`baseline.json` 加 `layer` 常量、version 1→2 | `eval-runs/20261214T121442Z-fd96ef4/`；基线 diff 仅 `+layer` 与 `version` |
