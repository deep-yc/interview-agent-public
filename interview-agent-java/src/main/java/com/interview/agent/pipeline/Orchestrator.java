package com.interview.agent.pipeline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.interview.agent.agent.*;
import com.interview.agent.memory.*;
import com.interview.agent.model.*;
import com.interview.agent.rag.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 面试流程编排器：把 6 个阶段按固定顺序串起来。
 *
 * <pre>
 *   jd_analysis → resume_match → question_plan → interview
 *                                                    │
 *                              (用户未作答即终止) ────┴── 结束（不生成报告）
 *                                                    │
 *                              weak_review → evaluation → review_plan → 结束
 * </pre>
 *
 * <p>实现上是显式顺序调用，不是 StateGraph。原因：当前版本没有跨节点状态持久化、断点续跑和
 * 动态路由的需求，图编排除了引入「state 必须可序列化」的约束外没有收益，反而让阻塞式的人机
 * 交互（等待作答）与框架的异步节点调度互相干扰。顺序流水线的执行语义与原来的图完全一致，
 * 每个阶段仍是独立方法，便于单测和替换。
 */
@Slf4j
@Component
public class Orchestrator {

    private final JDAnalyzer jdAnalyzer;
    private final ResumeMatcher resumeMatcher;
    private final QuestionPlanner questionPlanner;
    private final Interviewer interviewer;
    private final Evaluator evaluator;
    private final ReviewPlanner reviewPlanner;
    private final ShortTermMemory shortTermMem;
    private final LongTermMemory longTermMem;
    private final MilvusStore milvusStore;
    private final BM25Manager bm25Manager;
    private final Reranker reranker;
    private final MySQLStore mysqlStore;
    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    public Orchestrator(JDAnalyzer jdAnalyzer, ResumeMatcher resumeMatcher,
                        QuestionPlanner questionPlanner, Interviewer interviewer,
                        Evaluator evaluator, ReviewPlanner reviewPlanner,
                        ShortTermMemory shortTermMem, LongTermMemory longTermMem,
                        MilvusStore milvusStore, BM25Manager bm25Manager,
                        Reranker reranker, MySQLStore mysqlStore) {
        this.jdAnalyzer = jdAnalyzer;
        this.resumeMatcher = resumeMatcher;
        this.questionPlanner = questionPlanner;
        this.interviewer = interviewer;
        this.evaluator = evaluator;
        this.reviewPlanner = reviewPlanner;
        this.shortTermMem = shortTermMem;
        this.longTermMem = longTermMem;
        this.milvusStore = milvusStore;
        this.bm25Manager = bm25Manager;
        this.reranker = reranker;
        this.mysqlStore = mysqlStore;
    }

    /**
     * 执行完整面试流程：按阶段顺序调用，终止分支直接跳过报告环节。
     */
    public Session runInterview(String jdText, String resumeText, String userID,
                                InterviewCallbacks cb) throws Exception {
        Ctx c = new Ctx(jdText, resumeText, userID, cb);

        log.info("[Orchestrator] 面试流程开始");
        jdAnalysis(c);
        resumeMatch(c);
        questionPlan(c);
        interview(c);

        if ("continue".equals(afterInterview(c))) {
            weakReview(c);
            evaluation(c);
            reviewPlan(c);
        }
        log.info("[Orchestrator] 面试流程结束，状态={}", c.session != null ? c.session.getStatus() : "unknown");

        return c.session;
    }

    // ============================================================
    // 各阶段节点（读写 Ctx，调回调推送前端）
    // ============================================================

    /** 阶段 1：JD 分析 */
    private void jdAnalysis(Ctx c) {
        c.session = new Session();
        c.session.setId(UUID.randomUUID().toString());
        c.session.setUserId(c.userID);
        c.session.setStatus(Session.STATUS_INIT);
        c.session.setCreatedAt(LocalDateTime.now());

        c.cb.onStageChange("jd_analysis", "正在分析岗位 JD...");

        c.jdAnalysis = jdAnalyzer.analyze(c.jdText);
        c.session.setJdAnalysis(c.jdAnalysis);
        c.session.setStatus(Session.STATUS_JD_ANALYZED);

        c.cb.onStageChange("jd_analysis_done",
                String.format("JD 分析完成：%s - %s", c.jdAnalysis.getPosition(), c.jdAnalysis.getExperienceLevel()));
    }

    /** 阶段 2：简历匹配 */
    private void resumeMatch(Ctx c) {
        c.cb.onStageChange("resume_match", "正在分析简历匹配度...");

        c.resume = new Resume();
        c.resume.setRawText(c.resumeText);

        c.matchResult = resumeMatcher.match(c.jdAnalysis, c.resume);
        c.session.setMatchResult(c.matchResult);
        c.session.setStatus(Session.STATUS_RESUME_MATCHED);

        c.cb.onStageChange("resume_match_done",
                String.format("简历匹配完成，综合匹配度：%.0f%%", c.matchResult.getOverallScore()));
    }

