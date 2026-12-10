# InterviewAgent · AI 模拟面试系统

Java 21 + Spring Boot 3.4 + Spring AI Alibaba + React 的 AI 模拟面试系统：输入目标岗位 JD 与简历，自动完成 JD 分析 → 简历匹配 → 题库检索出题 → 多轮技术面试（动态难度 + 追问）→ 评估报告 → 复习计划。

> 这是公开版仓库，**不包含第三方题库与评估基准数据**（完整数据只保留在本地开发版）。
>
> **两分钟版本**：[FINDINGS.md](FINDINGS.md) —— 6 条决策（问题 / 选择 / 代价）、可引用的指标口径、已知限制。
>
> [![build](https://github.com/deep-yc/interview-agent-public/actions/workflows/build.yml/badge.svg)](https://github.com/deep-yc/interview-agent-public/actions/workflows/build.yml)

## 仓库结构

```
interview-agent-java/           后端（Spring Boot，Java 21，Maven）
interview-agent-web/            前端（React + Vite + TypeScript）
docs/                           设计文档与面试材料
  ├── rag-evaluation-plan.md     RAG 离线评估方案与指标口径
  ├── interview-qa.md            面试问答速查（设计决策复盘）
  └── 启动手册.md                 本机环境相关的启动排错手册
.github/workflows/build.yml     CI：后端单测 + 前端 typecheck/build
docker-compose.yml              基础设施编排（Milvus + etcd + MinIO + Redis + MySQL）
Dockerfile                      后端镜像（构建上下文 = 仓库根目录）
Makefile                        常用命令（mvn 指向 interview-agent-java/pom.xml）
start-all.ps1 / stop-all.ps1    Windows 一键启停（根目录执行）
smoke-test.ps1                  冒烟验证（10 项 HTTP/WS 断言）
.env.example                    环境变量模板（复制为根目录 .env）
```

目录约定：**`start-all.ps1`、`docker-compose.yml`、`.env` 都在仓库根目录**，后端在 `interview-agent-java/`，前端在 `interview-agent-web/`。

## 快速开始

前置：JDK 21、Maven 3.9+、Node.js 20.19+ / 22.12+、Docker Desktop（Milvus / MySQL / Redis）、DashScope API Key。

```bash
# 1. 配置环境变量（在仓库根目录）
cp .env.example .env        # 必填两项：DASHSCOPE_API_KEY 和 JWT_SECRET（openssl rand -hex 32）

# 2. 启动基础设施（Milvus / MySQL / Redis）
make infra-up

# 3. 启动后端 → http://localhost:9090
make run

# 4. 启动前端 → http://localhost:5173
cd interview-agent-web
npm install && npm run dev
```

Windows 下也可以一键启动（会自动起容器、后端、前端）：

```powershell
powershell -ExecutionPolicy Bypass -File .\start-all.ps1
powershell -ExecutionPolicy Bypass -File .\start-all.ps1 -SkipFrontend   # 只起后端
powershell -ExecutionPolicy Bypass -File .\smoke-test.ps1               # 10 项冒烟断言
powershell -ExecutionPolicy Bypass -File .\run-tests.ps1                # 后端 182 + 前端 12 个测试
```

`run-tests.ps1` 会自动找 JDK 21、探测 Docker 并把集成测试需要的环境变量设好
（`DOCKER_HOST` / 镜像前缀 / 关闭 Ryuk），Docker 不可用时集成测试自动跳过而不是报错。

## 文档

- [后端 README：架构 / 特性 / 环境变量 / 评估 / 安全 / 已知限制](interview-agent-java/README.md)
- [RAG 离线评估方案与指标口径](docs/rag-evaluation-plan.md)
- [面试问答速查（设计决策复盘）](docs/interview-qa.md)
- [启动手册（Windows 本机排错）](docs/启动手册.md)

## 技术要点

- **多 Agent 流水线**：7 个专职 Agent 按 JD 分析 → 简历匹配 → 出题规划 → 面试 → 低分巩固 → 评估 → 复习计划顺序编排；每个 Agent 是独立 Spring Bean，可以单独替换。
- **RAG 检索**：Milvus 向量 + 中文双字 BM25 两路召回（串行调用、按文档 ID 去重），cross-encoder 重排取题；离线评估支持 Recall@K、原题命中、改写质检与数据集分版。
- **安全**：除注册/登录/健康检查外 `/api/**` 一律要求 JWT；WebSocket 用一次性握手票据（不把 Token 放 URL）；`JWT_SECRET` 为空或仍是内置默认值时拒绝启动；登录/注册限流、CORS 来源白名单；JD 链接抓取带 SSRF 防护（拒绝本机/内网/元数据地址、不跟随重定向）。
- **稳定性**：ChatModel 对可重试错误指数退避、有界线程池、断连唤醒等待线程；WS 心跳（25s ping/pong）保证长时等待作答不被空闲超时切断；评分失败标记为「未评分」而不是默认给分；出题计划为 0 时直接终止，不对着空记录生成报告。
- **测试**：179 个后端单元测试（20 个测试类，含参数化用例）+ 3 个 MySQL 集成测试（Testcontainers，本机无 Docker 自动跳过、CI 真跑）+ 12 个前端 Vitest 用例，覆盖票据、限流与代理 IP 解析、作答通道与题号校验、重试分类、中文分词、filter 转义、重排降级、评估指标、阶段调度与难度曲线、面试编排流程（0 题/中途退出/追问/未评分/超时）、JSON 提取、BM25 按文件索引、JWT 密钥派生、SSRF 规则、线程池形态与会话串行化；CI 同时跑前端 typecheck/build。

## 已知限制

- `WebSocketHandler` 仍没有单元测试（需要真实 WS 连接），只有 `smoke-test.ps1` 做端到端冒烟；编排层 `pipeline/Orchestrator` 已有基于 mock 的流程测试，`StageScheduler`、`QuestionPool` 有独立的纯逻辑测试。
- 限流计数与 WS 票据存在进程内存，多实例部署失效；
- 评估集规模有限（50 条样本 / 308 道题），且原题命中指标在 v4 数据集上已到 1.0，失去区分度。

完整清单见 [后端 README](interview-agent-java/README.md) 的「已知限制」章节与 [RAG 离线评估方案](docs/rag-evaluation-plan.md)。
