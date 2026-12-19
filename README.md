# Tokeout

基于 Java 17、Spring Boot、MyBatis-Plus、MySQL、Redis 和 RabbitMQ 的外卖练习项目，实现用户下单、商家接单/拒单/出餐、骑手配送的最小业务闭环。仓库包含后端及最小同源骑手 Web 工作台；支付和退款为本地模拟。

项目文档统一放在 [`docs/`](docs/项目文档索引.md)，本文件保留仓库入口。

| 从这里开始 | 内容 |
| --- | --- |
| [完整项目说明](docs/项目说明与运行指南.md) | 技术栈、模块、环境变量、启动、测试与数据库初始化 |
| [骑手 Web 真实定位](docs/骑手Web真实定位接入.md) | 同源页面、浏览器定位、位置上报、任务列表与手机 HTTPS 限制 |
| [架构与业务流程](docs/architecture/README.md) | 模块依赖、订单创建、履约、缓存、购物车与实现边界 |
| [Redis 接入与故障边界](docs/项目说明与运行指南.md#8-redis-的接入范围与故障边界) | 商品缓存、登录与下单限流、骑手位置、任务 GEO 与降级策略 |
| [Redis 商品详情缓存设计与删除决策](docs/Redis商品详情缓存设计与删除决策.md) | 为什么提交后删除成功仍保留 PENDING，以及延迟补删如何处理旧值回填 |
| [数据库结构](docs/数据库结构.md) / [迁移说明](docs/数据库迁移与脚本镜像.md) | 表、索引、版本化升级与部署 SQL 镜像 |
| [状态流转](docs/状态流转表.md) / [幂等设计](docs/幂等与重复请求设计.md) | 订单、配送、取消来源与重复请求处理 |
| [当前风险复核](docs/当前项目风险与架构复核_2026-10-11.md) | 尚未修复风险、已接受边界与历史验证记录 |
| [本次文档核查](docs/GEO文档同步与仓库导航清理_2026-10-28.md) | GEO 接入、全量对账、测试证据与仓库文档链接核验 |

本地启动需要 JDK 17、MySQL 8、RabbitMQ 4，以及 `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`、`JWT_SECRET`、`RABBITMQ_HOST`、`RABBITMQ_PORT`、`RABBITMQ_USERNAME`、`RABBITMQ_PASSWORD`；数据库与 MQ 的连接参数没有内置默认值，缺失任一变量应用会拒绝启动。具体命令见[启动说明](docs/项目说明与运行指南.md#6-启动方式)。数据库核心交易约束不依赖 Redis，缓存、限流和 GEO 行为的验证需要 Redis。

## 本地快速启动

### Windows PowerShell

启动 Docker Desktop。首次使用时，在项目根目录复制一份本地启动脚本。已有 `start-local.ps1` 时跳过复制。

```powershell
Copy-Item .\start-local.example.ps1 .\start-local.ps1
```

在 `start-local.ps1` 中填写 `DB_PASSWORD`、`RABBITMQ_PASSWORD` 和至少 32 字节的 `JWT_SECRET`，按需调整用户名。Git 会忽略 `start-local.ps1`，仓库中保留的是留空凭据的模板。

如果 Windows PowerShell 提示脚本没有数字签名，在当前窗口运行以下命令。`Process` 作用域随窗口关闭而失效。参见 [PowerShell 执行策略](https://learn.microsoft.com/zh-cn/powershell/module/microsoft.powershell.core/about/about_execution_policies?view=powershell-5.1)。

```powershell
Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass
.\start-local.ps1
```

脚本会通过 Compose 启动 MySQL 和 Redis，然后在当前窗口启动 Spring Boot。RabbitMQ 使用本机已经运行的 broker，默认连接 `127.0.0.1:5672`。运行前请确认该 broker 已启动，并且 `RABBITMQ_USERNAME`、`RABBITMQ_PASSWORD` 与其账号匹配。按 `Ctrl+C` 停止前台后端。

### Linux/macOS 手动启动

```bash
# 1. 后端（环境变量按本机实际值填写；JWT_SECRET 不少于 32 字节）
export DB_URL='jdbc:mysql://127.0.0.1:3306/takeout?serverTimezone=Asia%2FShanghai&useSSL=false&allowPublicKeyRetrieval=true'
export DB_USERNAME='root'
export DB_PASSWORD='your-password'
export JWT_SECRET='replace-with-at-least-32-byte-secret'
export RABBITMQ_HOST='127.0.0.1'
export RABBITMQ_PORT='5672'
export RABBITMQ_USERNAME='takeout_app'
export RABBITMQ_PASSWORD='your-rabbitmq-password'
./mvnw spring-boot:run

# 2. 前端（另开终端）
npm --prefix merchant-web run dev    # http://localhost:5173/#/
```

在 Windows PowerShell 手动设置环境变量时，使用 `$env:X='Y'` 和 `.\mvnw.cmd`。本地 RabbitMQ 的 `RABBITMQ_HOST` 填 `127.0.0.1` 可避免 `localhost` 被解析为 IPv6 时连不上仅监听 IPv4 的 broker。

文档以当前工作区源码、SQL 和配置为准，包含未提交改动。测试用例存在与本次实际运行通过分别记录。

## 数据库锁等待限制

应用的 Hikari 连接池在新建 MySQL 连接时，将该会话的 InnoDB 行锁等待上限设为 **1 秒**。Inbox 获取消费权遇到锁竞争时可以尽快失败并重试，避免 Consumer 工作线程和数据库连接长时间停留在锁等待中。

这是当前最简单的配置方式，代价是共享连接池上的普通业务事务在行锁竞争时也可能更早收到超时。设置范围是应用连接池的 MySQL 会话，服务器的全局默认值保持原配置。事务回滚和消息重试边界见[数据库结构中的 Inbox 章节](docs/数据库结构.md#13-rabbitmq-inbox-与锁等待策略)。
