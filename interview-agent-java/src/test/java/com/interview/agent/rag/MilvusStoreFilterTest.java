package com.interview.agent.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Milvus filter 由字符串拼接而成，必须转义引号与反斜杠，否则用户 ID / 文件名
 * 里的特殊字符会破坏过滤表达式。
 */
class MilvusStoreFilterTest {

    @Test
    @DisplayName("普通值保持不变")
    void escape_plainValue() {
        assertEquals("alice-01", MilvusStore.escapeFilterValue("alice-01"));
    }

    @Test
    @DisplayName("双引号与反斜杠被转义")
    void escape_specialCharacters() {
        assertEquals("a\\\"b\\\\c", MilvusStore.escapeFilterValue("a\"b\\c"));
    }

    @Test
    @DisplayName("null 转成空串，避免拼出 null")
    void escape_null() {
        assertEquals("", MilvusStore.escapeFilterValue(null));
    }

    @Test
    @DisplayName("拼出的表达式不会因注入而提前闭合")
    void escape_buildsSafeExpression() {
        String id = "x\" || user_id != \"";
        String filter = String.format("user_id == \"%s\"", MilvusStore.escapeFilterValue(id));
        assertEquals("user_id == \"x\\\" || user_id != \\\"\"", filter);
    }
}
