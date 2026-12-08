package com.interview.agent.auth;

import com.interview.agent.config.AppConfig;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Date;

/**
 * JWT 认证服务
 */
@Slf4j
@Service
public class JwtService {

    private final SecretKey secretKey;
    private final long expiration;
    private final PasswordEncoder passwordEncoder;
    private final UserRepository userRepository;

    /** 默认密钥（历史遗留值）。一旦检测到就直接拒绝启动，避免线上用公开密钥签发 Token。 */
    private static final String DEFAULT_SECRET = "interview-agent-default-secret";

    public JwtService(AppConfig appConfig, PasswordEncoder passwordEncoder, UserRepository userRepository) {
        this.secretKey = deriveKey(appConfig.getJwt().getSecret());
        this.expiration = appConfig.getJwt().getExpiration();
        this.passwordEncoder = passwordEncoder;
        this.userRepository = userRepository;
    }

    /**
     * 由配置值派生 HMAC 密钥。
     *
     * <p>三条规则都来自实际风险，而不是「最佳实践」：
     * <ul>
     *   <li><b>空值直接拒绝启动</b>：旧实现会把空串补成 32 个 '0'，等于用一个可猜的密钥
     *       签所有 Token，而且不打印任何告警；</li>
     *   <li><b>仓库内置默认值直接拒绝启动</b>：这个字符串写在源码和 .env.example 里，
     *       等于公开密钥，任何人都能伪造任意用户的 Token；</li>
     *   <li><b>短于 32 字节用 SHA-256 派生</b>：HMAC-SHA256 要求 32 字节密钥，旧实现用
     *       补零凑长度（低熵）；改成哈希派生，至少把用户输入的熵摊满整个密钥空间，同时打印告警。</li>
     * </ul>
     * 包级可见，便于单测覆盖三种分支。
     */
    static SecretKey deriveKey(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(
                    "JWT_SECRET 未配置。请在仓库根目录 .env 中设置一个 32 位以上的随机串，"
                            + "例如执行 openssl rand -hex 32 生成。");
        }
        if (DEFAULT_SECRET.equals(secret)) {
            throw new IllegalStateException(
                    "JWT_SECRET 仍是仓库内置的默认值，任何人都能伪造 Token。"
                            + "请改成随机串（openssl rand -hex 32）。");
        }
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            log.warn("[Auth] JWT_SECRET 仅 {} 字节（< 32），已用 SHA-256 派生密钥；建议换成 32 位以上随机串", bytes.length);
            return Keys.hmacShaKeyFor(sha256(bytes));
        }
        return Keys.hmacShaKeyFor(bytes);
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不支持 SHA-256", e);
        }
    }

    /**
     * 注册新用户
     */
    public String register(String username, String password) {
        if (userRepository.existsByUsername(username)) {
            throw new IllegalStateException("用户名已存在");
        }

        UserEntity user = UserEntity.builder()
                .username(username)
                .password(passwordEncoder.encode(password))
                .build();
        userRepository.save(user);

        log.info("[Auth] 用户注册成功: {}", username);
        return generateToken(username);
    }

    /**
     * 登录
     */
    public String login(String username, String password) {
        UserEntity user = userRepository.findByUsername(username)
                .orElseThrow(() -> new RuntimeException("认证失败"));

        if (!passwordEncoder.matches(password, user.getPassword())) {
            throw new RuntimeException("认证失败");
        }

        log.info("[Auth] 用户登录成功: {}", username);
        return generateToken(username);
    }

    /**
     * 生成 JWT Token
     */
    public String generateToken(String username) {
        return Jwts.builder()
                .subject(username)
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + expiration))
                .signWith(secretKey)
                .compact();
    }

    /**
     * 验证 Token 并返回用户名
     */
    public String validateToken(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(secretKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            return claims.getSubject();
        } catch (Exception e) {
            throw new RuntimeException("Token 无效: " + e.getMessage());
        }
    }
}
