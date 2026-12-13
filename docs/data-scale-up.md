# 数据量级放大与优化记录（4 千行 → 120 万行）

> 最后核对：2026-12-13

> 目的：把库从「演示数据」拉到十万/百万级，看哪些接口先崩，**只修实测崩掉的**，
> 不加任何中间件。所有数字都是本机（JMeter/HttpClient 与应用同机）实测，可复现。

---

## 1. 结论速览

| 指标 | 改造前 | 改造后 |
|---|---|---|
| 业务数据行数 | 3,875 | **1,203,927** |
| 单表最大行数 | 1,505 | **300,193** |
| 库占用 | 0.98 MB | **约 178 MB** |
| 粉丝列表首页（10 万粉丝） | **7,828 ms / 4.9 MB** | **13 ms / 1.0 KB** |
| 关注列表首页（5 万关注） | **3,606 ms / 2.5 MB** | **13 ms / 1.0 KB** |
| 深分页（第 5000 页，SQL 层） | **279 ms**（扫 9.9 万条索引项） | **1.8 ms**（索引范围扫描，与页码无关） |
| 热门笔记 | 206 ms | 30 ms |
| 店铺缓存 TTL | 20 s | 1,800 s |
| GEO 索引覆盖 | 60 家店 | **50,060 家店** |
| 发笔记推送（10 万粉丝） | 请求线程内 10 万次 ZADD（约 10 s） | **65 ms 返回**，后台 8.75 s 推完 |
| 评论列表 | 全量 `.list()` | 游标分页 20 条/页 |

---

## 2. 数据注入

用 `seed_seq`（1..100 万的数字表）+ `INSERT ... SELECT` 集合插入，整批 30 秒完成。

| 表 | 注入前 | 注入后 | 量级 |
|---|---:|---:|---|
| `tb_blog_comments` | 193 | 300,193 | 十万 |
| `tb_sign` | 304 | 200,304 | 十万 |
| `tb_voucher_order` | 252 | 200,252 | 十万 |
| `tb_follow` | 48 | 150,047 | 十万 |
| `tb_user` / `tb_user_info` | 1,505 | 101,505 | 十万 |
| `tb_blog` | 60 | 100,060 | 十万 |
| `tb_shop` | 60 | 50,060 | 十万 |
| **合计** | **3,875** | **1,203,927** | **百万** |

造数标记（便于一条 SQL 清空）：手机号 `137%`、昵称 `seeduserN`、店铺 `seedshopN`、
笔记 `seedblogN`、订单 id `900000000000000000+n`。

> 注意：造数**能压「量」，压不了「形」**——它是均匀分布，真实数据是长尾。
> 所以只用于验证索引、分页、复杂度，不用于计算缓存命中率或排序质量。

---

## 3. 改动总览

| # | 改动 | 位置 | 改动前 | 改动后 | 实测效果 |
|---|---|---|---|---|---|
| 1 | 关注/粉丝列表分页 | `FollowServiceImpl`、`FollowController`、`IFollowService` | 全量 `.list()` + 拼 `IN` | `LIMIT` 分页，`size` 默认 20 上限 100 | 7,828 ms → 13 ms |
| 2 | 前端「加载更多」 | `app.js` `renderFollowList` | 一次渲染全部 | 每页 20 条 + 加载更多 | 响应 4.9 MB → 1 KB |
| 3 | 店铺缓存 TTL | `ShopServiceImpl` | `SHOP_CACHE_TTL_SECONDS = 20L` | `1800L` | 回源 ↓ 约 90 倍 |
| 4 | GEO 索引重建接口 | `ShopServiceImpl`、`ShopController`、`IShopService` | 无（只有同步时顺带建） | `POST /shop/geo/rebuild` | 50,060 成员 / 590 ms |
| 5 | 复合索引 | DDL | 无 | `idx_fans_time`、`idx_follow_time`、`idx_area` | 200 ms → 13 ms |
| 6 | 热门榜索引 | DDL（上一轮） | 无 | `idx_liked` | 206 ms → 30 ms |

---

## 4. 逐项对比与代码

### 4.1 关注/粉丝列表：全量拉取 → 分页（本阶段唯一 P0）

**问题**：一个用户关注 5 万人时，先把 5 万条关注关系全捞进内存，再拼一个 5 万个 id 的
`IN` 去查用户，单请求 3.6 秒、返回 2.5 MB；10 万粉丝时是 7.8 秒、4.9 MB。

**改动前** `FollowServiceImpl.java`：

