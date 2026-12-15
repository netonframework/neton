# 📦 Neton

**高性能 Kotlin/Native Web 框架**

Native-first、零反射、编译期生成、结构化日志、工程化 DSL

## AI 原生服务端开发

Neton + [官方 skill](https://github.com/netonframework/netonframework.github.io/tree/main/skills)
引导 AI 从固定版本的规范出发，实现 KSP 路由、业务服务、显式迁移和可执行验收。
新服务可基于公开 [neton-app](https://github.com/netonframework/neton-app) 起步。
skill 辅助遵循标准，不替代测试和评审，也不会随 Gradle 依赖自动安装。

这与运行时调用模型不同：[neton-ai](https://github.com/netonframework/neton-ai)
是独立版本的官方可选集成；普通服务无需模型密钥。Ktor、Hyper4k、Geario4k
适配器也独立维护，不属于框架 BOM 或核心发布门禁。

---

## 🚀 特性

Neton 是一个面向生产环境、工程化 Web 框架，它与传统 JVM 框架（Spring Boot、Ktor）不同：

- **🎯 原生优先（Native-first）**：可编译为本地可执行文件，启动快、资源占用低
- **⚡ 无反射**：所有路由/表/字段由 KSP 编译期生成
- **📄 单一配置入口**：TOML 格式配置，优先级 CLI/ENV > 环境 conf > defaults
- **📊 结构化日志**：内置 multi-sink、异步写、WARN/ERROR 不丢
- **🔐 安全认证体系**：JWT 主路径稳定、Guard/Authenticator 可组合
- **🗂 数据库语义清晰**：Entity（数据类）+ Table（单表 CRUD）+ Logic（业务聚合）
- **🧪 契约测试保障**：核心行为通过 Contract Tests 固定

---

## 1.2.0 开发版的类型化业务协作

- 同进程查询直接调用 Logic。跨服务查询将普通 Kotlin 客户端绑定到共享的 ServiceEndpoint，实例地址变化由发现层处理。
- 用 ConfigRef<T> 读取已校验策略。同一业务操作依赖多项配置时，固定一次注册表快照。
- 将事件和业务写入一起提交。历史与统计各用一个类级 @EventHandler 订阅，失败可独立重试。Net 消息仍用 @Handler 和显式 Dispatcher。

[支付交付示例](https://neton.tech/zh-hans/guide/typed-business.html) 展示装配和回滚验证。默认 PostgreSQL Outbox 每库最多保留 4096 个提交身份。[可选 V084](neton-durable/sql/postgresql/maintenance/reusable_event_slots.md) 允许独立事件库在保留原键和回执的同时复用槽位。

## API 文档（1.2.0-beta.1）

引入 `neton-doc`，在 Controller 模块将 KSP 参数 `neton.contractMetadata` 设为 `true`。显式指定开发环境后，可在 `/openapi.json` 获取 OpenAPI 3.2.1。把 Scalar 资源放在工作目录的 `doc-assets/` 下，即可访问 `/docs`。默认不导出 KDoc。

```kotlin
Neton.run(args) {
    http()
    doc {
        title = "MMORPG Server API"
        version = "1.0.0"
    }
}
```

查看[默认行为、注解与发布方式](https://neton.tech/zh-hans/guide/api-docs.html)。

## 🧠 快速理解

| 维度 | Neton (Kotlin/Native) | Spring Boot (Java) | Rust (Actix/Axum) | Go (Gin/Fiber) | Node.js (Express/Nest) |
|------|------------------------|---------------------|-------------------|----------------|------------------------|
| 运行形态 | 原生可执行文件 | JVM | 原生可执行文件 | 原生可执行文件 | V8 + Node 运行时 |
| 工程性 | 高 | 高 | 中 | 低 | 高 |
| 开发效率 | 高 | 高 | 低 | 高 | 高 |
| 调试效率 | 高 | 高 | 低 | 一般 | 一般 |
| 启动时间 | 毫秒级 | 秒级 | 毫秒级 | 毫秒级 | 亚秒级 |
| 100 并发内存占用 | ~20MB | 400MB+ | 10~30MB | 15~40MB | 100MB+ |
| 反射依赖 | ✅ 无 | ❌ 大量使用 | ✅ 无 | ✅ 无 | ✅ 无 |
| 编译期生成 | ✅ KSP 路由/Table/安全 | ❌ 运行时扫描 | ❌ 无 | ❌ 无 | ❌ 无 |
| 架构抽象层级 | 明确 Core/Adapter/Entity/Table/Logic 分层 | IoC 容器驱动 | 库拼装 | 库拼装 | 中间件拼装 |
| 可维护性 | API Freeze + Contract Test 固化 | 成熟但庞大 | 强类型但分散 | 简洁但松散 | 依赖生态规范 |
| 扩展性 | Adapter 化（DB/Redis/HTTP 可替换） | 生态成熟 | 高度可定制 | 中等 | 依赖插件 |
| 配置体系 | 统一 TOML + CLI/ENV 强优先级 | YAML + Profiles | 手写 | 手写 | JSON/YAML |
| 日志体系 | 内建 multi-sink + async + contract | 依赖 Logback | 依赖 crate | 依赖库 | 第三方 |
| 安全模型 | Identity 冻结 + JWT 契约 | Spring Security 需自行组合 | 需自行组合 | 需第三方 | 需第三方 |
| 类型安全 DSL | Kotlin 强类型 DSL | 注解驱动 | Builder 函数式 | 中间件链 | 中间件链 |

---

## 🖥️ 支持平台

1.2.0 开发分支使用 Kotlin 2.5.0 和 JDK 17。macOS 仅支持 Apple Silicon。使用新 KLIB 的 Native 应用也需升级到 Kotlin 2.5.0 后重新构建。

| 平台 | 目标名称 | 状态 |
|------|---------|------|
| macOS ARM64 | `macosArm64` | 支持 |
| Linux x64 | `linuxX64` | 支持 |
| Linux ARM64 | `linuxArm64` | 支持 |
| Windows x64 | `mingwX64` | 支持 |

---

## 🛠️ 快速开始

### 📌 1. 极简架构

框架启动入口示例：

```kotlin
Neton.run(args) {

    http {
        port = 8080
    }

    routing {
        get("/") {
            "Hello Neton!"
        }
    }
}
```

---

## 🧩 特点讲解

- 不依赖反射/KSP 也可用
- 与自动生成路由可共存
- 可接入中间件/Guard

---

### 📌 配置

Neton 使用 TOML 配置体系。  
所有模块（http/logging/database/redis/routing）统一通过 ConfigLoader 加载。

```toml
# application.conf

[application]
name = "Neton App"
debug = true

[server]
port = 8080
host = "0.0.0.0"

[logging]
level = "INFO"

[[logging.sinks]]
name = "all"
file = "logs/all.log"
levels = "ALL"
```

---

### HTTP 引擎

`neton-http` 默认使用自研 Kotlin/Native I/O、HTTP 和 TLS 栈，无需额外引擎模块。
`neton-http-hyper4k` 和 `neton-http-ktor` 已迁为独立的可选兼容/对比工程，
不属于框架 BOM、API/ABI 清单或核心发布门禁。正常应用使用：

```kotlin
Neton.run(args) {
    http { port = 8080 }
}
```

可选 Adapter 由应用代码在编译期显式选择，不属于 `application.conf`
配置，也不通过运行时注册表发现。

---

### 📊 日志

内建结构化日志：

- 支持 multi-sink
- 异步写入（debug/info 可丢、warn/error 不丢）
- 自动注入 traceId/spanId

输出示例（JSON）：

```json
{
  "ts": "2026-02-13T10:21:33.123Z",
  "level": "INFO",
  "service": "neton-app",
  "traceId": "abc123",
  "msg": "http.request",
  "method": "GET",
  "path": "/",
  "status": 200,
  "latencyMs": 5
}
```

---

### 🔐 安全（JWT）

Neton 提供了一个默认的 JWT 认证/授权体系：

```kotlin
@Get("/profile")
fun profile(@CurrentUser user: User): User {
    return user
}
```

- 内建 Guard/Authenticator 机制
- JWT 主路径稳定
- security DSL 可组合

> SessionAuth / BasicAuth 在 v1 中为 experimental

---

### 🗄️ 数据库（Entity + Table + Logic）

**🔹 Table（单表 CRUD）**

KSP 自动生成单表 Table：

```kotlin
// 用户表
UserTable.get(id)
UserTable.query { where { ColumnRef("status") eq id } }.list()
UserTable.destroy(id)
```

**🔹 Logic（业务聚合层）**

```kotlin
class UserLogic(private val db: DbContext = dbContext()) : DbContext by db {
    suspend fun getWithRoles(id: Long): UserWithRoles? { ... }
}
```

原则：

- Controller → Logic → Table → Model（冻结分层）
- Table = 单表 CRUD（KSP 生成）
- Logic = 业务聚合（多表联查/事务/领域）

---

### 📁 路由组 & 挂载

你可以将路由按组组织：

```kotlin
routing {
    group("admin") {
        get("/dashboard") { ... }
    }
}
```

框架会根据组名将路径挂载到前缀，并自动应用对应的 Guard/Authenticator。

---

### 🧪 Contract Tests

Neton 的核心行为通过 contract tests 固定：

| Contract | 覆盖内容 |
|----------|----------|
| Config | 优先级/覆盖/ENV/CLI/fail-fast |
| Logging | sinks/async/error 不丢/字段冻结 |
| HTTP | commit 语义/access log 字段冻结 |
| Security/JWT | 错误码/认证/Guard 行为 |
| Database | Entity/Table/Query DSL 语义 |

---

## 📦 工程示例

### 🏃‍♂️ HelloWorld

```bash
# macOS ARM64
./gradlew :examples:helloworld:linkDebugExecutableMacosArm64
cd examples/helloworld && ./build/bin/macosArm64/debugExecutable/helloworld.kexe

# Linux x64
./gradlew :examples:helloworld:linkDebugExecutableLinuxX64

# Linux ARM64
./gradlew :examples:helloworld:linkDebugExecutableLinuxArm64

# Windows x64
./gradlew :examples:helloworld:linkDebugExecutableMingwX64
```

**访问：**

- http://localhost:8080/

**返回：**

```
Hello Neton!
```

---

## 📈 性能

以下是真实测量结果示例，可根据测试机器替换具体数字。

| 指标 | 测量值 |
|------|--------|
| 启动时间 | 0.003 秒 |
| 内存占用 | ~12 MB |
| 可执行体积 | ~3.5 MB |

- **启动时间定义**：从进程启动到 HTTP 监听端口完成
- 受构建模式（Debug/Release）、硬件、IO 状况影响

---

## 📦 模块一览

下表反映当前稳定状态（可用于 beta1 发布说明）

| 模块 | 职责 | 状态 |
|------|------|------|
| neton-core | 启动/组件/配置 | ✅ 稳定 |
| neton-http | 默认 Ktor Server Adapter + 出站 HTTP Client | ✅ 稳定 |
| neton-logging | 结构化日志 + sinks/async | ✅ 稳定 |
| neton-routing | 路由 DSL + KSP Controller | ✅ 稳定 |
| neton-security | Guard + JWT 主路径 | ✅ 稳定 |
| neton-database | Entity + Table 架构、Query DSL | ✅ 稳定 |
| neton-redis | Redis + lock | ✅ 稳定 |
| neton-cache | L1/L2 Cache | ✅ 稳定 |
| neton-storage | 文件存储（本地 + S3） | ✅ 稳定 |
| neton-net | 双向 Codec、连接读写和 Service 自定义分发 | 1.2.0 源码预览 |
| neton-jobs | 定时任务调度（Cron + FixedRate） | ✅ 稳定 |
| neton-ksp | 编译期生成支持 | ✅ 稳定 |

---

---

## 📄 授权协议

Apache 2.0 License

---

## 🤝 贡献指南

欢迎提交 Issue / PR。  
可参考 `examples/` 目录学习快速上手。

---

## 🙏 致谢

Neton 的诞生离不开以下优秀的开源项目：

| 项目 | 用途 | 链接 |
|------|------|------|
| **Ktor** | HTTP 服务器引擎（CIO） | [github.com/ktorio/ktor](https://github.com/ktorio/ktor) |
| **hyper4k** | 可选 Tokio + Hyper 引擎 | [github.com/netonframework/hyper4k](https://github.com/netonframework/hyper4k) |
| **kotlinx.coroutines** | Kotlin 协程支持 | [github.com/Kotlin/kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) |
| **kotlinx.serialization** | JSON / Protobuf 序列化 | [github.com/Kotlin/kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) |
| **sqlx4k** | Kotlin/Native 数据库驱动（SQLite / PostgreSQL / MySQL） | [github.com/smyrgeorge/sqlx4k](https://github.com/smyrgeorge/sqlx4k) |
| **re.this** | Kotlin Multiplatform Redis 客户端 | [github.com/vendelieu/re.this](https://github.com/vendelieu/re.this) |
| **cryptography-kotlin** | Kotlin Multiplatform 加密库（JWT / HMAC） | [github.com/whyoleg/cryptography-kotlin](https://github.com/whyoleg/cryptography-kotlin) |
| **Konform** | Kotlin Multiplatform 数据验证 | [github.com/konform-kt/konform](https://github.com/konform-kt/konform) |
| **KSP** | Kotlin Symbol Processing 编译期代码生成 | [github.com/google/ksp](https://github.com/google/ksp) |

感谢这些项目的作者和贡献者们！
