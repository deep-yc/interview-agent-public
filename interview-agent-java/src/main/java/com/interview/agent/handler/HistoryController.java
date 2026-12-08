package com.interview.agent.handler;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.interview.agent.agent.Evaluator;
import com.interview.agent.agent.ReviewPlanner;
import com.interview.agent.memory.MySQLStore;
import com.interview.agent.model.EvaluationReport;
import com.interview.agent.model.ReviewPlan;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 历史面试记录查询接口。
 *
 * <p>用户身份来自 Spring Security 上下文（{@code Authorization: Bearer <JWT>} 由
 * {@code JwtAuthenticationFilter} 解析），本类不再手工校验 Token；未登录请求在进入
 * Controller 之前就会被 Security 拦下并返回 401。
 *
 * <ul>
 *   <li>{@code GET /api/history}：当前用户的面试记录列表；</li>
 *   <li>{@code GET /api/history/{sessionId}}：单条记录详情（报告 + 复习计划的 Markdown）。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/history")
@RequiredArgsConstructor
public class HistoryController {

    private final MySQLStore mysqlStore;

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @GetMapping
    public ResponseEntity<?> list(Authentication authentication) {
        String user = resolveUser(authentication);
        if (user == null) {
            return ResponseEntity.status(401).body(Map.of("error", "未登录或 Token 无效"));
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : mysqlStore.listInterviewRecords(user)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sessionId", str(row.get("session_id")));
            item.put("position", str(row.get("position")));
            item.put("score", row.get("overall_score"));
            item.put("createdAt", str(row.get("created_at")));
            items.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("total", items.size());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/{sessionId}")
    public ResponseEntity<?> detail(@PathVariable String sessionId, Authentication authentication) {
        String user = resolveUser(authentication);
        if (user == null) {
            return ResponseEntity.status(401).body(Map.of("error", "未登录或 Token 无效"));
        }

        Map<String, Object> row = mysqlStore.getInterviewRecord(user, sessionId);
        if (row == null) {
            return ResponseEntity.status(404).body(Map.of("error", "记录不存在"));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", str(row.get("session_id")));
        body.put("position", str(row.get("position")));
        body.put("score", row.get("overall_score"));
        body.put("createdAt", str(row.get("created_at")));
        body.put("report", reportMarkdown(str(row.get("report_json"))));
        body.put("reviewPlan", planMarkdown(str(row.get("review_plan_json"))));
        return ResponseEntity.ok(body);
    }

    /** 从 SecurityContext 取用户名，未认证返回 null。 */
    private String resolveUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        String name = authentication.getName();
        return name == null || name.isBlank() || "anonymousUser".equals(name) ? null : name;
    }

    private String reportMarkdown(String json) {
        if (json == null || json.isBlank()) return "";
        try {
            return Evaluator.formatReport(mapper.readValue(json, EvaluationReport.class));
        } catch (Exception e) {
            log.warn("[History] 报告反序列化失败: {}", e.getMessage());
            return "";
        }
    }

    private String planMarkdown(String json) {
        if (json == null || json.isBlank()) return "";
        try {
            return ReviewPlanner.formatReviewPlan(mapper.readValue(json, ReviewPlan.class));
        } catch (Exception e) {
            log.warn("[History] 复习计划反序列化失败: {}", e.getMessage());
            return "";
        }
    }

    private static String str(Object v) {
        return v == null ? "" : v.toString();
    }
}
