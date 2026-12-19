# Redis 与可靠副作用学习记录

学习主体整理：2026-10-02；当前状态补注：2026-10-26。  
依据：2026-10-26 对当前工作区源码与已有测试的静态核查。  
用途：接续结对学习；本文是导航，代码与测试优先于本文及历史报告。

当前状态以[当前项目风险与架构复核](当前项目风险与架构复核_2026-10-11.md)为准。本文保留 Redis/MQ 学习路线，历史 Redis 订单幂等实验及其测试已经删除；当前主路径使用数据库唯一键、参数指纹和事务。软删商品引用图片现已保留，历史订单图片的永久保留仍需单独定义。

## 当前进度与学习判断

已经实践商品 Cache Aside、登录失败计数、订单滑动窗口限流，以及“同事务保存失效任务、提交后快删、定时补删”。无需重学基础命令，也无需为了展示技术把 Redis 幂等实验强行接入下单接口。

下一阶段建议：**先收尾当前商品图片的资源生命周期，再用“订单支付成功后通知商家”学习 RabbitMQ，最后组合事件 Outbox 与消费者幂等。** 每次只推进一个主要知识点，业务代码优先由用户亲手完成。

| 能力 | 当前实际状态 |
| --- | --- |
| 商品详情缓存 | `GET /category/products/{id}` 已走 Redis；MySQL 是事实来源 |
| 商家编辑详情 | `GET /category/products/{id}/edit` 直接读 MySQL，返回当前库存与 `version` |
| 登录失败限流 | 用户、商家、骑手登录均已接入账号维度限流 |
| 订单创建限流 | `POST /order` 已接入 ZSET + Lua 滑动窗口 |
| 订单创建幂等 | 主路径使用 `userId + requestId` 数据库唯一键与本地事务 |
| Redis Hash/Set 实验 | `Experiment` 包下仍有 Hash 购物车和 Set 关注关系示例；不参与实际购物车/关注业务 |
| Redis 订单幂等 | 历史 `RedisOrderCreationExperiment` 已删除，删除前也未接入 Controller |
| 缓存失效任务 | 同事务写 `PENDING`，`afterCommit()` 快删，定时补删后才标成功 |
| 骑手位置 | `RiderLocationService` 已实现 Redis GEO 查询与位置写入，并用 ZSET 跟踪最后活跃时间及清理超时位置；目前仓库未找到位置服务的业务接口调用方 |
| 商家新订单提醒 | 进程内 SSE + 数据库 `merchant_seen`/ACK；不是 Redis Pub/Sub 或消息队列 |
| Redis Stream / Pub/Sub | 尚未接入 |
| 商品图片 | 工作区已有本地上传、静态访问、持久化卷配置和孤儿图片清理 |
| RabbitMQ / Outbox 消息 | 已接入 `order.paid` 支付成功通知（Outbox + RabbitMQ + Inbox）；`createOrder` 的 `order.created` 为无用遗留；本次 MQ 接入并非必要（为用为用），原有提交后异步 SSE 已足够 |

本次只做静态核查和文档更新，没有修改业务代码，也没有运行测试。“已有测试覆盖”表示核对了对应测试源码及断言，不代表本次验证通过。

## 一、商品缓存：展示副本与编辑数据分开

`MerchantProductController.getDetail()` → `ProductService.getProductDetail()` → Redis。命中 JSON 后转换 `ProductDetailCacheDTO`，再检查商品所属商家；未命中时竞争重建锁，从 MySQL 加载并写回。

已实践的保护：

- 不存在商品缓存 `__NULL__`，随机 TTL 2～5 分钟；正常缓存随机 TTL 50～70 分钟。分别减少重复查库穿透与集中失效，不能保证 Redis 故障时数据库不承压。
- `SET NX` 重建锁租期 10 秒，每个请求使用 UUID token，Lua 比较 token 后删除，防止误解锁。
- 首次及重试获得锁后都再读缓存，处理“未命中到真正拿锁之间别人已重建”的窗口。
- 未拿锁最多等待 5 次、每次 100ms，期间读缓存并重新抢锁；仍无结果返回业务超时，不让所有等待者直接回源。
- 中断等待会恢复线程中断标记再抛业务异常；只有获得锁后才进入解锁的 `try/finally`。
- JSON 损坏或缺少 `inStock` 时删除并重建，兼容旧缓存结构。

