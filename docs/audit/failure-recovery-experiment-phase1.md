# 外卖点餐系统故障恢复实验 · 第一批

实验日期 2026-11-30。基线为 `step` 分支、HEAD `8541c032d6bc1a2bab94812a2c6d40ae8030f121` 和静态审计时的工作区，包含原有的 RabbitMQ 未提交改动。范围限于 F05 支付恢复、F06 退款恢复、F07 Webhook。 [静态审计](failure-recovery-audit.md)

| 范围 | 通过 | 失败 | 未执行 |
| --- | ---: | ---: | ---: |
| F05 支付恢复 | 8 | 0 | 0 |
| F06 退款恢复 | 10 | 0 | 0 |
| F07 Webhook | 11 | 0 | 0 |
| 合计 | **29** | **0** | **0** |

统计按正式案例计数。同一案例的预跑、未命中注入点、夹具错误和复跑均保存原始日志。通过表示观察到与预设实验预期一致的行为，包含明确复现业务滞留或漏回执的问题。F04、F08、F09、F10、F11 为本批范围外项目。

## 执行环境和证据口径

- Maven 3.9.15，Microsoft JDK 17.0.18，RTK 1.1.0。Docker CLI 29.7.2 可用，Docker Desktop Linux 引擎的命名管道不可连接。通用测试 YAML 配置为内存 H2，Redis 默认 `127.0.0.1:6379`。`redis-test` profile 的默认 MySQL 地址为 `localhost:3306/takeout_integration_test`。本批选择的 Spring 测试上下文固定使用独立 H2 数据源与 Mock Gateway，未加载这些 Redis/MySQL 连接配置。
- 生产源码、POM、既有测试和 fixture 从当前工作区复制到单独的实验目录。只在副本增加 test-only 断点、数据源代理、文件账本与快照采集，使用隔离 H2 夹具的初始表。Maven 离线运行，进程去掉已有 Stripe、DB、Redis、RabbitMQ 和 Spring 环境变量。测试显式选定方法，Gateway 实现由 Mockito/文件账本提供，执行不依赖真实 Stripe 账户。
- 文件账本分开存储首次 create 返回、外部对象状态和请求流水。相同幂等键 replay 会增加调用计数，保留原对象 ID。退避到期和状态有效期以单独调整实验行的时间字段复现。
- 每个案例的 `before.txt`、`fault.txt`、`recovered.txt` 保存订单、明细、库存、支付、退款主单、Attempt、Webhook 回执及 Mock 账本的完整状态；`observations.txt` 记录注入点与应答。各实验只包含合成数据。JVM 崩溃案例使用文件 H2，父进程以屏障确认切点、强制结束指定实验子 JVM 后重新打开同一实验库。SQL 失败由测试数据源在指定 JDBC 语句执行前抛出，不添加数据库约束。
- 结果的适用范围是当前代码、H2 的真实本地事务和 Mock 的外部行为。MySQL InnoDB 的断线/COMMIT 协议、Stripe 实际网络与幂等保留、Redis 以及整栈部署需要另外的隔离环境验证。应用响应已生成后的丢响应实验与 MySQL COMMIT ACK 丢失分别看待。
- 隔离副本使用 H2 `2.4.240`、Mockito `5.20.0`。首轮 Mockito 动态附加在测试初始化阶段阻塞，线程转储定位到 `ByteBuddyAgent.installExternal`，后续测试 JVM 和子 JVM 显式加载本地 Mockito agent。独立探针重开 H2 文件时复现 `90097` 只读误判，同一路径实际可取得读写文件句柄。崩溃用例使用仅对证据目录生效的 H2 文件路径检查，以实际读写句柄确定可写，并使用 `WRITE_DELAY=0`。原始初始化日志与结果保留。这两个问题发生在注入点之外，未作为业务故障计数。

## F05 · Stripe 支付恢复

