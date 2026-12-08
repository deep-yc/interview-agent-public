package com.interview.agent.config;

import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 把容器里的 {@link ChatModel} 统一包装成 {@link RetryingChatModel}。
 *
 * <p>用后置处理器而不是在每个 Agent 里手工包装，好处是新增 Agent 时不会漏掉重试策略；
 * 已经包装过的实例会跳过，避免重复装饰。
 */
@Component
@RequiredArgsConstructor
public class ChatModelRetryPostProcessor implements BeanPostProcessor {

    private final Environment environment;

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (!(bean instanceof ChatModel chatModel) || bean instanceof RetryingChatModel) {
            return bean;
        }
        int maxAttempts = environment.getProperty("app.llm.retry.max-attempts", Integer.class, 3);
        long baseBackoffMs = environment.getProperty("app.llm.retry.base-backoff-ms", Long.class, 1000L);
        return new RetryingChatModel(chatModel, maxAttempts, baseBackoffMs);
    }
}