缓存 DTO 保存 `inStock = stock > 0`，不保存精确库存与编辑版本。库存仍为正数的普通增减不失效；零与正数跨界，以及编辑、上下架、删除、恢复时，登记失效任务。交易扣库存使用 MySQL 条件更新，不能用缓存 `inStock` 裁决。

新建商品插入并取得 ID 后也会登记详情缓存失效，处理这个 ID 先前可能已有的 `__NULL__` 空值标记；任务与商品同事务提交，提交后才删除。相关实现见 [ProductService](../src/main/java/org/example/takeout/Product/Service/ProductService.java)，已有事务测试见 [ProductCreateCacheTransactionTest](../src/test/java/org/example/takeout/Product/Service/ProductCreateCacheTransactionTest.java)。

新增 `getMerchantProductDetail()` 直接查询当前商家的商品及分类，返回 `MerchantProductVO` 的库存、`version`。编辑时取得版本，更新时检查版本，防止旧表单静默覆盖；读取当前版本并不锁住商品，读取后别人仍可修改。

### 异常与租约边界

当前缓存编排位于 `ProductDetailCacheService`，Redis 访问位于 `Common/Redis/RedisCacheClient`（历史名称为 `ProductCacheService`）。读取、抢锁、删除故障转换为 `RedisCacheUnavailableException`；详情入口捕获后降级只读 MySQL。写缓存、解锁故障记录异常并吞掉，已查询的结果仍可返回。锁等待超时是业务异常，不触发故障降级。异常契约尚未完全统一。

看门狗对应的就是这个**商品详情缓存重建锁**。它由 [ProductDetailCacheService](../src/main/java/org/example/takeout/Product/Service/ProductDetailCacheService.java) 调用 [RedisCacheClient](../src/main/java/org/example/takeout/Common/Redis/RedisCacheClient.java) 的 `SET NX` 加固定 10 秒 TTL 实现；当前没有自动续租（也没有使用 Redisson 看门狗），也没有版本围栏。10 秒是租期，不是 SQL 超时：如果 A 查库超过租期，B 可以重新持锁；token 只防止 A 删除 B 的锁，不能阻止 A 继续写缓存。当前[架构决定 F02](architecture/06-findings.md)接受这个窗口，暂不增加锁续期；自动续期也不能单独保证读写缓存强一致。

已有 `ProductServiceTest`、`ProductDetailCacheServiceTest`、`RedisCacheClientTest` 覆盖命中、空值、重建、抢锁重试、超时、缓存写失败不重复查库和库存跨界失效。解锁封装测试模拟脚本结果，不代表真实 Redis 已验证 token 比较。尚未看到坏 JSON/旧结构、中断、读取及抢锁异常降级的明确测试。

真实 MySQL + Redis 的 `ProductDetailCacheInvalidationIntegrationTest` 验证顺序改价、提交前保留缓存、提交后删除和新价重建，不是并发旧值回填测试。

## 二、缓存失效任务：提交后快删 + 持久化补删

### 当前时序

商品写事务 → 修改 MySQL → `requestInvalidation(cacheKey)` 同事务插入 `PENDING` → 注册 `afterCommit()` → 外层提交 → 快速 Redis `DEL`。

`Propagation.MANDATORY` 要求已有事务；无事务调用失败。任务插入失败会阻止业务事务提交，避免修改成功却没留下失效意图。外层回滚时商品与任务一起回滚，也不执行提交后删除。

**快删成功也保留 `PENDING`，不标记 `SUCCESS`。** 快删遇到 Redis 异常只记录日志，已提交业务不受影响。定时任务随后再次执行幂等 `DEL`，成功后按预期旧状态更新为 `SUCCESS`。

任务只存 cacheKey，不异步写商品快照；旧任务重复执行最多再删缓存，不会主动写回旧价格。

### 为什么快删成功仍保留任务

以价格 10 元改为 12 元说明：

1. A 尚未提交改价；B 缓存未命中，从 MySQL 读到旧的 10 元，暂停在写缓存之前。
2. A 提交，`afterCommit()` 删除缓存。
3. B 把先前的 10 元写回。
4. C 在任务到期后再次删除，后续请求从 MySQL 重建为 12 元。

若 A 提交后进程退出、快删回调没有执行，已提交的 `PENDING` 也能在应用恢复后继续补偿。

