package com.interview.agent.auth;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/**
 * 登录限流的行为测试。
 *
 * <p>旧实现有三个问题，这里逐一锁住：
 * <ol>
 *   <li>登录成功会清空「该 IP」的计数 —— 攻击者登录自己的账号就能无限重置，
 *       然后对任意目标账号继续猜；</li>
 *   <li>只按 IP 限流 —— 换 IP 就能绕过，对同一账号无限尝试；</li>
 *   <li>反代下 {@code remoteAddr} 永远是代理地址 —— 全站共享 10 次，
 *       而直接信任 X-Forwarded-For 又等于关掉限流。</li>
 * </ol>
 */
class AuthControllerRateLimitTest {

    private static final int MAX = 10;

    private JwtService jwtService;
    private AuthController controller;

    @BeforeEach
    void setUp() {
        jwtService = mock(JwtService.class);
        controller = new AuthController(jwtService, new LoginRateLimiter(MAX, 300));
    }

    private static HttpServletRequest request(String remote, String xff) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn(remote);
        when(req.getHeader("X-Forwarded-For")).thenReturn(xff);
        when(req.getHeader("X-Real-IP")).thenReturn(null);
        return req;
    }

    private static AuthController.AuthRequest body(String username, String password) {
        AuthController.AuthRequest r = new AuthController.AuthRequest();
        r.setUsername(username);
        r.setPassword(password);
        return r;
    }

    @Test
    @DisplayName("登录成功不清空 IP 桶：登录自己账号无法重置计数")
    void successDoesNotResetIpBucket() {
        doReturn("token").when(jwtService).login(anyString(), anyString());
        HttpServletRequest req = request("203.0.113.5", null);

        for (int i = 0; i < MAX; i++) {
            ResponseEntity<?> resp = controller.login(body("user" + i, "Passw0rd1"), req);
            assertEquals(200, resp.getStatusCode().value(), "第 " + (i + 1) + " 次登录应成功");
        }

        ResponseEntity<?> blocked = controller.login(body("other", "Passw0rd1"), req);
        assertEquals(429, blocked.getStatusCode().value(),
                "IP 桶已用满时必须 429；若这里返回 200，说明成功登录把 IP 计数清空了");
    }

    @Test
    @DisplayName("换 IP 也打不穿同一账号：账号维度独立限流")
    void accountBucketBlocksAcrossDifferentIps() {
        doThrow(new RuntimeException("认证失败")).when(jwtService).login(anyString(), anyString());

        for (int i = 0; i < MAX; i++) {
            // 每次换一个 IP，IP 桶每次只记 1 次，不会触发
            ResponseEntity<?> resp = controller.login(body("victim", "WrongPass1"), request("198.51.100." + i, null));
            assertEquals(401, resp.getStatusCode().value());
        }

        ResponseEntity<?> blocked = controller.login(body("victim", "WrongPass1"), request("198.51.100.200", null));
        assertEquals(429, blocked.getStatusCode().value(),
                "账号桶用满后，换 IP 也必须被拦住");
    }

    @Test
    @DisplayName("登录成功清空账号桶：本人输错几次后成功登录，计数复位")
    void successResetsAccountBucket() {
        doThrow(new RuntimeException("认证失败")).when(jwtService).login(anyString(), anyString());
        for (int i = 0; i < MAX - 1; i++) {
            controller.login(body("alice", "WrongPass1"), request("198.51.100." + i, null));
        }

        doReturn("token").when(jwtService).login(anyString(), anyString());
        assertEquals(200, controller.login(body("alice", "Passw0rd1"), request("198.51.100.99", null))
                .getStatusCode().value());

        // 复位后应重新拥有完整配额：第 MAX 次失败仍是 401 而不是 429
        doThrow(new RuntimeException("认证失败")).when(jwtService).login(anyString(), anyString());
        for (int i = 0; i < MAX; i++) {
            ResponseEntity<?> resp = controller.login(body("alice", "WrongPass1"), request("198.51.101." + i, null));
            assertEquals(401, resp.getStatusCode().value(), "复位后第 " + (i + 1) + " 次应为认证失败");
        }
    }

    @Test
    @DisplayName("账号键大小写不敏感，避免 Alice/alice 绕过")
    void accountKeyIsCaseInsensitive() {
        assertEquals(AuthController.loginUserKey("Alice"), AuthController.loginUserKey("alice"));
        assertEquals(AuthController.loginUserKey("ALICE"), AuthController.loginUserKey("alice"));
    }

    // ------------------------------------------------------------------
    // 客户端 IP 解析
    // ------------------------------------------------------------------

    @Test
    @DisplayName("直连对端是本机代理时，信任 X-Forwarded-For 的第一个合法 IP")
    void trustsForwardedForOnlyBehindLocalProxy() {
        assertEquals("203.0.113.9",
                AuthController.clientIp(request("127.0.0.1", "203.0.113.9, 10.0.0.1")));
        assertEquals("203.0.113.9",
                AuthController.clientIp(request("::1", "203.0.113.9")));
    }

    @Test
    @DisplayName("直连对端是公网地址时忽略 X-Forwarded-For（防伪造）")
    void ignoresForwardedForFromPublicPeer() {
        assertEquals("198.51.100.7",
                AuthController.clientIp(request("198.51.100.7", "1.2.3.4")));
    }

    @Test
    @DisplayName("X-Forwarded-For 里不是合法 IP 时回退到 remoteAddr")
    void fallsBackWhenForwardedForIsGarbage() {
        assertEquals("127.0.0.1",
                AuthController.clientIp(request("127.0.0.1", "not-an-ip")));
        assertEquals("127.0.0.1",
                AuthController.clientIp(request("127.0.0.1", "evil\" or 1=1")));
    }
}
