# RabbitMQ 当前拓扑与消息处理

2026-12-10 根据仓库配置与源码整理。2026-12-14 补充死信收集进度，2026-12-16 更新为 `order.paid` 支付成功通知链路，2026-12-17 补充死信重放最多 3 次与 `REVIEW` 状态流向，2026-12-19 补充发布计数与补发不设上限、按队列聚合的告警任务，以及清理任务覆盖 `PENDING` 与 `REVIEW`；方案取舍见 [RabbitMQ 失败消息分类与恢复架构决策](RabbitMQ失败消息分类与恢复架构决策.md)。

> **必要性说明（2026-12-16）**：本次把支付成功后的商家 SSE 提醒改走 MQ 并不必要，主要是为了使用 MQ 而额外接入（为用而用）。原有“支付事务提交后异步执行 SSE 通知”的执行方式已经足够完成原有的推送消息，无需 MQ。引入 Outbox、队列、消费者和 Inbox 后链路更长、组件更多，而且 SSE 仍然不是可靠送达保证。

> **无用遗留说明（createOrder）**：`createOrder` 相关的 `order.created` 任务/消息链路当前是无用的。订单创建事务已不再写入 `order.created` 消息，`order.created.queue` 也没有消费者；`OrderMessage`、`ORDER_CREATED_*` 常量、`OrderEventProducer.enqueueOrderCreated`、旧队列/绑定与迁移只是保存保留，不产生实际业务任务。它来自初期没有决定好锁方案时的过渡设计，不属于当前支付成功提醒链路。详见 [订单创建架构](architecture/02-order-creation.md)。

## 订单支付成功事件拓扑

```mermaid
flowchart LR
    P[payOrder / confirmOrderPayment<br/>支付事务] --> O[(mq_outbox)]
    O --> D[OutboxDispatcher]
    D --> X[order.exchange<br/>direct]
    X -->|order.paid| Q[order.paid.queue<br/>quorum]
    Q --> C[OrderPaidConsumer]
    C --> I[(mq_inbox)]
    C --> S[OrderMessageService.notifyMerchantNewOrder]
    S --> E[MerchantSseService.notifyNewOrder<br/>尽力而为 SSE 刷新提醒]
    Q -->|达到投递上限或拒绝且不重入| DX[dead.exchange<br/>direct]
    DX -->|order.dead| DQ[order.dead.queue]
    DQ --> L[DeadLetterListener]
    L --> DLR[(mq_dead_letter)]
    DLR --> RS[RecoveryScheduler]
    RS -->|默认交换机按队列名直投<br/>等待发布确认| Q
    I -.->|清理任务匹配 Inbox| DLR
    RS -->|本轮发布满 8 次仍未确认| AL[每 5 分钟按队列聚合<br/>输出 ERROR 告警]
```

| 角色 | 名称 | 类型与绑定 | 用途 |
| --- | --- | --- | --- |
| 业务交换机 | `order.exchange` | 持久化 Direct Exchange，非自动删除 | 接收订单支付成功事件 |
| 业务队列 | `order.paid.queue` | 持久化 Quorum Queue，通过 `order.paid` 绑定到业务交换机 | 支付成功事件的消费入口 |
| 历史遗留队列 | `order.created.queue` | 持久化 Quorum Queue，通过 `order.created` 绑定到业务交换机 | 早期 createOrder 过渡设计保留；当前无生产者写入、无消费者 |
| 死信交换机 | `dead.exchange` | 持久化 Direct Exchange，非自动删除 | 接收业务队列转出的死信 |
| 死信队列 | `order.dead.queue` | 持久化队列，通过 `order.dead` 绑定到死信交换机 | 保留超过投递上限或被拒绝且不重入的消息 |
| 重放投递 | 默认交换机（空名称） | 不经业务交换机，按来源队列名作为 routing key 直投原队列 | `RecoveryScheduler` 把死信原文发回来源队列并等待发布确认，避免原交换机把消息再分发给其他队列 |

两个业务队列都配置了 `x-delayed-retry-type=failed`、重试延迟下限 10 秒、上限 60 秒和 `x-delivery-limit=3`。达到投递上限后，消息按死信交换机和 routing key 转入 `order.dead.queue`。

`DeadLetterListener` 监听 `order.dead.queue`。`DeadLetterCollector` 提取消息 ID、原始消息体、来源队列、交换机、路由键和消息头。监听器调用 `saveIfAbsent` 将记录保存至 `mq_dead_letter`（初始 `PENDING`、`retry_count=0`），方法正常返回后 ACK。此后由 `RecoveryScheduler` 的四个定时任务接管，按[失败分类白名单和退避时间](RabbitMQ失败消息分类与恢复架构决策.md)决定是否重放：