原风险清单 R-12 的“提交前删除且立即标成功”时序已被当前代码修正。**延迟补删仍不是强一致保证**：极慢的 B 如果在 C 删除之后才回填，旧值仍可能留下，最终依赖下一次失效或 TTL。现有测试未证明所有并发交错均被解决。

### 实际重试规则

初始 `nextRetryTime` 为**创建任务时刻 + 15 秒**，不是提交后重新计时；长事务提交时可能已到期。

| 阶段 | 当前行为 |
| --- | --- |
| 快删 | 提交后执行一次；成功或 Redis 失败都保留 `PENDING`，不增加重试计数 |
| `PENDING` 扫描 | 每轮完成后等待 10 秒，每批最多 100 条，只取到期任务 |
| 前四次短周期失败 | 依次安排 10、30、60、120 秒退避，保持 `PENDING` |
| 第五次短周期失败 | 转 `FAILED`，计数增至 5，保留原 `nextRetryTime`；正常路径不会走到 Mapper 中的 300 秒分支 |
| `FAILED` 扫描 | 每轮完成后等待 1 小时，每批最多 100 条，只取到期任务 |
| 长周期失败 | 计数加一，下次时间设为数据库当前时间 + 1 小时 |
| 删除成功 | 按预期旧状态标 `SUCCESS`；Key 已不存在也可视为删除成功 |
| 成功记录清理 | 每轮完成后等待 1 小时；按创建时间清理满 7 天的 `SUCCESS`，每批最多 1000 条，按创建时间和 ID 升序 |

`FAILED` 是长周期补偿状态，不是永久放弃。7 天从任务创建时间计算，不是成功时间；`PENDING` 和 `FAILED` 不会被此清理删除。

状态条件更新不等于任务抢占；当前没有领取/租约，多实例可重复处理。Redis 删除失败且失败记录成功时能继续下一条；数据库异常或状态更新行数异常仍可能中断本批。扫描未指定稳定排序，同 Key 不聚合；成功记录已有定时清理。当前按单实例、单消费者运行，扩大部署前再评估领取和积压治理。

`CacheInvalidationTaskServiceIntegrationTest` 使用 H2 与模拟 Redis，已有断言覆盖 MANDATORY、提交后执行、回滚不删、业务写和任务共同回滚、快删失败仍提交、补删才成功、第五次失败转 `FAILED`、长周期恢复，以及 `SUCCESS` 七天边界和每批 1000 条清理。模拟状态变化不等于真实多实例抢占测试。

## 三、登录失败限流：账号计数与失败窗口

三条登录均调用 `LoginAttemptLimiter`。Key 为 `security:login:fail:{role}:{loginName}`：查认证数据库前 `checkAllowed()`；账号不存在或密码错误均 `recordFailure()`；凭据正确后 `clearFailures()`，再判断账号状态并签 Token。

计数表达“连续凭据验证失败”，所以账号禁用或 Token 签发失败不撤销正确凭据后的清除。

- Lua 原子执行 `INCR` 与条件 `EXPIRE`，避免首次计数成功却无 TTL。
- 首次失败开启 5 分钟观察窗口；第 2～4 次不重置 TTL；第 5 次设置完整 5 分钟锁定时间。
- 计数达到 5 且剩余 TTL 为正时拒绝；限流异常转换为响应体 `code = 403`，当前处理器未设置 HTTP 403。
- Redis 存储异常转换为 `LoginAttemptStoreException`；限流器记录日志并 fail-open，故障期间优先登录可用性，保护会减弱。

A/B 可同时通过前置检查后分别计数。Lua 不会召回在途请求，也不把密码验证与 Redis 合成事务，因此计数可以超过 5。当前只有账号维度，账号轮换、IP/NAT、可信代理等留到多维限流阶段。

已有 `LoginAttemptLimiterTest`、三种账号 Service 测试及 `RedisLoginAttemptStoreIntegrationTest`，覆盖阈值、调用顺序、凭据清除、fail-open 和真实 Lua TTL 变化。

## 四、新增订单创建限流：ZSET 滑动窗口

主路径：`OrderController.create()` → `OrderCreateRateLimiter.tryAcquire(userId)` → `OrderService.createOrder()` → `OrderTransactionExecutor`。

规则为**同用户滑动 10 秒最多放行 5 次创建请求**：Key `rate:order:create:{userId}`；score 为应用传入的毫秒时间，member 为时间戳 + UUID，避免同毫秒互相覆盖。Lua 原子清理 `score <= now - 10秒`、计数、判断、加入本次记录并设置 15 秒 TTL。窗口为 `(now - 10秒, now]`，拒绝时不加入也不刷新 TTL。

