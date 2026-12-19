# RabbitMQ 失败消息分类与恢复架构决策

2026-12-15 · 已采纳 · 适用于订单消息的消费失败处理（当前为 `order.paid`；`order.created` 为无消费者的无用遗留）

**当前选择统一死信队列（DLQ）+ 后置判断。** 业务消费者决定消息是否还能在原队列重试。拒绝且不重入或达到投递上限的消息由 RabbitMQ 转入 `order.dead.queue`。收集器保存死信并 ACK，恢复任务按最新失败分类和到期时间筛选可重放的记录。

选择这一方案，是为了沿用现有的死信路由，让业务消费者专注于本次消费结果，暂时无需承担向多个恢复队列可靠转发消息的职责。代价是后置分类时，原始异常上下文可能已经缺失。

## 一、DLQ 处理端如何判断消息能否继续执行

[RecoveryScheduler](../src/main/java/org/example/takeout/infrastructure/messaging/consumer/Scheduler/RecoveryScheduler.java) 每轮结束 10 秒后再次扫描。每个白名单最多取 100 条到期的 `PENDING` 记录，按来源队列和消息 ID 关联 `mq_message_failure`。缺少记录时按 `UNKNOWN` 处理。只选取 `retry_count < 3` 的记录，最多进行 3 轮消费重放，同一轮内的发布补发不计入次数。具体分类见 [ReplayPolicy](../src/main/java/org/example/takeout/infrastructure/messaging/deadletter/ReplayPolicy.java)。

| 重放策略 | 失败分类 | 3 次重放内依次等待 |
| --- | --- | --- |
| 快速 | `DATABASE_TIMEOUT`，包括锁竞争 | 10、20、40 秒（第 3 次失败转 `REVIEW`） |
| 慢速 | `DATABASE_UNAVAILABLE`、`REDIS_UNAVAILABLE`、`REDIS_OPERATION_ERROR`、`EXTERNAL_SERVICE_UNAVAILABLE`、`FILE_STORAGE_ERROR`、`UNKNOWN` | 60、120、240 秒（第 3 次失败转 `REVIEW`） |
| 留待排查 | 其他分类、`NonRetryableException`，包括历史上被归为 `UNKNOWN` 的该异常 | 不自动重放 |

首次等待从死信收集时间开始。每条消息单独开启事务，认领时增加 `publish_attempt_count`，并按[发布退避策略](../src/main/java/org/example/takeout/infrastructure/messaging/deadletter/PublishRetryPolicy.java)写入 `next_retry_time`。相邻两次发布至少间隔 60、120、240、480 秒，之后固定为 600 秒，次数不设上限。通过默认交换机向原队列发送原始消息体和消息 ID 后，最多等待发布确认 10 秒。收到 ACK 且消息未被退回时清空 `next_retry_time` 并将发布次数归零，否则保留两者。两种情况下状态都保持 `REPLAYING`。第 8 次仍未确认时记录进入告警聚合，并继续按 600 秒间隔补发，直到确认成功、匹配到 Inbox 或本轮结束。

补发任务每轮结束 10 秒后再次扫描，按 `next_retry_time`、`id` 取最多 100 条已到期的 `REPLAYING` 记录，跳过已有对应 Inbox 的消息。确认丢失或事务提交失败仍可能造成重复投递，消费端依靠 Inbox 去重。

告警任务每轮结束 5 分钟后再次扫描。按来源队列聚合状态为 `REPLAYING`、`publish_attempt_count >= 8`、`next_retry_time` 非空且未匹配 Inbox 的记录，每个队列输出一条 ERROR 日志，包含记录条数和最大发布次数。发布确认成功、匹配到 Inbox 或本轮结束后，记录离开聚合，告警随之停止。

清理任务每轮结束 60 秒后再次扫描。通过 `mq_queue` 将来源队列名映射为队列 ID，按队列 ID 和消息 ID 匹配已提交的 Inbox 记录。`PENDING`、`REPLAYING`、`REVIEW` 记录匹配成功后，同一事务内改为 `REPLAYED` 并删除对应失败记录：补发留下的重复副本可能在本轮转为 `REVIEW` 后才消费成功，已有 Inbox 的待重放记录也无需再投递。单条清理失败会回滚，下轮继续尝试。

### 死信记录状态与重放完整流转（2026-12-17）

`mq_dead_letter.status` 当前有四种取值：`PENDING`、`REPLAYING`、`REPLAYED`、`REVIEW`（需要人工审核），不再使用 `DISCARDED`。

```mermaid
stateDiagram-v2
    [*] --> PENDING: 首次收集（retry_count=0）
    PENDING --> REPLAYING: 认领重放，写入 60 秒后的补发时间
    REPLAYING --> REPLAYING: 到期补发，第 8 次起告警并按 600 秒继续，确认成功后清零
    REPLAYING --> PENDING: 第 1 或第 2 轮消费再次进入 DLQ，按策略退避
    REPLAYING --> REVIEW: 第 3 轮消费再次进入 DLQ，清空下次时间
    PENDING --> REPLAYED: 清理任务匹配到 Inbox 记录
    REPLAYING --> REPLAYED: 清理任务匹配到 Inbox 记录
    REVIEW --> REPLAYED: 清理任务匹配到 Inbox 记录
    REPLAYED --> [*]
    REVIEW --> [*]
```

