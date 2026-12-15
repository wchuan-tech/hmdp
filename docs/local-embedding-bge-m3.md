# 本地向量模型：bge-m3（Ollama）

> 最后核对：2026-12-15
> 目标：把「语义补位」用到的 embedding 服务放到本机，不依赖外部 Key / 配额。

## 1. 最终落点

| 项 | 位置 / 值 |
|---|---|
| Ollama 可执行文件 | `D:\ollama\ollama.exe`（便携版，未安装、无需管理员） |
| 模型目录 | `D:\ollama\models`（用户环境变量 `OLLAMA_MODELS`；模型实占 1104 MB） |
| 模型 | `bge-m3:latest`（BERT 架构，566.70M 参数，F16） |
| 服务地址 | `http://127.0.0.1:11434`（OpenAI 兼容层：`/v1/embeddings`，1024 维） |
| 应用侧配置 | `xiangli.ai.embedding.*`，见 §3 |
| 向量索引文件 | `data/vector/shops.json`、`data/vector/meta.json`（`data/` 已 gitignore） |

> 装到 D 盘是为了不占系统盘：Ollama 便携包 + 模型合计约 3 GB（解压前 zip 1.65 GB 已删）。

## 2. 怎么起 / 怎么停

```powershell
# 起服务 + 缺模型时拉取 + 预热（幂等，可以先跑它）
pwsh -File tools/start-ollama.ps1

# 再起应用：检测到 Ollama + bge-m3 会自动打开向量检索并预热
pwsh -File tools/run-with-ai-key.ps1 -Port 8082

# 停 Ollama（可选）
Get-Process ollama -ErrorAction SilentlyContinue | Stop-Process -Force
```

`start-ollama.ps1` 做的事：

1. 设 `OLLAMA_MODELS=D:\ollama\models`，找不到服务就用 `D:\ollama\ollama.exe serve` 后台启动（`OLLAMA_KEEP_ALIVE=30m`，避免 5 分钟空闲后被卸载）；
2. 等 `/api/version` 返回 200；
3. `/api/tags` 里没有 `bge-m3` 就执行 `ollama pull --insecure bge-m3`；
4. 调一次 `/api/embed` 预热（把模型加载进显存），并打印模型参数与维度。

**为什么拉模型用 `--insecure`**：本机开启了代理 TUN，模型分片的 CDN 域名会被解析成
`198.18.0.0/15`（fake-IP）——Ollama 0.35+ 的「重定向目标必须解析到公网地址」检查会直接拒绝
（报错 `redirect target not allowed ... resolves to non-public 198.18.x.x`）。
`--insecure` 只放宽地址检查，TLS 校验仍在；模型是从官方 registry 拉的，属于本机环境妥协。

## 3. 应用侧接线

`application.yaml` 的 embedding 默认值已指向本机 Ollama（`enabled` 默认仍为 false，不强制启用）：

```yaml
xiangli:
  ai:
    embedding:
      enabled: ${XIANGLI_AI_EMBEDDING_ENABLED:false}
      base-url: ${EMBEDDING_BASE_URL:http://127.0.0.1:11434}
      api-key: ${EMBEDDING_API_KEY:}
      model: ${EMBEDDING_MODEL:bge-m3}
      timeout-millis: ${EMBEDDING_TIMEOUT_MILLIS:3000}
```

`EmbeddingConfig` 的装配条件是「开关打开且 api-key 非空」，本地 Ollama 不校验 Key，
所以 `run-with-ai-key.ps1` 在检测到 bge-m3 时会自动注入：

| 环境变量 | 值 |
|---|---|
| `XIANGLI_AI_EMBEDDING_ENABLED` | `true` |
| `EMBEDDING_BASE_URL` | `http://127.0.0.1:11434` |
| `EMBEDDING_API_KEY` | `ollama`（只用于满足条件，不会被校验） |
| `EMBEDDING_MODEL` | `bge-m3` |

没起 Ollama 时脚本只打印提示，向量检索保持关闭，对话主链路不受影响。

