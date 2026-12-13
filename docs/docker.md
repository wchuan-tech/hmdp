# Docker Compose 部署

> 最后核对：2026-12-13

> 目标：一条命令起完整环境（MySQL + Redis + 应用 + Nginx），
> 不依赖本机已装的 MySQL / Redis / nginx。

---

## 1. 服务与端口

| 服务 | 镜像 | 容器内 | 宿主机 | 说明 |
|---|---|---|---:|---|
| `mysql` | `mysql:8.4` | 3306 | **13306** | 字符集 utf8mb4 |
| `redis` | `redis:7.4-alpine` | 6379 | **16379** | 开启 AOF |
| `app` | 本地构建（`xiangli/Dockerfile`） | 8082 | **8082** | Spring Boot 应用 |
| `nginx` | `nginx:1.27-alpine` | 80 | **8089** | 前端 + `/api` 反代 |

宿主机端口刻意避开默认值（3306/6379），**与本机正在跑的 MySQL、Redis 不冲突**。

---

## 2. 快速开始

```powershell
# 在仓库根目录
cd C:\develop\Git\Reposity\xiangli

# 首次：构建 jar + 镜像并启动全部服务
pwsh -File docker\build.ps1

# 看状态
docker compose ps

# 看应用日志
docker compose logs -f app
```

`docker/build.ps1` 做两件事：宿主 `mvn package` → `docker compose up -d --build`。

**为什么不在容器里跑 Maven**：构建期需要拉 `maven:3.9-eclipse-temurin-21`、
`eclipse-temurin:21-jre` 这类基础镜像，国内镜像站经常限流（本次就遇到
`403 免费节点当前繁忙`）。改成宿主构建、运行镜像用 `mcr.microsoft.com/openjdk/jdk:21-ubuntu`
（独立 registry，不受限流影响），更稳也更快。

启动后访问：

```
前端      http://127.0.0.1:8089/
健康检查  http://127.0.0.1:8082/actuator/health
```

> **首次启动数据库是空的**：Flyway 只建表结构，不含业务数据。
> 需要数据的话，对着容器库（`127.0.0.1:13306`）执行 `tools/sql/seed-business-data.sql`
> 或者导入自己的 dump。

---

## 3. 环境变量

| 变量 | 默认值 | 作用 |
|---|---|---|
| `MYSQL_ROOT_PASSWORD` | `root` | MySQL root 密码 |
| `MYSQL_PORT` | `13306` | 宿主映射端口 |
| `REDIS_PORT` | `16379` | 宿主映射端口 |
| `APP_PORT` | `8082` | 应用端口 |
| `WEB_PORT` | `8089` | 前端端口 |
| `DEEPSEEK_API_KEY` | 空 | AI 能力；不配则自动降级 |
| `XIANGLI_AMAP_KEY` | 空 | 高德店铺同步；不配则同步接口不可用 |

两种传法：

```powershell
# 1) 直接写在命令前
$env:DEEPSEEK_API_KEY = "sk-..."; docker compose up -d

# 2) 放 .env 文件（已被 .gitignore 忽略）
Copy-Item .env.example .env
```

---

## 4. 数据与卷

| 卷 | 挂载点 | 内容 |
|---|---|---|
| `mysql-data` | `/var/lib/mysql` | 数据库文件 |
| `redis-data` | `/data` | AOF 文件 |
| `./nginx-1.18.0/html/xiangli/imgs` | `/app/imgs` | 上传的图片 |

- `docker compose down` 保留数据
- `docker compose down -v` 删卷，下次启动是空库

**首次启动时 Flyway 会自动建表**（`V1__baseline.sql`），不需要手工导 SQL。

---

## 5. 和本地开发的关系

| 场景 | 端口 |
|---|---|
| 本地 IDEA / `mvn spring-boot:run` | 8082 + 本机 MySQL(3306) / Redis(6379) |
| 本地 nginx 预览（`conf/preview.conf`） | 8089 → 反代 8082 |
| Docker Compose | 8089（nginx）+ 8082（app）+ 13306 / 16379 |

两套可以同时存在，只是端口会抢。**跑 compose 前先停掉本地 8082 / 8089 的进程。**

---

## 6. 踩过的坑

**① 应用起来后健康检查一直 unhealthy、端口也连不上**

`application.yaml` 里 `server.port` 默认是 **8081**（本机 8081 被别的服务占用时才用 8082 启动）。
容器里没传启动参数，于是应用监听 8081，而 healthcheck 和端口映射都指向 8082。

解决：compose 里显式传 `SERVER_PORT=8082`。

**② 传了空的 `DEEPSEEK_API_KEY`，应用直接启动失败**

```
OpenAI API key must be set. Use the connection property: spring.ai.openai.api-key
```

原因：`DEEPSEEK_API_KEY=${DEEPSEEK_API_KEY:-}` 会把**空字符串**传进容器，
Spring AI 认为「Key 存在但为空」直接抛异常——它不会走 `sk-not-configured` 那个兜底值。

解决：compose 里用列表写法 `- DEEPSEEK_API_KEY`（不带 `=`），
宿主没设置时这个变量根本不会传进容器，应用才会走降级。

**③ 镜像拉取 403（免费节点繁忙）**

```
denied: 免费节点当前繁忙
```

本机 Docker 配的是国内镜像站，`eclipse-temurin` 这类镜像经常被限流。
所以运行镜像换成 `mcr.microsoft.com/openjdk/jdk:21-ubuntu`，构建也挪到宿主机。

**④ 前端能打开，但接口全返回"店铺不存在"**

容器库是空的（Flyway 只建表）。导入数据即可：

```powershell
# 用宿主机的 mysql 客户端连容器库（端口 13306）
Get-Content tools\sql\seed-business-data.sql -Raw |
  & 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe' -h127.0.0.1 -P13306 -uroot -proot --default-character-set=utf8mb4 xiangli
```

**Q：图片上传后 404？**

上传目录由 `XIANGLI_UPLOAD_DIR=/app/imgs/` 指定，已挂到宿主的 `nginx-1.18.0/html/xiangli/imgs`，nginx 容器挂的是同一份目录。

**Q：AI 一直显示"演示模式"？**

`DEEPSEEK_API_KEY` 没传进去。用 `docker compose exec app env | findstr DEEPSEEK` 确认。


---

## 7. 生产化还需要什么

这个 compose 面向本地/演示，真实生产还缺：

| 项 | 说明 |
|---|---|
| 镜像仓库 | 推到私有 registry，而不是本地 build |
| 密钥管理 | Docker Secrets / Vault，而不是环境变量明文 |
| 资源限制 | `deploy.resources.limits`（内存、CPU） |
| 日志 | 输出到 stdout，由 Loki/ELK 采集（当前是 logback 文件） |
| 备份 | MySQL 定时 `mysqldump` 到对象存储 |
| TLS | nginx 挂证书，监听 443 |
