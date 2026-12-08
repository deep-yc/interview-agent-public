package com.interview.agent.config;

import com.interview.agent.auth.WsTicketService;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;

/**
 * WebSocket 握手鉴权：校验并消费一次性票据，把用户名写入会话属性。
 *
 * <p>校验失败直接返回 401 并中止握手，后续 {@link com.interview.agent.handler.WebSocketHandler}
 * 只信任会话属性里的用户名，不再从 URL 读取 JWT。
 */
@Component
public class WsTicketHandshakeInterceptor implements HandshakeInterceptor {

    /** 会话属性 key：登录用户名。 */
    public static final String ATTR_USER_ID = "userId";

    private final WsTicketService ticketService;

    public WsTicketHandshakeInterceptor(WsTicketService ticketService) {
        this.ticketService = ticketService;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        if (!(request instanceof ServletServerHttpRequest)) {
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            return false;
        }

        String ticket = UriComponentsBuilder.fromUri(request.getURI())
                .build()
                .getQueryParams()
                .getFirst("ticket");

        String username = ticketService.consume(ticket);
        if (username == null) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        attributes.put(ATTR_USER_ID, username);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
        // 无需处理
    }
}