| 任务 | 每轮结束后的间隔 | 做什么 |
| --- | --- | --- |
| `replayPendingDeadLetters` | 10 秒 | 为 `retry_count < 3` 的到期 `PENDING` 记录开启新一轮，认领后改为 `REPLAYING` |
| `retryUnconfirmedReplays` | 10 秒 | 补发已到期且未匹配 Inbox 的 `REPLAYING` 记录，沿用原轮次 |
| `clearConsumedReplays` | 60 秒 | 把匹配到 Inbox 的 `PENDING`、`REPLAYING`、`REVIEW` 记录改为 `REPLAYED`，并删除对应失败记录 |
| `alertPublishFailures` | 5 分钟 | 按来源队列聚合本轮已发布 8 次及以上、仍在补发且未匹配 Inbox 的记录，每个队列输出一条 ERROR 日志 |

同一轮内的发布次数不设上限：每次认领递增 `publish_attempt_count`，并按 60、120、240、480 秒、之后固定 600 秒的退避写入 `next_retry_time`，首次发布计入次数。第 8 次仍未确认时记录进入告警聚合并继续补发；发布确认成功且未被退回时清空时间并将发布次数归零。只有重放的消息再次进入死信队列才增加 `retry_count`：前两轮回到 `PENDING` 按策略退避，第三轮转为 `REVIEW` 等待人工审核。四个任务与 `OutboxDispatcher` 共用 `mqTaskScheduler` 线程池。完整状态流转见 [RabbitMQ 失败消息分类与恢复架构决策](RabbitMQ失败消息分类与恢复架构决策.md)。

## 生产与消费

### `order.paid`：支付成功通知（当前使用）

`OrderService.payOrder`（本地模拟支付）与 `OrderService.confirmOrderPayment`（Stripe 可信支付成功确认）在支付状态 CAS 成功后，构造 `OrderPaidMessage` 并调用 `OrderEventProducer.enqueueOrderPaid`。消息在三者之一的事务内写入 `mq_outbox`：本地模拟支付的订单事务，或 Stripe 支付快照应用的本地事务。Outbox 写入参与当前事务，支付事务回滚时不会留下待发布事件。

当前消息类型为 `order.paid`，routing key 为 `order.paid`，exchange 为 `order.exchange`，message ID 形如 `order.paid:<orderId>`。`OrderPaidMessage` 包含 `messageId`、`orderId`、`userId`、`merchantId` 和 `paidAt`。`MessageProducer` 的类型注册表包含 `order.created -> OrderMessage` 和 `order.paid -> OrderPaidMessage`。

`OutboxDispatcher` 首次扫描前和每轮结束后默认等待 5 秒，每轮最多查询 100 条到期记录。`outbox.dispatch.interval-ms` 可覆盖此间隔。发布使用 correlated publisher confirms，等待确认最多 10 秒，并启用 mandatory returns 检测不可路由消息。只有收到 ACK 且消息没有被退回时，才把 outbox 记录标为完成。发送前会先独立提交认领状态和下次重试时间，避免多实例同时领取同一条记录。调度器首次认领时将下次尝试时间推迟 60 秒，后续退避依次为 120、240 秒，最长 300 秒。

`OrderPaidConsumer` 监听 `order.paid.queue`。监听器使用手动 ACK，prefetch 为 1。共享消费处理器先通过 `mq_queue.queue_name` 查出队列 ID，再在同一个数据库事务内插入 Inbox 去重记录并调用 `OrderMessageService.notifyMerchantNewOrder`。该方法按消息中的 `merchantId` 调用 `MerchantSseService.notifyNewOrder` 推送 `NEW_ORDER` 刷新事件。当前没有站内通知表或其他持久化副作用，SSE 发送失败由 `MerchantSseService` 记录并吞掉，消费仍按成功处理并 ACK；重复投递由 `(queue_id, message_id)` 唯一约束去重，重复记录视为已处理并 ACK。`NonRetryableException` 会拒绝且不重入，锁等待失败及其他可重试错误会拒绝并重入，错误类型和 Quorum Queue 的投递上限共同决定消息最终是否进入死信队列。

虽然入队、发布和消费都有 Outbox/Inbox 记录，端到端仍只保证尽力提醒：SSE 连接是单进程内存连接，页面未收到或未刷新时仍依赖前端重新打开/重连后的 `/merchant/orders/unseen` 补查与展示后 ACK，见 [商家新订单提醒与 NEW 标记 ACK 决策](商家新订单提醒与NEW标记ACK决策.md)。

### `order.created`：createOrder 无用遗留

早期在 `OrderTransactionExecutor.executeOrderCreation` 中写入 `order.created` 消息，并由 `OrderCreatedConsumer` / `OrderMessageService.processOrder` 消费，处理逻辑只记录订单 ID 日志，没有产生实际业务任务。现在订单创建事务已不再写入该消息，消费者已删除，`order.created.queue` 没有消费者。`OrderMessage`、`ORDER_CREATED_MESSAGE_TYPE` / `ORDER_ROUTING_KEY` / `ORDER_QUEUE`、`OrderEventProducer.enqueueOrderCreated` 与 `MessageProducer` 中的类型注册仍被保留编译，但当前没有任何调用方；队列与迁移也保留在配置和数据库中。这些内容只是保留保存，不产生实际任务；该设计源于初期没有决定好锁（并发控制）方案时的过渡安排，当前下单链路不依赖它，也不应把它理解为可用的事件通知。

## 数据库消息记录

