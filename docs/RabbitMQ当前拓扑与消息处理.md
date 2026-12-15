# RabbitMQ 当前拓扑与消息处理

2026-12-10 根据仓库配置与源码整理。2026-12-14 补充死信收集进度，方案取舍见 [RabbitMQ 失败消息分类与恢复架构决策](RabbitMQ失败消息分类与恢复架构决策.md)。

## 订单创建事件拓扑

```mermaid
flowchart LR
    P[订单创建事务] --> O[(mq_outbox)]
    O --> D[OutboxDispatcher]
    D --> X[order.exchange<br/>direct]
    X -->|order.created| Q[order.created.queue<br/>quorum]
    Q --> C[OrderCreatedConsumer]
    C --> I[(mq_inbox)]
    Q -->|达到投递上限或拒绝且不重入| DX[dead.exchange<br/>direct]
    DX -->|order.dead| DQ[order.dead.queue]
```

| 角色 | 名称 | 类型与绑定 | 用途 |
| --- | --- | --- | --- |
| 业务交换机 | `order.exchange` | 持久化 Direct Exchange，非自动删除 | 接收订单创建事件 |
| 业务队列 | `order.created.queue` | 持久化 Quorum Queue，通过 `order.created` 绑定到业务交换机 | 订单创建事件的消费入口 |
| 死信交换机 | `dead.exchange` | 持久化 Direct Exchange，非自动删除 | 接收业务队列转出的死信 |
| 死信队列 | `order.dead.queue` | 持久化队列，通过 `order.dead` 绑定到死信交换机 | 保留超过投递上限或被拒绝且不重入的消息 |

业务队列配置了 `x-delayed-retry-type=failed`、重试延迟下限 10 秒、上限 60 秒和 `x-delivery-limit=3`。达到投递上限后，消息按死信交换机和 routing key 转入 `order.dead.queue`。

`DeadLetterListener` 监听 `order.dead.queue`。`DeadLetterCollector` 提取消息 ID、原始消息体、来源队列、交换机、路由键和消息头。监听器调用 `saveIfAbsent` 将记录保存至 `mq_dead_letter`，方法正常返回后 ACK。`RecoveryScheduler` 按[失败分类白名单和退避时间](RabbitMQ失败消息分类与恢复架构决策.md)重放到原队列，匹配到该队列的 Inbox 记录后清理失败信息。

## 生产与消费

订单创建事务在写入订单、订单明细及相关库存/购物车变更后，将 `order.created` 消息写入 `mq_outbox`。Outbox 写入参与当前订单事务，因此订单事务回滚时不会留下待发布事件。当前消息类型为 `order.created`，routing key 为 `order.created`，message ID 形如 `order.created:<orderId>`。消息包含订单 ID、用户 ID 和创建时间。

`OutboxDispatcher` 首次扫描前和每轮结束后默认等待 5 秒，每轮最多查询 100 条到期记录。`outbox.dispatch.interval-ms` 可覆盖此间隔。发布使用 correlated publisher confirms，等待确认最多 10 秒，并启用 mandatory returns 检测不可路由消息。只有收到 ACK 且消息没有被退回时，才把 outbox 记录标为完成。发送前会先独立提交认领状态和下次重试时间，避免多实例同时领取同一条记录。

调度器首次认领时将下次尝试时间推迟 60 秒，后续退避依次为 120、240 秒，最长 300 秒。认领成功后，发送失败、确认超时或未能写入完成状态的记录会在到期后重新扫描。发送成功但确认丢失时，消息仍可能再次发布，因此消费端必须允许重复投递。

`OrderCreatedConsumer` 监听 `order.created.queue`。监听器使用手动 ACK，prefetch 为 1。共享消费处理器先通过 `mq_queue.queue_name` 查出队列 ID，再在同一个数据库事务内插入 Inbox 去重记录并调用业务处理器。`(queue_id, message_id)` 唯一约束用于判断重复消息。重复记录视为已处理并 ACK。业务处理成功后 ACK，`NonRetryableException` 会拒绝且不重入，锁等待失败及其他可重试错误会拒绝并重入。错误类型和 Quorum Queue 的投递上限共同决定消息最终是否进入死信队列。

当前 `OrderMessageService.processOrder` 仅记录订单 ID 日志，尚未执行额外的订单业务副作用。

## 数据库消息记录

`mq_queue` 是队列名称到 Inbox 队列 ID 的映射表，`queue_name` 有唯一约束。应用启动时由 Flyway 注册 `order.created.queue`。如果队列已经登记，迁移会保留其原有 ID，已有 Inbox 记录仍可按该 ID 去重。若该映射缺失，共享消费者无法取得 `queue_id`，会拒绝消息且不重入，消息将进入死信路径。[队列注册迁移](../src/main/resources/db/migration/V20261210__register_order_created_queue.sql)

`mq_outbox` 以 `message_id` 唯一约束保证事件 ID 不重复，并保存交换机、routing key、消息类型、JSON payload、完成状态和重试调度字段。已完成记录当前没有定期清理任务。

`mq_inbox` 以队列 ID 和 message ID 唯一约束记录已消费消息。清理任务每 5 分钟最多删除 1000 条超过 7 天的记录，因而 Inbox 去重记录不会永久保留。

`mq_message_failure` 按来源队列名和业务消息 ID 保存最近一次消费异常。[FailureRecorder](../src/main/java/org/example/takeout/infrastructure/messaging/consumer/failure/FailureRecorder.java) 使用独立事务保存异常类型、[失败分类](../src/main/java/org/example/takeout/infrastructure/messaging/consumer/failure/MessageFailureClassifier.java)、异常摘要和时间。记录失败会写日志，原消息仍按既定策略拒绝。Inbox 重复投递按成功处理，不写失败记录。原队列重试成功后仍可能保留上次异常，恢复任务只处理已入死信表的记录。

## 连接与源码入口

RabbitMQ 连接通过 `RABBITMQ_HOST`、`RABBITMQ_PORT`、`RABBITMQ_USERNAME`、`RABBITMQ_PASSWORD` 配置。`RABBITMQ_VIRTUAL_HOST` 未设置时使用 `/`。发布确认、mandatory returns、手动 ACK 和 prefetch 也集中在应用配置中。[application.yaml](../src/main/resources/application.yaml)

- 拓扑与队列策略见 [OrderRabbitMQConfig.java](../src/main/java/org/example/takeout/Order/messaging/config/OrderRabbitMQConfig.java)
- 订单事务与事件写入见 [OrderTransactionExecutor.java](../src/main/java/org/example/takeout/Order/Service/OrderTransactionExecutor.java)、[OrderEventProducer.java](../src/main/java/org/example/takeout/Order/messaging/producer/OrderEventProducer.java)
- Outbox 发布和调度见 [MessageProducer.java](../src/main/java/org/example/takeout/infrastructure/messaging/productor/MessageProducer.java)、[OutboxDispatcher.java](../src/main/java/org/example/takeout/infrastructure/messaging/outbox/OutboxDispatcher.java)
- 消费、去重与清理见 [OrderCreatedConsumer.java](../src/main/java/org/example/takeout/Order/messaging/consumer/OrderCreatedConsumer.java)、[MessageConsumerHandler.java](../src/main/java/org/example/takeout/infrastructure/messaging/consumer/MessageConsumerHandler.java)、[InboxConsumeService.java](../src/main/java/org/example/takeout/infrastructure/messaging/inbox/InboxConsumeService.java)、[InboxCleanupScheduler.java](../src/main/java/org/example/takeout/infrastructure/messaging/inbox/InboxCleanupScheduler.java)
