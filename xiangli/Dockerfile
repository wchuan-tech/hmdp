# 运行时镜像
#
# 为什么不在容器里跑 Maven：
#   国内网络拉 maven:3.9-eclipse-temurin-21 这类构建镜像经常失败（镜像站限流），
#   所以 jar 由宿主机 `mvn package` 产出，这里只负责运行。
#   一条命令完成构建 + 启动：pwsh -File docker/build.ps1
FROM mcr.microsoft.com/openjdk/jdk:21-ubuntu

ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8

WORKDIR /app

# 只拷 jar（.dockerignore 里已排除 target 下其他产物）
COPY target/*.jar app.jar

# 上传目录（compose 里挂到宿主 imgs 目录，nginx 也能访问）
RUN mkdir -p /app/imgs

EXPOSE 8082

# 容器停止时让 Spring 有机会优雅关闭（等异步任务收尾）
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
