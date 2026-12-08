# InterviewAgent 常用命令
# 目录约定：本 Makefile 位于仓库根目录，后端工程在同级 interview-agent-java/

BACKEND := interview-agent-java
MVN     := mvn -f $(BACKEND)/pom.xml

.PHONY: run build test infra-up infra-down infra-status clean package docker-build docker-run

# 运行后端（端口 9090）
run:
	$(MVN) spring-boot:run

# 编译
build:
	$(MVN) compile

# 打包（跳过测试）
package:
	$(MVN) package -DskipTests

# 运行测试
test:
	$(MVN) test

# 启动基础设施（Milvus + etcd + MinIO + Redis + MySQL）
infra-up:
	docker-compose up -d

# 停止基础设施（保留数据卷）
infra-down:
	docker-compose down

# 查看基础设施状态
infra-status:
	docker-compose ps

# 构建后端镜像（构建上下文为仓库根目录，见根目录 Dockerfile）
docker-build:
	docker build -t interview-agent-java .

# 以容器方式运行后端
docker-run:
	docker run --rm -p 9090:9090 --env-file .env interview-agent-java

# 清理编译产物
clean:
	$(MVN) clean
