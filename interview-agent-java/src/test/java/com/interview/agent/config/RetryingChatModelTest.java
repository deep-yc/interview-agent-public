package com.interview.agent.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 重试策略的边界：可重试错误才重试、不可重试错误立刻失败、重试次数有上限。
 */
class RetryingChatModelTest {

    private static final class StubChatModel implements ChatModel {
        private final Deque<RuntimeException> failures = new ArrayDeque<>();
        private int calls;

        StubChatModel(RuntimeException... errors) {
            failures.addAll(Arrays.asList(errors));
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            calls++;
            if (!failures.isEmpty()) {
                throw failures.poll();
            }
            return new ChatResponse(List.of());
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.empty();
        }
    }

    @Test
    @DisplayName("429 连续失败两次后第三次成功")
    void call_retriesTransientFailure() {
        StubChatModel delegate = new StubChatModel(
                new RuntimeException("429 Too Many Requests"),
                new RuntimeException("503 Service Unavailable"));
        RetryingChatModel model = new RetryingChatModel(delegate, 3, 1);

        assertNotNull(model.call(new Prompt("hi")));
        assertEquals(3, delegate.calls);
    }

    @Test
    @DisplayName("401 鉴权失败不重试")
    void call_doesNotRetryAuthFailure() {
        StubChatModel delegate = new StubChatModel(new RuntimeException("401 Unauthorized"));
        RetryingChatModel model = new RetryingChatModel(delegate, 3, 1);

        assertThrows(RuntimeException.class, () -> model.call(new Prompt("hi")));
        assertEquals(1, delegate.calls);
    }

    @Test
    @DisplayName("持续失败时尝试次数不超过上限")
    void call_stopsAfterMaxAttempts() {
        StubChatModel delegate = new StubChatModel(
                new RuntimeException("502 Bad Gateway"),
                new RuntimeException("502 Bad Gateway"),
                new RuntimeException("502 Bad Gateway"),
                new RuntimeException("502 Bad Gateway"));
        RetryingChatModel model = new RetryingChatModel(delegate, 3, 1);

        assertThrows(RuntimeException.class, () -> model.call(new Prompt("hi")));
        assertEquals(3, delegate.calls);
    }

    @Test
    @DisplayName("错误分类：瞬时错误可重试，参数/鉴权/审核类不可重试")
    void isRetryable_classification() {
        assertTrue(RetryingChatModel.isRetryable(new RuntimeException("Read timed out")));
        assertTrue(RetryingChatModel.isRetryable(new RuntimeException("Connection reset by peer")));
        assertTrue(RetryingChatModel.isRetryable(new RuntimeException("engine overload")));

        assertFalse(RetryingChatModel.isRetryable(new RuntimeException("InvalidParameter: bad input")));
        assertFalse(RetryingChatModel.isRetryable(new RuntimeException("DataInspection failed")));
        assertFalse(RetryingChatModel.isRetryable(new RuntimeException("401 unauthorized")));
    }

    @Test
    @DisplayName("嵌套异常的根因也会参与判定")
    void isRetryable_looksIntoCause() {
        RuntimeException wrapped = new RuntimeException("wrapper",
                new IllegalStateException("503 Service Unavailable"));
        assertTrue(RetryingChatModel.isRetryable(wrapped));
    }
}