完整路径：

1. **业务消费失败**：`MessageConsumerHandler` 记录 `mq_message_failure` 后，按异常类型选择拒绝并重入或拒绝且不重入。Quorum Queue 自身使用 `x-delivery-limit=3` 和延迟重试，达到投递上限或不可重入的消息经 `dead.exchange` 路由到 `order.dead.queue`。这个队列投递上限与死信收集后的手动重放次数是两套独立计数。
2. **死信收集**：`DeadLetterListener` 调用 `saveIfAbsent` 首次插入 `mq_dead_letter`，状态由数据库默认值设为 `PENDING`、`retry_count=0`，正常返回后 ACK 死信消息。若本条消息是重放消息，收集器会把消息头 `replay-attempt` 写入 `retryCount`，供后续去重和进度校验使用。
3. **到期筛选**：`RecoveryScheduler` 按 `FAST` / `SLOW` 策略分别查询 `status='PENDING'`、`retry_count < 3`、失败分类命中该策略白名单、且到期时间 `<=` 当前时间的记录。首次到期时间按收集时间加策略初始等待（FAST 10 秒、SLOW 60 秒）计算；后续使用数据库中的 `next_retry_time`。
4. **认领并发布**：`claimReplay` 校验状态、`retry_count`、`publish_attempt_count` 和发布时间。只有当前轮次已发布次数与扫描时一致，才能递增发布次数并按退避策略推迟 `next_retry_time`。只有更新成功的实例才发布消息，消息头 `replay-attempt = retry_count + 1`。
5. **失败处理**：
   - **发布未确认**：等待超时、中断、NACK、消息退回或发送异常时保留补发时间。补发沿用本轮消息头和消息 ID，不增加 `retry_count`。第 8 次仍未确认时保留 `REPLAYING` 并进入告警聚合，之后按 600 秒间隔继续补发，不设上限。若后续匹配到 Inbox 或收到本轮死信，仍按对应流程处理。
   - **消费再次进入 DLQ**：`saveIfAbsent` 按 `(source_queue, message_id)` 匹配原记录，校验消息体、`REPLAYING` 状态及 `replay-attempt = retry_count + 1`。校验通过后才将 `retry_count` 更新为本轮次数，避免重复死信覆盖当前进度。
   - 第 1、2 轮消费失败后改回 `PENDING`，按最新失败分类计算下次时间。第 3 轮失败后改为 `REVIEW` 并清空 `next_retry_time`。
6. **重放成功**：发布成功且记录保持 `REPLAYING`；业务消费成功并在同一事务提交 Inbox 后，清理任务每 60 秒扫描一次，对匹配 Inbox 的 `PENDING`、`REPLAYING`、`REVIEW` 记录将其改为 `REPLAYED` 并删除对应 `mq_message_failure`。
7. **当前边界**：失败分类不在任何策略白名单内或为 `NonRetryableException` 时不会自动重放；`REVIEW` 目前仅落库标记，尚未提供人工审核、重投或处置接口。重放次数上限为 3，因此实际只会用到 `FAST` 的 10、20、40 秒和 `SLOW` 的 60、120、240 秒退避，策略中更长的退避档位不再会到达。发布持续失败的记录没有次数上限，会一直按 600 秒间隔补发，依靠告警任务的日志提醒人工介入。

## 二、扩展方向：一次故障只分类一次

如果以后需要让不同故障分别等待、重试或隔离，可以在判断消息是否仍需处理的基础上，进一步按故障类型选择恢复通道。

**基于故障类型的消息分流（Failure-Based Message Routing）** 决定一条失败消息进入哪个恢复通道。**恢复策略解耦（Recovery Policy Decoupling）** 则把等待、重试、隔离和人工处理交给各通道独立执行。

假设待处理的消息中，有些在等外部服务 A 恢复，有些在等服务 B，还有些缺少必填字段。A 恢复时，只应重放等待 A 的那一批消息。等待 B 的消息保持暂停，缺少字段的消息继续隔离。要做到这一点，分类时既要识别出“外部依赖故障”，也要记录具体依赖哪项服务。

| 职责 | 要做的判断 | 判断时机 |
| --- | --- | --- |
| 故障分类 | 这次为什么失败，应该交给哪个通道？ | 本轮消费失败进入恢复流程时，确定并保留结果 |
| 恢复执行 | 依赖是否恢复、退避是否到期、是否获准重放？ | 对应通道被触发时，只检查该通道的恢复条件 |

这样可以隔离不同故障，减少每轮恢复时对混合消息集合的重复筛选。队列数量取决于需要独立控制的恢复策略。这里希望避免的“轮询”特指反复遍历待恢复消息、逐条检查业务状态或依赖可用性，与 RabbitMQ 向消费者投递消息的方式无关。

