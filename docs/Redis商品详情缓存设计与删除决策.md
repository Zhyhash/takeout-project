# Redis 商品详情缓存设计与删除决策

商品改价后，Redis 里的旧价格已经删掉了，为什么数据库里还留着一条 `PENDING` 任务？

**第一次删除让新请求尽快读到新价格，第二次删除清理由并发读请求回填的旧价格。** 因此，`afterCommit` 即使删除成功也不改任务状态。只有 Scheduler 补删成功后，才把对应任务标为 `SUCCESS`。

这里的缓存 Outbox 指 MySQL 的 `cache_invalidation_task` 表。它记录要删除的 Redis 键，不保存商品快照，也不通过 RabbitMQ 投递。商品价格和实际库存以 MySQL 为准。

## 哪些请求使用缓存

商家详情接口 `GET /category/products/{id}` 和[用户浏览历史服务](../src/main/java/org/example/takeout/User/Service/BrowseHistoryService.java)都调用 [ProductService.getProductDetail](../src/main/java/org/example/takeout/Product/Service/ProductService.java)。浏览历史列表只保存商品 ID，展示时再逐个查详情。商家编辑页 `GET /category/products/{id}/edit`、购物车和结算直接查 MySQL。

| Redis 键 | 内容 | 有效期 |
| --- | --- | --- |
| `product:detail:{id}` | 商品详情 JSON，包含价格、状态、商家、分类和是否有货等信息 | 随机 50～70 分钟 |
| 同一个详情键，商品不存在时 | 字符串 `__NULL__`，避免短时间内反复查库 | 随机 2～5 分钟 |
| `Lock:product:detail:{id}` | 本次重建请求的 UUID | 固定 10 秒，无自动续期 |

读取采用 Cache Aside 模式。命中详情就返回，命中空值标记就报“商品不存在”。遇到坏 JSON、反序列化结果为空或缺少 `inStock` 的旧数据，先删掉再按未命中处理。

未命中时，读请求按商品 ID 抢重建锁。获得锁后再读一次缓存，仍未命中才查 MySQL，回填详情或空值标记。最后用 Lua 核对 UUID 并释放自己的锁。未获锁的请求最多等待 5 轮，每轮先等 100 毫秒，再读缓存，仍未命中才重新抢锁。

连续等不到结果且没拿到锁时，请求以超时结束，避免并发请求一起查库。Redis 读取、清理坏值或抢锁发生故障时，详情入口会直接查 MySQL。回填失败时仍使用刚查到的结果，不重复查库。完整分支见[商品详情缓存流程图](architecture/04-product-cache.md)。

## 哪些变更触发删除

| 写入场景 | 失效范围及原因 |
| --- | --- |
| 新建商品 | 取得 ID 后登记失效，清除该 ID 可能已有的 `__NULL__` |
| 编辑、上下架、逻辑删除和恢复 | 登记该商品的详情键，避免继续展示旧价格、旧状态或已删除商品 |
| 分类迁移 | 逐个登记迁移商品的详情键，因为缓存中包含 `categoryId` |
| 订单扣减或归还库存 | 只在 `inStock` 改变时登记。例如 5 → 4 无需删除，1 → 0 和 0 → 1 都要删除。缓存不保存精确库存 |

业务写入通过 `evictProductDetailCache` 调用 `requestInvalidation`。后者使用 `Propagation.MANDATORY` 加入已有事务，插入 `PENDING` 任务并注册提交回调。业务修改和任务一起提交或回滚。回滚时不执行回调。即使进程在提交后、回调执行前退出，任务仍留在 MySQL 中。

## 决策一　为什么立即删除成功也不改 Outbox 状态

最初考虑在 `afterCommit` 中顺手完成任务。下面是当时的伪代码，项目没有采用这个方案。

```java
delete(cacheKey);
markPendingTasksSuccess(cacheKey);
```

Redis 的 `DEL` 对同一个键是幂等的。键已经不存在时，再删一次仍然符合失效目标。`RedisCacheClient.delete` 不检查实际删除的键数，只要没有抛出异常，Scheduler 就可以继续标记成功。

数据库状态更新有不同的约束。假设任务已到期，Scheduler 已经读到这条 `PENDING` 任务，此时提交回调也在执行。如果回调先把它改成 `SUCCESS`，Scheduler 再次执行 `DEL` 仍会成功，但接下来的条件更新会匹配不到记录。

```sql
UPDATE cache_invalidation_task
SET status = 1
WHERE id = #{id} AND status = #{status}
```

这里的 `#{status}` 是扫描时的旧状态。更新 0 行会触发 `rows != 1` 检查，抛出 `IllegalStateException`，本批剩余任务也会中断。让两个执行路径都写状态，反而让一次正常的重复删除产生了异常。

