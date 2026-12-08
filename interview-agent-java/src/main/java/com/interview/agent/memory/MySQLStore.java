package com.interview.agent.memory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.annotation.PostConstruct;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * MySQL 存储层
 * 使用 JPA EntityManager 执行原生 SQL，表结构对已有数据保持兼容。
 */
@Slf4j
@Component
public class MySQLStore {

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    // SQL 提成常量：生产代码与集成测试共用同一份语句，避免测试里的 SQL 和线上漂移。

    static final String DDL_USER_PROFILES = """
            CREATE TABLE IF NOT EXISTS user_profiles (
                user_id VARCHAR(128) PRIMARY KEY,
                name VARCHAR(256) DEFAULT '',
                skill_level JSON,
                weak_points JSON,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    static final String DDL_INTERVIEW_RECORDS = """
            CREATE TABLE IF NOT EXISTS interview_records (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                user_id VARCHAR(128) NOT NULL,
                session_id VARCHAR(128) NOT NULL UNIQUE,
                position VARCHAR(256) DEFAULT '',
                overall_score DOUBLE DEFAULT 0,
                report_json MEDIUMTEXT,
                review_plan_json MEDIUMTEXT,
                created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                INDEX idx_user_id (user_id),
                INDEX idx_session_id (session_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    static final String SQL_UPSERT_PROFILE = """
            INSERT INTO user_profiles (user_id, name, skill_level, weak_points)
            VALUES (:userId, :name, :skillLevel, :weakPoints)
            ON DUPLICATE KEY UPDATE
                name = VALUES(name),
                skill_level = VALUES(skill_level),
                weak_points = VALUES(weak_points),
                updated_at = NOW()
            """;

    static final String SQL_INSERT_RECORD = """
            INSERT INTO interview_records (user_id, session_id, position, overall_score, report_json, review_plan_json)
            VALUES (:userId, :sessionId, :position, :score, :report, :reviewPlan)
            """;

    /**
     * 初始化建表。
     * Spring Data JPA 的 ddl-auto 只处理 @Entity 的 users 表；user_profiles / interview_records
     * 是用原生 SQL 操作的非实体表，必须在此显式建表。
     * 用 JdbcTemplate 执行 DDL（自带连接、自动提交），避免 @PostConstruct 上 @Transactional
     * 自调用代理不生效导致的 TransactionRequired 问题。
     */
    @PostConstruct
    public void migrate() {
        try {
            jdbcTemplate.execute(DDL_USER_PROFILES);
            jdbcTemplate.execute(DDL_INTERVIEW_RECORDS);
            log.info("[MySQLStore] 表结构就绪");
        } catch (Exception e) {
            log.warn("[MySQLStore] 建表异常（可能已存在）: {}", e.getMessage());
        }
    }

    /**
     * 保存用户画像。
     *
     * <p>注意：这里**不能**在方法内 catch 掉异常。方法带 {@code @Transactional}，
     * 内部吞掉 SQLException 会让事务"成功提交"一次空写，调用方以为存进去了，
     * 而 DB 里永远是旧值——这种静默丢数据在日志里只留一行 error，极难发现。
     * 现在异常向上抛：事务回滚，由调用方决定是否降级（编排器对记忆写入是 best-effort）。
     */
    @Transactional
    public void saveProfile(UserProfile profile) {
        String skillLevelJson;
        String weakPointsJson;
        try {
            skillLevelJson = objectMapper.writeValueAsString(profile.getSkillLevel());
            weakPointsJson = objectMapper.writeValueAsString(profile.getWeakPoints());
        } catch (Exception e) {
            throw new IllegalStateException("序列化用户画像失败: " + e.getMessage(), e);
        }

        entityManager.createNativeQuery(SQL_UPSERT_PROFILE)
        .setParameter("userId", profile.getUserId())
        .setParameter("name", profile.getName() != null ? profile.getName() : "")
        .setParameter("skillLevel", skillLevelJson)
        .setParameter("weakPoints", weakPointsJson)
        .executeUpdate();
    }

    public UserProfile loadProfile(String userId) {
        try {
            @SuppressWarnings("unchecked")
            List<Object[]> results = entityManager.createNativeQuery(
                "SELECT user_id, name, skill_level, weak_points FROM user_profiles WHERE user_id = :userId"
            ).setParameter("userId", userId).getResultList();

            if (results.isEmpty()) return null;

            Object[] row = results.get(0);
            UserProfile profile = new UserProfile();
            profile.setUserId((String) row[0]);
            profile.setName((String) row[1]);

            if (row[2] != null) {
                profile.setSkillLevel(objectMapper.readValue(row[2].toString(),
                        new TypeReference<Map<String, String>>() {}));
            }
            if (row[3] != null) {
                profile.setWeakPoints(objectMapper.readValue(row[3].toString(),
                        new TypeReference<List<UserProfile.WeakPoint>>() {}));
            }

            return profile;
        } catch (Exception e) {
            log.error("[MySQLStore] 加载 Profile 失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 保存面试记录（报告 + 复习计划）。异常向上抛出，理由同 {@link #saveProfile}：
     * 事务内吞异常等于让「写失败」变成「写成功」。
     */
    @Transactional
    public void saveInterviewRecord(String userId, UserProfile.InterviewRecord record,
                                     String reportJson, String reviewPlanJson) {
        entityManager.createNativeQuery(SQL_INSERT_RECORD)
        .setParameter("userId", userId)
        .setParameter("sessionId", record.getSessionId())
        .setParameter("position", record.getPosition())
        .setParameter("score", record.getOverallScore())
        .setParameter("report", reportJson)
        .setParameter("reviewPlan", reviewPlanJson)
        .executeUpdate();
    }

    /**
     * 查询某用户的面试记录列表（按时间倒序，最多 100 条）。
     * 供 /api/history 使用。
     */
    public List<Map<String, Object>> listInterviewRecords(String userId) {
        try {
            return jdbcTemplate.queryForList("""
                SELECT id, session_id, position, overall_score, created_at
                FROM interview_records
                WHERE user_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT 100
            """, userId);
        } catch (Exception e) {
            log.error("[MySQLStore] 查询面试记录列表失败: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 查询单条面试记录（含报告与复习计划的原始 JSON），查不到返回 null。
     */
    public Map<String, Object> getInterviewRecord(String userId, String sessionId) {
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT id, session_id, position, overall_score, report_json, review_plan_json, created_at
                FROM interview_records
                WHERE user_id = ? AND session_id = ?
                LIMIT 1
            """, userId, sessionId);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (Exception e) {
            log.error("[MySQLStore] 查询面试记录失败: {}", e.getMessage());
            return null;
        }
    }
}
