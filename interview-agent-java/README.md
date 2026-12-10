# InterviewAgent · AI 模拟面试系统

基于 **Java 21 + Spring Boot 3.4 + [Spring AI Alibaba](https://github.com/alibaba/spring-ai-alibaba)** 构建的 AI 模拟面试系统。用户上传简历、输入目标岗位 JD，系统自动完成简历匹配、智能出题、多轮技术面试、实时评分，并在面试结束后生成评估报告与个性化复习计划。涵盖多 Agent 协作编排、RAG 多路召回、动态难度调节、Agent 记忆系统等大模型应用核心能力，底层大模型统一使用通义千问 DashScope。

---

## 系统架构

```
用户（浏览器）
      │
      ▼
前端 interview-agent-web  (React + Vite，:5173)
      │  /api、/ws 代理
      ▼
后端 Spring Boot  (:9090，WebSocket 实时通信)
      │
      ▼
Agent 编排层（显式阶段流水线，按固定顺序串联）
  ┌──────────────────────────────────────────────────────────┐
  │  JD 分析 → 简历匹配 → 历史薄弱点召回 → 出题规划（两阶段）   │
  │                                    ↓                       │
  │            面试官（多轮问答 + 动态难度调节 + 追问）          │
  │                                    ↓                       │
  │                   评估报告 → 复习规划（ReactAgent）          │
  └──────────────────────────────────────────────────────────┘
      │
      ▼
基础能力层
  ┌────────────────────┬────────────────────┬───────────────────┐
  │ RAG 多路召回         │ 记忆系统            │ Skill / 工具       │
  │ Milvus 向量 + BM25   │ 短期滑窗 + 长期画像  │ 4 个内置 Skill     │
  │ 去重合并 + 重排取题  │ Redis + MySQL       │ GitHub / 网页抓取  │
  └────────────────────┴────────────────────┴───────────────────┘
      │
      ▼
基础设施层（Docker Compose 一键启动）
  ┌───────────┬───────────┬───────────┐
  │  Milvus   │   Redis   │   MySQL   │
  │ 向量数据库 │  会话缓存  │  持久化    │
  └───────────┴───────────┴───────────┘
```

---

## 核心特性

- **多 Agent 协作**：7 个专职 Agent（聊天 + JD 分析 / 简历匹配 / 出题规划 / 面试官 / 评估 / 复习规划）由编排器按固定阶段串联执行，流程确定、各 Agent 可独立调优。这里用显式流水线而非图编排：当前没有跨节点持久化、断点续跑和动态路由的需求，图只会带来「状态必须可序列化」的约束。
- **RAG 多路召回**：Milvus 向量检索（text-embedding-v3，1024 维，COSINE）+ 自研内存 BM25 关键词检索（中文按相邻双字切分，英文按整词）两路召回（先向量后 BM25，串行调用），结果按文档 ID 去重合并后交由重排模型取题；另实现 RRF（k=60）融合器，只在离线评估的 `--fusion rrf` 分支使用，线上默认不走。BM25 索引**按来源文件分片**：重传同名文件时整体替换该文件的旧题（不再残留幽灵题），应用启动后会把 Milvus 里的已有题库异步重建回内存索引（重启不再静默退化成单路向量）。
- **RAG 离线评估**：基于标注数据集计算 Recall@K / MRR / 原题命中，支撑 TopK、分词、融合方式等参数的 A/B 对比；支持用 LLM 把题干改写成口语化提问再评估，避免「拿题干当 query」导致指标虚高，并对改写结果做 SAME/DRIFT 质检。另有一份基于 LLM 的三维质量评估实现（忠实度 / 相关性 / 完整性），目前只在代码里、没有接入 CLI 或前端。
- **动态难度调节**：出题阶段预生成按难度分档铺满的候选题池，面试时由阶段调度器按 basic → experience → design 三阶段从候选池自适应取题，连续答对升一档、连续答错降一档。
- **Agent 记忆系统**：短期对话记忆（20 条滑动窗口）+ 长期用户画像与薄弱点追踪（得分 <60 记录 / ≥80 移除 / 30 天淘汰），Redis 缓存热数据 + MySQL 持久化，Cache-Aside 统一管理。
- **Skill 技能系统**：有状态多轮交互，4 个内置 Skill（快速测验 / 概念教学 / 项目亮点 / 技术对比），通过 SkillRegistry 注册中心按优先级匹配，可插拔扩展。
- **工具集成**：GitHub 项目搜索工具（通过 FunctionToolCallback 注册，复习规划 Agent 的 ReactAgent 自主调用，推荐学习资源）、网页抓取工具（JD 链接基础抓取）。
- **WebSocket 实时通信**：面试编排在独立线程池中执行，通过阻塞队列与回调实现「人在环」的逐题问答，阶段进展实时推送前端。
- **调用韧性**：LLM 调用对 429 / 5xx / 读超时做指数退避重试（默认 3 次；参数错误、鉴权失败、内容审核不重试）；评分输出两次都无法解析时标记为「未评分」并从难度调节、薄弱点与报告均分中排除（不再给假的默认分）；面试任务走有界线程池，排队超限明确返回提示；WebSocket 每 25 秒一次 ping/pong 心跳，避免长时等待作答被 10 分钟空闲超时切断；浏览器断连或等待超时会立即唤醒等待线程，不会留下悬挂进程；出题计划为 0 道题时直接终止，不对着空记录生成虚构报告。
- **安全与持久化**：Spring Security + JWT + bcrypt 登录鉴权，WebSocket 使用一次性握手票据，接口限流与来源白名单；每次面试的评估报告与复习计划写入 MySQL，支持历史查询。

---

## 技术栈

| 类别 | 选型 | 用途 |
|------|------|------|
| 语言 | Java 21 | 主语言 |
| 应用框架 | Spring Boot 3.4.1 | Web / WebSocket / 依赖注入 / 数据访问 |
| AI 框架 | Spring AI Alibaba 1.1.2.0 | Agent 实现 / 工具调用（ReactAgent）/ RAG |
| 大模型 | 通义千问 DashScope | LLM 推理（qwen-plus，可换 qwen-max） |
| Embedding | text-embedding-v3 | 文本向量化（1024 维） |
| 向量数据库 | Milvus 2.4 | 向量存储与 COSINE 检索 |
| 缓存 | Redis 7 | 会话缓存 / 用户画像缓存 / 文件去重哈希 |
| 持久化 | MySQL 8.0 | 用户 / 面试记录 / 评估报告 / 复习计划 |
| 认证 | Spring Security + JWT（jjwt） | 登录鉴权、WS 握手票据、接口限流 |
| 容器化 | Docker Compose | 一键部署基础设施 |
| 前端 | React + Vite + TypeScript | Web 交互界面（独立仓库 interview-agent-web） |

---

## 项目结构

仓库采用「根目录放编排与文档 + 两个同级工程」的布局：

```
interview-agent-java/                   仓库根目录
├── README.md                           # 本文件之外的总览见根 README
├── .github/workflows/build.yml         # CI：后端单测 + 前端 typecheck/build
├── docs/                               # 设计文档（评估方案 / 面试问答 / 启动手册）
├── interview-agent-java/               # ← 后端工程（即本 README 所在目录）
│   ├── pom.xml                         # Maven 依赖
│   ├── data/eval/                      # RAG 评估数据集（v2–v4）与历史报告
│   ├── samples/                        # JD / 简历样例
│   └── src/
│       ├── main/resources/application.yml
│       └── main/java/com/interview/agent/
│           ├── InterviewAgentApplication.java   # Spring Boot 启动类
│           ├── agent/                           # Agent 实现
│           │   ├── ChatAgent.java               #   聊天 Agent（日常对话 / 面试引导）
│           │   ├── JDAnalyzer.java              #   JD 分析
│           │   ├── ResumeMatcher.java           #   简历匹配
│           │   ├── QuestionPlanner.java         #   出题规划 + 动态难度调节算法
│           │   ├── Interviewer.java             #   面试官（提问 / 评分 / 追问 / 画像更新）
│           │   ├── Evaluator.java               #   评估报告生成
│           │   ├── ReviewPlanner.java           #   复习计划生成（ReactAgent + 工具）
│           │   └── IntentRouter.java            #   意图路由（关键词匹配，非 LLM）
│           ├── rag/                             # RAG 多路召回
│           │   ├── MilvusStore.java             #   Milvus 向量检索（按用户隔离）
│           │   ├── BM25Retriever.java           #   BM25 内存倒排索引（中文双字切分）
│           │   ├── BM25Manager.java             #   按用户管理 BM25 实例
│           │   ├── Reranker.java                #   重排策略分发（cross-encoder / llm / none）
│           │   ├── RRFusion.java                #   RRF 融合器（仅评估 CLI 使用）
│           │   └── eval/                        #   离线评估（Recall@K / MRR / 原题命中）
│           ├── memory/                          # 记忆系统
│           │   ├── ShortTermMemory.java         #   短期记忆（滑动窗口）
│           │   ├── LongTermMemory.java          #   长期记忆（画像 / 薄弱点追踪）
│           │   ├── RedisStore.java              #   Redis 存储
│           │   ├── MySQLStore.java              #   MySQL 持久化
│           │   └── CombinedStore.java           #   组合存储（Cache-Aside）
│           ├── pipeline/                        # 面试阶段流水线
│           │   ├── Orchestrator.java            #   面试阶段流水线编排
│           │   ├── QuestionPool.java            #   候选题池（难度分桶）
│           │   ├── StageScheduler.java          #   阶段化自适应取题
│           │   └── InterviewCallbacks.java      #   面试过程回调
│           ├── skill/                           # Skill 技能系统（4 个内置 Skill + 注册中心）
│           ├── tools/                             # 工具：GitHubTool / WebScraperTool
│           ├── loader/                          # 文档加载与题库解析（PDF / DOCX / Web / 题库）
│           ├── auth/                            # JWT 认证、WS 票据、登录限流
│           ├── handler/                         # WebSocketHandler / 健康检查 / 历史查询
│           ├── config/                          # 配置（Milvus / Security / WebSocket / Skill 等）
│           └── model/                           # 数据模型
├── interview-agent-web/                 # ← 前端工程（React 19 + Vite 8 + Tailwind 4）
├── docker-compose.yml                   # 基础设施编排（Milvus + etcd + MinIO + Redis + MySQL）
├── docker-compose.override.yml          # 本地覆盖（MinIO 镜像替换，说明见文件头）
├── Dockerfile                           # 后端镜像（构建上下文 = 仓库根目录）
├── Makefile                             # 常用命令（mvn -f interview-agent-java/pom.xml）
├── start-all.ps1 / stop-all.ps1         # Windows 一键启停（根目录执行）
├── smoke-test.ps1                       # 冒烟验证（10 项 HTTP/WS 断言）
└── .env.example                         # 环境变量模板（复制为根目录 .env）
```

---

## 快速开始

### 第一步：环境准备

| 工具 | 版本 | 检查命令 | 说明 |
|------|------|----------|------|
| JDK | **21** | `java -version` | 必须 JDK 21；更高版本（如 24/26）会因 Lombok 注解处理器不兼容导致 `mvn` 编译失败。多 JDK 环境用 `export JAVA_HOME=$(/usr/libexec/java_home -v 21)` 指定 |
| Maven | 3.9+ | `mvn -v` | 构建后端 |
| Docker Desktop | 最新 | `docker compose version` | 跑基础设施，确保已启动 |
| Node.js | 18+ | `node -v` | 跑前端 |
| 通义千问 API Key | — | — | 见下方 |

**获取通义千问 API Key**：打开 [DashScope 控制台](https://dashscope.console.aliyun.com/) → 用支付宝/淘宝账号登录 → 「API-KEY 管理」→ 创建新 Key（以 `sk-` 开头）。新用户有免费额度，qwen-plus 足够跑完多次完整面试。

### 第二步：配置环境变量

```bash
cp .env.example .env
```

编辑 `.env`，**需要填两项**（其余默认值已与 `docker-compose.yml` 端口一一对应）：

```bash
DASHSCOPE_API_KEY=sk-你的真实key
JWT_SECRET=用 openssl rand -hex 32 生成的随机串
```

> `JWT_SECRET` 留空、或仍写成仓库内置的默认值，后端会**拒绝启动**——源码和 `.env.example` 里的默认密钥等于公开密钥，任何人都能拿它伪造任意用户的 Token。这是有意的 fail-fast，不是配置错误。
>
> 项目已集成 `spring-dotenv`，启动时会自动读取项目根目录的 `.env` 文件，无需手动 `export` 或 `source`。`.env` 已在 `.gitignore` 中，不会被提交。

环境变量一览：

| 变量 | 必填 | 默认值 | 说明 |
|------|------|--------|------|
| `DASHSCOPE_API_KEY` | ✅ | — | 通义千问 API Key |
| `LLM_MODEL` | | `qwen-plus` | 对话模型，可换 `qwen-max` |
| `EMBEDDING_MODEL` | | `text-embedding-v3` | Embedding 模型 |
| `MILVUS_HOST` / `MILVUS_PORT` | | `localhost` / `19530` | Milvus 地址 |
| `REDIS_HOST` / `REDIS_PORT` | | `localhost` / `6379` | Redis 地址 |
| `MYSQL_URL` / `MYSQL_USERNAME` / `MYSQL_PASSWORD` | | 见 `.env.example` | MySQL 连接 |
| `JWT_SECRET` | ✅ | — | JWT 签名密钥，**必填**：留空或仍为内置默认值后端会拒绝启动（`openssl rand -hex 32` 生成；短于 32 字节会自动 SHA-256 派生并告警） |
| `GITHUB_TOKEN` | | 空 | GitHub 搜索工具（可选，提高限额） |
| `CORS_ALLOWED_ORIGINS` | | `http://localhost:5173,http://127.0.0.1:5173` | 允许跨域的前端来源（逗号分隔） |
| `EMBED_QUESTION_ONLY` | | `true` | 是否只用题干做向量化（false = 题干+参考答案） |
| `WS_ANSWER_TIMEOUT_SECONDS` | | `1800` | 单题等待作答上限，超时按放弃面试处理 |
| `LLM_RETRY_MAX_ATTEMPTS` | | `3` | LLM 可重试错误（429/5xx/超时）的总尝试次数（= 重试 2 次） |
| `AUTH_RATE_LIMIT_MAX_ATTEMPTS` | | `10` | 同一 IP 登录/注册尝试上限（窗口 5 分钟） |
| `RERANKER_TYPE` | | `cross-encoder` | 重排策略：`cross-encoder` / `llm` / `none` |
| `RERANK_MODEL` | | `gte-rerank-v2` | cross-encoder 策略使用的 DashScope 重排模型 |
| `DASHSCOPE_READ_TIMEOUT` | | `600` | DashScope HTTP 读超时（秒），由 `RagHttpClientAutoConfig` 读取 |
| `QUESTION_SEGMENT_LEN` | | `3500` | 题库解析分段长度 |
| `EVAL_RETRIEVE_TOP_K` | | `20` | 离线评估时向量召回的 topK |

### 第三步：启动基础设施

在**仓库根目录**执行（`docker-compose.yml` 已上提到根目录）：

```bash
make infra-up      # = docker-compose up -d，启动 Milvus + etcd + MinIO + Redis + MySQL（5 个容器）
```

首次启动需拉取镜像，耐心等 3~5 分钟。查看状态：

```bash
make infra-status  # = docker-compose ps
```

应看到 5 个容器全部 `Up (healthy)`。Milvus 启动较慢，若未健康再等 30 秒。

> MinIO 官方镜像已从 Docker Hub 下架，根目录 `docker-compose.override.yml` 会把它替换成 `bitnamilegacy/minio`。该文件必须和 `docker-compose.yml` 放在同一目录，否则 `minio` 容器会拉取失败。

### 第四步：启动后端

```bash
make run           # = mvn -f interview-agent-java/pom.xml spring-boot:run
```

首次会下载依赖（1~2 分钟）。启动成功后后端监听 `http://localhost:9090`。

> **`.env` 位置**：`.env` 统一放在**仓库根目录**即可。后端 `src/main/resources/.env.properties` 把 spring-dotenv 的读取目录指到了 `../`，所以无论从仓库根目录 `make run`、还是 `start-all.ps1`、还是 `java -jar`，都会自动读到根目录的 `.env`；Docker 里用 `--env-file .env` 注入时优先级更高，不受影响。

> **多 JDK 环境**：若默认 `java` 不是 21，先设置 `JAVA_HOME` 指向 JDK 21 再 `make run`，否则 Lombok 注解处理器会因 JDK 版本过高而编译失败（Windows：`$env:JAVA_HOME='C:\path\to\jdk-21'`）。

### 第五步：启动前端

前端在仓库根目录的 `interview-agent-web/`（Vite 已将 `/api`、`/ws` 代理到 `localhost:9090`）：

```bash
cd interview-agent-web
npm install        # 首次需安装依赖
npm run dev        # 启动后访问 http://localhost:5173
```

### 第六步：使用

1. **注册 / 登录**：在页面注册账号并登录。
2. **上传题库（可选）**：上传 PDF / TXT / MD 格式的面试题库，系统自动解析、向量化并写入 Milvus + BM25（按用户隔离）。公开版不附带题库，上传自己的 PDF / MD 即可。不上传也能面试，系统会由 LLM 直接出题。
3. **开始面试**：填入 JD 与简历，系统自动执行 `JD 分析 → 简历匹配 → 题库检索 → 出题规划 → 逐题面试 → 评估报告 → 复习计划` 全流程。JD 支持三种输入：直接粘贴文本、上传文件（PDF / DOCX）、粘贴招聘链接（基础抓取，JS 渲染页面建议改用粘贴）。
4. **查看结果**：评估报告与复习计划均持久化在 MySQL，可随时查看。

---

## 常用命令（Makefile，在仓库根目录执行）

```bash
make run            # 启动后端（mvn -f interview-agent-java/pom.xml spring-boot:run）
make build          # 编译
make package        # 打包 jar（跳过测试）
make test           # 运行后端单测
make infra-up       # 启动 Milvus + Redis + MySQL
make infra-down     # 停止基础设施
make infra-status   # 查看容器状态
make docker-build   # 构建后端镜像（上下文 = 仓库根目录）
make docker-run     # 以容器方式运行后端（--env-file .env）
make clean          # 清理编译产物
```

一键启动 / 冒烟验证（Windows，在仓库根目录执行）：

```powershell
powershell -ExecutionPolicy Bypass -File .\start-all.ps1                 # 起容器 + 后端 + 前端
powershell -ExecutionPolicy Bypass -File .\start-all.ps1 -SkipFrontend   # 只起后端
powershell -ExecutionPolicy Bypass -File .\smoke-test.ps1                # 10 项冒烟断言
```

---

## RAG 离线评估（可选）

项目内置一条命令行评估流水线（`rag/eval/EvalCommandRunner`），用于量化检索质量：解析题库 → 向量化写入 Milvus 并导出 `manifest.json` → 按 topic 采样生成评估数据集 → 跑检索算 Recall@10 / Recall@20 / MRR / 原题命中 → 输出 Markdown / JSON 报告。`data/eval/` 下有 v2–v4 数据集与历史报告；`manifest.json` 与含题干原文的 `dataset_v1.json` 不随公开版分发。

生成数据集时默认直接截取题干当 query，这会让向量检索几乎必中、指标偏乐观；加 `--paraphrase` 可让 LLM 把题干改写成口语化提问，更接近真实用户提问再测：

```bash
# 在 interview-agent-java/ 目录下执行（或 mvn -f interview-agent-java/pom.xml ...）
mvn spring-boot:run -Dspring-boot.run.arguments="eval --gen-dataset --paraphrase --dataset data/eval/dataset_v3.json"
mvn spring-boot:run -Dspring-boot.run.arguments="eval --dataset data/eval/dataset_v3.json --note v3-qa"
```

生成时会默认做一次**改写质检**（可用 `--no-qa` 关闭），详见下方结果。

完整流程与指标口径见 [docs/rag-evaluation-plan.md](../docs/rag-evaluation-plan.md)。

### 评估结果（数字与口径说明）

50 条样本、题库 308 道题。先给结论：**能对外引用的是「原题命中 / 原题排名」，Recall 数字要看标注口径**。

**dataset_v3（口语化提问 + 改写质检 + 仅题干向量化，可比基准）**，报告 `data/eval/reports/eval_report_20261206_202756.md`：

| 指标 | 值 | 说明 |
|------|----|------|
| Recall@10 | 0.7633 | 分母含「同技能不同问法」相关题，主要反映标注口径 |
| Recall@20 | 0.8233 | 同上 |
| 原题命中@10 / @20 | 1.0000 / 1.0000 | 种子题是否进 Top-K，衡量检索本身 |
| 原题 MRR | 1.0000 | 50 条种子全部排第 1 |

按 topic 拆（同报告）：MySQL 的 Recall@10 是 0.6000，是五个方向里最低；但其**原题命中同样是 1.0000**——低的是「同技能题也召回」的能力，不是「找回原题」的能力。Go 0.7167 / Redis 0.7333 / 消息队列 0.8667 / 分布式系统 0.9000。

**向量化文本瘦身**（`EMBED_QUESTION_ONLY=true`，默认）：原来把「题干 + 参考答案」一起 embedding，长答案稀释了题干语义；改成只向量化题干后，同一 dataset_v2 上 Recall@10 从 0.7133 到 0.7633（+5.0pt），原题命中从 0.9800 到 1.0000（50 条里 1 条由未命中变为命中）。参考答案仍然随 `content` 字段返回，不影响出题与低分巩固。用 `eval --reindex --embed question|full` 可以只重建向量、不重新解析题库。

**改写质检**：只靠 prompt 约束挡不住语义漂移（实测「你对 Kafka 有什么了解」被改成「Kafka 的框架和组件」，检索直接打偏）。生成数据集时会把「原题 + 改写」再交给模型判一次 SAME / DRIFT，判为 DRIFT 就回退题干。dataset_v3 的 50 条里命中 1 条漂移并回退；回退后这条样本变简单，比较 v2/v3 时要记得这一点。代价是生成成本翻倍（50 条约 100 次模型调用）。

**标注口径分界（v4 起）**：v1–v3 的相关集是「种子题 + 同技能题」；dataset_v4 起改用「只把种子题算相关」（`--label seed-only`）。v4 上 Recall@10 = 1.0000，与原题命中等价（报告 `eval_report_20261206_203412.md`）——说明「找回原题」这件事已到顶，想继续压指标只能换更难的数据（同题多问法、干扰题）。v1–v3 的报告保留，但**不要与 v4 横向比较**。

**历史基线与不适合再引用的数字**：

| 数据集 / 配置 | Recall@10 | Recall@20 | 能否引用 |
|---|---|---|---|
| dataset_v1（题干直取，未去题号） | 0.7833 | 0.8567 | ⚠️ query 就是题干本身，MRR 恒为 1.0，不能与口语化数据集横向比较 |
| dataset_v2（题干+答案向量化） | 0.7133 | 0.7133 | ⚠️ 这批报告的返回列表被截断到 10 条，Recall@20 在数学上不可能大于 Recall@10，**不可引用** |
| dataset_v2（仅题干向量化） | 0.7633 | 0.8233 | ✅ 可引用（HEAD 代码已修掉 topK 截断） |
| dataset_v4（种子口径） | 1.0000 | 1.0000 | ✅ 但与「原题命中」等价，已无区分度 |

因此：**「Recall@20 +11pt」这类结论已从文档中删除**——它混入了「评测器从 10 条扩到 20 条」的修复，不能归因于向量化策略。同理，代码注释里提到的「过滤式重排把 Recall 打到 0.6533」目前没有对应报告留档，只作为历史实验记录，不作为结论引用。

已有题库迁移（换默认向量化策略后，旧数据仍是旧向量）：

```bash
# 在 interview-agent-java/ 目录下执行
# 单个用户
mvn spring-boot:run -Dspring-boot.run.arguments="eval --reindex-user <用户名> --embed question"
# 所有上传过题库的用户（离线 CLI，约 300 题/80 秒，只动 Milvus 向量，不碰 MySQL/Redis）
mvn spring-boot:run -Dspring-boot.run.arguments="eval --reindex-all-users --embed question"
```

检索参数对照（dataset_v1、全文向量化基线）：

| 配置 | 原题命中@10 | 原题 MRR | 备注 |
|------|------|------|------|
| cross-encoder 重排（默认） | 0.9800 | 0.9800 | 报告 `eval_report_20261206_201009.md` |
| 关闭重排 | 0.9800 | 0.9207 | 报告 `..._200640.md`；该报告头部的配置快照仍写 `cross-encoder`，MRR 需从原始结果复算 |
| RRF 融合后重排 | 0.9800 | 0.9800 | 与 union 结果逐条相同，**不构成有效对照** |
| 向量 TopK 20 → 30 | 0.9800 | 0.9800 | 该批报告返回列表仍被截到 10，**topK 结论不可用** |

能站住的结论只有一条：**重排让原题排得更靠前**（原题 MRR 0.9207 → 0.9800，6 条样本名次变化）；融合方式与 topK 在 308 题的规模上没有可证明的增益。真正有效的改进是减少向量噪声（题干单独向量化），其次是改写质量。上表有两组对照因为评测器当时的截断 bug 失效，已在「历史基线与不适合再引用的数字」一节标注。

---

## 性能（本机实测）

「点开始面试 → 看到第一题」最初要 **194 秒**，主要卡在两次「一次让模型产出全部内容」的调用上。
经过并行化 + 懒启动，现在是 **73.5 秒**（同一台机器、同一份 JD/简历、同一模型 `qwen-plus`）：

| 阶段 | 最初 | 并行化后 | 现在（含懒启动） | 做法 |
|---|---|---|---|---|
| JD 分析 | 7s | 7s | 7.7s | 单次调用 |
| 简历匹配 | 20s | 20s | 19.1s | 依赖 JD 结果 |
| Phase 1 规划 31 个方向 | 62s | 30s | 30–36s | 按 basic(15)/experience(12)/design(4) 三路并发 |
| RAG 检索 15 个方向 | ~1s | 0.6s | 0.5s | 并行（本来就不是瓶颈） |
| 首批 2 道题组装 | — | — | **9.8s** | 只同步生成够问前两题的题 |
| 其余 29 道题 | 138s（全量） | 34s（全量） | 50s（**后台**，与用户作答重叠） | 面试开始后在 `planningPool` 里继续生成 |
| **合计到第一题** | **194s** | **92.7s** | **73.5s** | |

**懒启动怎么工作**：开始面试前只同步组装 `MIN_READY_QUESTIONS`（默认 2）道 basic 题，
其余方向交给后台线程池；首批问完后（`StageScheduler.next()` 返回 null），编排线程
再 `awaitRestQuestions()` 取回剩余题目，用「basic 6 / experience 5 / design 2」的配额继续。
真实用户每答一题要几十秒，后台通常早就生成完了；实测这次因为脚本秒答，才等待了 34 秒。

**降级**：任一批次超时/失败只少几道题；Phase 1 三路全失败退回单次全量规划；Phase 2 全部
批次失败退回单次全量组装；后台补充失败/超时则用首批题目收尾并照常出报告；连首批都没有时
由「0 题守卫」终止并提示用户。任何一层都不会把异常抛给编排器。

并发度常量：`Orchestrator.PLANNING_POOL_SIZE=6`、`ASSEMBLE_BATCH_SIZE=5`、`MIN_READY_QUESTIONS=2`，
以及 `QuestionPlanner` 里三路 Phase 1 的配额。调大能更快，但要注意 DashScope 的并发/限流配额。

---

## 测试

```bash
# 后端：179 个单元测试（不需要任何外部服务）
mvn test

# 前端：12 个 Vitest 用例
cd ../interview-agent-web && npm run test
```

**MySQL 集成测试**（`MySQLSchemaIntegrationTest`，3 个）用 Testcontainers 起真实 MySQL 8.0，
验证建表 SQL 与写入语句（`MySQLStore` 里的同名常量）在真实库上成立。本机没有可用的 Docker 时
整个类自动跳过，不会让 `mvn test` 变红。

本机跑集成测试时常踩的三个坑（按报错对照）：

| 现象 | 原因 | 处理 |
|---|---|---|
| `Status 400: ...` / `Could not find a valid Docker environment` | docker-java 默认 API 版本低于 Docker 守护进程要求（Docker 29 要求 ≥1.40） | 已把 `testcontainers.version` 提到 `1.21.4`（自带更新的 docker-java），无需再手动指定 API 版本 |
| 客户端连上但操作报错 | Docker Desktop 用 WSL2 时默认 `docker_engine` 管道可能指向另一套引擎 | `DOCKER_HOST=npipe:////./pipe/dockerDesktopLinuxEngine`（与 `docker context ls` 的当前 context 一致） |
| 卡在拉 `testcontainers/ryuk` | 本地 Docker 配了代理但代理没开，或国内拉 Docker Hub 慢 | 设 `TESTCONTAINERS_RYUK_DISABLED=true` 跳过 Ryuk；镜像走镜像站：`TESTCONTAINERS_HUB_IMAGE_NAME_PREFIX=docker.m.daocloud.io/library/` |

PowerShell 里一次设好：

```powershell
$env:DOCKER_HOST='npipe:////./pipe/dockerDesktopLinuxEngine'
$env:TESTCONTAINERS_HUB_IMAGE_NAME_PREFIX='docker.m.daocloud.io/library/'
$env:TESTCONTAINERS_RYUK_DISABLED='true'
$env:JAVA_HOME='C:\path\to\jdk-21'
mvn -o test
```

CI（GitHub Actions 的 ubuntu runner）自带 Docker，直接 `mvn test` 就会跑这 3 个集成测试。

---

## 常见问题

**Q：启动报 `Could not resolve placeholder 'DASHSCOPE_API_KEY'`，或 LLM 调用 401？**
确认项目根目录已有 `.env`（`cp .env.example .env`）且 `DASHSCOPE_API_KEY` 填了真实 key。`spring-dotenv` 会在启动时自动加载，无需手动 export。

**Q：`mvn` 编译报 `ExceptionInInitializerError: ... TypeTag :: UNKNOWN`？**
你的 `mvn` 用了过高的 JDK（如 24/26），Lombok 不兼容。切到 JDK 21：`export JAVA_HOME=$(/usr/libexec/java_home -v 21)` 后重试。

**Q：启动卡在连接 Milvus，或报 collection 加载超时？**
Milvus standalone 已知问题：重启后内部节点 ID 变更、旧 collection 元数据未清理导致加载卡住。清空 Milvus 数据卷后重启即可（会清空已上传题库，MySQL / Redis 不受影响）：
```bash
docker-compose down
docker volume rm interview-agent-java_milvus_data
docker-compose up -d
```

**Q：`make infra-up` 后容器一直不 healthy？**
Milvus 首次启动较慢，等 1~2 分钟。仍不健康看日志：`docker-compose logs milvus` / `docker-compose logs mysql`。

**Q：端口被占用（3306 / 6379 / 19530）？**
本地已有同类服务在跑。修改 `docker-compose.yml` 的端口映射，并同步更新 `.env` 中对应地址。

**Q：大模型偶发返回 JSON 解析失败？**
LLM 输出的偶发格式异常，重试即可；频繁出现可在 `.env` 中换更强的模型 `LLM_MODEL=qwen-max`。

**Q：前端打开后连不上后端？**
确认后端已在 `:9090` 运行、基础设施容器健康；前端 Vite 默认把 `/api`、`/ws` 代理到 `localhost:9090`。

---

## 安全设计

- **接口鉴权**：除注册、登录、健康检查与 WebSocket 握手外，`/api/**` 一律要求 `Authorization: Bearer <JWT>`，未认证返回 401 JSON（前端是 SPA，不做登录页重定向）。
- **WebSocket 握手**：浏览器无法给 WebSocket 加自定义请求头，因此不把 JWT 拼进 URL，而是先 `POST /api/ws-ticket` 换一张 **60 秒有效、只能消费一次** 的票据，握手时由拦截器校验并作废，避免 Token 进入代理日志与浏览器历史。
- **账号策略**：用户名 3–32 位字母/数字/下划线/短横线；密码 8–64 位且需同时包含字母和数字；登录失败统一返回「用户名或密码错误」，不区分「用户不存在」与「密码错误」，避免用户名枚举。
- **限流**：登录同时按 **IP**（防单机爆破）和 **账号**（防换 IP 打同一账号）两个维度计数，默认各 10 次 / 5 分钟，超出返回 429；注册按 IP 限流。登录成功只清账号桶，**不清 IP 桶**——否则攻击者登录自己的账号就能把 IP 计数归零，再对任意目标无限尝试。反代部署时仅当直连对端是本机回环才信任 `X-Forwarded-For`（且校验必须是合法 IP），否则只用 `remoteAddr`，避免伪造绕过或全站共享一个桶。
- **跨域**：HTTP 与 WebSocket 共用同一份来源白名单（`CORS_ALLOWED_ORIGINS`），默认只放行本机 5173，不再使用 `*`。
- **凭据管理**：`.env`、`target/`、`node_modules/` 均已写入 `.gitignore`；`JWT_SECRET` **必填**——留空或仍是仓库内置默认值时后端直接拒绝启动（不再像旧版那样补零后继续跑），短于 32 字节会用 SHA-256 派生并打印告警。生产环境请用 `openssl rand -hex 32` 生成并定期轮换。
- **SSRF 防护**：JD 链接由服务端代发请求，因此只允许 http/https，拒绝 localhost、内网/回环/链路本地/组播/云元数据地址（含 `169.254.169.254`、`100.64/10`、IPv6 `fc00::/7`），域名会解析出全部地址逐个校验，且**不跟随重定向**（否则 302 到内网即可绕过）。被抓取正文上限 2MB。
- **作答归属**：`answer` 消息带 `question_num`，服务端只接受当前题号的答案；上一题迟到或重复提交的答案会被丢弃并记日志，不会串到下一题。
- **终止原因如实传达**：用户主动退出、作答超时、连接断开分别记为 `USER_QUIT` / `TIMEOUT` / `DISCONNECT`，前端提示与评估报告的措辞都据此区分——不会再把「超时/断连」写成「候选人主动终止了面试」。

---

## 数据说明（本分支）

本分支不包含第三方题库与评估基准文件：

- data/questions/（内置题库）不随公开版分发，需要题库请上传自己的 PDF / MD；
- data/eval/manifest.json 与含题干原文的 dataset_v1.json 不随公开版分发，因此历史评估无法直接复跑；
- data/eval/dataset_v2–v4.json 与 data/eval/reports/ 保留，仅作历史结果参考。

完整数据只保留在本地开发版本中。

---

## 已知限制

这些是有意留在当前版本之外的，不是遗漏；写出来是为了避免被误当成"已经做完"。

1. **单机假设**：登录限流计数、WebSocket 票据都存在进程内存里，多实例部署会失效（需换 Redis 并做会话粘滞）。
2. **无断点续答**：连接断开或单题等待超时（默认 30 分钟）会结束当前面试，基于已完成题目出报告；重连不能续上原会话。
3. **评估集规模有限**：50 条样本 / 308 道题；v4 种子口径的 Recall@10 已经是 1.0，没有继续优化的空间，v3 才是有区分度的可比基准。改写质检回退时用的是题干，会让该条样本略变简单。
4. **重试只覆盖 ChatModel**：embedding 与 rerank 没有重试；rerank 失败会降级为原召回顺序，不阻断流程。
5. **改写质检是单次 LLM 判定**：仍可能误判（实测有过一次"了解 → 用过"被判成漂移），回退样本的可比性略受影响。
6. **向量化策略变更需迁移**：换 embedding 模型或 `EMBED_QUESTION_ONLY` 后，旧题库仍是旧向量，需要 `eval --reindex-all-users` 重建，否则新旧向量混用。
7. **工程配套仍偏薄**：CI 已覆盖后端单测、MySQL 集成测试与前端测试/构建，但鉴权、WebSocket 端到端链路与 Milvus/Redis 仍没有集成测试；无监控指标、无压测，日志只落文件，没有链路追踪与成本看板。
8. **编排与 WS 层测试不完整**：`pipeline/Orchestrator` 已有 4 条流程测试（0 题 / 中途退出 / 追问 / 未评分），但 `WebSocketHandler` 仍没有单元测试（需要真实 WS 连接），只有 `smoke-test.ps1` 的 10 项端到端冒烟；`StageScheduler` / `QuestionPool` / `AgentUtils` / `BM25Manager` 已有纯逻辑单测。
9. **账号能力有限**：只有注册/登录，没有改密、找回、注销；没有管理员后台。

---

## 面试流程示意

```
输入 JD + 简历
      │
      ▼
┌─────────────┐    ┌──────────────┐
│  JD 分析     │──▶│  简历匹配     │──▶ 读取历史薄弱点（按 JD 过滤）
└─────────────┘    └──────────────┘
                          │
                          ▼
                   ┌──────────────────────────┐
                   │  出题规划（两阶段）        │
                   │  Phase1 规划方向 + 分档题池 │ ◀── Milvus 向量检索
                   │  Phase2 RAG 检索 / LLM 出题 │ ◀── BM25 关键词检索
                   └──────────┬───────────────┘   去重合并 + LLM 全量重排
                          │
                          ▼
                   ┌──────────────┐
                   │  面试官       │◀── 动态难度调节（连对升 / 连错降）
                   │ (多轮问答+追问)│◀── 短期记忆（对话窗口）+ 候选人画像
                   └──────┬───────┘
                          │
            ┌─────────────┴──────────────┐
            ▼                            ▼
     ┌─────────────┐          ┌──────────────┐
     │  评估报告    │          │  复习规划     │◀── ReactAgent + GitHub 工具
     └──────┬──────┘          └──────┬───────┘
            │                        │
            ▼                        ▼
     ┌──────────────────────────────────────────┐
     │  持久化：MySQL 面试记录 + Redis 用户画像   │
     │  长期记忆：薄弱点追踪（跨会话针对性出题）   │
     └──────────────────────────────────────────┘
```