| 执行路径 | 职责 | 对任务的影响 |
| --- | --- | --- |
| `afterCommit` | 提交后立即尝试一次 `DEL`，缩短旧值可见时间 | 成功不改状态，Redis 故障只记日志，也不增加 `retry_count` |
| Scheduler | 扫描到期任务，再次执行 `DEL` | 按任务 ID 和旧状态更新，成功标记 `SUCCESS`，失败记录次数并安排重试 |

同一个键可以有多条 `PENDING` 任务。按键批量标记成功，还可能提前结束另一次改价尚未到期的补删任务。Scheduler 按任务 ID 逐条处理，每次改价都能保留自己的补删机会。

这项分工消除了回调与调度器之间的状态竞争。当前没有独占领取任务的机制，多个调度实例之间仍可能扫到同一行。

## 决策二　为什么保留 PENDING 并延后约 15 秒补删

如果第一次删除成功就结束任务，即使 Redis 全程正常，也可能留下旧数据。以商品从 10 元改到 12 元为例，A 是读请求，B 是改价请求。

| 顺序 | 发生的事 | MySQL 价格 | Redis 详情键 |
| --- | --- | --- | --- |
| 1 | A 未命中缓存，从 MySQL 读到 10 元，暂时还没回填 | 10 元 | 不存在 |
| 2 | B 修改价格并提交失效任务，`afterCommit` 执行第一次 `DEL` | 12 元 | 不存在 |
| 3 | A 恢复执行，把先前查到的 10 元写入 Redis | 12 元 | **10 元** |
| 4 | Scheduler 扫到到期的 `PENDING`，再次 `DEL`，标记 `SUCCESS` | 12 元 | 不存在 |
| 5 | 下一个读请求未命中，查库并回填 | 12 元 | 12 元 |

第一次删除无法清除 A 手里尚未写入 Redis 的旧值。若 Scheduler 紧跟着第一次删除执行，两次删除都可能发生在第 3 步之前。为给在途读请求留出回填时间，`createPending` 在创建任务时设置首次到期时间。

```java
task.setNextRetryTime(LocalDateTime.now().plusSeconds(15));
```

**15 秒从创建任务时算起。** Scheduler 扫描 `PENDING` 时只取 `next_retry_time <= 当前时间` 的已提交任务。每轮扫描结束后再等 10 秒，每批最多取 100 条。长事务会缩短提交后剩余的等待时间，扫描间隔和积压也可能让实际补删更晚。

重建锁只协调读请求，改价和删缓存都不拿这把锁。若 A 在补删之后才回填，旧值仍可能保留到 TTL 到期或下一次失效。反过来，若补删前已有请求填入 12 元，补删也会清掉新值，代价是下一次读取需要重建。这里接受这次额外回源，以降低旧值长期留在缓存中的概率。

## 如何判断任务是否异常

| 观察到的状态 | 含义 |
| --- | --- |
| `PENDING (0)`，`retry_count = 0` | 尚未记录补删失败。即使第一次删除成功，也会看到这条记录 |
| `PENDING (0)`，失败 1～4 次 | Scheduler 分别延后 10、30、60、120 秒再试 |
| `FAILED (2)` | 第 5 次补删失败后转入低频扫描，保留原到期时间。每轮扫描结束后等 1 小时，再失败则将下次到期时间推迟 1 小时 |
| `SUCCESS (1)` | Scheduler 已完成补删。后续读请求仍可重建缓存。清理任务按创建时间删除已满 7 天的成功记录，每批最多 1000 条 |

## 源码与验证依据

- [商品详情缓存服务](../src/main/java/org/example/takeout/Product/Service/ProductDetailCacheService.java)和 [Redis 客户端](../src/main/java/org/example/takeout/Common/Redis/RedisCacheClient.java)实现读缓存、互斥重建、回填和删除。
- [失效任务服务](../src/main/java/org/example/takeout/CacheInvalidationTask/Service/CacheInvalidationTaskService.java)、[调度器](../src/main/java/org/example/takeout/CacheInvalidationTask/Config/CacheInvalidationTaskScheduler.java)和 [Mapper](../src/main/java/org/example/takeout/CacheInvalidationTask/Mapper/CacheInvalidationTaskMapper.java)分别定义提交回调与补删、扫描间隔和条件更新。
- [失效任务集成测试](../src/test/java/org/example/takeout/CacheInvalidationTask/Service/CacheInvalidationTaskServiceIntegrationTest.java)使用 H2 和模拟的 Redis 客户端。`pendingWorkerDeletesAgainAndMarksTaskSuccessAfterFastDelete` 验证两次删除与状态变化，`retryPendingTasksDoesNotExecutePendingTaskBeforeItsRetryTime` 验证未到期的任务不会执行。
- [商品改价集成测试](../src/test/java/org/example/takeout/integration/ProductDetailCacheInvalidationIntegrationTest.java)验证提交前保留缓存、提交后删除和新价格重建。上面的 A/B 并发时序用于解释设计，该测试只覆盖顺序改价流程。
