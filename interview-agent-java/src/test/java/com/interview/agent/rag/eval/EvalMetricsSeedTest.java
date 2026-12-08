package com.interview.agent.rag.eval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 原题（种子题）指标：只看 relevantIds[0] 是否被召回，避免「同技能不同问法」的相关题
 * 把指标拉到与检索质量无关的水平。
 */
class EvalMetricsSeedTest {

    private static SampleResult sample(String id, List<String> relevant, List<String> retrieved) {
        return SampleResult.builder()
                .sampleId(id)
                .query("q")
                .topic("t")
                .difficulty("medium")
                .relevantIds(relevant)
                .retrievedIds(retrieved)
                .recallAt10(EvalMetrics.calcRecallAtK(retrieved, relevant, 10))
                .recallAt20(EvalMetrics.calcRecallAtK(retrieved, relevant, 20))
                .mrr(EvalMetrics.calcMRR(retrieved, relevant))
                .build();
    }

    @Test
    @DisplayName("原题命中率与 MRR 只统计种子题")
    void seedMetrics_countSeedOnly() {
        List<SampleResult> results = List.of(
                sample("a", List.of("s1", "r1"), List.of("s1", "x")),
                sample("b", List.of("s2"), List.of("x1", "x2", "s2")),
                sample("c", List.of("s3"), List.of("x")));

        MetricsSummary m = EvalMetrics.computeMetricsSummary(results);

        assertEquals(0.6667, m.getSeedHitAt10(), 1e-4);
        assertEquals(0.6667, m.getSeedHitAt20(), 1e-4);
        assertEquals((1.0 + 1.0 / 3) / 3, m.getSeedMrr(), 1e-4);
        // 传统 Recall 仍按全部相关题算，这里 0.5 是因为 a 只命中 1/2
        assertEquals(0.5, m.getRecallAt10(), 1e-9);
    }

    @Test
    @DisplayName("原题全部未命中时指标为 0，不抛异常")
    void seedMetrics_allMiss() {
        List<SampleResult> results = List.of(sample("a", List.of("s1"), List.of("x", "y")));
        MetricsSummary m = EvalMetrics.computeMetricsSummary(results);
        assertEquals(0.0, m.getSeedHitAt10());
        assertEquals(0.0, m.getSeedMrr());
    }

    @Test
    @DisplayName("相关题列表为空时跳过，不影响分母以外逻辑")
    void seedMetrics_emptyRelevant() {
        List<SampleResult> results = List.of(
                sample("a", List.of("s1"), List.of("s1")),
                sample("b", List.of(), List.of("x")));
        MetricsSummary m = EvalMetrics.computeMetricsSummary(results);
        assertEquals(0.5, m.getSeedHitAt10(), 1e-9);
    }
}