```java
@Override
public Result queryFollows(Long userId) {
    List<Long> ids = query()
            .eq("user_id", userId)
            .orderByDesc("create_time")
            .list()
            .stream()
            .map(Follow::getFollowUserId)
            .collect(Collectors.toList());
    return Result.ok(toUserDTOs(ids));
}

@Override
public Result queryFans(Long userId) {
    List<Long> ids = query()
            .eq("follow_user_id", userId)
            .orderByDesc("create_time")
            .list()
            .stream()
            .map(Follow::getUserId)
            .collect(Collectors.toList());
    return Result.ok(toUserDTOs(ids));
}
```

**改动后** `FollowServiceImpl.java`：

```java
@Override
public Result queryFollows(Long userId, Integer current, Integer size) {
    // 关键：一定要带 LIMIT。原来是把全部关注关系捞出来再拼 IN 查用户，
    // 关注 5 万人时单次请求要 3.6 秒、返回 2.5 MB，页面直接不可用。
    List<Long> ids = query()
            .eq("user_id", userId)
            .orderByDesc("create_time")
            .last(pageClause(current, size))
            .list()
            .stream()
            .map(Follow::getFollowUserId)
            .collect(Collectors.toList());
    return Result.ok(toUserDTOs(ids));
}

@Override
public Result queryFans(Long userId, Integer current, Integer size) {
    // 同上：粉丝 10 万人时原来要 7.8 秒、返回 4.9 MB
    List<Long> ids = query()
            .eq("follow_user_id", userId)
            .orderByDesc("create_time")
            .last(pageClause(current, size))
            .list()
            .stream()
            .map(Follow::getUserId)
            .collect(Collectors.toList());
    return Result.ok(toUserDTOs(ids));
}

/** 默认每页条数，与前端保持一致 */
private static final int DEFAULT_PAGE_SIZE = 20;
/** 单页上限，防止前端传个 100000 又把全量拉回来 */
private static final int MAX_PAGE_SIZE = 100;

private static int clampSize(Integer size) {
    if (size == null || size <= 0) {
        return DEFAULT_PAGE_SIZE;
    }
    return Math.min(size, MAX_PAGE_SIZE);
}

/** 拼 LIMIT 子句。参数都是整数，不存在注入风险。 */
private static String pageClause(Integer current, Integer size) {
    int cur = (current == null || current <= 0) ? 1 : current;
    int limit = clampSize(size);
    return "LIMIT " + (cur - 1) * limit + "," + limit;
}
```

**改动前** `IFollowService.java`：

```java
/** 某个用户关注的人。 */
Result queryFollows(Long userId);

/** 某个用户的粉丝。 */
Result queryFans(Long userId);
```

**改动后** `IFollowService.java`：

```java
/** 某个用户关注的人（分页，按关注时间倒序）。 */
Result queryFollows(Long userId, Integer current, Integer size);

/** 某个用户的粉丝（分页，按关注时间倒序）。 */
Result queryFans(Long userId, Integer current, Integer size);
```

**改动前** `FollowController.java`：

```java
@GetMapping("/follows/{id}")
public Result queryFollows(@PathVariable("id") Long userId) {
    return followService.queryFollows(userId);
}

@GetMapping("/fans/{id}")
public Result queryFans(@PathVariable("id") Long userId) {
    return followService.queryFans(userId);
}
```

**改动后** `FollowController.java`：

```java
/** 某个用户关注的人，分页返回（current 从 1 开始，size 默认 20、上限 100）。 */
@GetMapping("/follows/{id}")
public Result queryFollows(@PathVariable("id") Long userId,
                           @RequestParam(value = "current", defaultValue = "1") Integer current,
                           @RequestParam(value = "size", defaultValue = "20") Integer size) {
    return followService.queryFollows(userId, current, size);
}

/** 某个用户的粉丝，分页返回。 */
@GetMapping("/fans/{id}")
public Result queryFans(@PathVariable("id") Long userId,
                        @RequestParam(value = "current", defaultValue = "1") Integer current,
                        @RequestParam(value = "size", defaultValue = "20") Integer size) {
    return followService.queryFans(userId, current, size);
}
```

`defaultValue` 保证了不带参数的旧调用方式仍然可用（默认第 1 页 20 条）。

### 4.2 前端「加载更多」

**改动前** `app.js` `renderFollowList`：一次请求拿全量、一次渲染。

```js
function renderFollowList(id, type) {
  if (!localStorage.getItem(TOKEN_KEY)) {
    renderLoginPrompt();
    return;
  }
  loading();
  var isFans = type === 'fans';
  api.get(isFans ? '/follow/fans/' + id : '/follow/follows/' + id).then(function (list) {
    $('#app').innerHTML =
      '<div class="card">' +
        '<div class="spread" style="margin-bottom:4px">' +
          '<div class="h2" style="margin:0">' + (isFans ? '粉丝' : '关注') + '</div>' +
          '<a class="muted" href="#/user/' + id + '">返回主页 ›</a>' +
        '</div>' +
        '<div id="userList">' + userRows(list || [], isFans ? '还没有粉丝' : '还没有关注任何人') + '</div>' +
      '</div>';
  }).catch(function (e) {
    empty('加载失败：' + e.message);
  });
}
```