| 编号 | 初始状态 | 故障注入与故障后快照 | 恢复执行及最终状态 | Mock 请求 / 对象 | 判定 |
| --- | --- | --- | --- | --- | --- |
| F05.01 | `WAIT_PAY`，无支付行，库存 7 | 资格事务提交后、外呼前强制结束子 JVM。重开库看到 `PAYING/PENDING`，无 PI，`retry_count=0` | 调支付恢复任务，使用保存的键绑定 `pi_phase1_crash`。本地仍待客户确认，`retry_count=1`，有下一次时间，库存 7 | create 1，retrieve 0，cancel 0。PI 1 | 通过 |
| F05.02 | `WAIT_PAY`，无支付行，库存 7 | 资格及领取事务提交后、外呼前强制结束子 JVM。重开库看到 `PAYING/PENDING`，无 PI，计数 1、占位时间已提交 | 令实验行占位到期，任务用原键绑定 `pi_phase1_crash`，计数 2，库存 7 | create 1，retrieve 0，cancel 0。PI 1 | 通过 |
| F05.03 | `WAIT_PAY`，无支付行，库存 7 | Mock 已创建 `pi_phase1_f0503`。绑定 SQL 执行前注入异常，本地 `PAYING/PENDING`、无 PI、计数 1 | 到期恢复使用同一个键，绑定原 PI，计数 2，库存 7 | create 2，retrieve 0，cancel 0。PI 1，流水是 new、replay | 通过 |
| F05.04 | `WAIT_PAY`，无支付行，库存 7 | 账本写入 `pi_phase1_f0504` 后 Gateway 抛出结果未知的超时。本地 `PAYING/PENDING`、无 PI、计数 1 | 到期恢复用原键绑定原 PI，计数 2，库存 7 | create 2，retrieve 0，cancel 0。PI 1，流水是 new、replay | 通过 |
| F05.05 | `PAYING/PENDING`，已绑 PI，库存 7 | Stripe Mock 返回 `canceled` 后，支付更新 SQL 失败。取消订单和库存回补随同步事务回滚，本地仍 `PAYING/PENDING`、库存 7 | 再回查看到 `canceled`，推进 `CANCELLED/RECONCILED`，计数 2、下次时间清空。库存 `7→10` 一次 | create 0，retrieve 2，cancel 1。PI 1 | 通过 |
| F05.06 | `PAYING/PENDING`，已绑 PI，库存 7 | Mock 将同一个 PI 标为已收全款，省略 Webhook。本地仍 `PAYING`，回执 0 | 调用用户主动同步入口，经回查推进 `PAID/RECONCILED`，计数 1、下次时间清空，回执仍 0，库存 7 | create 0，retrieve 1，cancel 0。PI 1 | 通过，复跑 |
| F05.07 | `PAYING/PENDING`，已绑 PI，库存 7 | 定时 worker 已领取并进入暂停的 retrieve 时，主动同步并发进入。第二个调用返回尚未推进的本地状态 | 释放屏障后仅已领取的 worker 同步成功，`PAID/RECONCILED`，计数 1、下次时间清空，库存 7 | create 0，retrieve 1，cancel 0。PI 1 | 通过 |
| F05.08 | `PAYING/PENDING`，无 PI 或外部对象，库存 7 | 将本地创建时间移到保守幂等窗口之外 | 重扫进入 `REVIEW`，订单仍 `PAYING`，计数 0、下次时间清空，库存 7 | create 0，retrieve 0，cancel 0。PI 0 | 通过 |