Redis 异常/null 结果 fail-open；正常拒绝返回响应体 `code = 1001`（`RATE_LIMIT_EXCEEDED`），全局处理器没有设置 HTTP 429。15 秒 TTL 是清理机制，不是业务窗口。

限流位于数据库幂等查询之前：同 `requestId` 重试与后续业务失败的已放行请求都计入额度。A 连续提交 5 次相同 requestId，可以返回同一张订单，第 6 次仍可能被限流。**限流控制频率，幂等控制重复副作用，事务控制一起提交或回滚。**

已有单测验证放行、拒绝、异常/null 降级；真实 Redis 集成测试验证第六次拒绝与用户隔离，API/响应测试验证业务码 1001。尚未看到窗口滑出、同毫秒并发、多实例时钟偏差的完整测试；当前采用应用时钟。

## 五、订单主路径与 Redis 实验的边界

主路径以 `uk_orders_user_request_id(user_id, request_id)` 裁决重复请求：先查已有订单并比较请求指纹，未命中则准备数据，由独立 `OrderTransactionExecutor` 开启事务，覆盖订单插入、购物车数量条件消费/归零删除、库存条件扣减及明细写入。重复键分支再次核对指纹后返回已有订单 ID 和编号，不保存首次 HTTP 响应快照。准备得到 `CART_EMPTY` 时也按原 key 补查；其他准备错误不进入此分支。

已删除的历史 Redis 实验为 `MISSING` → `SET NX PROCESSING`（10 秒）→ `SUCCEEDED:{orderId}`（10 分钟），当时未接 Controller。入口 GET 的 `DataAccessException` 可降级，其他操作降级不统一，清理失败可覆盖原异常；没有 owner token，长事务越过租期后旧请求可能清理新标记。保留这段用于学习租约边界，不将其列为当前生产风险，演进来源见[重构历史](架构重构历史与测试职责.md)。

支付是本地模拟支付。商家接单要求 `PAID`；制作完成同事务执行 `PREPARING → READY` 并创建 `WAIT_ASSIGN` 配送任务；骑手接取和送达也同事务修改任务与订单。MQ 用于后续通知，不为展示技术拆开这些核心事务。

相同 requestId 现已比较收货信息/备注指纹；购物车/商品预检与写事务间仍有窗口，但写入通过 Header 锁、购物车数量条件和商品库存条件保护。准备阶段商品报价/名称与商家营业状态快照是已接受语义。真实支付、自动重试或共享环境下重新评估，不因 MQ 顺带扩大改造范围。

## 六、当前先收尾：商品图片资源生命周期

商品名称已采用“同一商家未删除商品名称唯一”：`active_name_guard` 生成列及唯一索引、20260922 迁移已存在；删除释放名称，恢复重新竞争名称并处理冲突。可恢复商品也意味着删除不一定是永久放弃图片。

工作区新增链路：`POST /category/products/image` 上传 → 校验 5MB、JPEG/PNG MIME、后缀与 `ImageIO` 可解码 → UUID 名称写入 `./uploads/products` → 返回 `/uploads/products/{filename}` → 商品保存 URL。静态映射、公开图片 GET、Compose 持久化卷已配置。上传与商品保存分开，数据库回滚不会自动撤销文件写入。

清理任务每轮完成后等待 12 小时；候选为顶层普通文件且修改时间严格超过 24 小时，排除**所有商品（含逻辑删除商品）**引用后删除。单文件删除失败记录并继续；引用查询失败传播异常，尚未执行删除。

当前已明确保留可恢复商品的原图；软删行持续引用的文件不会因 24 小时到期被回收。购物车和订单图片快照仍不单独参与引用查询，商品替换图片后历史快照是否永久保护旧图属于独立保留政策，不能只看“24 小时到了”。

并发窗口也仍在：A 查询无引用，B 随后把 URL 绑定商品，A 再删文件。宽限时间不能把引用判断与删除变成原子操作。

已有清理 Service、H2 Mapper、调度注册和编辑详情/version 测试；尚未看到上传到静态访问的完整验证与引用/清理并发测试。小收尾关卡为：

