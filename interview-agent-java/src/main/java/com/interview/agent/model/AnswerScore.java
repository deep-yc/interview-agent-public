package com.interview.agent.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AnswerScore {

    private double score;
    private String feedback;

    @JsonProperty("key_points_hit")
    private List<String> keyPointsHit;

    @JsonProperty("key_points_missed")
    private List<String> keyPointsMissed;

    @JsonProperty("should_follow_up")
    private boolean shouldFollowUp;

    /**
     * 本题是否「未能评分」。
     * <p>LLM 输出无法解析且重试后仍失败时置为 true：此时 {@link #score} 恒为 0，
     * 但调用方应把它排除在难度调节、薄弱点统计与报告均分之外，而不是当成「答了 0 分」。
     */
    private boolean unscored;
}
