package com.interview.agent.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 重建向量时需要从 content 里拆出题干：题库写入时统一存成「题干 + \\n参考答案： + 答案」。
 */
class MilvusStoreContentTest {

    @Test
    @DisplayName("带参考答案标记时拆成题干与答案")
    void split_withReference() {
        MilvusStore.QuestionParts parts = MilvusStore.splitContent(
                "Redis 为什么快？\n参考答案：纯内存、单线程 IO 多路复用……");

        assertEquals("Redis 为什么快？", parts.question());
        assertEquals("纯内存、单线程 IO 多路复用……", parts.reference());
    }

    @Test
    @DisplayName("没有标记时整段都算题干")
    void split_withoutReference() {
        MilvusStore.QuestionParts parts = MilvusStore.splitContent("什么是分布式事务？");

        assertEquals("什么是分布式事务？", parts.question());
        assertEquals("", parts.reference());
    }

    @Test
    @DisplayName("空内容返回空串而不是 null")
    void split_nullSafe() {
        MilvusStore.QuestionParts parts = MilvusStore.splitContent(null);

        assertEquals("", parts.question());
        assertEquals("", parts.reference());
    }
}