1. 可恢复商品图片已保留；以后按需求明确历史订单图片的保留规则及软删图片存储治理。
2. 验证上传 → 绑定 → 替换 → 清理，以及删除/恢复和历史记录。
3. 用 A/B 时间线说明竞态，选当前可接受的边界；不要求一次引入对象存储、完整资产表或分布式锁。

## 七、下一主线：支付成功通知与 RabbitMQ

### 场景与学习顺序

创建后是 `WAIT_PAY`，商家待接单列表只含 `PAID`，因此首个场景选**支付成功后通知商家有新待接订单**。后续再扩展送达通知。**2026-12-16 状态补注：** `order.paid` 的 Outbox、RabbitMQ 发布/消费与 Inbox 去重已经接入，消费者最终调用原有 `MerchantSseService` 发送 SSE；`createOrder` 的 `order.created` 链路是无用遗留，仅保留定义。需要强调：本次把 SSE 接入 MQ 实际上并不必要，主要是为了使用 MQ 而额外接入（为用为用）；原有的支付事务提交后异步执行 SSE 通知已经足够完成推送，无需 MQ。以下学习路线保留作背景。

**第一步：定义 OrderPaid，解释双写窗口。** 沿用 `OrderService.payOrder()`，明确 `eventId`、`orderId`、`merchantId` 和触发时机，先画正常流程及失败：

- 数据库提交后进程在发送前退出：事件丢失。
- 消息已发而数据库随后回滚：可能通知未成功支付的订单。
- broker 已接收但发送方未收到确认：重试可能重复发布。

提交后回调避免回滚也发送，却不是持久化事件记录，进程退出后不能自行恢复；这与当前持久化失效任务形成学习连接。

**第二步：先学 RabbitMQ 投递与消费。** 一个生产者、一个 exchange、routing key 和队列，逐步练习手动 ack、失败重投、有限重试及死信，观察重启、断连和重复发送。

