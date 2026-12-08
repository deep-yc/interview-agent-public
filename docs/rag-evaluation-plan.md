# RAG 离线评估方案

> 目标：把「检索变好了还是变差了」从感觉变成数字，让 TopK、分词、重排策略这类改动可以对比、可以回滚。

## 1. 评估对象

线上检索链路（出题阶段 Phase 2）实际走的是：

```
query（出题方向的 search_query）
   ├─ Milvus 向量召回（text-embedding-v3，1024 维，COSINE，topK=10）
   └─ BM25 关键词召回（内存倒排，k1=1.5 / b=0.75，topK=20）
        ↓ 按文档 ID 去重合并
   └─ Rerank（默认 DashScope gte-rerank-v2；可切 llm / none）
        ↓
     取 top-1 作为该方向的题目
```

离线评估复用同一套召回与重排实现（`RetrievalEvaluator`），只把「取 top-1 出题」换成「取 top-K 算指标」，避免评估代码与线上代码各写一套。

## 2. 流水线

```
题库 MD ──(QuestionParser)──> 结构化题目 ──(embedding)──> Milvus
                                   │
                                   └──> manifest.json（题目 ID / 内容 / topic / difficulty）

manifest.json ──(gen-dataset)──> dataset_v1.json（query = 题干，正样本 = 来源题目）

dataset_v1.json ──(retrieve)──> 排名列表 ──> Recall@K / MRR ──> Markdown + JSON 报告
```

三种模式（`eval` 子命令）：

```bash
# 1. 解析题库、写入向量库、导出 manifest
mvn spring-boot:run -Dspring-boot.run.arguments="eval --prepare"

# 2. 基于 manifest 生成评估数据集（加 --paraphrase 时用 LLM 改写题干为口语化提问）
mvn spring-boot:run -Dspring-boot.run.arguments="eval --gen-dataset"
mvn spring-boot:run -Dspring-boot.run.arguments="eval --gen-dataset --paraphrase"

# 3. 跑检索评估，产出报告（可加 --note 标记本轮实验）
mvn spring-boot:run -Dspring-boot.run.arguments="eval --note baseline"
mvn spring-boot:run -Dspring-boot.run.arguments="eval --note no-rerank --skip-rerank"
```

报告写入 `data/eval/reports/eval_report_<时间戳>.md` 与同名 `.json`，配置快照（Embedding 模型、维度、TopK、BM25 参数、重排策略）随报告一起落盘，便于事后回溯「这个数字是哪套参数跑出来的」。

## 3. 指标定义

| 指标 | 含义 | 用途 |
|---|---|---|
| Recall@10 | 返回的前 10 条里覆盖了多少比例的相关题 | 主指标，决定出题时能拿到多少原题 |
| Recall@20 | 前 20 条的召回覆盖 | 看重排前召回是否够用 |
| MRR | 第一条相关结果排名的倒数和 | 反映「最相关的那道题排得够不够前」 |
| Recall / MRR（按 topic、按 difficulty） | 分组指标 | 定位是哪个方向、哪个难度掉点 |

## 4. 当前结果与已知偏差

以 `data/eval/reports/eval_report_20260614_151045.md` 为例：50 条样本，Recall@10 = 0.783、Recall@20 = 0.857、MRR = 1.000。

**MRR 恒为 1.0 是一个需要警惕的信号**：说明每条 query 的第一名一定相关。原因在数据集构造方式——`--gen-dataset` 直接拿题库题干原文当 query，而正样本就是这道题本身，向量检索几乎不可能把它排到后面。因此：

- Recall@10/20 偏乐观，只能用于**同一构造方式下的相对对比**（换分词、换 TopK、开关重排），不能对外宣称「真实检索准确率 78%」；
- MRR 在当前数据集上基本没有区分度，不要用它做决策。

Worst-10 里 `eval_015「4.9 什么是select」` 这类 query 带着题号、口语化严重，正是真实用户提问与题干不一致的写照——它们掉点反而更有参考价值。

### 4.1 口语化数据集（dataset_v2）

用 `--gen-dataset --paraphrase` 重建 50 条口语化提问后（报告 `data/eval/reports/eval_report_20261206_195707.md`）：