**一次分类的有效期是本轮故障。** 例如，服务 A 恢复后，消息重新执行业务时又遇到数据库锁等待超时。此时应根据新的失败原因决定是否退避重试，不能继续把消息放回等待 A 的通道。

## 三、原始方案：前置分类与专用恢复队列

业务消费者在仍能取得原始异常时完成分类，再将消息交给对应队列。下图展示候选设计，队列名称仅表示职责。

```mermaid
flowchart TD
    C[业务消费者] -->|不可重试或重试耗尽| F[故障分类器]
    F -->|外部依赖故障| D[依赖恢复队列]
    F -->|临时系统故障| T[延迟重试队列]
    F -->|不可恢复错误| L[终止处理的死信队列]
    F -->|未知故障| Q[调查隔离队列]
    D --> DA[按依赖恢复信号定向重放]
    T --> TA[按退避计划有限重试]
    L --> LA[留存并由人工决定如何处置]
    Q --> QA[补充证据后再决定去向]
```

**消息进入专用队列之前，恢复策略就已选定。** 队列同时承担消息缓冲和故障隔离职责。恢复处理器可以独立暂停、限速或恢复消费，无需再次推断消息为何失败。

这里的死信队列只接收已知无法自动恢复的消息。未知故障单独隔离，避免把证据不足的消息直接判为永久失败，也避免无条件重试。

## 四、与统一 DLQ 后置判断的取舍

| 决策点 | 前置分类 + 专用恢复队列 | 统一 DLQ + 后置判断（当前选择） |
| --- | --- | --- |
| 判断时机 | 原始异常仍在业务消费端时 | 消息进入统一 DLQ 后 |
| 转发职责 | 应用选择目标并可靠转发 | RabbitMQ 按既有死信交换机和路由键转发 |
| 判断依据 | 业务异常、错误码及具体依赖 | 死信状态、最近失败分类、重放到期时间 |
| 恢复调度 | 可按队列独立启停、退避和限速 | 若不保留分类结果或进一步分流，恢复时可能反复筛选混合消息 |
| 主要成本 | 维护多条通道，处理发布确认、原消息 ACK 和重复投递 | 恢复时需核实业务状态，难以仅靠死信元数据按故障定向恢复 |

前置方案若由应用直接转发，只有收到肯定的发布确认（Publisher Confirm）且消息未被退回时，才能 ACK 原消息。若转发成功后进程在 ACK 原消息前退出，消息仍可能重复投递，接收端需要幂等处理。

若将来需要按故障类型分流，还要考虑**能否从死信还原业务故障**。例如，当前消费处理器在队列映射缺失和抛出 `NonRetryableException` 时都会调用 `basicReject(tag, false)`。仅凭“被拒绝”无法区分配置缺失和业务错误。届时需要能关联到本轮失败的错误码、依赖标识等证据。

## 五、当前工程边界与演进条件

- [业务消费处理器](../src/main/java/org/example/takeout/infrastructure/messaging/consumer/MessageConsumerHandler.java) 决定 ACK、拒绝并重入或拒绝且不重入。[订单队列配置](../src/main/java/org/example/takeout/Order/messaging/config/OrderRabbitMQConfig.java) 将死信经 `dead.exchange` 按 `order.dead` 路由到 `order.dead.queue`。“统一”指订单创建链路中各类失败共用入口。
- [收集器](../src/main/java/org/example/takeout/infrastructure/messaging/deadletter/DeadLetterCollector.java) 提取消息 ID、原始消息体、来源队列、交换机、路由键和消息头。[死信监听器](../src/main/java/org/example/takeout/infrastructure/messaging/deadletter/DeadLetterListener.java) 在[死信表](../src/main/resources/db/migration/V20261213__create_mq_dead_letter.sql)保存方法正常返回后才 ACK。这个 ACK 只确认收集完成，不能据此认定业务执行成功或消息可以重放。

[保存逻辑](../src/main/java/org/example/takeout/infrastructure/messaging/deadletter/DeadLetterRecordService.java)按原始队列和消息 ID 去重，并核对消息体。只有本轮消息再次进入 DLQ 才增加 `retry_count`。每轮发布单独计数，发布成功、进入下一轮、转入 `REVIEW` 或完成 Inbox 清理时将 `publish_attempt_count` 清零。

后续可根据两类信号评估是否调整方案。

1. **同一批消息被反复筛选，或某一依赖故障造成大量积压。** 先保留统一 DLQ，在后置分类后按故障类别和具体依赖分流。以服务 A 为例，验证 A 恢复时能否只处理等待 A 的消息，其他类别的等待时间是否仍受影响。
2. **后置分类经常缺少必要的异常信息。** 若无法可靠关联本轮故障，导致大量可恢复消息进入人工调查，再评估把分类移到业务消费端，并承担应用转发的可靠性成本。

分类时机与恢复通道数量可以分别决定。即使保留统一死信入口，也可以在分类后使用专用恢复队列，实现一次分类、按需恢复。

相关文档见 [RabbitMQ 当前拓扑与消息处理](RabbitMQ当前拓扑与消息处理.md)。
