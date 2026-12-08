package com.interview.agent.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BM25 分词与中文召回。
 *
 * <p>重点回归：旧实现按空白切分，中文整句会变成一个 token，导致中文 query 几乎召回不到东西。
 */
class BM25RetrieverTest {

    private static RagDocument doc(String id, String content) {
        return RagDocument.builder().id(id).content(content).build();
    }

    private static List<String> ids(List<RagDocument> docs) {
        return docs.stream().map(RagDocument::getId).toList();
    }

    @Test
    @DisplayName("英文与数字按整词保留并转小写")
    void tokenize_keepsLatinWords() {
        assertEquals(List.of("mysql", "innodb"), BM25Retriever.tokenize("MySQL InnoDB"));
    }

    @Test
    @DisplayName("中文按相邻双字切分")
    void tokenize_chineseBigrams() {
        assertEquals(List.of("死锁", "锁如", "如何", "何排", "排查"),
                BM25Retriever.tokenize("死锁如何排查"));
    }

    @Test
    @DisplayName("单个汉字退化为单字 token")
    void tokenize_singleChineseChar() {
        assertEquals(List.of("锁"), BM25Retriever.tokenize("锁"));
    }

    @Test
    @DisplayName("中英混排按边界切开（连续中文再按双字切）")
    void tokenize_mixedText() {
        assertEquals(List.of("redis", "哨兵", "兵选", "选举"),
                BM25Retriever.tokenize("Redis 哨兵选举"));
    }

    @Test
    @DisplayName("中文 query 能召回中文文档（旧分词下必然失败）")
    void retrieve_chineseQueryHits() {
        BM25Retriever retriever = new BM25Retriever(5);
        retriever.indexDocuments(List.of(
                doc("d1", "MySQL 死锁如何排查：先看 innodb status，再看锁等待"),
                doc("d2", "Redis 持久化：RDB 与 AOF 的区别"),
                doc("d3", "Java 线程池的核心参数与拒绝策略")));

        assertEquals("d1", ids(retriever.retrieve("死锁排查")).get(0));
        assertEquals("d2", ids(retriever.retrieve("Redis 持久化")).get(0));
        assertEquals("d3", ids(retriever.retrieve("线程池 拒绝策略")).get(0));
    }

    @Test
    @DisplayName("没有任何词命中时返回空列表，而不是抛异常")
    void retrieve_noMatch() {
        BM25Retriever retriever = new BM25Retriever(5);
        retriever.indexDocuments(List.of(doc("d1", "MySQL 死锁")));

        assertTrue(retriever.retrieve("Kubernetes Operator").isEmpty());
    }
}