| 指标 | dataset_v1（题干直取） | dataset_v2（全文向量化） | dataset_v2（仅题干向量化，默认） |
|---|---|---|---|
| Recall@10 | 0.7833 | 0.7133 | 0.7633 |
| Recall@20 | 0.8567 | 0.7133 ⚠️ | 0.8233 |
| MRR | 1.0000 | 0.9800 | 1.0000 |
| 原题命中@10 | — | 0.9800 | 1.0000 |
| 原题 MRR | — | 0.9800 | 1.0000 |

> ⚠️ 中间那列的 Recall@20 与 Recall@10 相等，不是巧合：这批报告每样本只返回 10 条候选（评测器 bug 修掉之前的历史数据），**该格不可引用**。v1 列是「题干直取」口径，MRR 恒为 1.0 没有区分度，只能与同口径数据比。

Recall 下降是预期内的：query 不再是题干原文，向量匹配变难；MRR 不再恒为 1.0，说明这版数据集开始有区分度。

**向量化文本的影响大于所有检索参数**：把「题干 + 400 字参考答案」改成只向量化题干后（`EMBED_QUESTION_ONLY=true`，默认），原题命中 98% → 100%，Recall@10 从 0.7133 到 0.7633（+5.0pt）。原因：参考答案长达数百字，把题干语义摊薄，短 query 与长文档的向量相似度被拉低。参考答案仍随 `content` 返回，出题与低分巩固逻辑不受影响。

> ⚠️ **不要把 Recall@20 的变化算进这个改进**：上面这组基线（`eval_report_20261206_201009.md`）每样本只返回了 10 条候选，它的 Recall@20 在数学上不可能高于 Recall@10，属于评测器 bug 修掉之前的历史数据。该 bug 已在 `RetrievalEvaluator` 中修复（评估时把 `EVAL_RETRIEVE_TOP_K` 传给 rerank 而不是用默认 10）。因此「Recall@20 +11pt」这个结论已从 README 与项目经历文档中删除。

重建向量不必重新解析题库：`eval --reindex --embed question|full` 会按 `manifest.json` 清空并重写 `eval_user` 的向量，只花 embedding 费用（308 条约 80 秒）。

线上已有题库的迁移同理，按用户或全量重建（只动 Milvus，不碰 MySQL/Redis）：

```bash
# 单个用户（用户名即 user_id）
eval --reindex-user <username> --embed question
# 所有上传过题库的用户
eval --reindex-all-users --embed question
```

实现上先 `query` 出该用户的全部题目（分页 500 条），按 `content` 里的「\n参考答案：」拆出题干，删除该用户数据后按同一批 ID 重新写入——ID、metadata、source_file 都保留，评估集与历史报告仍然对得上。

**为什么还要加「原题命中」**：Recall 的分母里混着 `findRelatedEntries` 按 skill 重叠挑出来的「相关题」——它们和种子题只是同技能、不同问法，一条 query 不可能同时召回，于是 Recall 的上限被标注口径锁死。原题命中只看种子题，才反映检索本身。实测两者差异很大：dataset_v3 上 MySQL 的 Recall@10 只有 0.6000，但原题命中是 1.0。

调优对照（同一数据集、全文向量化基线，重排默认 cross-encoder）：

| 配置 | 原题命中@10 | 原题 MRR | 备注 |
|---|---|---|---|
| 默认（union 合并 + 重排 + TopK 20） | 0.98 | 0.98 | 有效 |
| `--skip-rerank` | 0.98 | 0.9207 | 有效；报告头部的配置快照仍写 `cross-encoder`，MRR 需从原始结果复算 |
| `--fusion rrf` | 0.98 | 0.98 | ⚠️ 与 union 结果逐条相同，不构成有效对照 |
| `EVAL_RETRIEVE_TOP_K=30` | 0.98 | 0.98 | ⚠️ 该批报告返回列表仍被截到 10 条，topK 结论不可用 |

重排的收益体现在排名（原题 MRR 0.9207 → 0.98，6 条样本名次前移），不改变命中率。融合方式与 TopK 在 308 题的规模上没有**可证明的**增益——后两组对照因数据截断失效，重跑后才好下结论。

