# LinkAlign 流程与知识库优化分析

本文基于 [LinkAlign: Scalable Schema Linking for Real-World Large-Scale Multi-Database Text-to-SQL](https://aclanthology.org/2025.emnlp-main.51/)（EMNLP 2025）整理，说明其 Schema Linking 流程，https://github.com/Satissss/LinkAlign

## 1. 要解决的问题

传统流程将用户问题和全部数据库 Schema 一次性交给 Text-to-SQL 模型。面对多库、大量相似表和同名字段时，模型容易遗漏正确 Schema，或在已召回的候选中错误选择相似但无关的表、字段。

LinkAlign 将问题拆成两层：

| 层级 | 典型错误 | 目标 |
| --- | --- | --- |
| 数据库定位（Database Retrieval） | 正确数据库未召回；无关数据库被引用 | 找到目标库并隔离跨库噪声 |
| Schema 项落地（Schema Item Grounding） | 选错/漏掉表；选错/漏掉字段 | 提取生成 SQL 所需的最小表、字段和关系集合 |

## 2. LinkAlign 总体流程图




## 3. 三个步骤的含义

### 步骤一：召回潜在数据库 Schema

在每轮检索之后，从索引节点提取字段级元数据（如类型、描述、值示例），并将其序列化为符合 LLM 处理偏好的结构化自然语言序列。生成的模式表示与原始用户查询结合，形成上下文。随后，我们利用 LLMs 评估用户查询与检索到的模式上下文之间的语义对齐情况，并进一步推断准确生成 SQL 所需的潜在缺失模式元素。推断出的模式与原始查询整合，并进行优化以消除冗余或模糊的表达。这种整合有助于减少幻觉引起的用户意图偏差，并改善与真实模式的语义对齐。然后，将重写后的查询嵌入到向量表示中，用于检索相关的数据库模式。

目标是提高召回率，解决“正确库或正确表根本没进入候选集”的问题。

### 步骤二：隔离无关 Schema

多轮检索虽然可以补回正确 Schema，也会引入语义相近的错误候选。系统先将候选按数据库分组：Data Analyst 判断候选库与问题的业务相关性及 Schema 覆盖度，Database Expert 再验证该库能否完整回答问题。无关库和无关 Schema 会被剔除。

目标是降低噪声，解决“正确字段已召回，却被其他库同名字段覆盖”的问题。

### 步骤三：提取 SQL 所需的最小 Schema

即使已经确定目标库，库中仍有很多不相关的表和字段。Schema Parser 识别生成 SQL 所需的表、字段和关联路径，并分别核对 `SELECT`、`JOIN`、`WHERE`、`GROUP BY` 所需字段；Data Scientist 对候选结果复核，避免漏表、漏字段或错误关联。

目标是让 SQL 生成模型看到足够但不过量的 Schema 上下文。

## 4. 论文实验结果解读

论文通过 Locate Accuracy（LA）、Exact Matching（EM）和 Recall 评估 Schema Linking：

- **LA**：是否准确定位到目标数据库；
- **EM**：是否完整且准确地选出 SQL 所需 Schema；
- **Recall**：正确 Schema 是否被召回。

## 5. 实验结果图

![LinkAlign 在多数据库与单数据库场景下的 Schema Linking 实验结果](assets/linkalign-experiment-results.png)


## 6. 想法

在本项目中我是不是可以在知识库检索＋大模型汇总这一部分进行3次循环。我的输入为：查询春运第二天的东航客座率。第一次循环我只要目的我确定一张准确的表，在模型汇总后将问题改写为在XXX表中+原问题。第二次循环通过将表名带入rag检索，提高召回字段的准确性，再通过模型对问题进行二次改写，改写为：在XXX表中，查询春运第二天（春运时间）的东航客座率（东航客座率）。其中（）的中内容为rag召回的准确字段名。第三次循环：大模型根据重写的query和召回的信息判断是否合格，合格则返回重写后的query和参考信息
