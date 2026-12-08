package com.interview.agent.config;

import com.interview.agent.handler.WebSocketHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

import java.util.Arrays;

/**
 * WebSocket 配置：握手鉴权、来源白名单、消息缓冲区。
 *
 * <p>握手前由 {@link WsTicketHandshakeInterceptor} 校验一次性票据，失败直接 401；
 * 来源限制与 CORS 使用同一份白名单配置，避免出现「HTTP 防了、WS 没防」的缺口。
 */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final WebSocketHandler webSocketHandler;
    private final WsTicketHandshakeInterceptor handshakeInterceptor;
    private final String[] allowedOrigins;

    public WebSocketConfig(WebSocketHandler webSocketHandler,
                           WsTicketHandshakeInterceptor handshakeInterceptor,
                           @Value("${app.cors.allowed-origins}") String allowedOrigins) {
        this.webSocketHandler = webSocketHandler;
        this.handshakeInterceptor = handshakeInterceptor;
        this.allowedOrigins = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .toArray(String[]::new);
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(webSocketHandler, "/ws")
                .addInterceptors(handshakeInterceptor)
                .setAllowedOrigins(allowedOrigins);
    }

    /**
     * 放大 WebSocket 消息缓冲区，并设定空闲超时。
     *
     * <p>题库文件（MD/PDF/TXT）经 base64 编码后通过 WebSocket 的 upload_questions 消息上传，
     * 体积常达几百 KB 到数 MB，而 Spring/Tomcat 默认单条文本消息上限仅 8KB——超限会导致后端
     * 直接关闭连接，前端表现为上传失败、控制台刷 EPIPE。这里放大到 32MB 以支持大题库上传。
     *
     * <p>空闲超时 10 分钟必须与前端心跳配合看：单题作答上限是 30 分钟
     * （{@code WS_ANSWER_TIMEOUT_SECONDS}），但等待期间两端本来没有任何报文，
     * 若只设 10 分钟空闲超时，用户思考到第 10 分钟就会被 Tomcat 断开、面试被误判为「用户终止」。
     * 因此前端 {@code WSClient} 每 25 秒发一次 {@code ping}、后端回 {@code pong}，
     * 让连接在长时间等待作答时保持活跃；即使浏览器把后台标签页的定时器节流到 1 分钟一次，
     * 仍远小于这里的 10 分钟。这个值同时是「心跳彻底失效」时的兜底。
     */
    @Bean
    public ServletServerContainerFactoryBean createWebSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(32 * 1024 * 1024);
        container.setMaxBinaryMessageBufferSize(32 * 1024 * 1024);
        container.setMaxSessionIdleTimeout(600_000L);
        return container;
    }
}
