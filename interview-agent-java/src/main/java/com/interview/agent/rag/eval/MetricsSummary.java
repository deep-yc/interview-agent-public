package com.interview.agent.rag.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 指标汇总（用于整体 / 按 topic / 按 difficulty 分组）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MetricsSummary {

    private int count;

    @JsonProperty("recall_at_10")
    private double recallAt10;

    @JsonProperty("recall_at_20")
    private double recallAt20;

    private double mrr;

    /** 原题（relevantIds[0]）是否出现在 Top-10 的比例。 */
    @JsonProperty("seed_hit_at_10")
    private double seedHitAt10;

    /** 原题是否出现在 Top-20 的比例。 */
    @JsonProperty("seed_hit_at_20")
    private double seedHitAt20;

    /** 原题排名倒数均值（未命中记 0）。 */
    @JsonProperty("seed_mrr")
    private double seedMrr;
}