**改动后** `app.js` `renderFollowList`：每页 20 条，满页才显示「加载更多」。

```js
function renderFollowList(id, type) {
  if (!localStorage.getItem(TOKEN_KEY)) {
    renderLoginPrompt();
    return;
  }
  loading();
  var isFans = type === 'fans';
  var url = (isFans ? '/follow/fans/' : '/follow/follows/') + id;
  var PAGE = 20;
  var page = 1;

  $('#app').innerHTML =
    '<div class="card">' +
      '<div class="spread" style="margin-bottom:4px">' +
        '<div class="h2" style="margin:0">' + (isFans ? '粉丝' : '关注') + '</div>' +
        '<a class="muted" href="#/user/' + id + '">返回主页 ›</a>' +
      '</div>' +
      '<div id="userList"></div>' +
    '</div>';

  var box = document.getElementById('userList');

  function dropMore() {
    var b = document.getElementById('moreUsers');
    if (b) b.remove();
  }

  // 后端分页返回，满页就认为还有下一页；不做全量渲染，粉丝多的账号也能正常打开
  function load(append) {
    dropMore();
    api.get(url + '?current=' + page + '&size=' + PAGE).then(function (list) {
      list = list || [];
      var html = list.length ? userRows(list) : '';
      if (append) {
        box.insertAdjacentHTML('beforeend', html);
      } else {
        box.innerHTML = html || '<div class="empty">' + (isFans ? '还没有粉丝' : '还没有关注任何人') + '</div>';
      }
      if (list.length >= PAGE) {
        var btn = document.createElement('button');
        btn.id = 'moreUsers';
        btn.className = 'btn block';
        btn.textContent = '加载更多';
        btn.style.margin = '14px 0';
        btn.onclick = function () { page++; btn.textContent = '加载中…'; load(true); };
        box.appendChild(btn);
      }
    }).catch(function (e) {
      box.innerHTML = '<div class="empty">加载失败：' + e.message + '</div>';
    });
  }

  load(false);
}
```

### 4.3 店铺缓存 TTL：20 秒 → 1800 秒

**问题**：20 秒 TTL 是为演示「缓存过期重建」留的，上量后回源频率高到缓存几乎没意义。

**改动前**：

```java
/** 店铺缓存时长。演示阶段取 20 秒，便于观察过期行为，可按需调大 */
private static final long SHOP_CACHE_TTL_SECONDS = 20L;
```

**改动后**：

```java
/**
 * 店铺缓存时长。
 * <p>
 * 原来取 20 秒（为了演示过期重建），会让回源频率高到缓存几乎没意义；
 * 上量后统一按半小时，配合 {@code lock:shop:{id}} 互斥重建解决击穿。
 */
private static final long SHOP_CACHE_TTL_SECONDS = 1800L;

/** GEO 批量写入的分批大小，一次塞几万个成员会把单次往返拖到秒级 */
private static final int GEO_BATCH_SIZE = 1000;
```

验证：`TTL cache:shop:7` → `1800`。

### 4.4 新增 GEO 重建接口

**问题**：批量导入/造数后 `tb_shop` 已经有 5 万家店，但 `shop:geo:*` 里还是同步那一刻的
60 家——「附近店铺」查不到新数据，**这是功能错误，不是性能问题**。

**新增** `ShopServiceImpl.rebuildGeo()`：

```java
@Override
public Result rebuildGeo() {
    // 只取重建 GEO 需要的列，避免把整行（含 images 长文本）拉进内存
    List<Shop> shops = query().select("id", "type_id", "x", "y").list();
    if (shops.isEmpty()) {
        return Result.ok(0);
    }

    Map<Long, List<RedisGeoCommands.GeoLocation<String>>> grouped = new HashMap<>();
    for (Shop shop : shops) {
        if (shop.getX() == null || shop.getY() == null || shop.getX() <= 0 || shop.getY() <= 0) {
            continue;
        }
        grouped.computeIfAbsent(shop.getTypeId(), k -> new ArrayList<>())
                .add(new RedisGeoCommands.GeoLocation<>(
                        shop.getId().toString(), new Point(shop.getX(), shop.getY())));
    }

    int total = 0;
    for (Map.Entry<Long, List<RedisGeoCommands.GeoLocation<String>>> entry : grouped.entrySet()) {
        String key = SHOP_GEO_KEY + entry.getKey();
        // 先删后建：避免已删除店铺的坐标作为脏成员留在索引里
        stringRedisTemplate.delete(key);
        List<RedisGeoCommands.GeoLocation<String>> locations = entry.getValue();
        for (int i = 0; i < locations.size(); i += GEO_BATCH_SIZE) {
            stringRedisTemplate.opsForGeo().add(key,
                    locations.subList(i, Math.min(i + GEO_BATCH_SIZE, locations.size())));
        }
        total += locations.size();
    }
    return Result.ok(total);
}
```

