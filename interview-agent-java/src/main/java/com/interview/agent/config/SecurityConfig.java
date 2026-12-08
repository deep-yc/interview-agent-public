package com.interview.agent.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.interview.agent.auth.JwtAuthenticationFilter;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * 安全配置。
 *
 * <p>规则：
 * <ul>
 *   <li>只有注册、登录、健康检查和 WebSocket 握手四条路径匿名可达；</li>
 *   <li>{@code /api/**} 其余接口一律要求已认证（JWT 由 {@link JwtAuthenticationFilter} 解析）；</li>
 *   <li>跨域只放行配置白名单（默认本机 5173），不再 {@code *}；</li>
 *   <li>未认证返回 401 JSON，而不是重定向到登录页——前端是 SPA，只认 JSON。</li>
 * </ul>
 *
 * <p>注意：{@code /ws} 在 Spring Security 层放行是有意为之，真正的鉴权在
 * {@link WsTicketHandshakeInterceptor} 里完成（一次性票据），因为 WebSocket 握手不经过
 * 常规的过滤器鉴权链路。
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http,
                                           JwtAuthenticationFilter jwtAuthenticationFilter,
                                           @Value("${app.cors.allowed-origins}") String allowedOrigins)
            throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                // 纯 Token 认证的 SPA 后端：不启用表单登录、HTTP Basic 与会话登出
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource(allowedOrigins)))
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, e) ->
                                writeError(response, 401, "未登录或 Token 无效"))
                        .accessDeniedHandler((request, response, e) ->
                                writeError(response, 403, "无权访问")))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers("/api/register", "/api/login", "/health", "/error").permitAll()
                        .requestMatchers("/ws", "/ws/**").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().denyAll())
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    /**
     * 阻止 Spring Boot 把 {@link JwtAuthenticationFilter} 再注册成普通 Servlet 过滤器。
     *
     * <p>该过滤器是 {@code @Component}，容器会自动把它挂到 Servlet 链上；而我们已经在
     * {@link SecurityFilterChain} 里通过 {@code addFilterBefore} 显式插入，若不关闭自动注册，
     * 每个请求会被解析两次。
     */
    @Bean
    public FilterRegistrationBean<JwtAuthenticationFilter> jwtFilterRegistration(
            JwtAuthenticationFilter jwtAuthenticationFilter) {
        FilterRegistrationBean<JwtAuthenticationFilter> registration =
                new FilterRegistrationBean<>(jwtAuthenticationFilter);
        registration.setEnabled(false);
        return registration;
    }

    private CorsConfigurationSource corsConfigurationSource(String allowedOrigins) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .toList());
        config.setAllowedMethods(List.of("GET", "POST", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type"));
        config.setMaxAge(3600L);
        // 认证走 Authorization 头而不是 Cookie，因此无需携带凭证
        config.setAllowCredentials(false);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    private static void writeError(HttpServletResponse response, int status, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(MAPPER.writeValueAsString(Map.of("error", message)));
    }
}
