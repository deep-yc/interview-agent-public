package com.interview.agent.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 给底层大模型调用加一层受限重试的装饰器。
 *
 * <p>线路上偶发的 429 / 5xx / 读超时属于可重试错误，直接抛给用户会让一场面试在
 * 中途崩掉；而参数错误、鉴权失败、内容审核这类错误重试多少次都不会成功，重试只会
 * 白白消耗额度和时间。因此只对前一类做指数退避重试（默认 3 次，1s / 2s 起）。
 *
 * <p>流式调用（{@link #stream(Prompt)}）不做重试：重试意味着重新生成，已经吐给前端
 * 的内容无法撤回，容易造成重复输出。
 */
@Slf4j
public class RetryingChatModel implements ChatModel {

    private static final String[] RETRYABLE_HINTS = {
            "429", "too many requests", "rate limit", "500", "502", "503", "504",
            "service unavailable", "temporarily", "timeout", "timed out", "i/o error",
            "connection reset", "connection refused", "broken pipe", "read timed out",
            "overload", "socket"
    };

    private static final String[] NON_RETRYABLE_HINTS = {
            "401", "403", "invalid_api_key", "invalidapikey", "invalid api key",
            "invalid parameter", "data_inspection", "content_filter", "400 bad request"
    };

    private final ChatModel delegate;
    private final int maxAttempts;
    private final long baseBackoffMs;

    public RetryingChatModel(ChatModel delegate, int maxAttempts, long baseBackoffMs) {
        this.delegate = delegate;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.baseBackoffMs = Math.max(0, baseBackoffMs);
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return delegate.call(prompt);
            } catch (RuntimeException e) {
                last = e;
                boolean retryable = isRetryable(e);
                if (attempt >= maxAttempts || !retryable) {
                    log.warn("[LLM] 调用失败（第 {}/{} 次，可重试={}）：{}",
                            attempt, maxAttempts, retryable, rootMessage(e));
                    throw e;
                }
                long delay = baseBackoffMs * (1L << (attempt - 1))
                        + ThreadLocalRandom.current().nextLong(0, Math.max(1, baseBackoffMs / 4));
                log.warn("[LLM] 调用失败（第 {}/{} 次），{}ms 后重试：{}",
                        attempt, maxAttempts, delay, rootMessage(e));
                if (!sleep(delay)) {
                    throw e;
                }
            }
        }
        throw last;
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        return delegate.stream(prompt);
    }

    @Override
    public ChatOptions getDefaultOptions() {
        return delegate.getDefaultOptions();
    }

    static boolean isRetryable(Throwable throwable) {
        String text = collectedMessage(throwable);
        for (String hint : NON_RETRYABLE_HINTS) {
            if (text.contains(hint)) {
                return false;
            }
        }
        for (String hint : RETRYABLE_HINTS) {
            if (text.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    private static String collectedMessage(Throwable throwable) {
        StringBuilder sb = new StringBuilder();
        Throwable current = throwable;
        int guard = 0;
        while (current != null && guard++ < 8) {
            if (current.getMessage() != null) {
                sb.append(current.getMessage()).append(' ');
            }
            current = current.getCause();
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getClass().getSimpleName() + ": " + current.getMessage();
    }

    private static boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
