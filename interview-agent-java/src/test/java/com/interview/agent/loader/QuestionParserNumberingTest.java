package com.interview.agent.loader;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class QuestionParserNumberingTest {

    @Test
    void stripsMultiLevelSectionNumber() {
        assertEquals("哨兵机制原理是什么？",
                QuestionParser.normalizeContent("6.3 哨兵机制原理是什么？"));
        assertEquals("如何保证 Redis 和 MySQL 数据缓存一致性问题？",
                QuestionParser.normalizeContent("10.1 如何保证 Redis 和 MySQL 数据缓存一致性问题？"));
        assertEquals("分布式事务的常见实现方案有哪些？",
                QuestionParser.normalizeContent("2.3.1 分布式事务的常见实现方案有哪些？"));
    }

    @Test
    void stripsSimpleParenAndChineseNumbering() {
        assertEquals("什么是 Redis 的持久化机制？",
                QuestionParser.normalizeContent("1. 什么是 Redis 的持久化机制？"));
        assertEquals("说一下 MySQL 索引失效的常见场景",
                QuestionParser.normalizeContent("1、说一下 MySQL 索引失效的常见场景"));
        assertEquals("解释一下 RDB 和 AOF 的区别",
                QuestionParser.normalizeContent("（2）解释一下 RDB 和 AOF 的区别"));
        assertEquals("说说你对分布式锁的理解",
                QuestionParser.normalizeContent("第 3 题：说说你对分布式锁的理解"));
    }

    @Test
    void keepsContentWhenStrippingWouldLeaveTooShort() {
        // "1.5 倍…" 里的 1.5 是正文数字而非题号，剥完只剩 8 个字符，应保留原文
        assertEquals("1.5 倍扩容是什么意思",
                QuestionParser.normalizeContent("1.5 倍扩容是什么意思"));
    }

    @Test
    void keepsPlainQuestionUntouched() {
        String q = "哨兵机制原理是什么？";
        assertEquals(q, QuestionParser.normalizeContent(q));
    }
}
