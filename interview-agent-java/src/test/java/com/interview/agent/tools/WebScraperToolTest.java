package com.interview.agent.tools;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SSRF 防护规则测试。
 * <p>
 * JD 链接是用户输入、由服务端代发请求，不拦的话可以直接把云厂商元数据
 * （169.254.169.254）和内网服务的内容读出来送进 LLM。这里锁住四类规则：
 * 只允许 http/https、拒绝本机/内网字面量地址、拒绝 .local/.internal 域名、拒绝重定向跟随。
 */
class WebScraperToolTest {

    @ParameterizedTest(name = "拦截本机/内网地址: {0}")
    @ValueSource(strings = {
            "localhost",
            "LOCALHOST",
            "localhost.",
            "foo.localhost",
            "127.0.0.1",
            "127.1.2.3",
            "0.0.0.0",
            "10.1.2.3",
            "172.16.5.4",
            "172.31.255.255",
            "192.168.1.1",
            "169.254.169.254",   // 云厂商元数据
            "100.64.0.1",        // CGNAT
            "::1",
            "[::1]",
            "fe80::1",
            "fc00::1",           // IPv6 唯一本地
            "ff02::1",           // 组播
            "metadata.internal"
    })
    @DisplayName("本机与内网地址一律拒绝")
    void blocksInternalTargets(String host) {
        assertTrue(WebScraperTool.isBlockedLiteralHost(host), "应被拦截: " + host);
    }

    @ParameterizedTest(name = "放行公网字面量地址: {0}")
    @ValueSource(strings = {"1.1.1.1", "8.8.8.8", "223.5.5.5"})
    @DisplayName("公网字面量地址放行")
    void allowsPublicLiteralAddresses(String host) {
        assertFalse(WebScraperTool.isBlockedLiteralHost(host), "不应拦截: " + host);
    }

    @Test
    @DisplayName("普通域名不做字面量拦截（是否解析到内网在 assertAllowed 里按 DNS 结果判）")
    void domainNamesAreNotBlockedByLiteralCheck() {
        assertFalse(WebScraperTool.isBlockedLiteralHost("example.com"));
        assertFalse(WebScraperTool.isBlockedLiteralHost("jobs.bytedance.com"));
    }

    @ParameterizedTest(name = "拒绝非 http(s) 协议: {0}")
    @ValueSource(strings = {
            "file:///etc/passwd",
            "ftp://example.com/a",
            "gopher://127.0.0.1:6379/_info",
            "jar:http://example.com/a.jar!/",
            "javascript:alert(1)"
    })
    @DisplayName("非 http/https 协议一律拒绝")
    void rejectsNonHttpSchemes(String url) {
        assertThrows(IllegalArgumentException.class, () -> WebScraperTool.assertAllowed(url));
    }

    @ParameterizedTest(name = "拒绝指向内网的 URL: {0}")
    @ValueSource(strings = {
            "http://127.0.0.1:8080/actuator/env",
            "http://localhost/admin",
            "http://169.254.169.254/latest/meta-data/",
            "http://192.168.0.10/",
            "http://[::1]:9090/health"
    })
    @DisplayName("assertAllowed 直接拒绝内网 URL")
    void rejectsInternalUrls(String url) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> WebScraperTool.assertAllowed(url));
        assertTrue(e.getMessage() != null && !e.getMessage().isBlank());
    }

    @Test
    @DisplayName("公网 URL 通过校验（字面量 IP，不触发 DNS）")
    void allowsPublicUrl() {
        // 用字面量公网 IP，避免单测依赖 DNS
        WebScraperTool.assertAllowed("https://1.1.1.1/jobs/123");
    }

    @Test
    @DisplayName("空值、缺主机名、非法格式都拒绝")
    void rejectsMalformedUrls() {
        assertThrows(IllegalArgumentException.class, () -> WebScraperTool.assertAllowed(null));
        assertThrows(IllegalArgumentException.class, () -> WebScraperTool.assertAllowed(""));
        assertThrows(IllegalArgumentException.class, () -> WebScraperTool.assertAllowed("http://"));
        assertThrows(IllegalArgumentException.class, () -> WebScraperTool.assertAllowed("不是链接"));
    }

    @Test
    @DisplayName("被拦截的 URL 在 scrape 里返回 null，而不是抛异常穿透到调用方")
    void scrapeReturnsNullOnBlockedUrl() {
        WebScraperTool tool = new WebScraperTool();
        assertTrue(tool.scrape("http://127.0.0.1:8080/") == null);
        assertTrue(tool.scrape("file:///etc/passwd") == null);
    }
}
