# 三阶段 Schema Linking 改造方案

> 版本时间：2026-07-18 19:16

## 1. 背景与目标

当前系统将用户问题直接送入智谱知识库检索，再将召回片段交给模型精炼 Schema 上下文。知识库按 XLSX 的“一行一切片”处理；当不同表存在 `id`、`name`、`status`、时间字段等同名或相似字段时，单轮检索容易召回错误表或错误字段。

本方案将单轮检索改为固定的三阶段 Schema Linking：

1. 先确定目标表；
2. 在目标表内匹配字段；
3. 使用新的检索证据独立验证字段映射；
4. 仅将通过验证的 Schema Context 交给最终 SQL Agent。

目标不是无限循环，而是在可控成本内提高“正确表、正确字段、正确业务语义”同时成立的概率。

## 2. 关键术语

| 名称 | 含义 |
| --- | --- |
| `targetTable` | Schema Linking 确定的物理表名，例如 `DM_SFTR_2026_TRANS_TOP20_D` |
| `targetDatabase` | KingbaseES 数据库名，例如 `your_database`；不能与 `targetTable` 混用 |
| `semanticRewrittenQuery` | 只包含业务语义的重写问题，可进入第三轮 RAG |
| `candidateSchemaContext` | 第二轮候选物理字段，只能用于验证，不可写入第三轮 RAG 查询 |
| `verifiedSchemaContext` | 经第三轮独立证据验证通过后，交给 SQL Agent 的最终表字段上下文 |

## 3. 总体流程

```mermaid
flowchart LR
    Q["用户原始问题"] --> R1["第一轮 RAG：检索潜在表"]
    R1 --> M1["表定位模型"]
    M1 --> T["锁定 targetTable"]

    T --> R2["第二轮 RAG：targetTable + 原始问题"]
    R2 --> HF2["表名硬过滤"]
    HF2 --> M2["字段定位模型"]
    M2 --> SQ["semanticRewrittenQuery"]
    M2 --> CS["candidateSchemaContext"]

    SQ --> R3["第三轮 RAG：targetTable + 语义重写问题"]
    R3 --> HF3["表名硬过滤"]
    HF3 --> V["证据校验模型"]
    CS --> V
    V -->|"通过"| VS["verifiedSchemaContext"]
    V -->|"拒绝"| F["一次受限回退或返回证据不足"]
    VS --> A["最终 SQL Agent"]
```

## 4. 前置条件：XLSX 单行切片必须自描述

由于知识库每行独立切片，不能假设同表其他字段行会同时被召回。每一行至少应包含：

```text
数据域
+ 完整表名
+ 中文表名
+ 表用途和数据粒度
+ 完整字段名（表名.字段名）
+ 字段业务含义
+ 数据类型
+ 已确认同义词
+ 已确认的枚举值或脱敏样例
+ 主外键或关联关系
```

建议新增 `RAG检索文本` 列，将上述信息合成为自然语言字段卡。表名必须位于正文中，不能只放在文件名、表头或另一条表说明记录中。

## 5. 第一阶段：目标表定位

### 输入

```text
查询春运第一天的东航客座率
```

### 流程

1. 使用原始问题调用知识库检索；
2. 模型只从召回片段中真实出现的表名里选择候选表；
3. 输出表名、表级证据和置信度；
4. 置信度不足时不锁定表，回退到原始流程或保留前两张候选表进行一次受限重试。

### 模型输出契约

```json
{
  "target_table": "DM_SFTR_2026_TRANS_TOP20_D",
  "confidence": 0.90,
  "table_evidence": [
    "召回片段中出现的表定义或字段定义"
  ],
  "reason": "表用途和已召回字段与用户问题匹配"
}
```

禁止模型创造未出现在第一轮 RAG 片段中的表名。

## 6. 目标表硬约束

第一阶段一旦锁定：

```text
targetTable = DM_SFTR_2026_TRANS_TOP20_D
```

第二轮和第三轮返回的每个片段都必须先经 Java 服务端过滤。只保留从 XLSX 行中解析出的表名与 `targetTable` 标准化后完全一致的片段：

```text
normalize(row.tableName) == normalize(targetTable)
```

示例：

```text
DM_SFTR_2026_TRANS_TOP20_D       -> 保留
DM_SFTR_2026_TRANS_TOP20_DETAIL  -> 丢弃
其他表的 dh_air_mu               -> 丢弃
```

不能只做“字符串包含”判断，以免相似表名误通过。若知识库 API 不支持元数据过滤，则必须在 `retrieveChunks()` 之后、发送模型之前执行该过滤；若过滤后没有片段，立即判定证据不足，不得用其他表片段继续生成。

## 7. 第二阶段：目标表内字段定位

### RAG 查询

```text
目标表：DM_SFTR_2026_TRANS_TOP20_D。
查询春运第一天的东航客座率。
请检索该表中与时间、春运第几天和东航客座率有关的字段定义。
```

RAG 返回后，先执行目标表硬过滤，再交给字段定位模型。

### 模型输出契约

