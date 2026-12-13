# 生产部署检查清单

> 最后核对：2026-12-13
> 适用版本：`eafad9f` 之后的代码

生产启动命令：

```bash
SPRING_PROFILES_ACTIVE=prod java -jar xiangli-0.0.1-SNAPSHOT.jar
```

`prod` profile 会做两件事：日志收敛到 info、Actuator 只暴露 `health`/`info`；
并在启动时校验 `XIANGLI_SYNC_TOKEN`（不配或过短直接启动失败）。

---

## 1. 必配环境变量

| 变量 | 默认值 | 不配会发生什么 |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | 无 | 不设为 `prod` 时：日志是 debug（写量大）、Actuator 暴露 5 个端点、sync-token 校验不生效 |
| `XIANGLI_SYNC_TOKEN` | 空 | **prod 下启动直接失败**（校验长度 ≥ 16）。若绕过 profile，`POST /shop/sync` 处于免登录白名单且「空 token = 不校验」，任何人都能触发高德全量同步、烧配额、覆盖店铺数据 |
| `XIANGLI_UPLOAD_DIR` | 本机绝对路径（`C:/develop/.../imgs/`） | 用默认值时会往一个生产上不存在的目录写，上传接口报错；且 nginx 静态目录访问不到 |
| `XIANGLI_AMAP_KEY` | 空 | 高德同步接口返回「未配置 Key」，`/shop/sync` 不可用；AI 能力不受影响 |
| `DEEPSEEK_API_KEY` | 空 | AI 全部降级为 `fallback=true` 的演示文案（页面不白屏，但没有真实回答） |
| `SPRING_DATASOURCE_URL` | `jdbc:mysql://127.0.0.1:3306/xiangli?...` | 连不上数据库，启动失败（Flyway 迁移也会失败） |
| `SPRING_DATASOURCE_USERNAME` / `PASSWORD` | `root` / `root` | 生产用 root 且弱口令，等于把库交出去 |
| `SPRING_DATA_REDIS_HOST` / `PORT` | `127.0.0.1` / `6379` | 连不上 Redis：启动失败（Redisson、Stream 消费者、缓存都依赖它） |
| `EMBEDDING_API_KEY`（可选） | 空 | 向量检索不启用（语义补位失效，关键词检索照常） |
| `XIANGLI_REINDEX_TOKEN`（可选） | 空 | `/ai/admin/reindex` 不做 token 校验；只要该接口不对外暴露即可接受 |

> 默认值仅用于本地开发。生产**每一个**都应该显式设置。

---

## 2. 启动后自检

```bash
# 1) 健康检查：应为 200，且 body 只有 status（show-details=never）
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8082/actuator/health
curl -s http://127.0.0.1:8082/actuator/health

# 2) 敏感端点必须 404
for ep in env beans configprops; do
  code=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8082/actuator/$ep)
  echo "/actuator/$ep -> $code"
done

# 3) 同步接口必须带 token（未带应被拒）
curl -s -o /dev/null -w '%{http_code}\n' -X POST http://127.0.0.1:8082/shop/sync

# 4) 上传目录可写（上传一张图，再用 nginx 地址访问）
curl -s -F "file=@test.png" http://127.0.0.1:8082/upload/blog
```

期望结果：

| 检查 | 期望 |
|---|---|
| `/actuator/health` | 200，`{"status":"UP"}`（无组件详情） |
| `/actuator/env` / `beans` / `configprops` | 404 |
| `POST /shop/sync` 不带 token | 非 200（被拒） |
| `POST /upload/blog` | 返回文件名；对应 nginx `/imgs/...` 可访问 |

---

## 3. 配置外置说明

| 配置 | 位置 | 覆盖方式 |
|---|---|---|
| 上传目录 | `xiangli.upload-dir` | `XIANGLI_UPLOAD_DIR` |
| 高德 Key 文件 | `spring.config.import` | `XIANGLI_AMAP_KEY_FILE` |
| 高德 Key 本体 | `xiangli.amap.key` | `XIANGLI_AMAP_KEY` |
| 同步 token | `xiangli.amap.sync-token` | `XIANGLI_SYNC_TOKEN` |
| AI Key | `xiangli.ai.api-key` | `DEEPSEEK_API_KEY` |
| 向量检索 | `xiangli.ai.embedding.*` | `EMBEDDING_BASE_URL` / `EMBEDDING_API_KEY` |

> 原则：**代码与 yaml 里不允许出现生产路径或密钥明文**，只允许出现本地开发的默认值。
---

## 4. 图片目录（部署时挂载）

店铺与笔记图片**不再进 git 仓库**（`.gitignore` 已排除 `nginx-1.18.0/html/xiangli/imgs/`）。
目录内容 64.5 MB / 314 个文件（302 张图片，其余为目录占位文件），从 git 里移出是为了仓库瘦身，不是删除数据。

生产部署要求：

1. 准备一个持久化目录（对象存储挂载或宿主机目录）；
2. 设置 `XIANGLI_UPLOAD_DIR` 指向它，并把同一目录挂给 nginx 的 `/imgs/`；
3. 从备份恢复图片（见下），保持原文件名与子目录结构——数据库里存的是 `/imgs/...` 路径，
   改名会让历史数据 404。

本地开发恢复命令（从备份或对象存储拉回）：

```powershell
# 从本地备份恢复（备份目录示例：temp/imgs-backup）
Copy-Item -Recurse -Force ..\temp\imgs-backup\* nginx-1.18.0\html\xiangli\imgs\

# 或从对象存储同步（示例，按实际桶与工具替换）
# aws s3 sync s3://xiangli-imgs/ nginx-1.18.0/html/xiangli/imgs/
```

> 目录为空时服务仍能启动，只是店铺/笔记图片显示为破图；上传接口写入的也是这个目录。
### 4.1 git 体积说明（「图片历史」是什么）

图片曾经被提交进仓库，所以**旧提交里仍有它们**。`git rm --cached` 只让当前版本不再跟踪，
不会动历史，否则老提交就损坏了。

实测（2026-12-13）：

| 项 | 数字 |
|---|---|
| `.git` 目录总大小 | 37.3 MB |
| 其中历史里的图片对象 | 约 34.6 MB（170 个对象） |
| 当前 HEAD 跟踪的图片 | 0 |
| 磁盘工作区图片 | 64.5 MB（仍在，nginx 使用） |

**决策：不重写历史。** 本仓库单人维护，多下载 ~35 MB 换取完整可追溯的提交记录是划算的，
而 `git filter-repo` 会让所有 commit hash 变化、必须 force push、协作者要重新 clone。

将来若开源或多人频繁 clone，再考虑重写，步骤是：先 `git clone --mirror` 备份，
dry-run 确认 `--path nginx-1.18.0/html/xiangli/imgs --invert-paths` 只影响图片，最后 force push。