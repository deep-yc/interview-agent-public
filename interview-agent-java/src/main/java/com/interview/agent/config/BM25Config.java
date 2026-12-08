package com.interview.agent.config;

import com.interview.agent.rag.BM25Manager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * BM25 索引的装配。
 * <p>{@link BM25Manager} 故意不标 {@code @Component}：它需要 topK 参数，
 * 用显式 {@code @Bean} 装配比在类里塞 {@code @Value} 更好测（单测直接 {@code new BM25Manager(10)}）。
 */
@Configuration
public class BM25Config {

    /** 与历史行为保持一致：每条 query 最多返回 10 条 BM25 候选。 */
    private static final int DEFAULT_TOP_K = 10;

    @Bean
    public BM25Manager bm25Manager() {
        return new BM25Manager(DEFAULT_TOP_K);
    }
}