**新增** `ShopController` 端点：

```java
/**
 * 按库中坐标整体重建 Redis GEO 索引（批量导入店铺后调用一次）
 * @return 重建的店铺数量
 */
@PostMapping("/geo/rebuild")
public Result rebuildGeo() {
    return shopService.rebuildGeo();
}
```

**新增** `IShopService` 声明：

```java
/**
 * 按库里的店铺坐标整体重建 Redis GEO 索引。
 * <p>
 * 批量导入 / 造数之后必须调一次，否则「附近店铺」只认同步那一刻写进去的旧数据。
 */
Result rebuildGeo();
```

实测：`POST /shop/geo/rebuild` → `{"success":true,"data":50060}`，耗时 590 ms，
10 个 key 各 5,006 成员，`ZCARD` 合计 = 店铺总数。

### 4.5 索引补齐

```sql
-- 热门笔记：ORDER BY liked DESC 原来没有索引，10 万行要 filesort
ALTER TABLE tb_blog   ADD INDEX idx_liked (liked);

-- 关注/粉丝列表按 create_time 倒序分页：只有单列索引时仍要 filesort
ALTER TABLE tb_follow ADD INDEX idx_fans_time   (follow_user_id, create_time);
ALTER TABLE tb_follow ADD INDEX idx_follow_time (user_id, create_time);

-- 店铺同步预检 count(area LIKE '城市%') 走全表扫
ALTER TABLE tb_shop   ADD INDEX idx_area (area);
```

> 只加 `LIMIT` 不够：第一版改完是 **200 ms**，因为 `ORDER BY create_time` 没有索引覆盖，
> 每次都要对 10 万行做 filesort；补了复合索引才降到 **13 ms**。

---

## 5. 实测对比

测试方式：本机 HttpClient 直连 8081，token 取 `target/tokens.csv` 第一条，粉丝数 10 万、
关注数 5 万。

| 接口 | 改造前 | 改造后 | 说明 |
|---|---:|---:|---|
| `GET /follow/fans/1507?current=1&size=20` | 7,828 ms / 4.9 MB | **13 ms / 1.0 KB** | 第 1 页 |
| `GET /follow/follows/1508?current=1&size=20` | 3,606 ms / 2.5 MB | **13 ms / 1.0 KB** | 第 1 页 |
| `GET /follow/fans/1507?current=5000` | — | 295 ms | 深分页，见遗留问题 |
| `GET /follow/follows/1508?current=2500` | — | 148 ms | 同上 |
| `GET /blog/hot?current=1` | 206 ms | 30 ms | 索引 |
| `GET /shop/of/type?typeId=3&current=1` | 82 ms | 62 ms | `count(*)` 仍有成本 |
| `GET /shop/of/type?...&x=&y=`（GEO） | 4.1 ms（60 店） | 16 ms（50,060 店） | 覆盖全量，慢是应该的 |

---

## 6. 遗留问题

| 问题 | 现状 | 修法 |
|---|---|---|
| **深分页** | ✅ 已解决，见第 9 节 | keyset 分页，279 ms → 1.8 ms |
| **`hasMore` 靠条数推断** | ✅ 已解决，见第 9 节 | 后端返回 `{records, hasMore, nextCursor}` |
| **剩余 5 处 OFFSET 列表** | ✅ 已解决，见 10.1 | 全部改游标，`COUNT(*)` 一并去掉 |
| **发笔记推 10 万粉丝** | ✅ 已解决，见 10.2 | 异步线程池 + 分批 + pipeline |
| **评论列表全量返回** | ✅ 已解决，见 10.3 | 游标分页 + 前端「加载更多」 |
| **共同关注全量 IN** | ✅ 已解决，见 10.4 | 交集排序后限 200 条 |
| **GEO 重建全表加载** | ✅ 已解决，见 10.5 | 每批 5000 行扫描 |
| **列表 N+1** | `fillAuthor` / `fillLikedState` 每篇笔记两次查询 | 批量查 |
| **`LIKE '%关键词%'`** | 5 万行 82 ms，百万行会到秒级 | 前缀索引或全文索引 |

> 数据里还发现一条脏数据：一条关注记录指向不存在的用户（id 101506），
> 导致粉丝列表首页只返回 19 条。已清理。

---

## 7. 复现步骤