publisher confirm 表达 broker 接受发布，consumer ack 表达消费方处理确认，两者独立；发送正常返回不等于消费者已处理。参照 [RabbitMQ 官方确认文档](https://www.rabbitmq.com/docs/confirms)。

重发和未 ack 重投会产生重复，不能承诺端到端恰好一次，参照 [官方可靠性指南](https://www.rabbitmq.com/docs/reliability)。多个发布通道、消费者及重投会影响业务观察顺序，参照 [官方队列顺序说明](https://www.rabbitmq.com/docs/queues#message-ordering)。消费者不能拿迟到事件覆盖订单权威状态。

**第三步：组合事件 Outbox、MQ 和消费者幂等。** 支付事务同时保存状态与 OrderPaid Outbox → 独立发布器发送并处理确认/无法路由 → 消费者以 eventId 数据库幂等 → 保存通知成功后 ack。

Outbox 保存可靠待办，MQ 负责传输、缓冲与解耦。现有 `cache_invalidation_task` 只存待删 Key，不直接充当订单事件表；事件需要类型、内容及发布状态。

去重记录与通知写入应在同一本地事务中，否则可能“已去重但通知未写入”。发布成功未标 Outbox 就退出、消费提交后未 ack 就退出，都可重复执行，因此重试与幂等要一起设计。短信等外部副作用不由数据库通知事务自动保证。

阶段验收：回滚无事件；broker 不可用保留待发布记录；确认丢失可安全重试；重复事件只产生一条通知；消费提交前失败不 ack；提交后 ack 前退出可重投；无法路由及反复失败有可检查的去向。先完成一个事件类型，再扩展。

## 八、后续候选与代码导航

当前接受单实例扫描、固定缓存等待与限流 fail-open，Redis 订单幂等实验已经删除。以后按实际需求选择多维限流、缓存等待抖动/截止时间、任务领取/聚合/归档、命中率和积压监控。自动迁移已由 Flyway 实现，实际部署仍应核对迁移历史。进入共享或长期环境前再核对旧值回填、任务异常中断和图片清理，不把所有增强塞进 MQ 入门。

源码根目录为 `src/main/java/org/example/takeout/`，测试根目录为 `src/test/java/org/example/takeout/`；下表常规路径相对于对应根目录。新增条目使用从本文件所在 `docs/` 目录出发的链接。

| 主题 | 主要源码 | 主要测试 |
| --- | --- | --- |
| 商品缓存与编辑 | `Product/Service/ProductService.java`、`Product/Service/ProductDetailCacheService.java`、`Common/Redis/RedisCacheClient.java`、`Product/Cache/ProductDetailCacheDTO.java`、`Product/Controller/MerchantProductController.java` | `Product/Service/ProductServiceTest.java`、`Product/Service/ProductDetailCacheServiceTest.java`、`Common/Redis/RedisCacheClientTest.java`、`integration/ProductDetailCacheInvalidationIntegrationTest.java`、`Product/Service/ProductCreateCacheTransactionTest.java` |
| 持久化失效 | `CacheInvalidationTask/Service/CacheInvalidationTaskService.java`、`CacheInvalidationTask/Mapper/CacheInvalidationTaskMapper.java`、`CacheInvalidationTask/Config/CacheInvalidationTaskScheduler.java` | `CacheInvalidationTask/Service/CacheInvalidationTaskServiceIntegrationTest.java` |
| 登录限流 | `Common/Auth/LoginAttemptLimiter.java`、`Common/Redis/RedisLoginAttemptStore.java`、三种账号 Service | `Common/Auth/LoginAttemptLimiterTest.java`、`integration/RedisLoginAttemptStoreIntegrationTest.java`、三种账号 Service 测试 |
| 下单限流 | `Order/Limited/OrderCreateRateLimiter.java`、`Order/Controller/OrderController.java` | `Order/Service/OrderCreateRateLimiterTest.java`、`integration/OrderCreateRateLimiterIntegrationTest.java`、`Common/OrderRateLimitResponseTest.java`、`api/CartOrderApiTest.java` |
| 数据库幂等 | `Order/Service/OrderService.java`、`Order/Service/OrderTransactionExecutor.java`、`Order/Support/OrderRequestFingerprint.java` | `integration/OrderServiceIntegrationTest.java`、`Order/Service/OrderTransactionExecutorIdempotencyTest.java`、`Order/Service/OrderServiceValidationTest.java` |
| 图片清理 | `Product/Service/ProductImageService.java`、`Product/Config/ProductImageCleanupService.java`、`Product/Mapper/ProductMapper.java` | `Product/Service/ProductImageServiceTest.java`、`Product/Mapper/ProductImageCleanupMapperTest.java`、`Product/Config/ProductImageCleanupServiceTest.java` |
| Redis Hash/Set 实验（非业务主路径） | [RedisHashCartServiceExperiment](../src/main/java/org/example/takeout/Experiment/RedisHashCartServiceExperiment.java)、[RedisSetFollowServiceExperiment](../src/main/java/org/example/takeout/Experiment/RedisSetFollowServiceExperiment.java) | [Hash 单测](../src/test/java/org/example/takeout/Experiment/RedisHashCartServiceExperimentTest.java)、[Hash Redis 集成测试](../src/test/java/org/example/takeout/Experiment/RedisHashCartServiceExperimentIntegrationTest.java)；未找到 Set 实验的专属测试 |
| 骑手位置 Redis GEO（服务实现，未找到业务接口调用方） | [RiderLocationService](../src/main/java/org/example/takeout/Rider/Service/RiderLocationService.java)、[RiderLocationCleanupScheduler](../src/main/java/org/example/takeout/Rider/Config/RiderLocationCleanupScheduler.java) | [RiderLocationServiceTest](../src/test/java/org/example/takeout/Rider/Service/RiderLocationServiceTest.java)、[RiderLocationServiceIntegrationTest](../src/test/java/org/example/takeout/integration/RiderLocationServiceIntegrationTest.java)、[RiderLocationCleanupSchedulerTest](../src/test/java/org/example/takeout/Rider/Config/RiderLocationCleanupSchedulerTest.java) |

资源与部署依据：`src/main/resources/mapper/ProductMapper.xml`、`deploy/schema.sql`、`deploy/migrations/V20260912__cache_invalidation_task.sql`、`deploy/migrations/V20260922__product_active_name_uniqueness.sql`、`compose.yaml`。项目已接入 Flyway，脚本存在仍不代替核对实际环境的迁移历史。

真实 Redis 测试在依赖不可用时可能 assumption 跳过；部分集成测试使用专用 MySQL 库并清表。运行前先读配置与准备逻辑，跳过不算覆盖，不对业务数据库运行清表测试。

旧风险清单与重复架构/数据库审计报告已归并至[当前项目风险与架构复核](当前项目风险与架构复核_2026-10-11.md)。发生冲突以当前代码及测试为准。每次开始新阶段，都先阅读本文的学习路线与当前风险报告，再检查调用链和工作区改动。
