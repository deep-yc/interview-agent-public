package com.interview.agent.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class QAPair {

    private PlannedQuestion question;

    @JsonProperty("user_answer")
    private String userAnswer;

    private double score;
    private String feedback;

    @JsonProperty("follow_up_used")
    private boolean followUpUsed;

    /** 追问得分；未追问时保持 0。 */
    @JsonProperty("follow_up_score")
    private double followUpScore;

    /**
     * 本题是否未能评分（LLM 评分输出两次都无法解析）。
     * <p>评分链路会跳过未评分题：不参与难度调节、不写入薄弱点、报告里单独标注。
     */
    private boolean unscored;
}
