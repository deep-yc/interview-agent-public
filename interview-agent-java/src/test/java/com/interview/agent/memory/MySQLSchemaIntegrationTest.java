package com.interview.agent.memory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 MySQL 上的 schema 与写入语句验证（Testcontainers）。
 *
 * <p>为什么需要：{@code user_profiles} / {@code interview_records} 是原生 SQL 维护的非实体表，
 * 列名、类型、唯一约束只存在于字符串里——写错一个列名，单元测试全绿，线上第一次保存才炸。
 * 这里用容器起一个真实 MySQL 8.0，执行生产代码里**同一份** SQL 常量（{@code MySQLStore.SQL_*}），
 * 所以能真正拦住「测试里的 SQL 和线上漂移」。
 *
 * <p>本机没有 Docker 时整个类自动跳过（{@code disabledWithoutDocker = true}），不会让本地构建变红；
 * CI 上只要 runner 有 Docker 就会真正执行。
 */
@Testcontainers(disabledWithoutDocker = true)
class MySQLSchemaIntegrationTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("interview_agent")
            .withUsername("test")
            .withPassword("test");

    private static JdbcTemplate jdbc() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        return new JdbcTemplate(ds);
    }

    private static NamedParameterJdbcTemplate named(JdbcTemplate jdbc) {
        return new NamedParameterJdbcTemplate(jdbc.getDataSource());
    }

    private static MySQLStore storeWith(JdbcTemplate jdbc) {
        MySQLStore store = new MySQLStore();
        ReflectionTestUtils.setField(store, "jdbcTemplate", jdbc);
        return store;
    }

    private static Map<String, Object> profileParams(String userId, String name) {
        Map<String, Object> p = new HashMap<>();
        p.put("userId", userId);
        p.put("name", name);
        p.put("skillLevel", "{\"java\":\"advanced\"}");
        p.put("weakPoints", "[{\"topic\":\"jvm\",\"score\":40}]");
        return p;
    }

    private static Map<String, Object> recordParams(String userId, String sessionId) {
        Map<String, Object> r = new HashMap<>();
        r.put("userId", userId);
        r.put("sessionId", sessionId);
        r.put("position", "Java 后端");
        r.put("score", 82.5);
        r.put("report", "{\"overall\":82.5}");
        r.put("reviewPlan", "{\"items\":[]}");
        return r;
    }

    @Test
    @DisplayName("建表可重复执行，且两张表与索引都真实存在")
    void migrateIsIdempotentAndCreatesSchema() {
        JdbcTemplate jdbc = jdbc();
        MySQLStore store = storeWith(jdbc);

        store.migrate();
        store.migrate();   // 第二次必须是幂等的

        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name IN ('user_profiles','interview_records')
                """, Integer.class));

        // 写入语句依赖的列必须都在（列名拼错时这里会直接暴露）
        assertTrue(jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'user_profiles'
                  AND column_name IN ('user_id','name','skill_level','weak_points','created_at','updated_at')
                """, Integer.class) == 6);

        assertTrue(jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'interview_records'
                  AND column_name IN ('id','user_id','session_id','position','overall_score',
                                      'report_json','review_plan_json','created_at')
                """, Integer.class) == 8);
    }

    @Test
    @DisplayName("画像保存走 ON DUPLICATE KEY UPDATE：同一用户重复保存只有一行")
    void profileUpsertWorks() {
        JdbcTemplate jdbc = jdbc();
        storeWith(jdbc).migrate();
        NamedParameterJdbcTemplate named = named(jdbc);

        named.update(MySQLStore.SQL_UPSERT_PROFILE, profileParams("u1", "第一次"));
        named.update(MySQLStore.SQL_UPSERT_PROFILE, profileParams("u1", "第二次"));

        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM user_profiles", Integer.class));
        assertEquals("第二次", jdbc.queryForObject(
                "SELECT name FROM user_profiles WHERE user_id = ?", String.class, "u1"));
        // JSON 列可用 JSON 函数读取
        assertEquals("advanced", jdbc.queryForObject(
                "SELECT JSON_UNQUOTE(JSON_EXTRACT(skill_level, '$.java')) FROM user_profiles WHERE user_id = 'u1'",
                String.class));
    }

    @Test
    @DisplayName("面试记录可写入且 session_id 唯一约束生效")
    void interviewRecordInsertAndUniqueConstraint() {
        JdbcTemplate jdbc = jdbc();
        storeWith(jdbc).migrate();
        NamedParameterJdbcTemplate named = named(jdbc);

        named.update(MySQLStore.SQL_INSERT_RECORD, recordParams("u1", "session-1"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM interview_records", Integer.class));
        assertEquals(82.5, jdbc.queryForObject(
                "SELECT overall_score FROM interview_records WHERE session_id = 'session-1'", Double.class));

        // 同一 session_id 再插必须失败（幂等/重复提交保护靠这个约束）
        assertThrows(DataAccessException.class,
                () -> named.update(MySQLStore.SQL_INSERT_RECORD, recordParams("u1", "session-1")));
    }
}