```powershell
# 1. 造数（建数字表 + 集合插入，约 30 秒）
mysql -u root -proot xiangli -e "CREATE TABLE IF NOT EXISTS seed_seq (n INT UNSIGNED NOT NULL PRIMARY KEY);"

# 2. 重建 GEO（新接口）
curl -X POST http://127.0.0.1:8081/shop/geo/rebuild

# 3. 验证
redis-cli ZCARD shop:geo:1          # 5006
redis-cli TTL cache:shop:7          # 1800
curl "http://127.0.0.1:8081/follow/fans/1507?size=20"
```

## 8. 回滚

```sql
DELETE FROM tb_blog_comments WHERE user_id >= 1506;
DELETE FROM tb_blog           WHERE user_id >= 1506;
DELETE FROM tb_follow         WHERE user_id >= 1506 OR follow_user_id >= 1506;
DELETE FROM tb_sign           WHERE user_id >= 1506;
DELETE FROM tb_voucher_order  WHERE user_id >= 1506;
DELETE FROM tb_user_info      WHERE user_id >= 1506;
DELETE FROM tb_user           WHERE phone LIKE '137%';
DELETE FROM tb_shop           WHERE name LIKE 'seedshop%';
DROP TABLE seed_seq;

ALTER TABLE tb_blog   DROP INDEX idx_liked;
ALTER TABLE tb_follow DROP INDEX idx_fans_time, DROP INDEX idx_follow_time;
ALTER TABLE tb_shop   DROP INDEX idx_area;
```

代码改动回滚：`git checkout -- xiangli/src nginx-1.18.0/html/xiangli/js/app.js`。

---

## 9. 第二轮改造：keyset 分页 + hasMore

第一轮把「全量拉取」改成了 `LIMIT offset, size`，首页降到 13 ms，但**翻得越深越慢**：
第 5000 页仍要 295 ms。第二轮把它彻底解决。

### 9.1 问题：OFFSET 的成本与页码成正比

同一时刻、同一条 SQL 的 `EXPLAIN ANALYZE` 对比（粉丝 10 万，取第 5000 页附近）：

```
-- 改造前：OFFSET 99980
-> Limit/Offset: 20/99980 row(s)  (actual time=279..279 rows=19)
    -> Index lookup on tb_follow using idx_fans_time (follow_user_id=1507) (reverse)
       (actual time=11.9..274 rows=99999)          ← 扫了 9.99 万条索引项

-- 改造后：keyset 游标
-> Limit: 21 row(s)  (actual time=1.81..1.84 rows=21)
    -> Index range scan on tb_follow using idx_fans_time
       over (follow_user_id=1507 AND create_time < '2025-10-29 00:00:00') OR (...)
       (actual time=1.81..1.83 rows=21)            ← 只扫 21 条
```

**279 ms → 1.84 ms，而且耗时与翻到第几页无关。**

### 9.2 为什么不直接用行构造器

最直觉的写法是 `WHERE (create_time, id) < ('...', 999999999)`，但 MySQL 8.4 在这里
**没有把它优化成范围扫描**：

```
-> Filter: ((create_time,id) < ('2025-07-29 00:00:00',999999999))  (actual time=714..714 rows=0)
    -> Index lookup on tb_follow using idx_fans_time (follow_user_id=1507) (reverse)
       (actual time=29.1..687 rows=99999)           ← 全范围扫描后再过滤
```

714 ms，比 OFFSET 还慢。所以最终用 **OR 拆开**的写法，它能被优化成
`index range scan`：

```sql
WHERE follow_user_id = ?
  AND (create_time < ? OR (create_time = ? AND id < ?))
ORDER BY create_time DESC, id DESC
LIMIT ?
```

### 9.3 改动前（第一轮的 offset 版本）

```java
@Override
public Result queryFollows(Long userId, Integer current, Integer size) {
    List<Long> ids = query()
            .eq("user_id", userId)
            .orderByDesc("create_time")
            .last(pageClause(current, size))     // LIMIT (cur-1)*size, size
            .list()
            .stream()
            .map(Follow::getFollowUserId)
            .collect(Collectors.toList());
    return Result.ok(toUserDTOs(ids));
}
```

### 9.4 改动后

`FollowServiceImpl.java`——两个方法收敛成一个 `queryPage`：

