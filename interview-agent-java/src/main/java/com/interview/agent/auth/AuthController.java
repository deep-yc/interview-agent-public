package com.interview.agent.auth;

import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * 注册 / 登录接口。
 *
 * <p>安全约束：
 * <ul>
 *   <li>用户名 3–32 位字母、数字、下划线或短横线；密码 8–64 位且必须同时包含字母和数字；</li>
 *   <li>同一 IP 在窗口期内尝试次数受限（默认 10 次 / 5 分钟），超出返回 429；</li>
 *   <li>登录失败统一返回「用户名或密码错误」，不区分「用户不存在」与「密码错误」，避免用户名枚举。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class AuthController {

    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{3,32}$");
    private static final Pattern PASSWORD_PATTERN = Pattern.compile("^(?=.*[A-Za-z])(?=.*\\d).{8,64}$");

    private final JwtService jwtService;
    private final LoginRateLimiter rateLimiter;

    @PostMapping("/register")
    public ResponseEntity<?> register(@RequestBody AuthRequest request, HttpServletRequest http) {
        rateLimiter.sweep(System.currentTimeMillis());
        if (!rateLimiter.tryAcquire("register:" + clientIp(http))) {
            return tooManyRequests();
        }

        String username = request.getUsername() == null ? "" : request.getUsername().trim();
        String password = request.getPassword() == null ? "" : request.getPassword();

        String validationError = validate(username, password);
        if (validationError != null) {
            return ResponseEntity.badRequest().body(Map.of("error", validationError));
        }

        try {
            String token = jwtService.register(username, password);
            log.info("[Auth] 注册成功: {}", username);
            return ResponseEntity.ok(Map.of("token", token, "username", username));
        } catch (IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            log.warn("[Auth] 注册失败: {}", e.getMessage());
            return ResponseEntity.badRequest().body(Map.of("error", "注册失败，请稍后重试"));
        }
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody AuthRequest request, HttpServletRequest http) {
        rateLimiter.sweep(System.currentTimeMillis());
        String ip = clientIp(http);

        String username = request.getUsername() == null ? "" : request.getUsername().trim();
        String password = request.getPassword() == null ? "" : request.getPassword();
        if (username.isEmpty() || password.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "用户名和密码不能为空"));
        }

        // 两个维度都限：IP 桶防单机爆破，账号桶防「换 IP 打同一个账号」。
        // 只用 IP 时，攻击者换代理即可无限猜；只按账号时，攻击者可以拿一个账号把
        // 别人锁死（账号锁死是有意的取舍，见 README 的已知限制）。
        if (!rateLimiter.tryAcquire(loginIpKey(ip)) || !rateLimiter.tryAcquire(loginUserKey(username))) {
            return tooManyRequests();
        }

        try {
            String token = jwtService.login(username, password);
            // 只清账号桶：清 IP 桶会让攻击者用「登录自己的账号」把 IP 计数归零，
            // 从而对任意目标账号无限尝试（这是旧实现的漏洞）。
            rateLimiter.reset(loginUserKey(username));
            log.info("[Auth] 登录成功: {}", username);
            return ResponseEntity.ok(Map.of("token", token, "username", username));
        } catch (Exception e) {
            log.info("[Auth] 登录失败: username={}, reason={}", username, e.getMessage());
            return ResponseEntity.status(401).body(Map.of("error", "用户名或密码错误"));
        }
    }

    /** 登录 IP 维度限流键。 */
    static String loginIpKey(String ip) {
        return "login:ip:" + ip;
    }

    /** 登录账号维度限流键（用户名大小写不敏感）。 */
    static String loginUserKey(String username) {
        return "login:user:" + (username == null ? "" : username.toLowerCase(java.util.Locale.ROOT));
    }

    private static String validate(String username, String password) {
        if (username.isEmpty() || password.isEmpty()) {
            return "用户名和密码不能为空";
        }
        if (!USERNAME_PATTERN.matcher(username).matches()) {
            return "用户名需为 3-32 位字母、数字、下划线或短横线";
        }
        if (!PASSWORD_PATTERN.matcher(password).matches()) {
            return "密码需为 8-64 位，且同时包含字母和数字";
        }
        return null;
    }

    private static ResponseEntity<?> tooManyRequests() {
        return ResponseEntity.status(429)
                .body(Map.of("error", "尝试过于频繁，请 5 分钟后再试"));
    }

    /**
     * 客户端 IP，用于限流键。
     *
     * <p>默认只取 TCP 层 {@code remoteAddr}——{@code X-Forwarded-For} 可被客户端任意伪造，
     * 直接采信等于把限流关掉。
     *
     * <p>但项目文档化的拓扑是「前端 Vite / nginx 反代到 9090」，此时 {@code remoteAddr}
     * 永远是代理地址，所有用户共享一个桶（10 次耗尽后全站都登不上）。折中做法：
     * <b>只有当直连对端是本机回环地址</b>（即代理就跑在本机）时，才信任
     * {@code X-Forwarded-For} 的第一个地址，并且要求它必须是合法的 IP 字面量。
     * 对端是公网地址时依旧只认 {@code remoteAddr}，避免伪造绕过。
     *
     * <p>包级可见，便于单测覆盖「直连 / 本机代理 / 伪造头」三种情况。
     */
    static String clientIp(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        if (remote == null || remote.isBlank()) {
            return "unknown";
        }
        if (!isLoopback(remote)) {
            return remote;
        }
        String forwarded = firstForwardedFor(request.getHeader("X-Forwarded-For"));
        if (forwarded != null) {
            return forwarded;
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && isIpLiteral(realIp.trim())) {
            return realIp.trim();
        }
        return remote;
    }

    /** 取 X-Forwarded-For 链里第一个合法 IP；不合法时返回 null（避免任意字符串进入限流键）。 */
    private static String firstForwardedFor(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        for (String part : header.split(",")) {
            String candidate = part.trim();
            if (isIpLiteral(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isLoopback(String ip) {
        return "127.0.0.1".equals(ip)
                || "::1".equals(ip)
                || "0:0:0:0:0:0:0:1".equals(ip)
                || "localhost".equalsIgnoreCase(ip);
    }

    private static boolean isIpLiteral(String value) {
        if (value == null || value.isEmpty() || value.length() > 45) {
            return false;
        }
        // 只接受 IPv4 点分形式或含冒号的 IPv6 形式，挡住 "abc"、通配符、带端口的写法
        if (value.contains(":")) {
            return value.matches("[0-9a-fA-F:.]+");
        }
        return value.matches("\\d{1,3}(?:\\.\\d{1,3}){3}");
    }

    @Data
    public static class AuthRequest {
        private String username;
        private String password;
    }
}
