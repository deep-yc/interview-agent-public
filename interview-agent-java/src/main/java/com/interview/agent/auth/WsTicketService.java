package com.interview.agent.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 一次性 WebSocket 握手票据。
 *
 * <p>浏览器无法给 {@code WebSocket} 加自定义请求头，早期实现把 JWT 直接放在
 * {@code ws://...?token=} 上，URL 会进入反向代理访问日志、浏览器历史与 Referer，
 * 长期有效的 JWT 一旦泄漏即可被重放。这里改为：
 * <ol>
 *   <li>前端先用 Bearer Token 调 {@code POST /api/ws-ticket} 换一张票据；</li>
 *   <li>票据 60 秒过期、只能消费一次，且仅用于握手；</li>
 *   <li>握手拦截器消费票据后把用户名写入会话属性，JWT 不再出现在 URL 里。</li>
 * </ol>
 */
@Service
public class WsTicketService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private record Ticket(String username, Instant expiresAt) {
        boolean expired(Instant now) {
            return !now.isBefore(expiresAt);
        }
    }

    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();
    private final Duration ttl;

    public WsTicketService(@Value("${app.ws.ticket-ttl-seconds:60}") long ttlSeconds) {
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ws ticket ttl 必须为正数");
        }
        this.ttl = Duration.ofSeconds(ttlSeconds);
    }

    /** 为已登录用户签发一张票据。 */
    public String issue(String username) {
        Instant now = Instant.now();
        purgeExpired(now);

        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);

        tickets.put(ticket, new Ticket(username, now.plus(ttl)));
        return ticket;
    }

    /** 消费票据：不存在、已使用或已过期都返回 null。 */
    public String consume(String ticket) {
        if (ticket == null || ticket.isBlank()) {
            return null;
        }
        Ticket found = tickets.remove(ticket);
        if (found == null || found.expired(Instant.now())) {
            return null;
        }
        return found.username();
    }

    public long ttlSeconds() {
        return ttl.toSeconds();
    }

    private void purgeExpired(Instant now) {
        tickets.entrySet().removeIf(e -> e.getValue().expired(now));
    }

    /** 仅供测试：直接写入一张已过期的票据。 */
    void putExpired(String ticket, String username) {
        tickets.put(ticket, new Ticket(username, Instant.now().minusSeconds(1)));
    }
}
