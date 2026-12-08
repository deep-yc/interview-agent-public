package com.interview.agent.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 登录 / 注册接口的滑动窗口限流（按 IP + 动作）。
 *
 * <p>目的不是防住分布式爆破，而是让单机场景下的密码猜测成本可控：
 * 同一 IP 在窗口期内最多尝试 N 次，超出返回 429。计数在内存中，重启即清空，
 * 多实例部署时应换成 Redis 实现。
 */
@Component
public class LoginRateLimiter {

    private final int maxAttempts;
    private final long windowMs;

    private final Map<String, Deque<Long>> hits = new ConcurrentHashMap<>();
    private final AtomicLong lastSweep = new AtomicLong();

    public LoginRateLimiter(@Value("${app.auth.rate-limit.max-attempts:10}") int maxAttempts,
                            @Value("${app.auth.rate-limit.window-seconds:300}") long windowSeconds) {
        if (maxAttempts <= 0 || windowSeconds <= 0) {
            throw new IllegalArgumentException("限流参数必须为正数");
        }
        this.maxAttempts = maxAttempts;
        this.windowMs = windowSeconds * 1000L;
    }

    /** 记一次尝试；返回 false 表示该 key 在窗口内已超限。 */
    public boolean tryAcquire(String key) {
        return tryAcquire(key, System.currentTimeMillis());
    }

    boolean tryAcquire(String key, long now) {
        Deque<Long> queue = hits.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (queue) {
            while (!queue.isEmpty() && now - queue.peekFirst() >= windowMs) {
                queue.pollFirst();
            }
            if (queue.size() >= maxAttempts) {
                return false;
            }
            queue.addLast(now);
            return true;
        }
    }

    /** 登录成功后清空该 key 的计数。 */
    public void reset(String key) {
        hits.remove(key);
    }

    /** 定期丢弃过期队列，避免 key 无限增长。 */
    public void sweep(long now) {
        long last = lastSweep.get();
        if (now - last < windowMs || !lastSweep.compareAndSet(last, now)) {
            return;
        }
        hits.entrySet().removeIf(entry -> {
            Deque<Long> queue = entry.getValue();
            synchronized (queue) {
                Long head = queue.peekFirst();
                return head == null || now - head >= windowMs;
            }
        });
    }

    int maxAttempts() {
        return maxAttempts;
    }
}
