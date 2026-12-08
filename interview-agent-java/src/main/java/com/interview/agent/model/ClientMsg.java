package com.interview.agent.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * WebSocket 客户端消息。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ClientMsg {
    private String type;        // chat / start_interview / answer / upload_questions / quit_interview
    private String content;
    private String jd;
    private String resume;
    private String filename;
    private String data;        // base64 编码的文件内容

    /**
     * 作答的题号（仅 answer 消息使用）。
     * <p>用于丢弃「上一题迟到的答案」：用户重复回车、网络重发、或前端状态错乱时，
     * 旧答案不会被当成当前题的作答。0 表示客户端未提供（兼容旧前端）。
     */
    @JsonProperty("question_num")
    private int questionNum;
}
