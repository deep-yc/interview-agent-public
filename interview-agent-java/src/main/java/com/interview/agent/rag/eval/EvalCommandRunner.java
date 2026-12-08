package com.interview.agent.rag.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.interview.agent.config.AppConfig;
import com.interview.agent.loader.DocumentLoader;
import com.interview.agent.loader.QuestionParser;
import com.interview.agent.rag.BM25Manager;
import com.interview.agent.rag.MilvusStore;
import com.interview.agent.rag.RagDocument;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * RAG 离线评估 CLI。
 *
 * <p>用法：以子命令 {@code eval} 启动应用，例如：
 * <pre>
 *   mvn spring-boot:run -Dspring-boot.run.arguments="eval --prepare"
 *   mvn spring-boot:run -Dspring-boot.run.arguments="eval --reindex --embed question"
 *   mvn spring-boot:run -Dspring-boot.run.arguments="eval --reindex-user demo --embed question"
 *   mvn spring-boot:run -Dspring-boot.run.arguments="eval --reindex-all-users"
 *   mvn spring-boot:run -Dspring-boot.run.arguments="eval --gen-dataset"
 *   mvn spring-boot:run -Dspring-boot.run.arguments="eval --note baseline"
 *   java -jar interview-agent.jar eval --note baseline --skip-rerank
 * </pre>
 *
 * 三种模式：
 * <ul>
 *   <li>{@code --prepare}      解析 MD 题库 → 写入 Milvus → 导出 manifest.json</li>
 *   <li>{@code --reindex}      不重新解析，仅按 manifest 重建向量（配合 --embed question|full 做 A/B）</li>
 *   <li>{@code --reindex-user <userID>}    按已有 content 重建单个用户的向量（线上题库迁移）</li>
 *   <li>{@code --reindex-all-users}        遍历所有有题库的用户批量重建</li>
 *   <li>{@code --gen-dataset}  基于 manifest 自动生成评估数据集</li>
 *   <li>默认                    加载 dataset → 检索 → 计算指标 → 输出报告（JSON + Markdown）</li>
 * </ul>
 *
 * 非 {@code eval} 启动时该 Runner 直接返回，不影响 Web 服务。
 */
@Slf4j
@Component
@Order(1)
public class EvalCommandRunner implements CommandLineRunner {