```java
@Override
public Result queryFollows(Long userId, Integer size, String lastTime, Long lastId) {
    return queryPage(userId, "user_id", "follow_user_id", size, lastTime, lastId);
}

@Override
public Result queryFans(Long userId, Integer size, String lastTime, Long lastId) {
    return queryPage(userId, "follow_user_id", "user_id", size, lastTime, lastId);
}

private Result queryPage(Long userId, String ownerField, String targetField,
                         Integer size, String lastTime, Long lastId) {
    int limit = clampSize(size);

    QueryWrapper<Follow> wrapper = new QueryWrapper<Follow>()
            .eq(ownerField, userId)
            .orderByDesc("create_time")
            .orderByDesc("id")
            // 多取一条用来判断 hasMore，省掉一次 COUNT
            .last("LIMIT " + (limit + 1));

    if (StrUtil.isNotBlank(lastTime) && lastId != null) {
        wrapper.apply("(create_time < {0} OR (create_time = {0} AND id < {1}))", lastTime, lastId);
    }

    List<Follow> rows = list(wrapper);
    boolean hasMore = rows.size() > limit;
    List<Follow> page = hasMore ? rows.subList(0, limit) : rows;

    boolean fans = "follow_user_id".equals(ownerField);
    List<Long> ids = page.stream()
            .map(f -> fans ? f.getUserId() : f.getFollowUserId())
            .collect(Collectors.toList());

    String nextCursor = null;
    if (hasMore && !page.isEmpty()) {
        Follow last = page.get(page.size() - 1);
        nextCursor = last.getCreateTime().format(CURSOR_TIME_FORMAT) + "_" + last.getId();
    }

    Map<String, Object> data = new LinkedHashMap<>(4);
    data.put("records", toUserDTOs(ids));
    data.put("hasMore", hasMore);
    data.put("nextCursor", nextCursor);
    return Result.ok(data);
}

private static final DateTimeFormatter CURSOR_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
```

`FollowController.java`——参数从 `current` 换成游标：

```java
@GetMapping("/follows/{id}")
public Result queryFollows(@PathVariable("id") Long userId,
                           @RequestParam(value = "size", defaultValue = "20") Integer size,
                           @RequestParam(value = "lastTime", required = false) String lastTime,
                           @RequestParam(value = "lastId", required = false) Long lastId) {
    return followService.queryFollows(userId, size, lastTime, lastId);
}
```

返回结构：

```json
{ "success": true,
  "data": { "records": [ ... ], "hasMore": true, "nextCursor": "2026-11-27 23:20:06_92048" } }
```

`app.js`——前端按 `hasMore` 决定要不要显示按钮，不再靠「条数是否满页」猜：

```js
function load(append) {
  dropMore();
  var q = url + '?size=' + PAGE;
  if (cursor) {
    var parts = cursor.split('_');
    q += '&lastTime=' + encodeURIComponent(parts[0]) + '&lastId=' + parts[1];
  }
  api.get(q).then(function (res) {
    res = res || {};
    var list = res.records || [];
    // ... 渲染 ...
    cursor = res.hasMore ? res.nextCursor : null;
    if (cursor) { /* 追加「加载更多」按钮 */ }
  });
}
```

### 9.5 一致性验证

连续翻页，检查有没有重复或漏掉：

| 接口 | 翻页数 | 记录数 | 去重后 | 重叠 |
|---|---:|---:|---:|---:|
| `/follow/fans/1507` | 20 | 400 | **400** | 0 |
| `/follow/follows/1508` | 10 | 200 | **200** | 0 |

游标用 `(create_time, id)` 两段而不是只用时间，是因为同一秒可能有多条关注记录，
只靠 `create_time < ?` 会漏掉同一秒里的第 2 条之后的数据。

### 9.6 接口层观察

keyset 之后，**深页不再比首页慢**（同一进程内 p50：首页 64 ms、深页 37 ms）。
首页反而更慢一点，原因是首页那 21 行的时间戳是随机的，回表时基本落在不同数据页；
而深页取的是时间相邻的一批，页命中率高。绝对值和运行环境相关，这里只看相对关系。

---

## 10. 第三轮：清掉剩余的「一次性全取」

第二轮只改了关注/粉丝一个接口。之后对全库做了一次审计，又发现 **5 处 OFFSET 列表**和
**4 处无上限的批量操作**，这一轮把它们全部处理掉。

### 10.1 五个列表接口改游标

| 接口 | 之前 | 现在 |
|---|---|---|
| `GET /shop/of/type`（无坐标） | `Page<>(current,5)` → `LIMIT offset,5` + `COUNT(*)` | `WHERE type_id=? AND id>? ORDER BY id LIMIT 5` |
| `GET /shop/of/name` | 同上 | `WHERE name LIKE ? AND id>? ORDER BY id LIMIT 5` |
| `GET /blog/hot` | `Page<>(current,10)` | `(liked,id)` 两段游标 |
| `GET /blog/of/me` | `Page<>(current,10)` | `WHERE user_id=? AND id>? ORDER BY id LIMIT 10` |
| `GET /blog/of/user` | 同上 | 同上 |

`page()` 去掉后，**`COUNT(*)` 也一并消失**——分页不再需要一次全表计数。

