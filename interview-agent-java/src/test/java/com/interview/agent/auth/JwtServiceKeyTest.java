package com.interview.agent.auth;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.SecretKey;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JWT 密钥派生的安全规则测试。
 * <p>
 * 旧实现有两个静默缺陷：
 * <ul>
 *   <li>空值补成 32 个 '0'，得到一个可猜的密钥且不告警；</li>
 *   <li>仓库内置默认密钥只 warn 不拦，而它写在源码与 .env.example 里 = 公开密钥。</li>
 * </ul>
 * 这里把三条规则锁死：空值拒绝、默认值拒绝、短值用 SHA-256 派生（而不是补零）。
 */
class JwtServiceKeyTest {

    private static final String DEFAULT = "interview-agent-default-secret";

    @Test
    @DisplayName("空密钥直接拒绝启动（不再补零成可猜的密钥）")
    void blankSecretIsRejected() {
        IllegalStateException e1 = assertThrows(IllegalStateException.class, () -> JwtService.deriveKey(null));
        assertTrue(e1.getMessage().contains("JWT_SECRET"), "错误信息要直接告诉用户改哪里：" + e1.getMessage());

        assertThrows(IllegalStateException.class, () -> JwtService.deriveKey(""));
        assertThrows(IllegalStateException.class, () -> JwtService.deriveKey("   "));
    }

    @Test
    @DisplayName("仓库内置默认密钥直接拒绝启动（它等于公开密钥）")
    void builtInDefaultSecretIsRejected() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> JwtService.deriveKey(DEFAULT));
        assertTrue(e.getMessage().contains("默认值"), "错误信息要说明是默认值问题：" + e.getMessage());
    }

    @Test
    @DisplayName("32 字节及以上的密钥直接使用原字节")
    void longSecretIsUsedAsIs() {
        String secret = "0123456789abcdef0123456789abcdef";   // 正好 32 字节
        SecretKey key = JwtService.deriveKey(secret);
        assertArrayEquals(secret.getBytes(StandardCharsets.UTF_8), key.getEncoded());
        assertEquals("HmacSHA256", key.getAlgorithm());
    }

    @Test
    @DisplayName("短密钥用 SHA-256 派生到 32 字节，而不是补零")
    void shortSecretIsHashedNotPadded() throws Exception {
        String secret = "short-secret";
        SecretKey key = JwtService.deriveKey(secret);

        byte[] expected = MessageDigest.getInstance("SHA-256")
                .digest(secret.getBytes(StandardCharsets.UTF_8));
        assertEquals(32, key.getEncoded().length);
        assertArrayEquals(expected, key.getEncoded(), "短密钥必须哈希派生，不能补零凑长度");
    }

    @Test
    @DisplayName("不同来源的密钥派生出不同结果，且同一输入稳定")
    void derivationIsDeterministicAndDistinct() {
        SecretKey a1 = JwtService.deriveKey("alpha-short");
        SecretKey a2 = JwtService.deriveKey("alpha-short");
        SecretKey b = JwtService.deriveKey("beta-short");

        assertArrayEquals(a1.getEncoded(), a2.getEncoded(), "同一密钥必须稳定，否则重启后旧 Token 全失效");
        assertTrue(!java.util.Arrays.equals(a1.getEncoded(), b.getEncoded()));
    }
}
