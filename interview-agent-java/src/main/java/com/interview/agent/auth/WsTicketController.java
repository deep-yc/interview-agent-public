package com.interview.agent.auth;

import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * WebSocket 握手票据签发接口。
 *
 * <p>{@code POST /api/ws-ticket} 需要携带 {@code Authorization: Bearer <JWT>}，
 * 返回一次性票据与有效期；前端随后用 {@code ws://host/ws?ticket=...} 建连。
 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class WsTicketController {

    private final WsTicketService wsTicketService;

    @PostMapping("/ws-ticket")
    public ResponseEntity<?> issue(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ticket", wsTicketService.issue(authentication.getName()));
        body.put("expiresIn", wsTicketService.ttlSeconds());
        return ResponseEntity.ok(body);
    }
}
