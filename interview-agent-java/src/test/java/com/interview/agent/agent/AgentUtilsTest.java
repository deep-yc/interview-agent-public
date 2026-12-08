package com.interview.agent.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link AgentUtils#extractJSON(String)} 的解析行为测试。
 * <p>
 * 这是所有 Agent（JD 分析 / 简历匹配 / 出题规划 / 面试评分 / 评估 / 复习规划）共用的
 * 唯一 JSON 提取入口，LLM 输出格式稍有偏差就会在这里被放大成阶段级异常，因此单独锁住。
 */
class AgentUtilsTest {

    @Nested
    @DisplayName("正常输入")
    class NormalCases {

        @Test
        @DisplayName("纯 JSON 原样返回")
        void plainJson() {
            String json = "{\"score\": 85, \"feedback\": \"ok\"}";
            assertEquals(json, AgentUtils.extractJSON(json));
        }

        @Test
        @DisplayName("前后有说明文字时只取 JSON 对象")
        void stripsSurroundingProse() {
            String text = "好的，下面是评分结果：\n{\"score\": 90}\n希望有帮助！";
            assertEquals("{\"score\": 90}", AgentUtils.extractJSON(text));
        }

        @Test
        @DisplayName("Markdown 代码块包裹（```json）时去掉围栏")
        void markdownFence() {
            String text = "```json\n{\"score\": 70}\n```";
            assertEquals("{\"score\": 70}", AgentUtils.extractJSON(text));
        }

        @Test
        @DisplayName("Markdown 代码块包裹（无语言标记）时去掉围栏")
        void markdownFenceWithoutLanguage() {
            String text = "```\n{\"a\": 1}\n```";
            assertEquals("{\"a\": 1}", AgentUtils.extractJSON(text));
        }

        @Test
        @DisplayName("缩进与换行保留，嵌套对象完整返回")
        void nestedObject() {
            String text = "结果：\n{\n  \"a\": {\n    \"b\": [1, 2]\n  }\n}";
            String expected = "{\n  \"a\": {\n    \"b\": [1, 2]\n  }\n}";
            assertEquals(expected, AgentUtils.extractJSON(text));
        }

        @Test
        @DisplayName("字符串字面量里的花括号不影响截取边界")
        void bracesInsideStringLiteral() {
            String json = "{\"feedback\": \"用 if {} else {} 举例\"}";
            assertEquals(json, AgentUtils.extractJSON(json));
        }
    }

    @Nested
    @DisplayName("边界与异常输入")
    class EdgeCases {

        @Test
        @DisplayName("null 原样返回 null")
        void nullInput() {
            assertNull(AgentUtils.extractJSON(null));
        }

        @Test
        @DisplayName("空串原样返回")
        void emptyInput() {
            assertEquals("", AgentUtils.extractJSON(""));
        }

        @Test
        @DisplayName("没有任何花括号时原样返回（交给 Jackson 报真实错误）")
        void noBraces() {
            String text = "抱歉，我无法回答";
            assertEquals(text, AgentUtils.extractJSON(text));
        }

        @Test
        @DisplayName("只有左花括号（JSON 被截断）时原样返回")
        void onlyOpenBrace() {
            String text = "{\"score\": 85";
            assertEquals(text, AgentUtils.extractJSON(text));
        }

        @Test
        @DisplayName("只有右花括号时原样返回")
        void onlyCloseBrace() {
            String text = "score\": 85}";
            assertEquals(text, AgentUtils.extractJSON(text));
        }

        @Test
        @DisplayName("两个 JSON 块时取第一个 { 到最后一个 }（文档化的已知行为）")
        void twoJsonBlocks() {
            String text = "{\"a\": 1}\n\n补充说明\n\n{\"b\": 2}";
            // 当前实现按「第一个 { 到最后一个 }」截取，会得到两个对象拼在一起；
            // 这里固化行为，避免未来无意改变边界策略而不自知。
            assertEquals("{\"a\": 1}\n\n补充说明\n\n{\"b\": 2}", AgentUtils.extractJSON(text));
        }

        @Test
        @DisplayName("说明文字里出现成对花括号时会把说明一并截进来（当前实现的已知缺陷）")
        void proseWithPairedBracesBeforeJson() {
            String text = "用 {A} 表示占位符，结果是 {\"ok\": true}";
            // 第一个 { 是说明文字里的 {A}，最后一个 } 是 JSON 的结尾，
            // extractJSON 会把中间整段都给出来；调用方必须自己再校验/重试。
            // 这里固化「它做不到什么」，而不是假装它能做到。
            assertEquals("{A} 表示占位符，结果是 {\"ok\": true}", AgentUtils.extractJSON(text));
        }

        @Test
        @DisplayName("不修改入参")
        void doesNotMutateInput() {
            String text = "前缀 {\"a\": 1} 后缀";
            String out = AgentUtils.extractJSON(text);
            assertEquals("{\"a\": 1}", out);
            assertEquals("前缀 {\"a\": 1} 后缀", text);
        }
    }
}