    /** 阶段 2.5 + 3：读取历史薄弱点 + 出题规划（Phase1 方向 + Phase2 检索/组装） */
    private void questionPlan(Ctx c) {
        String userID = c.userID;

        // ===== 阶段 2.5：读取历史薄弱点 =====
        String weakPointsContext = "";
        List<UserProfile.WeakPoint> weakPoints = longTermMem.getWeakPoints(userID);
        if (weakPoints != null && !weakPoints.isEmpty()) {
            List<String> jdSkills = collectJDSkills(c.jdAnalysis);
            List<String> wpLines = new ArrayList<>();
            for (UserProfile.WeakPoint wp : weakPoints) {
                if (isWeakPointRelevant(wp.getTopic(), jdSkills)) {
                    wpLines.add(String.format("- %s：历史得分 %.0f，被考察 %d 次，答错 %d 次",
                            wp.getTopic(), wp.getScore(), wp.getHitCount(), wp.getWrongCount()));
                }
            }
            if (!wpLines.isEmpty()) {
                weakPointsContext = String.join("\n", wpLines);
                c.cb.onStageChange("memory_loaded",
                        String.format("已加载 %d 个与当前 JD 相关的历史薄弱点，将针对性出题", wpLines.size()));
            }
        }

        // ===== 阶段 3 Phase 1：规划出题方向 =====
        c.cb.onStageChange("question_plan", "正在规划出题方向...");

        // Phase 1 按题型并行（basic 15 / experience 12 / design 4 三路并发）：
        // 单次让模型产出 31 个方向约 62 秒，是「开始面试→第一题」的最大单点。
        List<QuestionDirection> allDirections = questionPlanner.planDirectionsParallel(
                c.jdAnalysis, c.matchResult, weakPointsContext, planningPool, PHASE1_TIMEOUT_SECONDS);
        log.info("[Plan] Phase 1 完成，规划了 {} 个出题方向", allDirections.size());

        // ===== 阶段 3 Phase 2：按方向检索题库 + 组装题目 =====
        boolean hasRAG = milvusStore != null || bm25Manager != null;
        List<PlannedQuestion> matchedQuestions = new ArrayList<>();
        List<QuestionDirection> unmatchedDirs = new ArrayList<>();
        int matchedCount = 0;

        if (hasRAG) {
            c.cb.onStageChange("rag_retrieval", "正在按出题方向从知识库检索匹配题目...");
            long ragStart = System.currentTimeMillis();

            // 只有 basic 方向需要检索；experience/design 直接交给 LLM
            List<QuestionDirection> directions = allDirections;
            List<Integer> basicIdx = new ArrayList<>();
            for (int i = 0; i < directions.size(); i++) {
                if ("basic".equals(directions.get(i).getType())) {
                    basicIdx.add(i);
                } else {
                    unmatchedDirs.add(directions.get(i));
                }
            }

            // 串行检索时每个方向要一次 embedding + 向量检索 + BM25 + 重排，15 个方向约 70 秒。
            // 这些调用之间没有依赖，放到固定线程池里并发，实测能压到 15 秒左右。
            List<Callable<PlannedQuestion>> tasks = new ArrayList<>(basicIdx.size());
            for (int k = 0; k < basicIdx.size(); k++) {
                final int dirIndex = basicIdx.get(k);
                tasks.add(() -> retrieveOneQuestion(userID, directions.get(dirIndex), dirIndex));
            }

            List<PlannedQuestion> basicMatches = new ArrayList<>();
            try {
                List<Future<PlannedQuestion>> futures =
                        planningPool.invokeAll(tasks, RAG_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                for (int k = 0; k < futures.size(); k++) {
                    QuestionDirection dir = directions.get(basicIdx.get(k));
                    Future<PlannedQuestion> f = futures.get(k);
                    PlannedQuestion pq = null;
                    if (!f.isCancelled()) {
                        try {
                            pq = f.get();
                        } catch (Exception e) {
                            log.warn("[RAG] 方向 {} 检索异常: {}", basicIdx.get(k) + 1, e.getMessage());
                        }
                    }
                    if (pq != null) {
                        basicMatches.add(pq);
                        matchedCount++;
                    } else {
                        unmatchedDirs.add(dir);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("[RAG] 并行检索被中断，未完成的方向交给 LLM 出题");
                for (int k = 0; k < basicIdx.size(); k++) {
                    QuestionDirection dir = directions.get(basicIdx.get(k));
                    if (unmatchedDirs.stream().noneMatch(d -> d == dir)) {
                        unmatchedDirs.add(dir);
                    }
                }
            }
            matchedQuestions.addAll(basicMatches);

            log.info("[RAG] 并行检索完成：{} 个方向 / {} 命中，耗时 {} ms",
                    basicIdx.size(), matchedCount, System.currentTimeMillis() - ragStart);

            c.cb.onStageChange("rag_retrieval_done",
                    String.format("题库检索完成，%d 道用原题，%d 道由 LLM 出题", matchedCount, unmatchedDirs.size()));
        } else {
            unmatchedDirs.addAll(allDirections);
        }

        // ===== 懒启动：只同步组装「够问前几题」的首批，其余交给后台并行生成 =====
        // 为什么：已测到第一题 92.7 秒，其中 Phase 2（组装全部 31 道题）占 34 秒。
        // 但面试前 8 题只需 basic，完全没必要等 experience/design 也生成完。
        // 现在只同步生成 MIN_READY_QUESTIONS 道 basic，用户开始答题时其余方向在后台继续跑。
        List<QuestionDirection> basicUnmatched = unmatchedDirs.stream()
                .filter(d -> "basic".equals(d.getType()))
                .collect(Collectors.toList());
        List<QuestionDirection> advancedDirs = unmatchedDirs.stream()
                .filter(d -> !"basic".equals(d.getType()))
                .collect(Collectors.toList());

        List<PlannedQuestion> ready = new ArrayList<>(matchedQuestions);
        int needFirst = Math.max(0, MIN_READY_QUESTIONS - ready.size());
        List<QuestionDirection> firstBatchDirs = basicUnmatched.stream().limit(needFirst).toList();
        if (!firstBatchDirs.isEmpty()) {
            c.cb.onStageChange("question_assemble",
                    String.format("正在生成首批 %d 道面试题...", firstBatchDirs.size()));
            long t0 = System.currentTimeMillis();
            ready.addAll(questionPlanner.assembleQuestionsBatched(
                    c.jdAnalysis, c.matchResult, firstBatchDirs,
                    Collections.nCopies(firstBatchDirs.size(), ""),
                    firstBatchDirs.size(), planningPool, ASSEMBLE_TIMEOUT_SECONDS));
            log.info("[Plan] 首批 {} 道题组装耗时 {} ms",
                    firstBatchDirs.size(), System.currentTimeMillis() - t0);
        }

        // 剩余方向 = 首批没覆盖的 basic + 全部 experience/design
        List<QuestionDirection> restDirs = new ArrayList<>(
                basicUnmatched.subList(Math.min(firstBatchDirs.size(), basicUnmatched.size()), basicUnmatched.size()));
        restDirs.addAll(advancedDirs);
        if (!restDirs.isEmpty()) {
            List<String> restDocs = Collections.nCopies(restDirs.size(), "");
            c.restFuture = CompletableFuture.supplyAsync(() -> questionPlanner.assembleQuestionsBatched(
                    c.jdAnalysis, c.matchResult, restDirs, restDocs,
                    ASSEMBLE_BATCH_SIZE, planningPool, ASSEMBLE_TIMEOUT_SECONDS), planningPool);
            log.info("[Plan] 其余 {} 个方向已转入后台组装（面试可立即开始）", restDirs.size());
        }

        // 首批题目先编号；后台题目在补充时再编号
        for (int i = 0; i < ready.size(); i++) {
            ready.get(i).setId("q" + (i + 1));
        }

        int basicCount = 0, expCount = 0, designCount = 0;
        for (PlannedQuestion q : ready) {
            switch (q.getType() != null ? q.getType() : "") {
                case "basic" -> basicCount++;
                case "experience" -> expCount++;
                case "design" -> designCount++;
            }
        }

        QuestionPlan plan = new QuestionPlan();
        plan.setTotalQuestions(ready.size());
        plan.setDistribution(new QuestionPlan.QuestionDistrib(basicCount, expCount, designCount));
        plan.setQuestions(ready);
        c.questionPlan = plan;
        c.session.setQuestionPlan(plan);
        c.session.setStatus(Session.STATUS_PLANNED);

        c.cb.onStageChange("question_plan_done",
                String.format("首批 %d 道题已就绪，其余 %d 个方向正在后台生成，面试可立即开始",
                        ready.size(), restDirs.size()));
    }

    /** 出题阶段的并发度：RAG 检索与 Phase 2 分批共用这个池。 */
    private static final int PLANNING_POOL_SIZE = 6;
    private static final long RAG_TIMEOUT_SECONDS = 120;
    private static final long PHASE1_TIMEOUT_SECONDS = 120;
    /** Phase 2 每批方向数：太小会多打几次模型（成本），太大会退回单次长调用。 */
    private static final int ASSEMBLE_BATCH_SIZE = 5;
    private static final long ASSEMBLE_TIMEOUT_SECONDS = 240;
    /** 懒启动：开始面试前至少要同步准备好几道题（够用户答一轮，其余后台补）。 */
    private static final int MIN_READY_QUESTIONS = 2;
    /** 首批用完后等待后台题目补齐的上限。 */
    private static final long REFILL_WAIT_SECONDS = 180;
    /** 补充阶段的阶段配额：basic 补足到 8 题（首批已问 2 题），再走 experience 5 / design 2。 */
    private static final List<StageScheduler.StageConfig> REFILL_STAGES = List.of(
            new StageScheduler.StageConfig("basic", 6),
            new StageScheduler.StageConfig("experience", 5),
            new StageScheduler.StageConfig("design", 2));

    /**
     * 出题阶段的专用线程池（RAG 检索 + Phase 2 分批调用）。
     * <p>为什么和面试线程池分开：这里跑的是「一次面试内的并行子任务」，任务很短（秒级），
     * 不能和「一场面试独占一个线程、最长 30 分钟」的执行池混用。守护线程，停机不阻塞。
     */
    private final ExecutorService planningPool = Executors.newFixedThreadPool(PLANNING_POOL_SIZE, r -> {
        Thread t = new Thread(r, "planning-worker");
        t.setDaemon(true);
        return t;
    });

    /** 容器关闭时释放出题线程池。 */
    @jakarta.annotation.PreDestroy
    public void shutdownPlanningPool() {
        planningPool.shutdownNow();
    }

    /**
     * 单个 basic 方向的检索：Milvus + BM25 两路去重 → 重排取 top1。
     * <p>无匹配返回 null（调用方会把它交给 LLM 出题），单方向异常也只影响它自己。
     */
    private PlannedQuestion retrieveOneQuestion(String userID, QuestionDirection dir, int dirIndex) {
        String query = dir.getSearchQuery() != null && !dir.getSearchQuery().isEmpty()
                ? dir.getSearchQuery() : dir.getTopic();
        List<RagDocument> docs = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        if (milvusStore != null) {
            try {
                for (RagDocument doc : milvusStore.retrieveByUser(userID, query, 10)) {
                    if (seen.add(doc.getId())) {
                        docs.add(doc);
                    }
                }
            } catch (Exception e) {
                log.warn("[RAG] 方向 {} Milvus 检索失败: {}", dirIndex + 1, e.getMessage());
            }
        }
        if (bm25Manager != null) {
            try {
                for (RagDocument doc : bm25Manager.retrieve(userID, query)) {
                    if (seen.add(doc.getId())) {
                        docs.add(doc);
                    }
                }
            } catch (Exception e) {
                log.warn("[RAG] 方向 {} BM25 检索失败: {}", dirIndex + 1, e.getMessage());
            }
        }

        if (docs.isEmpty()) {
            log.info("[RAG] 方向 {} 无匹配题目，交给 LLM", dirIndex + 1);
            return null;
        }

        List<RagDocument> reranked = reranker.rerank(query, docs);
        if (reranked == null || reranked.isEmpty()) {
            reranked = docs;
        }
        RagDocument topDoc = reranked.get(0);
        log.info("[RAG] 方向 {} 匹配到题库原题 [{}]", dirIndex + 1, topDoc.getId());

        String content = topDoc.getContent();
        String reference = "";
        int refIdx = content.indexOf("\n参考答案：");
        if (refIdx >= 0) {
            reference = content.substring(refIdx + "\n参考答案：".length()).trim();
            content = content.substring(0, refIdx).trim();
        }

        return PlannedQuestion.builder()
                .id("q" + (dirIndex + 1))
                .content(content)
                .type(dir.getType())
                .difficulty(dir.getDifficulty())
                .skills(dir.getSkills())
                .followUps(List.of())
                .reference(reference)
                .source(topDoc.getId())
                .build();
    }

    /** 阶段 4：模拟面试（含追问、动态难度调节、薄弱点更新，人在环阻塞交互） */
    private void interview(Ctx c) {
        List<PlannedQuestion> firstQuestions = c.questionPlan.getQuestions();

        c.cb.onStageChange("interview", "面试正式开始！");

        // 难度调节函数（两段调度共用）
        StageScheduler.AdjustFunc adjust = (cur, consecRight, consecWrong) -> questionPlanner.adjustDifficulty(
                InterviewState.builder()
                        .currentDifficulty(cur)
                        .consecutiveRight(consecRight)
                        .consecutiveWrong(consecWrong)
                        .build());

        // 懒启动：第一段只跑「首批」basic 题；其余题目由后台继续组装，
        // 首批问完后（next() 返回 null）再去等待并切到第二段。
        List<StageScheduler.StageConfig> firstStages = List.of(
                new StageScheduler.StageConfig("basic", Math.max(1, firstQuestions.size())));
        StageScheduler sched = new StageScheduler(firstStages, firstQuestions, adjust);

        InterviewState state = new InterviewState();
        state.setSessionId(c.session.getId());
        state.setTotalQuestions(Math.max(firstQuestions.size(), MIN_READY_QUESTIONS));
        state.setCurrentDifficulty("medium");
        state.setQaHistory(new ArrayList<>());
        c.interviewState = state;
        c.session.setInterviewState(state);
        c.session.setStatus(Session.STATUS_INTERVIEWING);

        // 首批就可能是空的（生成失败）：先尝试等后台补齐，再判断是否真的没有题。
        // 不拦的话面试循环立刻 break、userTerminated 仍是 false，条件边判为 continue，
        // 最后评估模型会对着空记录"编"一份报告出来——用户拿到的是完全虚构的评估。
        if (firstQuestions.isEmpty() && c.restFuture != null) {
            List<PlannedQuestion> rest = awaitRestQuestions(c);
            if (!rest.isEmpty()) {
                sched = new StageScheduler(REFILL_STAGES, rest, adjust);
                state.setTotalQuestions(sched.totalToAsk());
            }
        }
        if (sched.totalToAsk() == 0) {
            c.noQuestions = true;
            c.session.setStatus(Session.STATUS_TERMINATED);
            c.session.setUpdatedAt(LocalDateTime.now());
            log.warn("[Orchestrator] 没有可提问的题目（首批 {} 道、后台 {} 道），跳过面试与评估",
                    firstQuestions.size(), c.restFuture == null ? 0 : "待定");
            c.cb.onStageChange("no_questions",
                    "本次没有生成出任何题目，已终止且不生成评估报告。请检查 JD / 题库内容后重试。");
            return;
        }

        boolean userTerminated = false;
        TerminationKind terminationKind = TerminationKind.NONE;
        boolean refillDone = false;
        int asked = 0;
        while (true) {
            StageScheduler.Picked picked = sched.next();
            if (picked == null) {
                // 首批问完 → 等后台把剩余题目补齐，再继续 experience/design
                if (!refillDone && c.restFuture != null) {
                    refillDone = true;
                    c.cb.onStageChange("question_ready", "正在等待后续题目生成完成...");
                    List<PlannedQuestion> rest = awaitRestQuestions(c);
                    if (!rest.isEmpty()) {
                        for (int i = 0; i < rest.size(); i++) {
                            rest.get(i).setId("q" + (asked + i + 1));
                        }
                        sched = new StageScheduler(REFILL_STAGES, rest, adjust);
                        state.setTotalQuestions(asked + sched.totalToAsk());
                        c.cb.onStageChange("question_ready",
                                String.format("后续题目已就绪，继续面试（共约 %d 题）", state.getTotalQuestions()));
                        continue;
                    }
                }
                break;
            }
            PlannedQuestion q = picked.question();
            asked++;
            state.setCurrentQuestion(asked);
            state.setCurrentDifficulty(picked.difficulty());
            log.info("[难度调节] 第{}题 type={} 抽取难度={} (上一题后 连对{}/连错{}) 来源={}",
                    asked, q.getType(), picked.difficulty(), sched.getConsecRight(), sched.getConsecWrong(), q.getSource());

            // 面试官提问
            String questionText = interviewer.askQuestion(state, q, c.jdAnalysis.getPosition());
            if (q.getSource() != null && !q.getSource().isEmpty() && !"llm".equals(q.getSource())) {
                questionText += String.format("\n\n`[来源: 题库 %s]`", q.getSource());
            } else {
                questionText += "\n\n`[来源: LLM 出题]`";
            }

            c.cb.onQuestion(asked, questionText);

            // 等待用户回答
            String answer;
            try {
                answer = c.cb.getUserAnswer();
            } catch (UserQuitException e) {
                userTerminated = true;
                terminationKind = e.getKind();
                c.cb.onStageChange("terminated",
                        describeTermination(terminationKind, state.getQaHistory().size(), state.getTotalQuestions()));
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                userTerminated = true;
                break;
            }

            // 评分
            AnswerScore score = interviewer.scoreAnswer(q, answer);
            boolean unscored = score.isUnscored();
            c.cb.onScore(score);
            if (unscored) {
                log.warn("[Orchestrator] 第 {} 题未能评分，跳过画像/难度/薄弱点更新", asked);
            }

            // 更新候选人动态画像（未评分题不参与，避免把"模型输出异常"当成"答得差"）
            if (!unscored) {
                try {
                    String updatedProfile = interviewer.updateCandidateProfile(
                            state.getCandidateProfile(), asked, q, score);
                    state.setCandidateProfile(updatedProfile);
                } catch (Exception e) {
                    log.warn("[Profile] 画像更新失败（不影响主流程）: {}", e.getMessage());
                }
            }

            // 记录问答
            QAPair qa = new QAPair();
            qa.setQuestion(q);
            qa.setUserAnswer(answer);
            qa.setScore(score.getScore());
            qa.setFeedback(score.getFeedback());
            qa.setUnscored(unscored);

            // 追问逻辑
            boolean shouldFollowUp = score.isShouldFollowUp()
                    && score.getScore() >= 30 && score.getScore() < 80
                    && score.getKeyPointsMissed() != null && !score.getKeyPointsMissed().isEmpty();

            if (shouldFollowUp) {
                try {
                    String followUpText = interviewer.followUp(state, q, answer,
                            score.getFeedback(), score.getKeyPointsMissed(), c.jdAnalysis.getPosition());
                    c.cb.onQuestion(asked, "[追问] " + followUpText);

                    try {
                        String followUpAnswer = c.cb.getUserAnswer();
                        qa.setFollowUpUsed(true);
                        qa.setUserAnswer(qa.getUserAnswer() + "\n[追问回答] " + followUpAnswer);

                        AnswerScore followUpScore = interviewer.scoreAnswer(q, followUpAnswer);
                        c.cb.onScore(followUpScore);
                        // 追问分写回 QAPair：原先只推给前端，报告里完全没有追问表现
                        if (!followUpScore.isUnscored()) {
                            qa.setFollowUpScore(followUpScore.getScore());
                        }
                    } catch (UserQuitException e) {
                        state.getQaHistory().add(qa);
                        userTerminated = true;
                        terminationKind = e.getKind();
                        c.cb.onStageChange("terminated",
                                describeTermination(terminationKind,
                                        state.getQaHistory().size(), state.getTotalQuestions()));
                        break;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        state.getQaHistory().add(qa);
                        userTerminated = true;
                        break;
                    }
                } catch (Exception e) {
                    log.warn("[Interviewer] 追问失败: {}", e.getMessage());
                }
            }

            state.getQaHistory().add(qa);

            // 动态难度调节（阶段内，由 scheduler 维护；同步到 state 供报告/前端展示）
            // 未评分题不参与：否则模型输出异常会被当成"答错"而错误降档
            if (!unscored) {
                sched.record(score.getScore());
                state.setConsecutiveRight(sched.getConsecRight());
                state.setConsecutiveWrong(sched.getConsecWrong());
            }

            // 更新薄弱点（best-effort：记忆写入失败不应中断面试主流程）
            if (!unscored && q.getSkills() != null) {
                try {
                    for (String skill : q.getSkills()) {
                        longTermMem.updateWeakPoints(c.userID, skill, score.getScore());
                    }
                } catch (Exception e) {
                    log.warn("[Orchestrator] 更新薄弱点失败（不影响主流程）: {}", e.getMessage());
                }
            }
        }

        c.userTerminated = userTerminated;
        c.terminationKind = userTerminated ? terminationKind : TerminationKind.NONE;

        // 终止时设置 session 状态（与顺序版本一致）
        if (userTerminated && state.getQaHistory().isEmpty()) {
            c.session.setStatus(Session.STATUS_TERMINATED);
            c.session.setUpdatedAt(LocalDateTime.now());
            c.cb.onStageChange("completed", "面试未作答即终止，不生成评估报告。");
        } else if (userTerminated) {
            c.session.setStatus(Session.STATUS_TERMINATED);
        }
    }

    /**
     * 等待后台组装的剩余题目，并与已问过的题目去重。
     * <p>失败/超时都返回空列表：面试只用首批题目收尾，不把异常抛给编排线程。
     */
    private List<PlannedQuestion> awaitRestQuestions(Ctx c) {
        if (c.restFuture == null) {
            return List.of();
        }
        long start = System.currentTimeMillis();
        try {
            List<PlannedQuestion> rest = c.restFuture.get(REFILL_WAIT_SECONDS, TimeUnit.SECONDS);
            Set<String> askedContents = c.interviewState.getQaHistory().stream()
                    .map(qa -> qa.getQuestion().getContent())
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            List<PlannedQuestion> filtered = rest.stream()
                    .filter(q -> q.getContent() != null && !askedContents.contains(q.getContent()))
                    .collect(Collectors.toList());
            log.info("[Plan] 后台题目已就绪：{} 道（去重后），等待 {} ms",
                    filtered.size(), System.currentTimeMillis() - start);
            return filtered;
        } catch (Exception e) {
            log.warn("[Plan] 等待后台题目失败（{}），本次面试只用首批题目结束", e.getMessage());
            return List.of();
        }
    }

    /** 终止原因对应给前端的文案。 */
    private static String describeTermination(TerminationKind kind, int answered, int total) {
        return switch (kind) {
            case TIMEOUT -> String.format("等待作答超时，面试提前结束（已完成 %d/%d 题）", answered, total);
            case DISCONNECT -> String.format("连接已断开，面试提前结束（已完成 %d/%d 题）", answered, total);
            default -> String.format("用户主动终止面试（已完成 %d/%d 题）", answered, total);
        };
    }

    /** interview 之后的分支：没题可问、或用户未作答即终止 → 直接结束（不生成报告）；否则进入评估。 */
    private String afterInterview(Ctx c) {
        if (c.noQuestions) {
            return "end";
        }
        InterviewState state = c.interviewState;
        if (c.userTerminated && (state.getQaHistory() == null || state.getQaHistory().isEmpty())) {
            return "end";
        }
        return "continue";
    }

    /** 阶段 4.5：低分题目巩固 */
    private void weakReview(Ctx c) {
        InterviewState state = c.interviewState;
        if (state.getQaHistory() != null && !state.getQaHistory().isEmpty()) {
            List<QAPair> weakQAs = state.getQaHistory().stream()
                    .filter(qa -> qa.getScore() < 60)
                    .collect(Collectors.toList());

            if (!weakQAs.isEmpty()) {
                c.cb.onStageChange("review_weak",
                        String.format("正在对 %d 道低分题目进行巩固...", weakQAs.size()));

                for (int idx = 0; idx < weakQAs.size(); idx++) {
                    QAPair qa = weakQAs.get(idx);
                    String reviewContent = buildWeakReviewContent(idx, weakQAs.size(), qa, c.userID);
                    if (reviewContent != null) {
                        c.cb.onQuestion(0, reviewContent);
                    }
                }

                c.cb.onStageChange("review_weak_done", "低分题目巩固完成");
            }
        }
    }

    /** 阶段 5：生成评估报告 */
    private void evaluation(Ctx c) {
        InterviewState state = c.interviewState;

        if (c.userTerminated) {
            c.cb.onStageChange("evaluation",
                    String.format("面试提前终止，正在基于已完成的 %d 道题生成评估报告...",
                            state.getQaHistory().size()));
        } else {
            c.cb.onStageChange("evaluation", "正在生成评估报告...");
            c.session.setStatus(Session.STATUS_EVALUATED);
        }

        c.report = evaluator.evaluate(state, c.jdAnalysis.getPosition(),
                c.resume != null ? c.resume.getName() : null, c.terminationKind);
        c.session.setReport(c.report);

        String reportMD = Evaluator.formatReport(c.report);
        c.cb.onReport(reportMD);
    }

    /** 阶段 6：生成复习计划 + 持久化面试记录 */
    private void reviewPlan(Ctx c) {
        c.cb.onStageChange("review_plan", "正在生成复习计划...");

        c.reviewPlan = reviewPlanner.plan(c.report);
        c.session.setReviewPlan(c.reviewPlan);
        c.session.setStatus(Session.STATUS_COMPLETED);
        c.session.setUpdatedAt(LocalDateTime.now());

        String planMD = ReviewPlanner.formatReviewPlan(c.reviewPlan);
        c.cb.onReviewPlan(planMD);

        // ===== 持久化面试记录 =====
        // best-effort：记忆写入失败不应让「复习计划」这一步抛异常——
        // 那样前端收不到 onReviewPlan/completed，用户看到面试卡在最后一步。
        try {
            longTermMem.addInterviewRecord(c.userID, UserProfile.InterviewRecord.builder()
                    .sessionId(c.session.getId())
                    .position(c.jdAnalysis.getPosition())
                    .overallScore(c.report.getOverallScore())
                    .date(LocalDateTime.now())
                    .build());
        } catch (Exception e) {
            log.warn("[Orchestrator] 保存面试记录到记忆层失败（不影响主流程）: {}", e.getMessage());
        }

        if (mysqlStore != null) {
            try {
                String reportJSON = objectMapper.writeValueAsString(c.report);
                String planJSON = objectMapper.writeValueAsString(c.reviewPlan);
                mysqlStore.saveInterviewRecord(c.userID, UserProfile.InterviewRecord.builder()
                        .sessionId(c.session.getId())
                        .position(c.jdAnalysis.getPosition())
                        .overallScore(c.report.getOverallScore())
                        .date(LocalDateTime.now())
                        .build(), reportJSON, planJSON);
            } catch (Exception e) {
                log.warn("[Orchestrator] 保存面试记录到 MySQL 失败: {}", e.getMessage());
            }
        }

        c.cb.onStageChange("completed", "面试流程全部完成！");
    }

    // ============================================================
    // 面试上下文持有者（不进入 graph state，避免被序列化）
    // ============================================================
    private static final class Ctx {
        final String jdText;
        final String resumeText;
        final String userID;
        final InterviewCallbacks cb;

        Session session;
        JDAnalysis jdAnalysis;
        Resume resume;
        ResumeMatchResult matchResult;
        QuestionPlan questionPlan;
        InterviewState interviewState;
        EvaluationReport report;
        ReviewPlan reviewPlan;
        boolean userTerminated;
        /** 出题计划为 0 道可用题：面试与评估都要跳过，避免对着空记录生成虚构报告。 */
        boolean noQuestions;
        /** 懒启动：首批题目之外的方向在后台组装，进入后续阶段前取用。 */
        java.util.concurrent.CompletableFuture<List<PlannedQuestion>> restFuture;
        /** 终止原因：让评估报告能区分「用户主动退出 / 超时 / 断连」。 */
        TerminationKind terminationKind = TerminationKind.NONE;

        Ctx(String jdText, String resumeText, String userID, InterviewCallbacks cb) {
            this.jdText = jdText;
            this.resumeText = resumeText;
            this.userID = userID;
            this.cb = cb;
        }
    }

    // ============================================================
    // 辅助方法（与顺序版本一致）
    // ============================================================

    /** 构建低分题巩固内容 */
    private String buildWeakReviewContent(int idx, int total, QAPair qa, String userID) {
        PlannedQuestion question = qa.getQuestion();
        String source = question.getSource();

        if (source != null && !source.isEmpty() && !"llm".equals(source)) {
            // 题库出题：优先用参考答案
            String refAnswer = question.getReference();
            if ((refAnswer == null || refAnswer.isEmpty()) && (milvusStore != null || bm25Manager != null)) {
                refAnswer = retrieveReferenceAnswer(userID, question.getContent());
            }
            if (refAnswer != null && !refAnswer.isEmpty()) {
                return String.format("**低分题目巩固 %d/%d**\n\n**题目：** %s\n\n**你的得分：** %.0f\n\n**题库参考答案：**\n%s",
                        idx + 1, total, question.getContent(), qa.getScore(), refAnswer);
            }
        } else if (question.getReference() != null && !question.getReference().isEmpty()) {
            return String.format("**低分题目巩固 %d/%d**\n\n**题目：** %s\n\n**你的得分：** %.0f\n\n**参考答案：**\n%s",
                    idx + 1, total, question.getContent(), qa.getScore(), question.getReference());
        }
        return null;
    }

    private String retrieveReferenceAnswer(String userID, String query) {
        try {
            Set<String> seen = new HashSet<>();
            List<RagDocument> docs = new ArrayList<>();

            if (milvusStore != null) {
                for (RagDocument doc : milvusStore.retrieveByUser(userID, query, 3)) {
                    if (!seen.contains(doc.getId())) {
                        seen.add(doc.getId());
                        docs.add(doc);
                    }
                }
            }
            if (bm25Manager != null) {
                for (RagDocument doc : bm25Manager.retrieve(userID, query)) {
                    if (!seen.contains(doc.getId())) {
                        seen.add(doc.getId());
                        docs.add(doc);
                    }
                }
            }

            if (!docs.isEmpty()) {
                String content = docs.get(0).getContent();
                int refIdx = content.indexOf("\n参考答案：");
                if (refIdx >= 0) {
                    return content.substring(refIdx + "\n参考答案：".length()).trim();
                }
            }
        } catch (Exception e) {
            log.warn("[Orchestrator] 检索参考答案失败: {}", e.getMessage());
        }
        return null;
    }

    /** 收集 JD 中的所有技能关键词（小写） */
    static List<String> collectJDSkills(JDAnalysis jd) {
        List<String> skills = new ArrayList<>();
        if (jd.getRequiredSkills() != null) {
            jd.getRequiredSkills().forEach(s -> skills.add(s.getName().toLowerCase()));
        }
        if (jd.getPreferredSkills() != null) {
            jd.getPreferredSkills().forEach(s -> skills.add(s.getName().toLowerCase()));
        }
        if (jd.getKeyTopics() != null) {
            jd.getKeyTopics().forEach(t -> skills.add(t.toLowerCase()));
        }
        return skills;
    }

    /** 判断薄弱点是否和当前 JD 技能相关 */
    static boolean isWeakPointRelevant(String topic, List<String> jdSkills) {
        String topicLower = topic.toLowerCase();
        for (String skill : jdSkills) {
            if (topicLower.contains(skill) || skill.contains(topicLower)) {
                return true;
            }
        }
        return false;
    }
}
