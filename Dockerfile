# InterviewAgent 后端镜像
#
# 构建上下文是**仓库根目录**（docker-compose.yml / Makefile 所在目录），
# 后端工程位于 interview-agent-java/ 子目录。
#
#   docker build -t interview-agent-java .
#   docker run --rm -p 9090:9090 --env-file .env interview-agent-java

# ---- Build Stage ----
FROM maven:3.9-eclipse-temurin-21 AS builder

WORKDIR /app

# 依赖缓存：只先拷 pom，源码变化不触发重新下载依赖
COPY interview-agent-java/pom.xml ./pom.xml
RUN mvn dependency:go-offline -B

# 编译
COPY interview-agent-java/src ./src
RUN mvn package -DskipTests -B

# ---- Runtime Stage ----
FROM eclipse-temurin:21-jre-alpine

RUN apk add --no-cache ca-certificates tzdata \
    && addgroup -S app && adduser -S -G app app

WORKDIR /app

COPY --from=builder /app/target/*.jar app.jar

# 以非 root 运行
USER app

EXPOSE 9090

HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
    CMD wget -qO- http://127.0.0.1:9090/health || exit 1

ENTRYPOINT ["java", "-jar", "app.jar"]
