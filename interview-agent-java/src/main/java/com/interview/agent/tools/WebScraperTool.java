package com.interview.agent.tools;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;

/**
 * 网页抓取 MCP 工具：用于抓取 JD 链接等网页内容。
 *
 * <p>抓取基于 {@link java.net.http.HttpClient}，只能拿到服务端渲染的 HTML；
 * 依赖 JS 渲染的页面会抓不到正文，此时建议用户直接粘贴岗位描述文本。
 *
 * <p><b>SSRF 防护</b>：URL 来自用户输入（JD 链接），服务端代发请求，天然是一个 SSRF 入口——
 * 攻击者可以让服务器访问 {@code 127.0.0.1}、内网网段、云厂商元数据地址（169.254.169.254），
 * 然后把响应内容（会进 LLM、可能回显给用户）带走。这里的防护策略：
 * <ul>
 *   <li>只允许 http / https；</li>
 *   <li>拒绝 localhost 及 .localhost / .local 域名；</li>
 *   <li>拒绝回环、内网、链路本地、组播、保留地址（IPv4 与 IPv6 都判）；</li>
 *   <li>域名会解析出全部地址并逐个检查，避免「域名指向 127.0.0.1」；</li>
 *   <li>不跟随重定向——否则 302 到内网地址就绕过了上面的检查。</li>
 * </ul>
 */
@Slf4j
@Component
public class WebScraperTool {

    /** 正文上限：招聘页正文通常几十 KB，超过这个量基本是异常页面或攻击载荷。 */
    private static final int MAX_BODY_CHARS = 2 * 1024 * 1024;

    private final HttpClient httpClient;

    public WebScraperTool() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * 抓取网页文本内容。
     *
     * @return 清洗后的正文；URL 不合法、被 SSRF 规则拦截或抓取失败时返回 null
     */
    public String scrape(String url) {
        try {
            assertAllowed(url);
        } catch (IllegalArgumentException e) {
            log.warn("[WebScraper] 拒绝抓取 {}: {}", url, e.getMessage());
            return null;
        }

        try {
            log.info("[WebScraper] 抓取网页: {}", url);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("User-Agent", "Mozilla/5.0 (compatible; InterviewAgent/1.0)")
                    .timeout(Duration.ofSeconds(15))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                log.warn("[WebScraper] 抓取失败，状态码: {}", response.statusCode());
                return null;
            }

            // 简单的 HTML 标签清理
            String body = response.body();
            body = body.replaceAll("<script[^>]*>[\\s\\S]*?</script>", "");
            body = body.replaceAll("<style[^>]*>[\\s\\S]*?</style>", "");
            body = body.replaceAll("<[^>]+>", " ");
            body = body.replaceAll("\\s+", " ").trim();

            if (body.length() > MAX_BODY_CHARS) {
                log.warn("[WebScraper] 正文 {} 字符，超过上限，已截断", body.length());
                body = body.substring(0, MAX_BODY_CHARS);
            }

            log.info("[WebScraper] 抓取完成，内容长度: {}", body.length());
            return body;
        } catch (Exception e) {
            log.warn("[WebScraper] 抓取异常: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 校验 URL 是否允许被服务端抓取；不允许时抛 {@link IllegalArgumentException}。
     * <p>包级可见，便于单测直接覆盖规则（不发起真实请求）。
     */
    static void assertAllowed(String url) {
        URI uri;
        try {
            uri = URI.create(url == null ? "" : url.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("URL 格式非法");
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("只允许 http/https 链接，实际为: " + (scheme.isEmpty() ? "空" : scheme));
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("链接缺少主机名");
        }
        host = host.toLowerCase(Locale.ROOT);

        if (isBlockedLiteralHost(host)) {
            throw new IllegalArgumentException("不允许访问本机或内网地址: " + host);
        }

        // 字面量 IP 已在上面判过；域名要解析出全部地址逐个检查，防止 DNS 指向内网
        if (!isIpLiteral(host)) {
            InetAddress[] addresses;
            try {
                addresses = InetAddress.getAllByName(host);
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("域名无法解析: " + host);
            }
            for (InetAddress address : addresses) {
                if (isBlockedAddress(address)) {
                    throw new IllegalArgumentException("域名解析到不允许访问的地址: " + address.getHostAddress());
                }
            }
        }
    }

    /**
     * 判断主机名是否属于「明显不该被服务端访问」的范围。
     * <p>只做字面量判断，不做 DNS 解析，所以单测不依赖网络。
     */
    static boolean isBlockedLiteralHost(String host) {
        if (host == null || host.isBlank()) {
            return true;
        }
        String h = host.toLowerCase(Locale.ROOT);
        // 去掉 IPv6 的方括号形式 [::1]
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        // 末尾的点是等价写法（localhost. 与 localhost 相同）
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }

        if (h.equals("localhost") || h.endsWith(".localhost")) {
            return true;
        }
        if (h.endsWith(".local") || h.endsWith(".internal")) {
            return true;
        }

        if (!isIpLiteral(h)) {
            return false;
        }
        try {
            return isBlockedAddress(InetAddress.getByName(h));
        } catch (UnknownHostException e) {
            // 字面量 IP 解析不出来，按不可信处理
            return true;
        }
    }

    /** 判断一个已解析的地址是否属于禁止范围。 */
    static boolean isBlockedAddress(InetAddress address) {
        if (address.isAnyLocalAddress()      // 0.0.0.0 / ::
                || address.isLoopbackAddress() // 127.0.0.0/8 / ::1
                || address.isLinkLocalAddress() // 169.254.0.0/16 / fe80::/10
                || address.isSiteLocalAddress() // 10/8、172.16/12、192.168/16
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        // IPv4 额外拦 CGNAT（100.64/10）与 0.0.0.0/8
        if (raw.length == 4) {
            int first = raw[0] & 0xFF;
            int second = raw[1] & 0xFF;
            if (first == 0) {
                return true;
            }
            return first == 100 && second >= 64 && second <= 127;
        }
        // IPv6 额外拦唯一本地地址 fc00::/7（isSiteLocalAddress 不覆盖它）
        if (raw.length == 16) {
            return (raw[0] & 0xFE) == 0xFC;
        }
        return false;
    }

    private static boolean isIpLiteral(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        if (host.indexOf(':') >= 0) {
            return true;   // IPv6
        }
        return host.matches("\\d{1,3}(?:\\.\\d{1,3}){3}");
    }
}
