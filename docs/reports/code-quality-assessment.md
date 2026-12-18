# 全局代码质量评估与优化报告

评估范围为 `xiangli/src/main/java/com/xiangli` 下 170 个 Java 源文件、关联测试及现有性能/上线评估记录。按用户约束未调整对外 HTTP DTO/API、数据库表结构或核心业务规则；只提交有明确触发条件的局部健壮性/并发优化。

## 本轮已修改

| 优先级 | 位置 | 发现与改动 | 验证 |
|---|---|---|---|
| 高 | `infrastructure/amap/ShopImageDownloader.java` | 下载器原本先将整个外部图片响应写入磁盘，再检查 8 MB 上限，响应超大时可造成磁盘耗尽。改为边读边限制，超过上限即终止并删除部分文件，原有失败回退仍保留来源 URL。 | 新增 `ShopImageDownloaderTest`，本地 HTTP 服务发送超限流，检查拒绝、清理和 URL 回退。通过。 |
| 中 | `modules/ai/memory/AiChatMemory.java` | `addTurn` 曾以共享 repository 对象作全局锁，不相关会话的写入也被串行化。改为 64 个有界会话锁条带，并让 `clear` 使用相同条带锁，保留同一条带内顺序保护。 | 新增并发测试验证不同会话写入能并行。`AiChatMemoryTest` 6 项通过。 |
| 中 | `modules/ai/memory/RedisChatMemoryRepositoryLiveTest.java` | Redis live 测试默认硬连 `16379`，导致普通 `mvn test` 在没有该端口时失败。改为显式传入 `-Dredis.test.port` 才启用，标准测试不会暗中依赖本机 Redis。 | 用 `-Dredis.test.port=6379` 对当前 Redis 单测实际连通并通过。 |

## 自动化验收

最终代码改动后的完整命令为 `mvn '-Dredis.test.port=6379' test`，**122 项通过，0 失败，0 错误，0 跳过**。该命令包含真实 Redis 仓储 live 测试，且 Spring 集成测试连接了本机 MySQL 8.4 与 Redis 6379。另单独运行 `mvn -Dtest=AiChatMemoryTest,ShopImageDownloaderTest test`，7 项通过。未修改数据库 schema 或业务接口。

## 已确认但本轮暂不改动的优化项

1. **店铺 GEO 深页开销**：`ShopServiceImpl.queryShopByType` 计算 `end = current * limit` 后让 Redis GEO 返回前 `end` 条，再丢弃前页结果。深分页的传输/排序成本随页码增加。使用游标或专门的 keyset GEO 方案会影响既有分页方式，需要单独设计兼容策略。
2. **笔记列表 Redis N+1**：`BlogServiceImpl.enrich` 对列表中的每条笔记分别查询点赞 ZSet。可考虑批处理/管道，并对空列表和匿名用户保持相同响应语义。
3. **逻辑缓存锁释放归属**：`CacheClient` 用固定值加租约锁，最后无条件删除锁。若持锁任务超过租约、另一请求续获锁，旧任务可能删除新任务的锁。宜采用唯一 owner token 与原子比较删除，并验证过期竞态。
4. **Redis 会话跨实例写竞争**：`RedisChatMemoryRepository` 的 `synchronized` 只保护当前 JVM。多实例对同一会话执行 read-modify-write 时仍可能覆盖消息或摘要状态。需要 Redis 原子脚本/乐观版本控制及多实例测试。
5. **坐标分页参数边界**：`ShopServiceImpl` 的 GEO 分支使用 `current` 做乘法且假设非空、正数。Controller 当前提供默认值，但极大或非法参数仍可能造成溢出/昂贵查询。修改前应明确对无效页码的既定 HTTP 行为并补回归测试。

以上待办是静态代码审查发现，尚未作为缺陷修复提交，也未宣称已验证。它们涉及分页契约或多实例语义，故按最小改动原则留待单独设计。

## 审查覆盖与限制

尝试按 AI、公共基础设施、业务模块并行启动 3 个只读子 Agent；其运行服务均返回额度不足的 403，未产生审查结果。本报告因此由主 Agent 对源码和测试做直接审查。AI、缓存、会话、Amap 图片、店铺检索、笔记 Feed、订单和拦截器均做了定向检查。全局评估不等同于形式化静态分析、依赖漏洞扫描、生产观测或人工审查。
