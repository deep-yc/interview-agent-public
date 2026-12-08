package com.interview.agent.pipeline;

import com.interview.agent.agent.Evaluator;
import com.interview.agent.agent.Interviewer;
import com.interview.agent.agent.JDAnalyzer;
import com.interview.agent.agent.QuestionPlanner;
import com.interview.agent.agent.ResumeMatcher;
import com.interview.agent.agent.ReviewPlanner;
import com.interview.agent.memory.LongTermMemory;
import com.interview.agent.memory.MySQLStore;
import com.interview.agent.memory.ShortTermMemory;
import com.interview.agent.model.AnswerScore;
import com.interview.agent.model.EvaluationReport;
import com.interview.agent.model.InterviewState;
import com.interview.agent.model.JDAnalysis;
import com.interview.agent.model.PlannedQuestion;
import com.interview.agent.model.QAPair;
import com.interview.agent.model.QuestionDirection;
import com.interview.agent.model.QuestionDirectionPlan;
import com.interview.agent.model.QuestionPlan;
import com.interview.agent.model.Resume;
import com.interview.agent.model.ResumeMatchResult;
import com.interview.agent.model.ReviewPlan;
import com.interview.agent.model.Session;
import com.interview.agent.model.TerminationKind;
import com.interview.agent.rag.BM25Manager;
import com.interview.agent.rag.MilvusStore;
import com.interview.agent.rag.Reranker;
import com.interview.agent.rag.RagDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;

import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 面试编排的流程级测试（不起 Spring 容器）。
 * <p>
 * 覆盖四条最容易出错的路径，它们都属于「流程走错但不会抛异常」的静默错误：
 * <ol>
 *   <li>出题计划为 0 道题 —— 必须终止，不能对着空记录生成评估报告；</li>
 *   <li>用户一道题都没答就退出 —— 不生成报告；</li>
 *   <li>正常答题 + 追问 —— 追问分要写回 QAPair；</li>
 *   <li>评分失败（unscored）—— 不能写进薄弱点、不能当成答错去降难度。</li>
 * </ol>
 */
class OrchestratorFlowTest {

    private JDAnalyzer jdAnalyzer;
    private ResumeMatcher resumeMatcher;
    private QuestionPlanner questionPlanner;
    private Interviewer interviewer;
    private Evaluator evaluator;
    private ReviewPlanner reviewPlanner;
    private ShortTermMemory shortTermMem;
    private LongTermMemory longTermMem;
    private MilvusStore milvusStore;
    private BM25Manager bm25Manager;
    private Reranker reranker;
    private MySQLStore mysqlStore;