两个刻意的选择：

1. **首页列表用 `id ASC` 而不是 `id DESC`**。库里 5 万家造数店的 id 远大于真实店（1–60），
   倒序会让首页被 `seedshop123` 占满；升序保持了原来的展示顺序。
2. **GEO 分支（带 x/y）仍然用 `current`**。按距离排序的游标要存「上一页最后一条的距离」，
   浮点精度、坐标变化都会带来翻重翻漏，暂时不动。

### 10.2 发笔记：推模式异步化

**问题**：`saveBlog` 在请求线程里查作者全部粉丝，然后逐个 `ZADD`。
10 万粉丝就是 10 万次 Redis 往返，接口直接超时。

**改法**：请求线程只落库 + 投递任务，推送交给独立线程池。

```java
// 之前
List<Follow> follows = followService.query().eq("follow_user_id", authorId).list();
for (Follow f : follows) { stringRedisTemplate.opsForZSet().add(...); }

// 现在
feedPushExecutor.execute(() -> pushToFollowers(blogId, authorId));
return Result.ok(blogId);
```

`pushToFollowers` 三个控制：

| 手段 | 值 | 作用 |
|---|---|---|
| 分批 | 每批 500 行，`id > lastId` 游标 | 内存只保留一批 |
| pipeline | `executePipelined` 把一批 500 次 ZADD 合成 1 次往返 | 1000 条命令 → 1 次 RTT |
| 裁剪 | 每批 `ZREMRANGEBYRANK 0 -1001` | 收件箱只保留最近 1000 条，ZSet 不无限增长 |

线程池 `FeedPushConfig`：2~4 线程、队列 200、`CallerRunsPolicy`（队列满时退化为同步，
宁可慢也不丢任务）、关闭时最多等 30 秒在途任务。

**实测**（作者有 99,999 个粉丝）：

```
POST /blog      → 200，响应 65 ms
后台日志        → 笔记 131131 推送完成：粉丝 99999 个，耗时 8750 ms
Redis           → DBSIZE 1167 → 101115（新增 10 万个 feed:{userId}）
                        ZSCORE feed:1508 131131 → 有值
```

### 10.3 评论列表分页

三个查询（按笔记 / 按店铺 / 按用户）原来都是 `.list()` 全量。

笔记评论有个细节：**不能直接对整表分页**，否则一页 20 条可能全是某条热评的回复。

```sql
-- 1. 先分页取一级评论（最新在前）
WHERE blog_id=? AND parent_id=0 AND id < ? ORDER BY id DESC LIMIT 20
-- 2. 再把这 20 条的子回复一次性带出来
WHERE blog_id=? AND parent_id IN (20 个 id)
```

**为什么必须倒序**：改成 `id ASC` 时踩过一个坑——某篇笔记评论超过 20 条后，
新发的评论会落到**最后一页**，用户发完回到第一页就"看不到自己的评论"，
表现得像写入失败。倒序之后新评论必然在第一页。

店铺评价和个人评论是平铺列表，同样用 `id` 倒序游标。

前端加「加载更多」时用「累积数组 + 整体重绘」，而不是 `insertAdjacentHTML` 追加——
重绘会重新绑定点赞/回复事件，比追加更不容易漏绑。

**写入后可见性验证**：4 并发 × 25 轮「发完立刻查」，100 次全部立即可见（0 次漏读，3.6 s）；
回复嵌套也正常（父评论 `replies` 里能查到刚发的回复）。

### 10.4 共同关注限流

```java
// 之前：交集结果全量拼 IN
userService.listByIds(ids);
// 现在：按 id 倒序取前 200，并保持返回顺序
.sorted(Comparator.reverseOrder()).limit(200)
```

实测：造 300 个共同关注 → 接口返回 **200 条（1805 → 1606 倒序），112 ms**。

顺带修了个顺序问题：原来 `listByIds` 返回的顺序由数据库决定，和交集顺序无关；
现在按 `ids` 顺序组装，结果稳定。

### 10.5 GEO 重建分批

原来 `query().select(...).list()` 把 5 万行一次读进内存，改成每批 5000 行扫描。

**坑**：每种类型的 `shop:geo:{typeId}` 只能在**第一次遇到时** `DEL`，
否则后续批次会把前面写好的成员删掉。用 `clearedTypes` 记录已清过的类型。

```
POST /shop/geo/rebuild → 50060 条，1539 ms，ZCARD 合计 50060
```

比一次性版本（590 ms）慢一点，但内存恒定在 5000 行——百万行时这是唯一可行的做法。

同时删掉了 `ShopSyncServiceImpl` 里那份「全表 `list()` + 一店一次 `GEOADD`」的重复实现，
改为直接调用 `shopService.rebuildGeo()`：一份逻辑，一处维护。

