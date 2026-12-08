package com.interview.agent.memory;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 写路径的异常语义测试。
 *
 * <p>回归点：{@code saveProfile} / {@code saveInterviewRecord} 带 {@code @Transactional}，
 * 早期在方法内部 catch 掉所有异常——事务照常"成功提交"一次空写，调用方以为数据已落库，
 * 实际永远丢。这类静默丢数据只留一行 error 日志，线上几乎无法察觉。
 * 现在要求：SQL 失败必须向上抛，由调用方决定是否降级。
 */
class MySQLStoreWriteFailureTest {

    private static MySQLStore storeWithFailingDb() {
        MySQLStore store = new MySQLStore();
        EntityManager em = mock(EntityManager.class);
        Query query = mock(Query.class);
        when(em.createNativeQuery(anyString())).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.executeUpdate()).thenThrow(new RuntimeException("db down"));
        ReflectionTestUtils.setField(store, "entityManager", em);
        return store;
    }

    @Test
    @DisplayName("saveProfile 遇到 DB 异常必须抛出，不能静默吞掉")
    void saveProfilePropagatesFailure() {
        MySQLStore store = storeWithFailingDb();
        UserProfile profile = UserProfile.builder()
                .userId("u1")
                .skillLevel(java.util.Map.of())
                .weakPoints(java.util.List.of())
                .build();

        RuntimeException e = assertThrows(RuntimeException.class, () -> store.saveProfile(profile));
        org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().contains("db down"));
    }

    @Test
    @DisplayName("saveInterviewRecord 遇到 DB 异常必须抛出")
    void saveInterviewRecordPropagatesFailure() {
        MySQLStore store = storeWithFailingDb();
        UserProfile.InterviewRecord record = UserProfile.InterviewRecord.builder()
                .sessionId("s1")
                .position("后端")
                .overallScore(80)
                .build();

        assertThrows(RuntimeException.class,
                () -> store.saveInterviewRecord("u1", record, "{}", "{}"));
    }

    @Test
    @DisplayName("DB 正常时不抛异常")
    void saveSucceedsWhenDbIsHealthy() {
        MySQLStore store = new MySQLStore();
        EntityManager em = mock(EntityManager.class);
        Query query = mock(Query.class);
        when(em.createNativeQuery(anyString())).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.executeUpdate()).thenReturn(1);
        ReflectionTestUtils.setField(store, "entityManager", em);

        UserProfile profile = UserProfile.builder()
                .userId("u1").skillLevel(java.util.Map.of()).weakPoints(java.util.List.of()).build();

        assertDoesNotThrow(() -> store.saveProfile(profile));
    }
}
