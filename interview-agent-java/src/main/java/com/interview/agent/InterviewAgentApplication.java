package com.interview.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;

/**
 * 启动类。
 *
 * <p>排除 {@link UserDetailsServiceAutoConfiguration}：本项目用 JWT 自建认证，
 * 不需要 Spring Boot 自动生成的默认内存用户（它会在启动日志里打印一个随机密码，
 * 并注册一个用不到的 UserDetailsService）。
 */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class InterviewAgentApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(InterviewAgentApplication.class);
        // eval 子命令为离线 CLI（由 EvalCommandRunner 处理后自行退出）：
        // 用随机端口启动，避免与正在运行的 Web 服务抢 9090。
        // 注意必须用系统属性：setDefaultProperties 的优先级低于 application.yml，
        // 会被配置里的 server.port=9090 覆盖，导致 CLI 反而去抢端口。
        if (args.length > 0 && "eval".equals(args[0])) {
            System.setProperty("server.port", "0");
        }
        app.run(args);
    }
}