踩过的坑：首次改写把「Go select」误写成「select 是框架里的哪个组件」，属于模型自由发挥。已在 prompt 中加入「不要引入题目中未出现的框架/产品名、不要改变技术领域」的约束并重新生成，该样本恢复为「select 是啥？」。

但 prompt 约束挡不住所有漂移：另一条「你对 Kafka 有什么了解？」仍被改写成「Kafka 的框架和组件」。因此 `--gen-dataset --paraphrase` 现在默认追加一次**改写质检**（`--no-qa` 关闭）：把「原题 + 改写」交给模型判 `SAME` / `DRIFT`，判为 DRIFT 就回退题干，并在样本 note 里标记「质检回退题干」。

dataset_v3 上 50 条命中 1 条漂移并回退，整体指标与未加质检的 dataset_v2 完全一致（该条在题干向量化后本来也能召回），但数据集不再包含语义跑偏的 query。质检让生成成本翻倍：50 条约 100 次模型调用、70 秒、¥0.03 量级。回退用的是题干本身，相当于把这条样本变简单了——这是当前实现的一个已知折中。

### 4.2 标注口径与版本分界

v1–v3 的相关集是「种子题 + 同 skill 题」，这个口径会让 Recall 被「同技能但不同问法」的噪声主导（分母里的同技能题一条 query 不可能全部召回，所以 Recall 上限被压低）。从 v4 起提供新口径：`--label seed-only`，相关集只放种子题，Recall 直接等价于原题命中。

| 数据集 | query 形态 | 标注口径 | 向量化文本 | 能否与 v4 横向比 |
|---|---|---|---|---|
| dataset_v1 | 题干截断 | 种子 + 同 skill | 题干+答案 | 否 |
| dataset_v2 | 口语化（无质检） | 种子 + 同 skill | 题干+答案 | 否 |
| dataset_v3 | 口语化 + 质检 | 种子 + 同 skill | 仅题干 | 否（query/标注同 v2 系列） |
| dataset_v4 | 口语化 + 质检 | **仅种子** | 仅题干 | 基准 |

v4 上 Recall@10 = 1.0000、MRR = 1.0000：这条链路在「找回原题」上已经到顶，继续提升只能改数据难度（同题多问法、加干扰题、跨 topic 混淆），而不是继续调 TopK / 融合方式。

**可比性规则**：同一 dataset_version 内的配置对照可比；跨版本只能比「定义没变的指标」（原题命中 / 原题 MRR）。历史报告只读，不覆盖；需要换口径重算时，用报告 JSON 里的 `retrieved_ids` + `relevant_ids` 离线重算，保留原始结果即可。

## 5. 参数与开关

| 参数 | 默认 | 说明 |
|---|---|---|
| 向量 topK | 20（评估）/ 10（线上） | 评估时放宽以观察 Recall@20 |
| BM25 topK | 20 | 内存 BM25 的返回上限 |
| BM25 分词 | 中文相邻双字 + 英文整词 | `BM25Retriever#tokenize`；单字成段退化为单字 |
| Rerank | cross-encoder（gte-rerank-v2） | `--skip-rerank` 关闭，用于对比重排增益 |
| 查询构造 | 题干截断 35 字 | 加 `--paraphrase` 改为 LLM 改写为口语化提问（每条多一次模型调用） |
| 评估用 userID | `eval_user` | 与业务用户数据隔离，避免污染 |

## 6. 已知局限与改进方向

1. **数据集可更接近真实**：`--paraphrase` 已能把题干改写为口语化提问，但正样本仍沿用「种子题 + skill 重叠」的自动标注，不是人工语义标注；要对外引用指标，仍建议人工抽检。
2. **BM25 中文分词已从「整句一个 token」改为双字切分**，中文查询现在能命中；但双字切分与词典分词（jieba / HanLP）的差距尚未量化，也没有跑出对比数据。
3. **只评检索、不评生成**：出题质量、评分一致性没有量化。可补 LLM-as-judge 的忠实度 / 相关性打分（`RagQualityEvaluator` 已有雏形）。
4. **样本量偏小**：50 条对分组指标（尤其 hard 只有 5 条）统计意义有限，建议扩到 200+ 并按 topic 均衡采样。