```json
{
  "target_table": "DM_SFTR_2026_TRANS_TOP20_D",
  "field_bindings": [
    {
      "question_term": "春运第一天",
      "column": "sftr_day",
      "meaning": "春运第几天"
    },
    {
      "question_term": "东航客座率",
      "column": "dh_air_mu",
      "meaning": "东航客座率"
    }
  ],
  "semantic_rewritten_query": "查看春运第一天（春运第几天）的东航客座率（东航客座率）",
  "candidate_schema_context": [
    "DM_SFTR_2026_TRANS_TOP20_D.dh_air_mu(东航客座率)",
    "DM_SFTR_2026_TRANS_TOP20_D.sftr_day(春运第几天)"
  ],
  "missing_terms": []
}
```

`semantic_rewritten_query` 与 `candidate_schema_context` 必须分开保存。前者只包含业务语义，后者包含候选物理字段。

## 8. 第三阶段：独立验证型检索与校验

第三阶段需要重新调用 RAG。输入可以直接使用第二阶段的 `semanticRewrittenQuery`，因为它补齐了用户的业务语义；但**不得写入第二阶段候选物理字段名**，例如不能直接写入 `sftr_day`、`dh_air_mu`。否则字段名可能因字面匹配再次被召回，造成“模型验证自己”的确认偏差。

### 第三轮 RAG 查询

```text
目标表：DM_SFTR_2026_TRANS_TOP20_D。

验证问题：
查看春运第一天（春运第几天）的东航客座率（东航客座率）。

检索要求：
仅检索该表中与“春运第几天”和“东航客座率”相关的字段定义、业务含义和时间口径。
```

第三轮 RAG 返回后仍执行目标表硬过滤。校验模型的输入为：

```text
原始问题
+ targetTable
+ 第二轮 candidateSchemaContext
+ 第三轮经过硬过滤后的原始 RAG 证据
```

### 校验通过条件

```text
1. 所有候选字段均属于 targetTable；
2. 每个候选字段都在第三轮原始 RAG 证据中出现；
3. “春运第一天”与“春运第几天”的字段语义匹配；
4. “东航客座率”与相应字段语义匹配；
5. 不存在未解决的时间口径、单位或关键关联字段缺失。
```

任一条件不满足时，返回 `pass=false` 和缺失原因；不得将未验证字段交给 SQL Agent。

## 9. 最终输出格式

校验模型应先返回 JSON，最终文本由 Java 固定模板渲染，避免模型改变换行、括号、字段顺序或参考信息格式。

```json
{
  "pass": true,
  "display_question": "查看春运第一天（春运第几天）的东航客座率（东航客座率）",
  "reference_fields": [
    {
      "table": "DM_SFTR_2026_TRANS_TOP20_D",
      "column": "dh_air_mu",
      "meaning": "东航客座率"
    },
    {
      "table": "DM_SFTR_2026_TRANS_TOP20_D",
      "column": "sftr_day",
      "meaning": "春运第几天"
    }
  ],
  "missing_evidence": []
}
```

渲染结果：

```text
查看春运第一天（春运第几天）的东航客座率（东航客座率）

参考信息：
DM_SFTR_2026_TRANS_TOP20_D.dh_air_mu(东航客座率), DM_SFTR_2026_TRANS_TOP20_D.sftr_day(春运第几天)
```

注意：展示文本必须保留用户原始时间表达。若输入是“春运第二天”，不得被模型擅自改写为“春运第一天”。

## 10. 失败与回退策略

| 场景 | 处理方式 |
| --- | --- |
| 第一轮没有高置信目标表 | 回退原始流程，或使用前两名候选表做一次受限重试 |
| 第二轮硬过滤后无片段 | 返回“目标表缺少字段证据”，不跨表补充 |
| 第二轮缺少关键业务概念字段 | 标记 `missing_terms`，不进入 SQL 生成 |
| 第三轮验证失败 | 允许一次回退到第一轮候选表；仍失败则返回“Schema 证据不足” |
| 第三轮通过 | 仅使用 `verifiedSchemaContext` 调用最终 SQL Agent |

## 11. 实施顺序与评估指标

建议先完成数据字典增强和硬过滤，再逐步引入三阶段模型调用：

1. 改造 XLSX 字段卡并建立新知识库版本；
2. 在 Java 中实现 `targetTable` 解析、标准化和精确过滤；
3. 增加第一、第二、第三阶段的结构化 DTO 与提示词；
4. 最终 SQL Agent 仅消费 `verifiedSchemaContext`；
5. 建立真实问题测试集并记录指标。

建议记录：

```text
第一阶段正确表命中率
第二阶段正确字段命中率
第三阶段通过率与错误拒绝率
硬过滤后平均保留片段数
同名字段误召回率
最终 SQL 执行正确率
端到端耗时与远程调用成本
```

当前流程约有一次知识库检索、一次 Schema 精炼模型调用和一次 SQL Agent 调用；本方案会增加为三次检索、三次 Schema 模型调用和一次 SQL Agent 调用。应通过上述指标评估准确率收益是否足以覆盖延迟和成本增加。