代码证据见 `beginOrderPayment` 的资格事务、`claimPaymentAttempt` 的持久占位、`recoverOrderPayment` 的原键重放和可信取消确认。测试账本中的同键回放模拟 Stripe 的窗口内契约，实际 Stripe 保留期不由本批实验推定。 [资格事务](../../src/main/java/org/example/takeout/Payment/Service/StripePaymentTransactionService.java#L46) · [领取和过窗](../../src/main/java/org/example/takeout/Payment/Service/StripePaymentTransactionService.java#L329) · [外呼和同步](../../src/main/java/org/example/takeout/Payment/Service/StripePaymentService.java#L104) · [取消与库存](../../src/main/java/org/example/takeout/Order/Service/OrderService.java#L355)

F05.06 首次执行的 Mock 只把 `status` 改成 `succeeded`，`amountReceived` 仍为 `0`，与本案例所需的已全额收款不符。生产校验拒绝该快照，订单实际留在 `PAYING`，原始失败保存在 `f05-full.log`。复跑补齐 Mock 的实收金额并使用主动同步入口，原断言保持不变。 [支付金额校验](../../src/main/java/org/example/takeout/Payment/Service/StripePaymentTransactionService.java#L416)

## F06 · Stripe 退款恢复

各例初始有一笔已成功支付，订单 `PAID`，库存 7，尚无退款。常规拒单准备将库存一次从 7 归还到 10。下表的创建及回查计数按 Mock Gateway 请求记录，Refund 数量来自独立对象记录。

| 编号 | 故障注入与故障后快照 | 恢复执行及最终数据库状态 | Mock 请求 / 对象 | 判定 |
| --- | --- | --- | --- | --- |
| F06.01 | 退款准备提交后、第一笔 create 尚未写入账本时强杀子 JVM。订单 `REFUNDING`，主退款与 Attempt `PENDING`、无 `refund_id`、库存 10 | 重读实验库后调用恢复任务，以原键绑定 `re_phase1_crash`，最终 `REFUNDED/SUCCEEDED/RECONCILED`，库存 10 | create 1，retrieve 0。Refund 1 | 通过 |
| F06.02 | Mock 已写入成功 Refund，首次绑定 Attempt SQL 被拒绝。本地主退款 `PENDING`、Attempt 未绑定、计数 0 | 重扫用原键绑定同一个 `refund_id`，最终 `REFUNDED/SUCCEEDED/RECONCILED`，下次时间为空、库存 10 | create 2，retrieve 0。Refund 1，new 后 replay | 通过 |
| F06.03 | 初始调用返回已绑定的 pending Refund，账本随后切至 `succeeded`。首次回查写订单状态前注入 SQL 故障，主退款和 Attempt 也回滚，保有原 ID 和 `pending`，计数 1，有退避时间 | 令退避到期，再次回查原 Refund，最终 `REFUNDED/SUCCEEDED/RECONCILED`，计数 1、下次时间为空、库存 10 | create 1，retrieve 2。Refund 1 | 通过 |
| F06.04 | 两个 worker 处理同一未绑定 Attempt，同时在 Mock Gateway 屏障等待。本地仍 `REFUNDING`、无退款 ID，账本已有两次调用和一个对象 | 释放两线程后，本地同一 Attempt 与订单收敛到 `REFUNDED/SUCCEEDED/RECONCILED`，库存 10 | **同键 create 2，Refund 1**。一次 new、一次 replay | 通过，确认重复请求 |
| F06.05 | 绑定 Refund，远端一直 `pending` | 连续调用三轮恢复，仍 `REFUNDING/PENDING`，Attempt Stripe 状态 `pending`、计数 0、下次时间为空，库存 10 | create 1，retrieve 3。Refund 1 | 通过，确认无进展探测不消耗失败预算 |
| F06.06 | Stripe Mock 返回 `failed`，原因 `declined`。采用默认空自动重试名单 | 扫描未新建 Attempt。订单 `REFUNDING`、主退款 `REVIEW`、Attempt 为 `failed/RECONCILED`，计数 0、下次时间为空，库存 10 | create 1，retrieve 0。Refund 1 | 通过，确认库存已释放且退款需复核 |
| F06.07 | Stripe Mock 返回 `requires_action`。本地同步拒绝该状态，Attempt 的 `refund_id` 和 Stripe 状态都未写入 | 扫描重放同一键，仍拒绝，计数从 0 到 1 并写入退避。最终订单 `REFUNDING`、主退款 `PENDING`，库存 10 | create 2，retrieve 0。Refund 1 | 通过，确认状态处理缺口 |
| F06.08 | 账本已有成功 Refund，首次绑定被拦截，将 Attempt 起始时间移到幂等恢复窗以外 | 重扫后主退款及 Attempt 均 `REVIEW`，保留原键、无 ID、下次时间为空，订单仍 `REFUNDING`、库存 10 | create 1，retrieve 0。Refund 1。过窗后无调用 | 通过，确认停止重发 |
| F06.09 | 未绑 ID 的 Attempt 已过窗，恢复扫描把两张退款表转到 `REVIEW`。收到可匹配 Attempt metadata 的晚到成功事件 | Webhook 回查原 Refund，提交一个回执并绑定原 ID。最终 `REFUNDED/SUCCEEDED/RECONCILED`，计数 0、库存 10 | create 1，retrieve 1。Refund 1 | 通过，确认这类迟到事件可退出复核 |
| F06.10 | 第一笔退款 `pending` 后，实验商家将库存从 10 重设为 4、版本升到 1，再令退款成功 | 回查后 `REFUNDED/SUCCEEDED/RECONCILED`，库存仍为 4、版本 1，成功同步没有再归还库存 | create 1，retrieve 1。Refund 1 | 通过 |

F06 的原始早期运行均保留。`f06-full.log` 中合成订单号超出 32 字符，`f06-fixture-retry.log` 中 H2 对常量 `IN` 形式的夹具 CHECK 保留了已关闭的 DDL 会话。夹具继续执行同一约束条件，改用既有支付测试使用的等价 `CASE` 写法。`f06-h2-check-retry.log` 中部分试验没有挂到实际数据源代理，另一个试验在每轮手工写到期值后仍断言为空。最终复跑明确替换测试 DataSource 并核对身份、对相关用例断言故障命中，长期 pending 用例直接运行到期条件原本满足的扫描。业务结果断言保持。F06.01 复用既有支付 H2 夹具，主退款表保留一个历史 `refund_id` 列，实验中的实际退款 ID 以当前 Attempt 表为准。

退款准备和库存归还在同一事务内。外呼分离、同键重放、退款终态和延迟回执的证据分别见以下生产入口。 [准备与归还](../../src/main/java/org/example/takeout/Order/Service/OrderCommandService.java#L113) · [退款外呼](../../src/main/java/org/example/takeout/Payment/Service/StripeRefundService.java#L51) · [过窗裁决](../../src/main/java/org/example/takeout/Payment/Service/StripeRefundTransactionService.java#L171) · [状态同步](../../src/main/java/org/example/takeout/Payment/Service/StripeRefundTransactionService.java#L291)

## F07 · Webhook 事务、丢响应和重复投递

本组由 MockMvc 调用真实 `StripeWebhookController` 及 Spring 事务服务，验签/解析网关用合成事件替身。支付用例通常从 `PAYING`、库存 7 开始，退款用例从 `REFUNDING/PENDING` 且库存已归还到 10 开始。每个用例前回执为 0。下表的回执数对应本例相关的支付或退款事件表。创建均使用隔离账本，所有原始 `event_id`、事件类型、HTTP 状态和响应体都保留在 `observations.txt`。

| 编号 | Event ID 与注入点 | 实测 HTTP 顺序 | 故障后 → 重投/恢复后数据库状态 | Mock 与重复效果 | 判定 |
| --- | --- | --- | --- | --- | --- |
| F07.01 | `evt_f07_payment_status_failure`，拦截订单写 `PAID` 的 SQL | `503 → 200` | `PAYING`、回执 0 → `PAID`、支付 `succeeded`、回执 1 | 同一个成功 PI。库存 7，只有一次确认 | 通过 |
| F07.02 | `evt_f07_payment_receipt_failure`，业务列更新后拦截支付回执 INSERT | `503 → 200` | 订单和支付一起回滚、回执 0 → `PAID/succeeded`、回执 1 | 同一个成功 PI。库存 7，只有一次确认 | 通过 |
| F07.03 | `evt_f07_payment_lost_response`，应用提交后，模拟客户端丢弃第一次已生成的响应 | `200（丢弃） → 200` | 第一次响应后观察连接已读到 `PAID/succeeded`、回执 1。重投同 ID 后仍为 1 | 同一个成功 PI。库存 7，未重复触发确认 | 通过 |
| F07.04 | `evt_f07_payment_same_id` 两次，`evt_f07_payment_second_id_same_object` 一次 | `200 → 200 → 200` | 回执依次 `1 → 1 → 2`，订单仅一次转 `PAID` | 一个 PI，多事件不重复推进。库存 7 | 通过 |
| F07.05 | `evt_f07_payment_new_success` 先到，再投两次 `evt_f07_payment_old_failure` | `200 → 200 → 200` | 订单保持 `PAID`、支付保持 `succeeded`，回执最终 2 | 一个 PI，旧非终态未覆盖成功。库存 7 | 通过 |
| F07.06 | `evt_f07_unbound_then_bound`，外部 PI 已成功，但本地 `payment_intent_id=NULL` | `503 → 200` | 未绑定时 `PAYING`、回执 0。复用原键恢复绑定后重投，`PAID/succeeded`、回执 1 | 重放命中原 PI，库存 7 | 通过 |
| F07.07 | `evt_f07_refund_status_failure`，回查成功后拦截退款 Attempt 状态 SQL | `503 → 200` | `REFUNDING/PENDING`、回执 0 → `REFUNDED/SUCCEEDED`、回执 1 | 原 Refund。库存 10，未二次归还 | 通过 |
| F07.08 | `evt_f07_refund_receipt_failure`，状态更新后拦截退款回执 INSERT | `503 → 200` | `REFUNDING/PENDING`、回执 0 → `REFUNDED/SUCCEEDED`、回执 1 | 原 Refund。库存 10，未二次归还 | 通过 |
| F07.09 | `evt_f07_refund_lost_response`，模拟客户端丢弃提交后的首次响应，再投同一 ID | `200（丢弃） → 200` | 首次已 `REFUNDED/SUCCEEDED`、回执 1，重投后仍为 1 | 原 Refund。库存 10，未二次归还 | 通过 |
| F07.10 | `evt_f07_refund_success`、`evt_f07_refund_second_success`、`evt_f07_refund_late_failure` 依次到达 | `200 → 200 → 200` | 回执依次 `1 → 2 → 3`，原对象主动回查仍为成功，主退款持续 `SUCCEEDED` | 一个 Refund。旧事件以回查的当前快照处理，库存始终 10 | 通过 |
| F07.11 | `evt_f07_unknown_refund`，Mock 中 Refund 存在，本地无对应 Attempt ID 或 metadata 关联 | `200 → 200` | 无退款主单、无 Attempt、回执 0。重投同 ID 仍无记录，订单状态和库存均未改变 | 外部 Refund 仍在账本中，应用日志为无法匹配 | 通过，确认返回 200 但未持久化 |

支付与退款各自的更新和回执在注入中一起回滚。丢响应案例使用测试客户端主动丢弃已生成响应，独立数据库检查证实提交发生后才重投。 [Webhook HTTP 响应](../../src/main/java/org/example/takeout/Payment/Controller/StripeWebhookController.java#L20) · [支付快照与回执](../../src/main/java/org/example/takeout/Payment/Service/StripePaymentTransactionService.java#L151) · [退款回执事务](../../src/main/java/org/example/takeout/Payment/Service/StripeRefundTransactionService.java#L208)

## 已复现的恢复边界

- **退款恢复并行时会重复请求外部**。F06.04 的两个 worker 都通过准备阶段并发送 create。两次请求在 Mock 中使用同一个幂等键，只保存一个 Refund，对账只推进当前 Attempt。结论依赖有效幂等窗口。 [退款预备](../../src/main/java/org/example/takeout/Payment/Service/StripeRefundTransactionService.java#L133) · [退款外呼](../../src/main/java/org/example/takeout/Payment/Service/StripeRefundService.java#L51)
- **退款长时间未终态时没有进展升级**。F06.05 三轮查询均不改变 `retry_count` 和 `next_retry_at`。F06.07 返回 `requires_action` 时，已创建外部对象但本地同步被拒绝，扫描重放原键并走失败退避。代码目前只接受该分支配置的四个退款状态。 [退款状态集合](../../src/main/java/org/example/takeout/Payment/Service/StripeRefundTransactionService.java#L41) · [相同状态分支](../../src/main/java/org/example/takeout/Payment/Service/StripeRefundTransactionService.java#L305)
- **无匹配 Attempt 的退款事件被应答成功，未留处理回执**。F07.11 两次投递均为 HTTP 200 且数据库无对应事件。已验证的可恢复条件是存在匹配的本地记录：F06.09 的晚到成功事件用 Attempt metadata 把已转 `REVIEW` 的退款推进到 `SUCCEEDED`。未绑定的支付则需先绑定，再重投通过，见 F07.06。 [退款 Webhook 匹配](../../src/main/java/org/example/takeout/Payment/Service/StripeRefundService.java#L80) · [未绑定支付](../../src/main/java/org/example/takeout/Payment/Service/StripePaymentTransactionService.java#L90)
- **过保守幂等窗口不会重发未知创建**。F05.08 与 F06.08 均转人工，订单留在 `PAYING` 或 `REFUNDING`。退款的外部账本已明确有一笔成功对象，本地持续无 ID。代码保护了过窗重发边界，也留下人工对账需要处理的业务停滞。 [支付过窗](../../src/main/java/org/example/takeout/Payment/Service/StripePaymentTransactionService.java#L345) · [退款过窗](../../src/main/java/org/example/takeout/Payment/Service/StripeRefundTransactionService.java#L171)

## 原始结果

结果已归档至独立的 `reliability-lab` 目录。以 `validated/<实验编号>/` 为准查看各案例三个阶段的完整数据库和外部状态、事件请求与应答。`evidence/` 保留所有尝试，包括夹具失败尚未打到目标注入点的部分证据。`reports/` 保存各次 Surefire 副本，`logs/` 保存 Maven 运行日志，`harness/` 保存本批新增测试代码和运行脚本。生产源文件和 POM 与实验副本逐文件校验一致。 [案例与原始目录索引](../../reliability-lab/failure-recovery-phase1-20261130-a/validated-index.csv) · [正式快照](../../reliability-lab/failure-recovery-phase1-20261130-a/validated/) · [Maven 日志](../../reliability-lab/failure-recovery-phase1-20261130-a/logs/) · [Surefire 报告](../../reliability-lab/failure-recovery-phase1-20261130-a/reports/) · [测试夹具](../../reliability-lab/failure-recovery-phase1-20261130-a/harness/)