**额外修了一处**：`EmbeddingConfig` 的 HTTP 读超时原来取 `3×timeout`（4.5s~9s）。
模型冷启动要把 1.1 GB 权重加载进显存（实测十几秒），这个超时会在第一次调用时误判失败；
现在放宽到 `max(30s, 10×timeout)`。查询的 3 秒软超时仍由 `ShopVectorIndexer` 的 future 控制，
不影响接口延迟。

## 4. 建索引

```powershell
curl.exe -X POST "http://127.0.0.1:8082/ai/admin/reindex?limit=200"
```

实测输出：

```json
{"success":true,"data":{"enabled":true,"indexed":60,"removed":0,"totalShops":60,
 "lastUpdateTime":"2026-12-09 17:21:38","hasMore":false}}
```

- 60 家店（`name NOT LIKE '%seedshop%'` 的店铺）一次建完，耗时 **6.2s**；
- `data/vector/shops.json` **824 KB**，`meta.json` 0.2 KB；
- 索引里每家店一个 `Document`，正文为 `店名｜商圈｜分类｜地址｜评分｜人均｜评价数｜营业时间`，metadata 带 `shopId`。

**注意（已确认的既有局限）**：增量水位只按 `tb_shop.update_time` **严格大于**推进，
`LIMIT` 截断后如果同批/下一批的时间戳相同会跳过。本次就踩到了：先多次 `limit=5` 只入了 8/60，
删掉 `data/vector/*` 后单次 `limit=200` 一次建完 60 家。
批量造数同一时间戳的场景，建索引时请直接 `limit` 设大一些（默认 200 已覆盖当前 60 家），
或先清 `data/vector` 再重建。

## 5. 实测数据

| 项 | 数值 |
|---|---|
| 模型加载（首次 / 重启后） | 99s（首次含着色器/内核编译）/ 13s；预热脚本实测 4.9~9.7s |
| 单条 embedding（热） | 35~300 ms |
| 批量 5 条（热） | 150~500 ms（首次同形状冷启动会更慢） |
| 显存占用 | 657 MB（RTX 3050 Laptop 4 GB 可用） |
| 索引重建 | 60 家 6.2s |
| 语义查询「想找个安静适合约会的地方」 | 召回 5 家，相似度 top1 0.5457 / 0.5281 / 0.5161 / 0.5086 / 0.5075 |
| 阈值分布 | 60 家中 52 家 ≥ `0.45`；阈值 0.50 仍返回 5 家，0.55 归零 |
| 应用侧调用 | `ShopVectorIndexer.lookup` 命中 5 家（ids: 49 52 51 59 33），耗时 ~0.5s（含一次 embedding HTTP） |

> 验证 `lookup` 时用临时探针测试直连开发库（`xiangli_test` 里没有店铺数据，
> 同一段 lookup 在测试库上会因 `listByIds` 查不到记录而返回 0——不是检索失效）。
> 探针已删除，未提交。

## 6. 排障

| 现象 | 原因 / 处理 |
|---|---|
| `pull` 报 `redirect target not allowed ... non-public 198.18.x.x` | 代理 TUN fake-IP；用 `tools/start-ollama.ps1`（内部 `--insecure`） |
| 建索引报 `content type [application/octet-stream]` 或第一次 embedding 超时 | 客户端读超时 9s 撞上模型冷启动；已放宽到 30s，并预热模型 |
| 启动后首个语义查询缺失 | 模型空闲被卸载（默认 5 分钟）：`start-ollama.ps1` 已在请求里带 `keep_alive: 30m` |
| 应用日志 `向量检索未启用` | 未检测到 Ollama/模型，或 `EMBEDDING_API_KEY` 为空；重新跑 §2 两个脚本 |
| `/ai/admin/reindex` 返回 `timeout:true` | 60s 保护触发（服务不可达或首次冷启动）；再次调用会从水位继续 |

## 7. 安全

- 模型在本地，**不需要外部 embedding Key**；`EMBEDDING_API_KEY=ollama` 只是占位，不会离开本机；
- 向量文件在 `data/` 下，已被 `.gitignore` 排除，不入库；
- Ollama 只监听 `127.0.0.1:11434`，不对外暴露；
- `D:\ollama` 与模型目录在仓库外，不随仓库分发。