    /** 评估专用 userID，和业务用户隔离 */
    private static final String EVAL_USER_ID = "eval_user";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT);

    private final QuestionParser questionParser;
    private final DocumentLoader documentLoader;
    private final MilvusStore milvusStore;
    private final BM25Manager bm25Manager;
    private final RetrievalEvaluator retrievalEvaluator;
    private final AppConfig appConfig;
    private final ChatModel chatModel;

    @Value("${spring.ai.dashscope.embedding.options.model:text-embedding-v3}")
    private String embeddingModel;

    /** 与线上一致：默认只用题干做向量化。 */
    @Value("${app.rag.embed-question-only:true}")
    private boolean embedQuestionOnly;

    public EvalCommandRunner(QuestionParser questionParser, DocumentLoader documentLoader,
                             MilvusStore milvusStore, BM25Manager bm25Manager,
                             RetrievalEvaluator retrievalEvaluator, AppConfig appConfig,
                             ChatModel chatModel) {
        this.questionParser = questionParser;
        this.documentLoader = documentLoader;
        this.milvusStore = milvusStore;
        this.bm25Manager = bm25Manager;
        this.retrievalEvaluator = retrievalEvaluator;
        this.appConfig = appConfig;
        this.chatModel = chatModel;
    }

    @Override
    public void run(String... args) {
        if (args.length == 0 || !"eval".equals(args[0])) {
            return; // 非 eval 子命令：正常 Web 启动，不介入
        }

        Args a = parseArgs(Arrays.copyOfRange(args, 1, args.length));
        int code = 0;
        try {
            if (a.prepare) {
                runPrepare(a.questionsDir, a.manifestPath);
            } else if (a.reindexUser != null) {
                runReindexUser(a.reindexUser, "question".equalsIgnoreCase(a.embedMode));
            } else if (a.reindexAll) {
                runReindexAll("question".equalsIgnoreCase(a.embedMode));
            } else if (a.reindex) {
                runReindex(a.manifestPath, "question".equalsIgnoreCase(a.embedMode));
            } else if (a.genDataset) {
                runGenDataset(a.manifestPath, a.datasetPath, a.sampleCount, a.paraphrase, a.qa, a.seedOnlyLabel);
            } else {
                runExecute(a.datasetPath, a.outDir, a.note, a.skipRerank, a.manifestPath, a.fusion);
            }
        } catch (Exception e) {
            log.error("[Eval] 执行失败: {}", e.getMessage(), e);
            code = 1;
        }
        // CLI 子命令执行完即退出，不保持 Web 服务运行
        System.exit(code);
    }

    // ============================================================
    // prepare 模式：解析 MD 题库 → 写入 Milvus/BM25 → 导出 manifest
    // ============================================================

    private void runPrepare(String questionsDir, String manifestPath) throws IOException {
        // 1. 扫描 MD 文件（questionsDir/*/*.md）
        List<Path> mdFiles = scanMarkdownFiles(questionsDir);
        if (mdFiles.isEmpty()) {
            throw new IllegalStateException("[Prepare] 未找到 MD 题库文件，请确认 " + questionsDir + " 目录结构正确（<topic>_interview/<name>.md）");
        }
        System.out.printf("[Prepare] 找到 %d 个 MD 题库文件%n", mdFiles.size());

        // 2. 清除旧的 eval_user 数据
        System.out.println("[Prepare] 清除 eval_user 旧数据...");
        try {
            milvusStore.deleteByUserID(EVAL_USER_ID);
        } catch (Exception e) {
            log.warn("[Prepare] 清除旧数据失败（可能无旧数据）: {}", e.getMessage());
        }

        // 3. 逐文件解析 + 写入
        List<ManifestEntry> allEntries = new ArrayList<>();
        Map<String, Integer> topicCounter = new LinkedHashMap<>();

        for (Path mdFile : mdFiles) {
            String baseName = mdFile.getFileName().toString();
            String dirName = mdFile.getParent().getFileName().toString();
            String topicPrefix = dirName.endsWith("_interview")
                    ? dirName.substring(0, dirName.length() - "_interview".length())
                    : dirName;

            System.out.printf("%n[Prepare] 解析: %s%n", mdFile);

            String rawText;
            try {
                rawText = documentLoader.loadFile(mdFile.toString());
            } catch (Exception e) {
                log.warn("[Prepare] 读取 {} 失败: {}，跳过", mdFile, e.getMessage());
                continue;
            }
            System.out.printf("[Prepare] 文件长度: %d 字符%n", rawText.length());

            System.out.println("[Prepare] LLM 解析中...");
            QuestionParser.ParseResult result = questionParser.parseQuestionBank(rawText);
            System.out.printf("[Prepare] 解析完成: 识别 %d 道，通过 %d 道，失败 %d 道%n",
                    result.getTotal(), result.getSuccess(), result.getFailed());

            if (result.getSuccess() == 0 || result.getQuestions().isEmpty()) {
                continue;
            }

            List<MilvusStore.ParsedQuestionInput> milvusQuestions = new ArrayList<>();
            for (QuestionParser.ParsedQuestion q : result.getQuestions()) {
                int n = topicCounter.merge(topicPrefix, 1, Integer::sum);
                String stableID = String.format("eval_%s_%03d", topicPrefix, n);

                milvusQuestions.add(MilvusStore.ParsedQuestionInput.builder()
                        .id(stableID)
                        .content(q.getContent())
                        .reference(q.getReference())
                        .type(q.getType())
                        .difficulty(q.getDifficulty())
                        .skills(q.getSkills())
                        .build());

                String preview = q.getContent();
                if (preview != null && preview.length() > 80) {
                    preview = preview.substring(0, 80) + "...";
                }
                allEntries.add(ManifestEntry.builder()
                        .id(stableID)
                        .contentPreview(preview)
                        .content(q.getContent())
                        .reference(q.getReference())
                        .topic(topicPrefix)
                        .difficulty(q.getDifficulty())
                        .type(q.getType())
                        .skills(q.getSkills())
                        .sourceFile(baseName)
                        .build());
            }

            try {
                milvusStore.loadParsedQuestions(EVAL_USER_ID, baseName, milvusQuestions, embedQuestionOnly);
                System.out.printf("[Prepare] ✓ %s: %d 道题写入 Milvus%n", baseName, milvusQuestions.size());
            } catch (Exception e) {
                log.warn("[Prepare] 写入 Milvus 失败 ({}): {}", mdFile, e.getMessage());
            }
        }

        if (allEntries.isEmpty()) {
            throw new IllegalStateException("[Prepare] 没有成功解析任何题目，请检查 MD 文件和 LLM 配置");
        }

        // 4. 导出 manifest.json
        writeJson(Path.of(manifestPath), allEntries);

        System.out.printf("%n======== Prepare 完成 ========%n");
        System.out.printf("题目总数:   %d%n", allEntries.size());
        topicCounter.forEach((topic, count) -> System.out.printf("  %s: %d 道%n", topic, count));
        System.out.printf("Manifest:   %s%n", manifestPath);
        System.out.printf("%n下一步：基于 manifest 中的 ID 标注评估数据集，或运行 eval --gen-dataset 自动生成%n");
    }

    // ============================================================
    // reindex 模式：不重新解析题库，只用 manifest 重建向量（换向量化文本 / 换 embedding 模型）
    // ============================================================

    private void runReindex(String manifestPath, boolean questionOnly) throws IOException {
        List<ManifestEntry> entries = readManifest(manifestPath);
        if (entries.isEmpty()) {
            throw new IllegalStateException("[Reindex] manifest 为空，请先运行 eval --prepare");
        }

        System.out.printf("[Reindex] 共 %d 题，向量化文本=%s%n",
                entries.size(), questionOnly ? "仅题干" : "题干+参考答案");

        try {
            milvusStore.deleteByUserID(EVAL_USER_ID);
            System.out.printf("[Reindex] 已清除 %s 旧向量%n", EVAL_USER_ID);
        } catch (Exception e) {
            log.warn("[Reindex] 清除旧向量失败（可能本来就没有）: {}", e.getMessage());
        }

        Map<String, List<MilvusStore.ParsedQuestionInput>> byFile = new LinkedHashMap<>();
        for (ManifestEntry e : entries) {
            String file = e.getSourceFile() == null ? "unknown.md" : e.getSourceFile();
            byFile.computeIfAbsent(file, k -> new ArrayList<>()).add(
                    MilvusStore.ParsedQuestionInput.builder()
                            .id(e.getId())
                            .content(e.getContent())
                            .reference(e.getReference())
                            .type(e.getType())
                            .difficulty(e.getDifficulty())
                            .skills(e.getSkills())
                            .build());
        }

        int total = 0;
        for (Map.Entry<String, List<MilvusStore.ParsedQuestionInput>> entry : byFile.entrySet()) {
            milvusStore.loadParsedQuestions(EVAL_USER_ID, entry.getKey(), entry.getValue(), questionOnly);
            total += entry.getValue().size();
            System.out.printf("[Reindex] %s: %d 条%n", entry.getKey(), entry.getValue().size());
        }
        System.out.printf("%n======== Reindex 完成：%d 题 ========%n", total);
        System.out.println("下一步：eval --dataset data/eval/dataset_v2.json --note <本轮标记>");
    }

    private void runReindexUser(String userID, boolean questionOnly) {
        int n = milvusStore.reindexUser(userID, questionOnly);
        System.out.printf("[Reindex] 用户 %s：重建 %d 条（向量化文本=%s）%n",
                userID, n, questionOnly ? "仅题干" : "题干+参考答案");
        if (n == 0) {
            System.out.println("[Reindex] 该用户没有已上传的题库，无需处理");
        }
    }

    /** 遍历题库中出现过的所有用户，逐个重建向量（换默认向量化文本后清理历史数据用）。 */
    private void runReindexAll(boolean questionOnly) {
        Set<String> users = milvusStore.distinctUserIds();
        System.out.printf("[Reindex] 共发现 %d 个有题库的用户，向量化文本=%s%n",
                users.size(), questionOnly ? "仅题干" : "题干+参考答案");
        int total = 0;
        int empty = 0;
        for (String user : users) {
            int n = milvusStore.reindexUser(user, questionOnly);
            total += n;
            if (n == 0) {
                empty++;
            }
            System.out.printf("[Reindex] %s: %d 条%n", user, n);
        }
        System.out.printf("%n======== Reindex 完成：%d 个用户 / %d 条题目（空用户 %d 个） ========%n",
                users.size(), total, empty);
    }

    // ============================================================
    // gen-dataset 模式：基于 manifest 自动生成评估数据集
    // ============================================================

    private void runGenDataset(String manifestPath, String datasetPath, int targetCount,
                               boolean paraphrase, boolean qa, boolean seedOnlyLabel) throws IOException {
        List<ManifestEntry> entries = readManifest(manifestPath);
        if (entries.isEmpty()) {
            throw new IllegalStateException("[GenDataset] manifest 为空，请先运行 eval --prepare");
        }

        qaFallbacks = 0;
        if (paraphrase) {
            System.out.println("[GenDataset] 已开启 --paraphrase：用 LLM 把题干改写成口语化提问"
                    + "（更接近真实用户提问，但每条会多一次模型调用）");
            if (qa) {
                System.out.println("[GenDataset] 改写质检已开启：改完再让模型判定是否偏离原题，偏离则回退题干");
            }
        }
        System.out.printf("[GenDataset] 标注口径：%s%n", seedOnlyLabel
                ? "仅种子题（新口径，Recall 不再受同技能噪声影响）"
                : "种子题 + 同技能相关题（旧口径，与 v1-v3 一致）");

        // 按 topic 分组
        Map<String, List<ManifestEntry>> topicGroups = new HashMap<>();
        for (ManifestEntry e : entries) {
            topicGroups.computeIfAbsent(e.getTopic(), k -> new ArrayList<>()).add(e);
        }
        List<String> topics = new ArrayList<>(topicGroups.keySet());
        Collections.sort(topics);

        int perTopic = Math.max(targetCount / Math.max(topics.size(), 1), 3);

        List<EvalSample> samples = new ArrayList<>();
        int sampleIdx = 0;

        for (String topic : topics) {
            List<ManifestEntry> group = topicGroups.get(topic);
            String displayName = topicDisplayName(topic);

            int step = Math.max(group.size() / perTopic, 1);
            int count = 0;
            for (int i = 0; i < group.size() && count < perTopic; i += step) {
                ManifestEntry entry = group.get(i);
                sampleIdx++;

                if (paraphrase && sampleIdx % 10 == 1) {
                    System.out.printf("[GenDataset] 改写进度 %d/%d%n", sampleIdx, targetCount);
                }

                String difficulty = (entry.getDifficulty() == null || entry.getDifficulty().isEmpty())
                        ? "medium" : entry.getDifficulty();

                String query;
                boolean fellBack = false;
                if (paraphrase) {
                    ParaphraseResult pr = paraphraseQuery(entry, qa);
                    query = pr.query();
                    fellBack = pr.fallback();
                } else {
                    query = generateQueryFromEntry(entry);
                }

                String note = (paraphrase
                        ? (fellBack ? "质检回退题干" : "LLM 改写")
                        : "自动生成") + (seedOnlyLabel ? "，标注:种子" : "") + "，种子题: " + entry.getId();

                samples.add(EvalSample.builder()
                        .id(String.format("eval_%03d", sampleIdx))
                        .query(query)
                        .relevantDocIds(seedOnlyLabel
                                ? new ArrayList<>(List.of(entry.getId()))
                                : findRelatedEntries(entry, group))
                        .topic(displayName)
                        .difficulty(difficulty)
                        .note(note)
                        .build());
                count++;
            }
        }

        writeJson(Path.of(datasetPath), samples);

        System.out.printf("%n======== 评估数据集生成完成 ========%n");
        System.out.printf("样本总数:   %d%n", samples.size());
        for (String t : topics) {
            String displayName = topicDisplayName(t);
            long c = samples.stream().filter(s -> displayName.equals(s.getTopic())).count();
            System.out.printf("  %s: %d 条%n", displayName, c);
        }
        if (paraphrase) {
            System.out.printf("质检回退:   %d 条（判定改写偏离，已退回题干）%n", qaFallbacks);
        }
        System.out.printf("输出路径:   %s%n", datasetPath);
        System.out.printf("%n下一步：运行 eval --note baseline 执行评估%n");
    }

    // ============================================================
    // eval 默认模式：加载数据集 → 检索 → 计算指标 → 输出报告
    // ============================================================

    private void runExecute(String datasetPath, String outDir, String note,
                            boolean skipRerank, String manifestPath, String fusion) throws IOException {
        // 1. 加载评估数据集
        List<EvalSample> samples = MAPPER.readValue(
                Files.readString(Path.of(datasetPath), StandardCharsets.UTF_8),
                new TypeReference<>() {
                });
        System.out.printf("[Eval] 数据集加载完成: %s (样本数: %d)%n", datasetPath, samples.size());

        // 2. 从 manifest 加载 BM25 索引（不依赖本地 JSON 题库文件）
        loadBm25FromManifest(manifestPath);
        System.out.printf("[Eval] BM25 索引就绪 (userID=%s)%n", EVAL_USER_ID);

        retrievalEvaluator.setFusion(parseFusion(fusion));
        System.out.printf("[Eval] 双路召回合并方式: %s%n", retrievalEvaluator.getFusion());

        String rerankerType = skipRerank ? "none" : retrievalEvaluator.activeRerankerType();
        if (skipRerank) {
            System.out.println("[Eval] 已跳过 Reranker");
        }

        // 3. 构造 RAGConfig 快照
        RagConfigSnapshot ragCfg = RagConfigSnapshot.builder()
                .embeddingModel(embeddingModel)
                .vectorDim(MilvusStore.VECTOR_DIMENSION)
                .vectorTopK(RetrievalEvaluator.RETRIEVE_TOP_K)
                .bm25TopK(20)
                .bm25K1(1.5)
                .bm25B(0.75)
                .rerankerType(rerankerType)
                .rerankTopN(RetrievalEvaluator.RETRIEVE_TOP_K)
                .note(note)
                .build();

        // 4. 跑评估
        System.out.println("[Eval] 开始评估...");
        EvalReport report = retrievalEvaluator.runEvaluation(samples, EVAL_USER_ID, ragCfg, !skipRerank);
        report.setDatasetPath(datasetPath);
        // 版本号取数据集文件名，避免报告里永远写着 v1
        String datasetFile = Path.of(datasetPath).getFileName().toString();
        report.setDatasetVersion(datasetFile.endsWith(".json")
                ? datasetFile.substring(0, datasetFile.length() - ".json".length())
                : datasetFile);

        // 5. 输出报告（JSON + Markdown）
        Path outDirPath = Path.of(outDir);
        Files.createDirectories(outDirPath);
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        Path jsonPath = outDirPath.resolve("eval_report_" + timestamp + ".json");
        Path mdPath = outDirPath.resolve("eval_report_" + timestamp + ".md");

        EvalReportRenderer.saveReportJson(report, jsonPath);
        EvalReportRenderer.saveReportMarkdown(report, mdPath);

        System.out.println();
        System.out.println("======== 评估完成 ========");
        System.out.printf("样本数:     %d%n", report.getSampleCount());
        System.out.printf("耗时:       %s%n", report.getDuration());
        System.out.printf("Recall@10:  %.4f%n", report.getOverall().getRecallAt10());
        System.out.printf("Recall@20:  %.4f%n", report.getOverall().getRecallAt20());
        System.out.printf("MRR:        %.4f%n", report.getOverall().getMrr());
        System.out.println();
        System.out.printf("JSON 报告:     %s%n", jsonPath);
        System.out.printf("Markdown 报告: %s%n", mdPath);
    }

    // ============================================================
    // 辅助：数据集自动生成（与 Go 一致）
    // ============================================================

    /** 从 manifest 条目生成 SearchQuery 风格的查询（关键词组合，不是完整问句）。 */
    static String generateQueryFromEntry(ManifestEntry entry) {
        String content = entry.getContent() == null ? "" : entry.getContent();

        String[] prefixes = {
                "请详细描述", "请详细解释", "请详细说明",
                "请描述一下", "请解释一下", "请说明一下",
                "请描述", "请解释", "请说明", "请简述", "请列举",
                "详细描述", "详细解释", "详细说明",
                "简述", "描述", "解释", "说明",
        };
        for (String p : prefixes) {
            if (content.startsWith(p)) {
                content = content.substring(p.length());
                break;
            }
        }

        // 标点替换为空格
        StringBuilder sb = new StringBuilder(content.length());
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            switch (c) {
                case '？', '?', '。', '！', '!', '（', '）', '(', ')', '、', '，', ',', '；', ';', '：', ':', '\n', '\r' ->
                        sb.append(' ');
                default -> sb.append(c);
            }
        }

        // 合并多余空格
        content = Arrays.stream(sb.toString().trim().split("\\s+"))
                .filter(s -> !s.isEmpty())
                .collect(Collectors.joining(" "));

        // 截断到合理长度（35 个字符）
        if (content.length() > 35) {
            content = content.substring(0, 35);
        }
        return content.trim();
    }

    /**
     * 用 LLM 把题干改写成候选人真实会问的口语化问题。
     *
     * <p>直接拿题干当 query 会让评估偏乐观：向量检索几乎总能把原题排到第一，MRR 恒为 1，
     * 指标没有区分度。改写成「用户视角的提问」后再评估，才能反映真实检索难度。
     * 改写失败时退回题干，保证流水线不中断。
     */
    private record ParaphraseResult(String query, boolean fallback) {
    }

    /** 本轮质检回退次数（仅用于汇总输出）。 */
    private int qaFallbacks = 0;

    private ParaphraseResult paraphraseQuery(ManifestEntry entry, boolean qa) {
        String fallback = generateQueryFromEntry(entry);
        String content = entry.getContent() == null ? "" : entry.getContent();
        if (content.length() > 300) {
            content = content.substring(0, 300);
        }
        String prompt = """
                你是正在准备面试的候选人。把下面这道面试题改写成一个你在真实面试中会脱口而出的提问。
                要求：
                1. 保留关键技术名词（框架、组件、参数名），不要替换成同义词；
                2. 口语化，不要出现「请解释」「请说明」「请描述」这类书面语；
                3. 不超过 25 个字；
                4. 不要引入题目中没有出现的框架、产品、组件名称，也不要改变问题所属的技术领域；
                5. 只输出问题本身，不要引号、不要编号、不要解释。

                题目：%s""".formatted(content);
        try {
            String rewritten = chatModel.call(prompt);
            if (rewritten == null) {
                return new ParaphraseResult(fallback, true);
            }
            rewritten = rewritten.replaceAll("[\\r\\n]+", " ")
                    .replaceAll("^[\"'“”「」]+|[\"'“”「」]+$", "")
                    .trim();
            if (rewritten.isEmpty()) {
                return new ParaphraseResult(fallback, true);
            }
            if (rewritten.length() > 40) {
                rewritten = rewritten.substring(0, 40);
            }
            if (qa && !faithfulToOriginal(content, rewritten)) {
                qaFallbacks++;
                log.warn("[GenDataset] 质检判定改写偏离，回退题干：改写=\"{}\" → 回退=\"{}\"", rewritten, fallback);
                return new ParaphraseResult(fallback, true);
            }
            return new ParaphraseResult(rewritten, false);
        } catch (Exception e) {
            log.warn("[GenDataset] 改写失败，使用题干代替: {}", e.getMessage());
            return new ParaphraseResult(fallback, true);
        }
    }

    /**
     * 改写质检：让模型判断「改写提问」是否仍在问同一件事。
     *
     * <p>只靠 prompt 约束不够——实测出现过「你对 Kafka 有什么了解」被改成「Kafka 的框架和组件」，
     * 技术名词没变但问的范围变了，检索自然打偏。这里用一次独立判定兜底，判为 DRIFT 就回退题干。
     * 判定调用失败时保留改写（避免整批退化成题干）。
     */
    private boolean faithfulToOriginal(String original, String rewritten) {
        String prompt = """
                你是数据质检员。判断「改写提问」与「原题」是否在问同一件事。
                判为 DRIFT 的情况：
                1. 新增了原题没有的限定范围（如「框架」「组件」「底层」「实现原理」）；
                2. 换了技术领域或对象；
                3. 把「是什么 / 为什么」改成了「怎么做 / 如何实现」。
                不算 DRIFT：同一对象、同一主题，只是把「了解 / 知道」换成「用过 / 接触过」，或换了口语说法。
                只输出一个词：SAME 或 DRIFT。

                原题：%s
                改写提问：%s""".formatted(original, rewritten);
        try {
            String verdict = chatModel.call(prompt);
            boolean drift = isDriftVerdict(verdict);
            if (drift) {
                log.info("[GenDataset] 质检 DRIFT | 原题=\"{}\" | 改写=\"{}\"", original, rewritten);
            }
            return !drift;
        } catch (Exception e) {
            log.warn("[GenDataset] 质检调用失败，保留改写: {}", e.getMessage());
            return true;
        }
    }

    /**
     * 解析质检模型输出：只有明确包含 DRIFT 才判为漂移。
     * 输出为空或含糊时按 SAME 处理——回退题干会让样本变简单，宁可放宽也不要把好样本换掉。
     */
    static boolean isDriftVerdict(String verdict) {
        return verdict != null && verdict.toUpperCase(Locale.ROOT).contains("DRIFT");
    }

    /** 旧口径：种子题 + 同 topic 中 skill 重叠 ≥2 的题目（最多 2 个）。 */
    static List<String> findRelatedEntries(ManifestEntry seed, List<ManifestEntry> group) {
        List<String> result = new ArrayList<>();
        result.add(seed.getId());

        if (seed.getSkills() == null || seed.getSkills().size() < 2) {
            return result;
        }

        Set<String> seedSkills = seed.getSkills().stream()
                .map(s -> s.trim().toLowerCase())
                .collect(Collectors.toSet());

        record Candidate(String id, int overlap) {
        }
        List<Candidate> candidates = new ArrayList<>();
        for (ManifestEntry e : group) {
            if (e.getId().equals(seed.getId()) || e.getSkills() == null) {
                continue;
            }
            int overlap = 0;
            for (String s : e.getSkills()) {
                if (seedSkills.contains(s.trim().toLowerCase())) {
                    overlap++;
                }
            }
            if (overlap >= 2) {
                candidates.add(new Candidate(e.getId(), overlap));
            }
        }
        candidates.sort((a, b) -> Integer.compare(b.overlap(), a.overlap()));
        for (int i = 0; i < Math.min(2, candidates.size()); i++) {
            result.add(candidates.get(i).id());
        }
        return result;
    }

    /** 将 manifest 中的 topic 前缀转为可读名称。 */
    static String topicDisplayName(String topic) {
        return switch (topic) {
            case "go" -> "Go";
            case "mysql" -> "MySQL";
            case "redis" -> "Redis";
            case "distributed" -> "分布式系统";
            case "mq" -> "消息队列";
            default -> topic;
        };
    }

    // ============================================================
    // 辅助：manifest / BM25 / 文件
    // ============================================================

    /** 从 manifest.json 加载题目到 BM25 索引（content + reference，和 Milvus 写入格式一致）。 */
    private void loadBm25FromManifest(String manifestPath) {
        List<ManifestEntry> entries;
        try {
            entries = readManifest(manifestPath);
        } catch (IOException e) {
            log.warn("[BM25] 读取 manifest 失败: {}，请先运行 eval --prepare 生成 manifest.json", e.getMessage());
            return;
        }
        if (entries.isEmpty()) {
            log.warn("[BM25] manifest 为空，BM25 检索将不可用");
            return;
        }
        List<RagDocument> docs = entries.stream().map(e -> {
            String content = e.getContent();
            if (e.getReference() != null && !e.getReference().isEmpty()) {
                content = content + "\n参考答案：" + e.getReference();
            }
            return RagDocument.builder().id(e.getId()).content(content).build();
        }).collect(Collectors.toList());

        bm25Manager.replaceDocuments(EVAL_USER_ID, docs);
        log.info("[BM25] 从 manifest 加载完成: {} 篇文档 (userID={})", docs.size(), EVAL_USER_ID);
    }

    private List<ManifestEntry> readManifest(String manifestPath) throws IOException {
        String data = Files.readString(Path.of(manifestPath), StandardCharsets.UTF_8);
        return MAPPER.readValue(data, new TypeReference<>() {
        });
    }

    private static List<Path> scanMarkdownFiles(String questionsDir) throws IOException {
        Path root = Path.of(questionsDir);
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(root, 2)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .sorted()
                    .collect(Collectors.toList());
        }
    }

    private static void writeJson(Path path, Object value) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.writeString(path, MAPPER.writeValueAsString(value), StandardCharsets.UTF_8);
    }

    // ============================================================
    // 辅助：参数解析
    // ============================================================

    private static class Args {
        boolean prepare = false;
        boolean genDataset = false;
        boolean skipRerank = false;
        boolean reindex = false;
        boolean reindexAll = false;
        String reindexUser = null;
        boolean paraphrase = false;
        boolean qa = true;
        boolean seedOnlyLabel = false;
        String embedMode = "full";
        String datasetPath = "data/eval/dataset_v1.json";
        String outDir = "data/eval/reports";
        String note = "";
        String questionsDir = "data/questions";
        String manifestPath = "data/eval/manifest.json";
        int sampleCount = 50;
        String fusion = "union";
    }

    private static Args parseArgs(String[] args) {
        Args a = new Args();
        for (int i = 0; i < args.length; i++) {
            String key = args[i].replaceFirst("^--?", "");
            switch (key) {
                case "prepare" -> a.prepare = true;
                case "gen-dataset" -> a.genDataset = true;
                case "reindex" -> a.reindex = true;
                case "reindex-user" -> a.reindexUser = next(args, ++i);
                case "reindex-all-users" -> a.reindexAll = true;
                case "embed" -> a.embedMode = next(args, ++i);
                case "skip-rerank" -> a.skipRerank = true;
                case "paraphrase" -> a.paraphrase = true;
                case "no-qa" -> a.qa = false;
                case "label" -> a.seedOnlyLabel = "seed-only".equalsIgnoreCase(next(args, ++i));
                case "dataset" -> a.datasetPath = next(args, ++i);
                case "out" -> a.outDir = next(args, ++i);
                case "note" -> a.note = next(args, ++i);
                case "questions" -> a.questionsDir = next(args, ++i);
                case "manifest" -> a.manifestPath = next(args, ++i);
                case "sample-count" -> a.sampleCount = Integer.parseInt(next(args, ++i));
                case "fusion" -> a.fusion = next(args, ++i);
                default -> log.warn("[Eval] 忽略未知参数: {}", args[i]);
            }
        }
        return a;
    }

    private static String next(String[] args, int i) {
        if (i >= args.length) {
            throw new IllegalArgumentException("参数缺少值");
        }
        return args[i];
    }

    /** --fusion rrf | union（默认 union，与线上检索保持一致）。 */
    private static RetrievalEvaluator.Fusion parseFusion(String value) {
        return "rrf".equalsIgnoreCase(value)
                ? RetrievalEvaluator.Fusion.RRF
                : RetrievalEvaluator.Fusion.UNION;
    }
}
