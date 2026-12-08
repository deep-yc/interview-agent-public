package com.interview.agent.rag;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * RAG 文档（统一的文档表示）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagDocument {
    private String id;
    private String content;
    private Map<String, Object> metadata;
    private String userId;
    private String sourceFile;
    private float score;

    /**
     * 构建向量时使用的文本。为空则用 {@link #content}。
     * <p>用于「题干单独向量化、参考答案仍随 content 返回」的场景；不落库、不参与检索结果返回。
     */
    private String embedText;
}
