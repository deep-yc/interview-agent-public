package com.interview.agent.agent;

import com.interview.agent.model.JDAnalysis;
import com.interview.agent.model.PlannedQuestion;
import com.interview.agent.model.QuestionDirection;
import com.interview.agent.model.ResumeMatchResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 2 分批并发的行为测试。
 *
 * <p>回归点：原先一次调用让模型输出 31 道题，实测 2 分 18 秒。改成每批 5 个方向并发后，
 * 必须保证：① 确实切成多批调用；② 合并顺序与方向顺序一致；③ 全部批次失败时能退回单次调用；
 * ④ 连兜底都失败时返回空列表（让 0 题守卫接管），而不是抛异常打挂整场面试。
 */
class QuestionPlannerBatchingTest {

    private static final Pattern TOPIC = Pattern.compile("- 考点: (.+)");

    private static ChatModel mockModelReturningOneQuestionPerCall() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(inv -> {
            Prompt prompt = inv.getArgument(0);
            String text = prompt.getInstructions().stream()
                    .map(m -> m.getText() == null ? "" : m.getText())
                    .reduce("", (a, b) -> a + "\n" + b);
            Matcher m = TOPIC.matcher(text);
            String topic = m.find() ? m.group(1).trim() : "unknown";
            String json = """
                    {"total_questions":1,"questions":[
                      {"id":"x","content":"%s","type":"basic","difficulty":"medium",
                       "skills":["jvm"],"follow_ups":[],"reference":"","source":"llm"}
                    ]}
                    """.formatted(topic);
            return new ChatResponse(List.of(new Generation(new AssistantMessage(json))));
        });
        return model;
    }

    private static List<QuestionDirection> directions(int n) {
        List<QuestionDirection> list = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            list.add(QuestionDirection.builder()
                    .topic("topic-" + i)
                    .type("basic")
                    .difficulty("medium")
                    .searchQuery("q" + i)
                    .build());
        }
        return list;
    }

    @Test
    @DisplayName("5 个方向 / 每批 2 个 → 调用 3 次，按批次顺序合并")
    void splitsIntoBatchesAndMergesInOrder() throws Exception {
        ChatModel model = mockModelReturningOneQuestionPerCall();
        QuestionPlanner planner = new QuestionPlanner(model);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<PlannedQuestion> result = planner.assembleQuestionsBatched(
                    JDAnalysis.builder().position("Java 后端").build(),
                    ResumeMatchResult.builder().overallScore(80).build(),
                    directions(5),
                    List.of("", "", "", "", ""),
                    2, pool, 30);

            verify(model, times(3)).call(any(Prompt.class));
            assertEquals(3, result.size(), "每批返回 1 道题，3 批应合并成 3 道");
            // 合并顺序 = 批次顺序：第 1、2 批各取 topic-1 / topic-3，第 3 批取 topic-5
            assertEquals("topic-1", result.get(0).getContent());
            assertEquals("topic-3", result.get(1).getContent());
            assertEquals("topic-5", result.get(2).getContent());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("方向数为 0 时不调用模型、直接返回空列表")
    void emptyDirectionsSkipsModel() throws Exception {
        ChatModel model = mock(ChatModel.class);
        QuestionPlanner planner = new QuestionPlanner(model);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<PlannedQuestion> result = planner.assembleQuestionsBatched(
                    JDAnalysis.builder().build(), ResumeMatchResult.builder().build(),
                    List.of(), List.of(), 5, pool, 10);
            assertTrue(result.isEmpty());
            verify(model, times(0)).call(any(Prompt.class));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("批次全部失败且兜底也失败时返回空列表，而不是抛异常")
    void returnsEmptyWhenEverythingFails() throws Exception {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenThrow(new RuntimeException("模型不可用"));
        QuestionPlanner planner = new QuestionPlanner(model);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<PlannedQuestion> result = planner.assembleQuestionsBatched(
                    JDAnalysis.builder().build(), ResumeMatchResult.builder().build(),
                    directions(3), List.of("", "", ""), 2, pool, 10);
            assertTrue(result.isEmpty(), "应返回空列表交给 0 题守卫，而不是把异常抛给编排器");
        } finally {
            pool.shutdownNow();
        }
    }
}
