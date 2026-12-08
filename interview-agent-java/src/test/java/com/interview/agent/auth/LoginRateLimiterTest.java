package com.interview.agent.auth;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LoginRateLimiterTest {

    @Test
    @DisplayName("窗口内超过上限即拒绝")
    void tryAcquire_blocksAfterLimit() {
        LoginRateLimiter limiter = new LoginRateLimiter(3, 60);
        long now = 1_000_000L;

        assertTrue(limiter.tryAcquire("k", now));
        assertTrue(limiter.tryAcquire("k", now));
        assertTrue(limiter.tryAcquire("k", now));
        assertFalse(limiter.tryAcquire("k", now));
    }

    @Test
    @DisplayName("不同 key 互不影响")
    void tryAcquire_isolatedByKey() {
        LoginRateLimiter limiter = new LoginRateLimiter(1, 60);
        long now = 1_000_000L;

        assertTrue(limiter.tryAcquire("1.1.1.1", now));
        assertFalse(limiter.tryAcquire("1.1.1.1", now));
        assertTrue(limiter.tryAcquire("2.2.2.2", now));
    }

    @Test
    @DisplayName("窗口滑过后恢复额度")
    void tryAcquire_allowsAgainAfterWindow() {
        LoginRateLimiter limiter = new LoginRateLimiter(2, 60);
        long now = 1_000_000L;

        assertTrue(limiter.tryAcquire("k", now));
        assertTrue(limiter.tryAcquire("k", now));
        assertFalse(limiter.tryAcquire("k", now));
        assertTrue(limiter.tryAcquire("k", now + 61_000L));
    }

    @Test
    @DisplayName("登录成功后 reset 可以立刻恢复额度")
    void reset_clearsWindow() {
        LoginRateLimiter limiter = new LoginRateLimiter(1, 60);
        long now = 1_000_000L;

        assertTrue(limiter.tryAcquire("k", now));
        assertFalse(limiter.tryAcquire("k", now));
        limiter.reset("k");
        assertTrue(limiter.tryAcquire("k", now));
    }

    @Test
    @DisplayName("sweep 清掉整体过期的 key")
    void sweep_removesStaleKeys() {
        LoginRateLimiter limiter = new LoginRateLimiter(5, 60);
        long now = 1_000_000L;
        limiter.tryAcquire("k", now);

        limiter.sweep(now + 61_000L);
        // 清理后重新计数，配额回到满值
        assertTrue(limiter.tryAcquire("k", now + 61_000L));
    }
}