`mq_queue` 是队列名称到 Inbox 队列 ID 的映射表，`queue_name` 有唯一约束。应用启动时由 Flyway 注册以下队列：

- `order.paid.queue`：[V20261216 队列注册迁移](../src/main/resources/db/migration/V20261216__register_order_paid_queue.sql)，在 `deploy/migrations` 有同名镜像。
- `order.created.queue`：[V20261210 历史迁移](../src/main/resources/db/migration/V20261210__register_order_created_queue.sql)，仅为无用遗留保留。

如果队列已经登记，迁移会保留其原有 ID，已有 Inbox 记录仍可按该 ID 去重。若该映射缺失，共享消费者无法取得 `queue_id`，会拒绝消息且不重入，消息将进入死信路径。

`mq_outbox` 以 `message_id` 唯一约束保证事件 ID 不重复，并保存交换机、routing key、消息类型、JSON payload、完成状态和重试调度字段。已完成记录当前没有定期清理任务。

`mq_inbox` 以队列 ID 和 message ID 唯一约束记录已消费消息。清理任务每 5 分钟最多删除 1000 条超过 7 天的记录，因而 Inbox 去重记录不会永久保留。

`mq_message_failure` 按来源队列名和业务消息 ID 保存最近一次消费异常。[FailureRecorder](../src/main/java/org/example/takeout/infrastructure/messaging/consumer/failure/FailureRecorder.java) 使用独立事务保存异常类型、[失败分类](../src/main/java/org/example/takeout/infrastructure/messaging/consumer/failure/MessageFailureClassifier.java)、异常摘要和时间。记录失败会写日志，原消息仍按既定策略拒绝。Inbox 重复投递按成功处理，不写失败记录。原队列重试成功后仍可能保留上次异常，恢复任务只处理已入死信表的记录。

`mq_dead_letter` 以 `(source_queue, message_id)` 唯一保存死信原文、路由信息、Broker 元数据和重放进度。`status` 取值为 `PENDING/REPLAYING/REPLAYED/REVIEW`；`retry_count` 是已经失败的重放轮次，取值 0 到 3，小于 3 时才会开启新一轮；`next_retry_time` 是下一次重放或补发的时间；`publish_attempt_count` 是当前轮次已发起的发布次数，发布确认成功后清零。字段细节见[数据库结构](数据库结构.md)。

## 连接与源码入口

RabbitMQ 连接通过 `RABBITMQ_HOST`、`RABBITMQ_PORT`、`RABBITMQ_USERNAME`、`RABBITMQ_PASSWORD` 配置。`RABBITMQ_VIRTUAL_HOST` 未设置时使用 `/`。发布确认、mandatory returns、手动 ACK 和 prefetch 也集中在应用配置中。[application.yaml](../src/main/resources/application.yaml)

- 拓扑与队列策略见 [OrderRabbitMQConfig.java](../src/main/java/org/example/takeout/Order/messaging/config/OrderRabbitMQConfig.java)
- 支付事件写入与生产者见 [OrderService.java](../src/main/java/org/example/takeout/Order/Service/OrderService.java)、[OrderEventProducer.java](../src/main/java/org/example/takeout/Order/messaging/producer/OrderEventProducer.java)
- 消息类型见 [OrderPaidMessage.java](../src/main/java/org/example/takeout/Order/messaging/message/OrderPaidMessage.java)、[OrderMessage.java](../src/main/java/org/example/takeout/Order/messaging/message/OrderMessage.java)（历史遗留）
- Outbox 发布和调度见 [MessageProducer.java](../src/main/java/org/example/takeout/infrastructure/messaging/productor/MessageProducer.java)、[OutboxDispatcher.java](../src/main/java/org/example/takeout/infrastructure/messaging/outbox/OutboxDispatcher.java)
- 消费、去重与清理见 [OrderPaidConsumer.java](../src/main/java/org/example/takeout/Order/messaging/consumer/OrderPaidConsumer.java)、[OrderMessageService.java](../src/main/java/org/example/takeout/Order/messaging/consumer/OrderMessageService.java)、[MessageConsumerHandler.java](../src/main/java/org/example/takeout/infrastructure/messaging/consumer/MessageConsumerHandler.java)、[InboxConsumeService.java](../src/main/java/org/example/takeout/infrastructure/messaging/inbox/InboxConsumeService.java)、[InboxCleanupScheduler.java](../src/main/java/org/example/takeout/infrastructure/messaging/inbox/InboxCleanupScheduler.java)
- 死信收集与重放见 [DeadLetterListener.java](../src/main/java/org/example/takeout/infrastructure/messaging/deadletter/DeadLetterListener.java)、[DeadLetterRecordService.java](../src/main/java/org/example/takeout/infrastructure/messaging/deadletter/DeadLetterRecordService.java)、[RecoveryScheduler.java](../src/main/java/org/example/takeout/infrastructure/messaging/consumer/Scheduler/RecoveryScheduler.java)、[ReplayPolicy.java](../src/main/java/org/example/takeout/infrastructure/messaging/deadletter/ReplayPolicy.java)、[PublishRetryPolicy.java](../src/main/java/org/example/takeout/infrastructure/messaging/deadletter/PublishRetryPolicy.java)