    @BeforeEach
    void setUp() {
        jdAnalyzer = mock(JDAnalyzer.class);
        resumeMatcher = mock(ResumeMatcher.class);
        questionPlanner = mock(QuestionPlanner.class);
        interviewer = mock(Interviewer.class);
        evaluator = mock(Evaluator.class);
        reviewPlanner = mock(ReviewPlanner.class);
        shortTermMem = mock(ShortTermMemory.class);
        longTermMem = mock(LongTermMemory.class);
        milvusStore = mock(MilvusStore.class);
        bm25Manager = mock(BM25Manager.class);
        reranker = mock(Reranker.class);
        mysqlStore = mock(MySQLStore.class);

        // 前两个阶段：固定返回可用的 JD / 简历匹配结果
        when(jdAnalyzer.analyze(anyString())).thenReturn(
                JDAnalysis.builder().position("Java 后端").company("某厂").build());
        when(resumeMatcher.match(any(), any())).thenReturn(
                ResumeMatchResult.builder().overallScore(80).build());

        // 难度调节：保持 medium（测试里不关心曲线，StageSchedulerTest 已覆盖）
        when(questionPlanner.adjustDifficulty(any())).thenReturn("medium");

        // RAG 两路都空 → 未匹配方向交给 LLM 出题；这里由 assembleQuestionsBatched 的桩决定
        when(milvusStore.retrieveByUser(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(bm25Manager.retrieve(anyString(), anyString())).thenReturn(List.of());

        // 记忆层全部 no-op
        when(longTermMem.getWeakPoints(anyString())).thenReturn(List.of());

        // 报告与复习计划：返回最小可用对象，让格式化逻辑不 NPE
        when(evaluator.evaluate(any(), any(), any(), any())).thenReturn(
                EvaluationReport.builder()
                        .overallScore(75)
                        .overallLevel("B")
                        .dimensionScore(java.util.Map.of())
                        .strengths(List.of())
                        .weaknesses(List.of())
                        .detailedReview(List.of())
                        .summary("ok")
                        .build());
        when(reviewPlanner.plan(any())).thenReturn(
                ReviewPlan.builder()
                        .weakAreas(List.of())
                        .studyPlan(List.of())
                        .resources(List.of())
                        .build());
    }

    private Orchestrator orchestrator() {
        return new Orchestrator(jdAnalyzer, resumeMatcher, questionPlanner, interviewer, evaluator,
                reviewPlanner, shortTermMem, longTermMem, milvusStore, bm25Manager, reranker, mysqlStore);
    }

    // ------------------------------------------------------------------
    // 测试用回调
    // ------------------------------------------------------------------

    private static class FakeCallbacks implements InterviewCallbacks {
        final Deque<String> answers = new ArrayDeque<>();
        final List<String> stages = new ArrayList<>();
        final List<String> messages = new ArrayList<>();
        final List<String> questions = new ArrayList<>();
        final List<AnswerScore> scores = new ArrayList<>();
        String report;
        String reviewPlan;
        /** true 表示不抛 UserQuitException，而是返回 answers 里的下一条 */
        boolean quitOnEmpty = true;
        /** 模拟哪种终止原因（用户退出 / 超时 / 断连）。 */
        TerminationKind quitKind = TerminationKind.USER_QUIT;

        @Override
        public void onStageChange(String stage, String msg) {
            stages.add(stage);
            messages.add(msg);
        }

        @Override
        public void onQuestion(int questionNum, String content) {
            questions.add(content);
        }

        @Override
        public void onScore(AnswerScore score) {
            scores.add(score);
        }

        @Override
        public void onReport(String report) {
            this.report = report;
        }

        @Override
        public void onReviewPlan(String plan) {
            this.reviewPlan = plan;
        }

        @Override
        public String getUserAnswer() throws UserQuitException {
            String a = answers.poll();
            if (a == null) {
                if (quitOnEmpty) {
                    throw new UserQuitException(quitKind, "测试：" + quitKind);
                }
                return "";
            }
            return a;
        }
    }

    /** 构造一个只有一个 basic 方向的出题计划。 */
    private QuestionDirectionPlan oneBasicDirection() {
        return QuestionDirectionPlan.builder()
                .directions(List.of(QuestionDirection.builder()
                        .topic("JVM")
                        .type("basic")
                        .difficulty("medium")
                        .searchQuery("JVM 内存模型")
                        .skills(List.of("jvm"))
                        .build()))
                .build();
    }

    private QuestionPlan oneQuestionPlan() {
        return QuestionPlan.builder()
                .totalQuestions(1)
                .questions(List.of(PlannedQuestion.builder()
                        .id("q1")
                        .content("什么是 JVM 内存模型？")
                        .type("basic")
                        .difficulty("medium")
                        .skills(List.of("jvm"))
                        .source("llm")
                        .build()))
                .build();
    }

    // ------------------------------------------------------------------
    // 场景 1：0 道题
    // ------------------------------------------------------------------

    @Test
    @DisplayName("出题计划为 0 道题时直接终止，不生成评估报告")
    void emptyPlanDoesNotGenerateReport() throws Exception {
        when(questionPlanner.planDirectionsParallel(any(), any(), any(), any(), anyLong()))
                .thenReturn(List.of());

        FakeCallbacks cb = new FakeCallbacks();
        Session session = orchestrator().runInterview("JD", "简历", "user-1", cb);

        // 关键断言：绝不能对着空记录让模型编报告
        verify(evaluator, never()).evaluate(any(), any(), any(), any());
        verify(reviewPlanner, never()).plan(any());
        assertNull(cb.report, "0 道题时不应推送评估报告");
        assertNull(cb.reviewPlan, "0 道题时不应推送复习计划");
        assertNull(session.getReport());
        assertTrue(cb.stages.contains("no_questions"), "应明确告知前端本次没有题目，实际阶段：" + cb.stages);
        assertEquals(Session.STATUS_TERMINATED, session.getStatus());
    }

    // ------------------------------------------------------------------
    // 场景 2：一道题都没答就退出
    // ------------------------------------------------------------------

    @Test
    @DisplayName("用户一道题都没答就退出时，不生成评估报告")
    void quitBeforeAnsweringDoesNotGenerateReport() throws Exception {
        when(questionPlanner.planDirectionsParallel(any(), any(), any(), any(), anyLong())).thenReturn(oneBasicDirection().getDirections());
        when(questionPlanner.assembleQuestionsBatched(any(), any(), any(), any(), anyInt(), any(), anyLong())).thenReturn(oneQuestionPlan().getQuestions());
        when(interviewer.askQuestion(any(), any(), anyString())).thenReturn("什么是 JVM 内存模型？");

        FakeCallbacks cb = new FakeCallbacks();   // answers 为空 → 第一次取答案就抛 UserQuitException
        Session session = orchestrator().runInterview("JD", "简历", "user-1", cb);

        assertEquals(1, cb.questions.size(), "应该已经问出第一题");
        assertEquals(1, cb.questions.size() > 0 ? 1 : 0);
        verify(evaluator, never()).evaluate(any(), any(), any(), any());
        assertNull(cb.report);
        assertNull(session.getReport());
        assertEquals(Session.STATUS_TERMINATED, session.getStatus());
    }

    // ------------------------------------------------------------------
    // 场景 3：正常答题 + 追问
    // ------------------------------------------------------------------

    @Test
    @DisplayName("追问的评分要写回 QAPair，并进入评估报告")
    void followUpScoreIsPersisted() throws Exception {
        when(questionPlanner.planDirectionsParallel(any(), any(), any(), any(), anyLong())).thenReturn(oneBasicDirection().getDirections());
        when(questionPlanner.assembleQuestionsBatched(any(), any(), any(), any(), anyInt(), any(), anyLong())).thenReturn(oneQuestionPlan().getQuestions());
        when(interviewer.askQuestion(any(), any(), anyString())).thenReturn("什么是 JVM 内存模型？");
        when(interviewer.followUp(any(), any(), anyString(), any(), any(), anyString()))
                .thenReturn("那堆和栈的区别呢？");

        // 主答 60 分、有遗漏点且建议追问 → 触发追问
        when(interviewer.scoreAnswer(any(), any())).thenReturn(
                AnswerScore.builder()
                        .score(60)
                        .feedback("覆盖了部分要点")
                        .keyPointsHit(List.of("堆"))
                        .keyPointsMissed(List.of("栈", "方法区"))
                        .shouldFollowUp(true)
                        .build(),
                AnswerScore.builder()
                        .score(75)
                        .feedback("追问回答不错")
                        .keyPointsHit(List.of("栈"))
                        .keyPointsMissed(List.of())
                        .shouldFollowUp(false)
                        .build());

        FakeCallbacks cb = new FakeCallbacks();
        cb.answers.add("主回答");
        cb.answers.add("追问回答");
        cb.quitOnEmpty = false;
        Session session = orchestrator().runInterview("JD", "简历", "user-1", cb);

        InterviewState state = session.getInterviewState();
        assertEquals(1, state.getQaHistory().size());
        QAPair qa = state.getQaHistory().get(0);
        assertTrue(qa.isFollowUpUsed());
        assertEquals(75.0, qa.getFollowUpScore(), 0.001, "追问分必须写回 QAPair，而不是只推给前端");
        assertTrue(qa.getUserAnswer().contains("追问回答"));
        // 前端会收到两次评分（主答 + 追问）
        assertEquals(2, cb.scores.size());
        // 正常路径应产出报告
        assertNotNull(cb.report);
    }

    // ------------------------------------------------------------------
    // 场景 4：评分失败（unscored）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("评分失败（unscored）时不写入薄弱点，也不当成答错")
    void unscoredAnswerDoesNotPolluteWeakPoints() throws Exception {
        when(questionPlanner.planDirectionsParallel(any(), any(), any(), any(), anyLong())).thenReturn(oneBasicDirection().getDirections());
        when(questionPlanner.assembleQuestionsBatched(any(), any(), any(), any(), anyInt(), any(), anyLong())).thenReturn(oneQuestionPlan().getQuestions());
        when(interviewer.askQuestion(any(), any(), anyString())).thenReturn("什么是 JVM 内存模型？");
        when(interviewer.scoreAnswer(any(), any())).thenReturn(
                AnswerScore.builder()
                        .score(0)
                        .unscored(true)
                        .feedback("本题未能评分")
                        .keyPointsHit(List.of())
                        .keyPointsMissed(List.of())
                        .shouldFollowUp(false)
                        .build());

        FakeCallbacks cb = new FakeCallbacks();
        cb.answers.add("我的回答");
        cb.quitOnEmpty = false;
        Session session = orchestrator().runInterview("JD", "简历", "user-1", cb);

        QAPair qa = session.getInterviewState().getQaHistory().get(0);
        assertTrue(qa.isUnscored(), "QAPair 要标记未评分，报告里才能排除");
        // 未评分题绝不能写进薄弱点（否则会把系统异常记成"这个人不会 JVM"）
        verify(longTermMem, never()).updateWeakPoints(anyString(), anyString(), anyDouble());
        // 但面试本身应继续走完，报告照常产出
        assertNotNull(cb.report);
        assertFalse(cb.stages.contains("no_questions"));
    }

    // ------------------------------------------------------------------
    // 场景 5：终止原因要如实传达
    // ------------------------------------------------------------------

    @Test
    @DisplayName("作答超时：阶段文案写「超时」，评估器收到 TIMEOUT 而不是「用户主动终止」")
    void timeoutIsReportedAccurately() throws Exception {
        when(questionPlanner.planDirectionsParallel(any(), any(), any(), any(), anyLong())).thenReturn(oneBasicDirection().getDirections());
        // 两道题：先答一题，第二题等到超时
        when(questionPlanner.assembleQuestionsBatched(any(), any(), any(), any(), anyInt(), any(), anyLong())).thenReturn(
                QuestionPlan.builder()
                        .totalQuestions(2)
                        .questions(List.of(
                                PlannedQuestion.builder().id("q1").content("题一").type("basic").difficulty("medium").source("llm").build(),
                                PlannedQuestion.builder().id("q2").content("题二").type("basic").difficulty("medium").source("llm").build()))
                        .build().getQuestions());
        when(interviewer.askQuestion(any(), any(), anyString())).thenReturn("请回答");
        when(interviewer.scoreAnswer(any(), any())).thenReturn(
                AnswerScore.builder().score(80).feedback("不错")
                        .keyPointsHit(List.of()).keyPointsMissed(List.of()).shouldFollowUp(false).build());

        FakeCallbacks cb = new FakeCallbacks();
        cb.answers.add("第一题的答案");
        cb.quitKind = TerminationKind.TIMEOUT;   // 第二题等待超时

        Session session = orchestrator().runInterview("JD", "简历", "user-1", cb);

        // 前端文案必须说「超时」，不能笼统说「用户主动终止」
        assertTrue(cb.stages.contains("terminated"));
        assertTrue(cb.messages.stream().anyMatch(m -> m.contains("超时")),
                "终止文案应写明超时，实际：" + cb.messages);
        // 评估器应当收到 TIMEOUT，报告才不会把超时写成「候选人主动结束」
        verify(evaluator).evaluate(any(), any(), any(), eq(TerminationKind.TIMEOUT));
        assertNotNull(session.getReport());
    }

    // ------------------------------------------------------------------
    // 场景 6：懒启动（首批 + 后台补充）
    // ------------------------------------------------------------------

    private static QuestionDirection dir(String topic, String type) {
        return QuestionDirection.builder()
                .topic(topic).type(type).difficulty("medium").searchQuery(topic).build();
    }

    private static PlannedQuestion pq(String content, String type) {
        return PlannedQuestion.builder().id("x").content(content).type(type)
                .difficulty("medium").skills(List.of()).followUps(List.of()).source("llm").build();
    }

    @Test
    @DisplayName("懒启动：首批问完后自动补充后台生成的题目")
    void refillAddsBackgroundQuestions() throws Exception {
        when(questionPlanner.planDirectionsParallel(any(), any(), any(), any(), anyLong()))
                .thenReturn(List.of(dir("JVM", "basic"), dir("订单系统", "experience")));
        when(questionPlanner.assembleQuestionsBatched(any(), any(), any(), any(), anyInt(), any(), anyLong()))
                .thenReturn(List.of(pq("首批基础题", "basic")))
                .thenReturn(List.of(pq("后台经历题", "experience")));
        when(interviewer.askQuestion(any(), any(), anyString())).thenReturn("请回答");
        when(interviewer.scoreAnswer(any(), any())).thenReturn(
                AnswerScore.builder().score(80).feedback("不错")
                        .keyPointsHit(List.of()).keyPointsMissed(List.of()).shouldFollowUp(false).build());

        FakeCallbacks cb = new FakeCallbacks();
        cb.answers.add("答案一");
        cb.answers.add("答案二");
        cb.quitOnEmpty = false;
        Session session = orchestrator().runInterview("JD", "简历", "user-1", cb);

        var qa = session.getInterviewState().getQaHistory();
        assertEquals(2, qa.size(), "首批 1 题 + 后台补充 1 题");
        assertEquals("首批基础题", qa.get(0).getQuestion().getContent());
        assertEquals("后台经历题", qa.get(1).getQuestion().getContent(), "第二批应该是后台组装出来的题");
        assertNotNull(cb.report, "补充题目后仍应正常产出报告");
    }

    @Test
    @DisplayName("懒启动：后台补充失败时，用首批题目收尾并照常出报告")
    void refillFailureEndsGracefully() throws Exception {
        when(questionPlanner.planDirectionsParallel(any(), any(), any(), any(), anyLong()))
                .thenReturn(List.of(dir("JVM", "basic"), dir("订单系统", "experience")));
        when(questionPlanner.assembleQuestionsBatched(any(), any(), any(), any(), anyInt(), any(), anyLong()))
                .thenReturn(List.of(pq("首批基础题", "basic")))
                .thenReturn(List.of());   // 后台没产出
        when(interviewer.askQuestion(any(), any(), anyString())).thenReturn("请回答");
        when(interviewer.scoreAnswer(any(), any())).thenReturn(
                AnswerScore.builder().score(70).feedback("ok")
                        .keyPointsHit(List.of()).keyPointsMissed(List.of()).shouldFollowUp(false).build());

        FakeCallbacks cb = new FakeCallbacks();
        cb.answers.add("答案一");
        cb.quitOnEmpty = false;
        Session session = orchestrator().runInterview("JD", "简历", "user-1", cb);

        assertEquals(1, session.getInterviewState().getQaHistory().size(), "后台无题时只问首批那一题");
        assertNotNull(cb.report, "仍应基于已完成题目出报告");
        assertFalse(cb.stages.contains("no_questions"));
    }
}
