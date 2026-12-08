package com.interview.agent.memory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 画像缓存的容量上限测试。
 * <p>
 * 这个 Map 是纯加速缓存（miss 了会从 Redis/MySQL 重新加载），但原实现永不淘汰：
 * 长期运行 + 用户增长会让它无限涨。这里锁住「超限会淘汰」且「淘汰后仍能重新加载」。
 */
class LongTermMemoryCacheTest {

    @Test
    @DisplayName("缓存超过上限时按最久未活动淘汰")
    void evictsWhenOversized() {
        LongTermMemory memory = new LongTermMemory(null, 2);

        memory.getProfile("u1");
        memory.getProfile("u2");
        memory.getProfile("u3");

        assertTrue(memory.cachedProfileCount() <= 2,
                "上限为 2 时缓存不应超过 2，实际: " + memory.cachedProfileCount());
    }

    @Test
    @DisplayName("被淘汰的用户再次访问能重新建出画像（淘汰不影响正确性）")
    void evictedUserIsReloadable() {
        LongTermMemory memory = new LongTermMemory(null, 1);

        UserProfile first = memory.getProfile("u1");
        assertNotNull(first);
        // 再塞几个，把 u1 挤出去
        memory.getProfile("u2");
        memory.getProfile("u3");

        UserProfile again = memory.getProfile("u1");
        assertNotNull(again, "缓存淘汰后应能重新加载/重建，而不是返回 null");
        assertTrue("u1".equals(again.getUserId()));
        assertNotNull(again.getWeakPoints());
    }

    @Test
    @DisplayName("上限非法时回退到默认值，不会退化成 0 容量")
    void invalidCapFallsBackToDefault() {
        LongTermMemory memory = new LongTermMemory(null, 0);
        memory.getProfile("u1");
        assertTrue(memory.cachedProfileCount() >= 1);
    }
}