### 10.6 覆盖索引：列顺序的坑

关注/粉丝的 keyset 虽然走索引，但索引里没有 `user_id`，每页要回表 21 次（23~31 ms）：

```sql
ALTER TABLE tb_follow ADD INDEX idx_fans_cover    (follow_user_id, create_time, id, user_id);
ALTER TABLE tb_follow ADD INDEX idx_follows_cover (user_id, create_time, id, follow_user_id);
ALTER TABLE tb_follow DROP INDEX idx_fans_time, DROP INDEX idx_follow_time;  -- 已成前缀冗余
```

**踩坑**：第一版写成 `(follow_user_id, create_time, user_id)`，`user_id` 排在 `id` 前面，
导致 `ORDER BY create_time DESC, id DESC` 用不上索引排序，**反而从 23 ms 变成 108 ms**
（`Filter` + 全范围扫描）。必须让 `id` 紧跟在 `create_time` 后面。

改完是 `Covering index lookup`，**0.8 ms / 0.6 ms**。

### 10.7 汇总

| # | 问题 | 改法 | 实测 |
|---|---|---|---|
| 1 | 关注/粉丝全量拉取 | keyset 分页 | 7.8 s → 13 ms |
| 2 | 深分页 OFFSET | 5 个列表接口改游标 | 279 ms → 1.84 ms |
| 3 | 热门榜无索引 | `idx_liked` | 206 ms → 30 ms |
| 4 | 关注/粉丝回表 | 覆盖索引（列顺序要对） | 23 ms → 0.8 ms |
| 5 | 发笔记推 10 万粉丝 | 异步 + 分批 + pipeline | 接口 65 ms，后台 8.75 s |
| 6 | 评论列表全量 | 游标分页 + 加载更多 | 有界 |
| 7 | 共同关注全量 IN | 限 200 + 保序 | 112 ms |
| 8 | GEO 重建全表 | 分批 5000 扫描 | 内存恒定 |

### 10.8 改动文件

| 文件 | 改动 |
|---|---|
| `modules/content/service/impl/BlogServiceImpl.java` | 发笔记异步推送 + 分批 pipeline + 收件箱裁剪；热门笔记改游标 |
| `config/FeedPushConfig.java` | **新增**，推送线程池 |
| `modules/content/service/impl/BlogCommentsServiceImpl.java` | 三个评论查询改游标分页 |
| `modules/content/controller/BlogCommentsController.java` / `ShopCommentController.java` | 增加 `size` / `lastId` 参数 |
| `modules/content/controller/BlogController.java` / `ShopController.java` | 5 个列表接口改游标（`hot` / `of/me` / `of/user`、`of/type` / `of/name`） |
| `modules/social/service/impl/FollowServiceImpl.java` | 共同关注限 200 + 保持顺序 |
| `modules/shop/service/impl/ShopServiceImpl.java` | 分类列表改游标；GEO 重建分批 |
| `modules/shop/service/impl/ShopSyncServiceImpl.java` | GEO 重建改为复用 `rebuildGeo()` |
| `js/app.js` | 首页列表 / 店铺评价 / 笔记评论接入游标与「加载更多」 |

### 10.9 验证

```powershell
# 分类列表游标：两页不重叠
curl "http://127.0.0.1:8082/shop/of/type?typeId=3&size=5"
curl "http://127.0.0.1:8082/shop/of/type?typeId=3&size=5&lastId=17"

# 评论分页
curl "http://127.0.0.1:8082/shop-comments/of/shop/1?size=2"
curl "http://127.0.0.1:8082/blog-comments/of/blog/16?size=2"

# GEO 重建（分批）
curl -X POST http://127.0.0.1:8082/shop/geo/rebuild     # 50060 条 / 约 1.5 s
```

实测结果：

```
分类列表  page1: 13,14,15,16,17    page2: 18,62,72,82,92    重叠 0
店铺评价  page1: 193,3             page2: 2,1               重叠 0
笔记评论  page1: 46,47             page2: 48                重叠 0
共同关注  300 个交集 → 返回 200 条
GEO 重建  50060 条，ZCARD 合计 50060
```

### 10.10 还没做的

| 问题 | 现状 | 为什么先不做 |
|---|---|---|
| 列表 N+1 | `fillAuthor` / `fillLikedState` 每篇笔记两次查询 | 一页 10 篇 = 20 次查询，量级小，收益有限 |
| `LIKE '%关键词%'` | 5 万行 82 ms，仍走全表扫 | 游标只解决翻页成本，根治要前缀索引/全文索引，属于产品语义变更 |
| 推送中途失败 | 应用重启会丢掉未推完的粉丝 | 需要本地消息表 + 启动补偿，成本明显高于收益 |
