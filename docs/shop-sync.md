# 店铺数据同步模块（高德 API）

> 最后核对：2026-12-13

## 1. 目标

把「调用高德 API 获取真实店铺数据，并据此重建 `tb_shop`」从一次性 PowerShell 脚本
（`tools/import-amap-shops.ps1`）收敛为后端的一个独立模块：

- 高德接口的请求、超时、错误码解析都在后端完成；
- 抓取的数据按统一规则映射成 `tb_shop` 记录；
- 支持「演练 → 正式」两步执行，正式执行按城市整体重建；
- 重建后同步维护 Redis GEO 索引和店铺缓存，避免出现「库里有店、按距离搜不到」。

## 2. 代码结构

```
com.xiangli.infrastructure.amap
├── AmapProperties          # xiangli.amap.* 配置
├── AmapPlaceClient         # GET /v3/place/text 客户端（超时、编码、错误包装）
├── AmapPlaceParser         # 高德 JSON -> AmapPoi，兼容空数组/数组字段
├── AmapPoi                 # 清洗后的 POI
├── AmapShopMapper          # AmapPoi -> Shop，字段规则集中在这里
└── ShopImageDownloader     # 高德图片 -> nginx 本地目录

com.xiangli.modules.shop.dto
├── ShopSyncRequest     # 同步参数
└── ShopSyncResult      # 同步结果

com.xiangli.modules.shop.service
├── IShopSyncService
└── impl/ShopSyncServiceImpl # 抓取 -> 图片 -> 短事务落库 -> 重建 GEO/缓存

com.xiangli.modules.shop.controller.ShopSyncController # POST /shop/sync
```

## 3. 配置

`application.yaml` 中新增：

```yaml
xiangli:
  amap:
    key: ${XIANGLI_AMAP_KEY:}        # 高德「Web服务」Key，必须
    city: 桂林
    per-type: 6                   # 每个分类抓几家
    page-size: 25                 # 单次请求条数，高德上限 25
    image-download: true          # 是否把图片下载到本地
    sync-token: ${XIANGLI_SYNC_TOKEN:} # 触发口令，留空不校验
    type-keywords:                # 分类 id -> 搜索关键词
      1: 美食
      2: KTV
      ...
```

Key 申请：<https://console.amap.com/dev/key/app>，类型选「Web服务」。
推荐用环境变量注入，不要提交进 Git：

```powershell
$env:XIANGLI_AMAP_KEY = '你的Key'
$env:XIANGLI_SYNC_TOKEN = '随便一个口令'   # 可选
```

也可以把 Key 放到仓库根目录的 `xiangli-amap-key.yaml`（已被 `.gitignore` 忽略），
`application.yaml` 会通过 `spring.config.import` 自动加载，IDEA 里直接启动也能用：

```yaml
xiangli:
  amap:
    key: ${XIANGLI_AMAP_KEY:你的Key}
```

## 4. 使用

先演练，只看抓取和字段映射，不改库、不下载图片：

```powershell
$body = @{ city = '桂林'; perType = 6; dryRun = $true } | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:8081/shop/sync' `
  -ContentType 'application/json' -Body $body | ConvertTo-Json -Depth 5
```

确认返回的 `preview` 没问题后正式执行：

```powershell
$body = @{
  city = '桂林'
  perType = 6
  clearOld = $true
  downloadImages = $true
  dryRun = $false
} | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:8081/shop/sync' `
  -ContentType 'application/json' -Body $body | ConvertTo-Json -Depth 5
```

设置了 `sync-token` 时加请求头：

```powershell
-Headers @{ 'X-Sync-Token' = $env:XIANGLI_SYNC_TOKEN }
```

参数说明：

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `city` | 配置里的 `city` | 城市名，同时作为 `tb_shop.area` 前缀 |
| `perType` | 6 | 每个分类保留几家，1~25 |
| `clearOld` | `true` | 是否先删除 `area LIKE '城市%'` 的旧数据 |
| `downloadImages` | 配置值 | 是否下载图片到 `xiangli.upload-dir/shops` |
| `dryRun` | `false` | 只抓取 + 预览，不写库、不下载 |

返回示例：

```json
{
  "success": true,
  "data": {
    "city": "桂林",
    "dryRun": false,
    "fetched": 48,
    "saved": 48,
    "deleted": 48,
    "skipped": 3,
    "imagesDownloaded": 132,
    "elapsedMs": 24567,
    "typeStats": [
      { "typeId": 1, "typeName": "美食", "keyword": "美食", "fetched": 6 }
    ],
    "warnings": [],
    "preview": []
  }
}
```

## 5. 字段映射规则

与旧脚本保持一致，避免两种口径：

| tb_shop 字段 | 来源 | 规则 |
| --- | --- | --- |
| `name` | `poi.name` | 去空白；为空则丢弃 |
| `type_id` | 当前遍历的 `tb_shop_type.id` | 关键词来自 `type-keywords` |
| `area` | `poi.adname` | `城市·行政区`，行政区为空时只写城市 |
| `address` | `poi.address` | 为空时退回 `area` |
| `x` / `y` | `poi.location` | `经度,纬度`；为 0 或缺失则丢弃 |
| `score` | `biz_ext.rating` | 评分 × 10；缺失/非法按 45 |
| `avg_price` | `biz_ext.cost` | 四舍五入；缺失按 60 |
| `open_hours` | `business.opentime` | 默认 `09:00-22:00`，截断到 32 字符 |
| `images` | `photos[].url` | 最多 3 张，逗号分隔；下载成功改本地路径 |
| `sold` / `comments` | — | 固定 0（高德不提供） |

同一批数据按 `name` 去重，先到先得。

## 6. 重建策略与影响

正式执行时：

1. 先把所有分类抓完、映射完；**一条都没抓到就直接失败，不删库**；
2. 在一个短事务里 `DELETE FROM tb_shop WHERE area LIKE '城市%'`，再批量 `INSERT`；
3. 事务提交后：
   - 删除所有 `shop:geo:*`，按库中坐标重建 `shop:geo:{typeId}`；
   - 删除 `cache:shop:*`，避免旧 id 的缓存继续命中。

注意：

- 店铺 **id 会整体变化**；`tb_blog.shop_id`、优惠券等如果引用了旧 id，需要另行处理。
  当前演示库的探店数据本来就指向已删除的旧店铺，重建后同样不会自动关联。
- 其他城市的店铺不受影响（只删当前城市前缀）。
- 旧图片文件不会删除，会在 nginx 目录留下孤儿文件，可按需手工清理。

## 7. 验证

```sql
-- 分类分布
SELECT type_id, COUNT(*) FROM tb_shop GROUP BY type_id ORDER BY type_id;
-- 城市与商圈
SELECT area, COUNT(*) FROM tb_shop GROUP BY area;
-- 无图/无坐标异常数据
SELECT COUNT(*) FROM tb_shop WHERE images = '' OR x <= 0 OR y <= 0;
```

```powershell
# 按距离查询（会走 shop:geo:*）
Invoke-RestMethod 'http://127.0.0.1:8081/shop/of/type?typeId=1&current=1&x=110.18&y=25.24'
# 查看 GEO 索引
redis-cli zcard shop:geo:1
```

## 8. 与旧脚本的关系

`tools/import-amap-shops.ps1` 仍然保留，用于对照字段口径或在没有后端进程时救急。
新流程以 `POST /shop/sync` 为准，两者不要同时对同一城市执行。
