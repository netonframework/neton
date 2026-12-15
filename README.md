# Neton

**High-performance Kotlin/Native Web Framework**

Native-first, zero reflection, compile-time code generation, structured logging, engineering-grade DSL

[中文文档](README.zh-CN.md)

## AI-native server development

Install the [Neton development skill from neton-docs](https://github.com/netonframework/netonframework.github.io/tree/main/skills)
for version-aware framework development and integration. Skills and specifications
are maintained centrally; adding a Gradle dependency does not install a skill.
[AGENTS.md](AGENTS.md) and [CLAUDE.md](CLAUDE.md) retain repository entry points.
Forks still need project-specific requirements and acceptance tests.

Neton + its skill guides AI assistants through versioned contracts, KSP-generated
routes, services, migrations and executable acceptance. Start from the public
[neton-app](https://github.com/netonframework/neton-app). Runtime model integration is
optional and independently versioned in [neton-ai](https://github.com/netonframework/neton-ai);
ordinary services require no AI provider or key. Ktor, Hyper4k and Geario4k compatibility
adapters are independent projects, not framework BOM entries or core release gates.

## Building This Development Branch

The source-integration build uses sibling protocol repositories, not Maven Local.
For a fresh checkout, fetch the exact CI revisions first (existing sibling checkouts
are verified, never reset):

```bash
bash tools/ci/checkout-protocols.sh
./gradlew -Pnetonstream.local=true -Pnetonstream.local.openssl=true -PnativeTargets=all \
  :neton-core:macosArm64Test :neton-http:macosArm64Test :neton-websocket:macosArm64Test
```

Use `linuxX64Test` instead on an x64 Linux host. To avoid existing sibling checkouts,
set `NETON_PROTOCOL_SOURCES_DIR` for the checkout script and pass the same absolute
directory as `-Pnetonstream.sourcesDir=...` to Gradle. Foundation-only checks can use
`-Pnetonstream.local=false`. Releases must use published dependencies, not these
source substitutions; see [RELEASING.md](RELEASING.md).

---

## Features

Neton is a production-ready, engineering-focused web framework that differs from traditional JVM frameworks (Spring Boot, Ktor):

- **Native-first**: Compiles to native executables with fast startup and low resource usage
- **Zero reflection**: All routes/tables/fields are generated at compile time via KSP
- **Unified configuration**: TOML-based config with priority: CLI/ENV > environment conf > defaults
- **Structured logging**: Built-in multi-sink, async writing, WARN/ERROR guaranteed delivery
- **Security**: JWT authentication with composable Guard/Authenticator
- **Clear database semantics**: Entity (data class) + Table (single-table CRUD) + Logic (business aggregation)
- **Contract tests**: Core behaviors locked down via contract tests

---

## Typed business workflows in 1.2.0 (development)

- Keep local queries in Logic. For a remote payment service, bind an ordinary Kotlin client to a shared ServiceEndpoint. Discovery can change addresses without changing the call site.
- Inject ConfigRef<T> for a validated policy. Pin a registry snapshot when several settings must agree throughout an operation.
- Commit a typed event with the business write. Give each independent projection its own class-level @EventHandler ID so one projection can retry without repeating the other. Net messages still use @Handler and an explicit dispatcher.

See the [payment walkthrough](https://neton.tech/guide/typed-business.html) for wiring and rollback checks. The default PostgreSQL outbox retains at most 4,096 submission identities per database. [Optional V084](neton-durable/sql/postgresql/maintenance/reusable_event_slots.md) lets standalone event stores reuse slots while retaining exact keys and receipts.

## API documentation (1.2.0-beta.1)

Add `neton-doc` and set the KSP argument `neton.contractMetadata` to `true` in controller modules.
The application exports OpenAPI 3.2.1 at `/openapi.json`. Serve local Scalar assets from `doc-assets/` to use `/docs`.
Both routes require an explicitly selected development environment. KDoc export is opt-in.

```kotlin
Neton.run(args) {
    http()
    doc {
        title = "MMORPG Server API"
        version = "1.0.0"
    }
}
```

See [defaults, annotations and publication](https://neton.tech/guide/api-docs.html).

## Framework Comparison

| Dimension | Neton (Kotlin/Native) | Spring Boot (Java) | Rust (Actix/Axum) | Go (Gin/Fiber) | Node.js (Express/Nest) |
|-----------|------------------------|---------------------|-------------------|----------------|------------------------|
| Runtime | Native executable | JVM | Native executable | Native executable | V8 + Node runtime |
| Engineering | High | High | Medium | Low | High |
| Dev efficiency | High | High | Low | High | High |
| Debug efficiency | High | High | Low | Fair | Fair |
| Startup time | Milliseconds | Seconds | Milliseconds | Milliseconds | Sub-second |
| Memory (100 conns) | ~20MB | 400MB+ | 10~30MB | 15~40MB | 100MB+ |
| Reflection | None | Heavy | None | None | None |
| Compile-time codegen | KSP routes/Table/security | Runtime scanning | None | None | None |
| Architecture | Core/Adapter/Entity/Table/Logic layers | IoC container driven | Library composition | Library composition | Middleware composition |
| Maintainability | API Freeze + Contract Tests | Mature but large | Strongly typed but scattered | Simple but loose | Ecosystem dependent |
| Extensibility | Adapter-based (DB/Redis/HTTP swappable) | Mature ecosystem | Highly customizable | Medium | Plugin dependent |
| Configuration | Unified TOML + CLI/ENV priority | YAML + Profiles | Manual | Manual | JSON/YAML |
| Logging | Built-in multi-sink + async + contract | Logback dependent | Crate dependent | Library dependent | Third-party |
| Security model | Identity freeze + JWT contract | Spring Security (manual assembly) | Manual assembly | Third-party | Third-party |
| Type-safe DSL | Kotlin strongly-typed DSL | Annotation-driven | Builder/functional | Middleware chain | Middleware chain |

---

## Supported Platforms

| Platform | Target | Status |
|----------|--------|--------|
| macOS ARM64 | `macosArm64` | Supported |
| Linux x64 | `linuxX64` | Supported |
| Linux ARM64 | `linuxArm64` | Supported |
| Windows x64 | `mingwX64` | Supported |

The 1.2.0 development branch requires Kotlin 2.5.0 and JDK 17. macOS builds
target Apple Silicon. Rebuild Native consumers with Kotlin 2.5.0 to read the new KLIBs.

---

## Quick Start

### Dependency

Use `1.1.2`, the current stable release on Maven Central. The `main` branch
targets `1.2.0-beta.1`. The beta requires Kotlin 2.5.0 and a compatible KSP processor.

```kotlin
implementation("com.netonstream:neton:1.1.2")
```

`neton` brings in `neton-core`, `neton-logging`, `neton-http` and `neton-routing`.
It also brings in the matching `neton-bom`, so optional modules managed by the BOM
do not need their own version:

```kotlin
implementation("com.netonstream:neton-database")
implementation("com.netonstream:neton-redis")
```

If you choose modules individually instead of using `neton`, import the BOM to
set the version once:

```kotlin
implementation(project.dependencies.platform("com.netonstream:neton-bom:1.1.2"))
implementation("com.netonstream:neton-http")
```

### Minimal Example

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

## Highlights

- Works without reflection or KSP
- Coexists with auto-generated routes
- Supports middleware and Guards

---

### Configuration

Neton uses a TOML-based configuration system.  
All modules (http/logging/database/redis/routing) are loaded through a unified ConfigLoader.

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

### Networking: Neton's own stack by default

Every Neton component networks through `neton-http`, which is built on Neton's own Kotlin/Native
io / http / tls libraries (coroutine reactors, no Rust or Ktor engine underneath):

| Role | Default | Entry point |
|------|---------|-------------|
| HTTP server (HTTP/1.1, h2, h2c, TLS + ALPN, SSE, gzip) | `DefaultHttpAdapter` | `http { port = 8080 }` |
| Outbound HTTP client (h1/h2 pooling, TLS, streaming, cancellation, HTTP proxy) | built-in client | `HttpClient.create { }` |
| SMTP (implicit TLS 465, STARTTLS 587) | built-in transport | `defaultSmtpTransport()` |
| WebSocket | `neton-websocket`'s default provider (netonstream websocket) | `websocket { }` |

The `neton` umbrella brings all of this; no engine module is needed. The independent repositories `neton-http-hyper4k` and
`neton-http-ktor` remain only as explicit, opt-in alternatives (`http(::Hyper4kHttpAdapter)`,
`HttpClient.createWith(::createKtorHttpClient)`); adding one never changes a default. Engine
selection is compile-time application code, not an `application.conf` setting or a runtime registry.
These compatibility/comparison adapters are outside the framework BOM, ABI inventory and release gates.
See [default engine](neton-http/DEFAULT_ENGINE.md).

### Optional WebSocket Engine Integration

`neton-websocket` includes its own default provider and allows an explicit third-party provider.
It is not included by the umbrella dependency. DSL and annotated routes, managed sessions,
heartbeat and bounded queues are implemented; see [usage and validation status](neton-websocket/README.md).

### Mail (SMTP transport)

`neton-http` defines `neton.http.mail.SmtpTransport` and ships its implementation on the same stack
as the HTTP client: implicit TLS on 465, STARTTLS on 587 (refused if the server does not offer it),
certificates checked against the OS trust store, AUTH PLAIN / LOGIN. Applications bind it like the
HTTP client:

```kotlin
bind(SmtpTransport::class, defaultSmtpTransport())
```

---

### Logging

Built-in structured logging:

- Multi-sink support
- Async writing (debug/info may drop, warn/error guaranteed)
- Auto-injected traceId/spanId

Output example (JSON):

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

### Security (JWT)

Neton provides a built-in JWT authentication/authorization system:

```kotlin
@Get("/profile")
fun profile(@CurrentUser user: User): User {
    return user
}
```

- Built-in Guard/Authenticator mechanism
- Stable JWT primary path
- Composable security DSL

> SessionAuth / BasicAuth are experimental in v1

---

### Database (Entity + Table + Logic)

**Table (Single-table CRUD)**

KSP auto-generates single-table operations:

```kotlin
UserTable.get(id)
UserTable.query { where { ColumnRef("status") eq id } }.list()
UserTable.destroy(id)
```

**Logic (Business aggregation)**

```kotlin
class UserLogic(private val db: DbContext = dbContext()) : DbContext by db {
    suspend fun getWithRoles(id: Long): UserWithRoles? { ... }
}
```

Principles:

- Controller → Logic → Table → Model (frozen layering)
- Table = single-table CRUD (KSP generated)
- Logic = business aggregation (multi-table joins / transactions / domain)

---

### Route Groups & Mounting

Organize routes by group:

```kotlin
routing {
    group("admin") {
        get("/dashboard") { ... }
    }
}
```

The framework mounts paths under the group prefix and automatically applies the corresponding Guard/Authenticator.

---

### Contract Tests

Core behaviors are locked down via contract tests:

| Contract | Coverage |
|----------|----------|
| Config | Priority/override/ENV/CLI/fail-fast |
| Logging | Sinks/async/error guaranteed/field freeze |
| HTTP | Commit semantics/access log field freeze |
| Security/JWT | Error codes/auth/Guard behavior |
| Database | Entity/Table/Query DSL semantics |

---

## Examples

### HelloWorld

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

### Cross-compiling Linux on macOS

Linux executables can be built on macOS. The small C bridge uses Kotlin/Native's
downloaded Linux sysroot, Clang and LLVM archiver by default; a third-party Homebrew
tap is not required. Kotlin/Native's dependency preparation runs before the bridge.

Custom toolchain paths can be supplied through `NETON_LINUX_X64_CC`, `NETON_LINUX_X64_AR`, `NETON_LINUX_ARM64_CC`, and `NETON_LINUX_ARM64_AR`, or the corresponding Gradle properties `neton.linuxX64.cc`, `neton.linuxX64.ar`, `neton.linuxArm64.cc`, and `neton.linuxArm64.ar`.

Cross-compilation verifies linking only. Run the produced executable and runtime smoke tests on the target Linux architecture before release.

Windows builds use the MinGW GCC toolchain distributed with Kotlin/Native for the small native lifecycle bridge. Custom tools can be selected with `NETON_MINGW_X64_CC` and `NETON_MINGW_X64_AR`, or the corresponding Gradle properties `neton.mingwX64.cc` and `neton.mingwX64.ar`.

**Visit:** http://localhost:8080/

**Response:**

```
Hello Neton!
```

---

## Performance

| Metric | Value |
|--------|-------|
| Startup time | 0.003s |
| Memory usage | ~12 MB |
| Binary size | ~3.5 MB |

- **Startup time**: Measured from process start to HTTP port listening
- Varies by build mode (Debug/Release), hardware, and I/O conditions

---

## Modules

| Module | Responsibility | Status |
|--------|---------------|--------|
| neton | Entry coordinate: core + logging + http + routing, plus BOM constraints | Stable |
| neton-bom | Version alignment for all modules | Stable |
| neton-core | Bootstrap / components / config | Stable |
| neton-http | Built-in HTTP server, outbound HTTP client and SMTP on Neton's io / http / tls | Stable |
| neton-logging | Structured logging + sinks/async | Stable |
| neton-routing | Routing DSL + KSP Controller | Stable |
| neton-security | Guard + JWT | Stable |
| neton-database | Entity + Table architecture, Query DSL | Stable |
| neton-redis | Redis + distributed lock | Stable |
| neton-cache | L1/L2 Cache | Stable |
| neton-storage | File storage (Local + S3) | Stable |
| neton-net | Typed message endpoints with a bidirectional codec and service-owned dispatch | 1.2.0 source preview |
| neton-jobs | Job scheduling (Cron + FixedRate) | Stable |
| neton-ksp | Compile-time code generation | Stable |

---

## License

Apache 2.0 License

---

## Contributing

Issues and PRs are welcome.  
Check the `examples/` directory to get started.

---

## Acknowledgements

Neton is built on top of these excellent open-source projects:

| Project | Usage | Link |
|---------|-------|------|
| **Ktor** | Optional engine adapter (`neton-http-ktor`) | [github.com/ktorio/ktor](https://github.com/ktorio/ktor) |
| **hyper4k** | Optional Tokio + Hyper engine adapter (`neton-http-hyper4k`) | [github.com/netonframework/hyper4k](https://github.com/netonframework/hyper4k) |
| **kotlinx.coroutines** | Kotlin coroutines | [github.com/Kotlin/kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) |
| **kotlinx.serialization** | JSON / Protobuf serialization | [github.com/Kotlin/kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) |
| **sqlx4k** | Kotlin/Native database driver (SQLite / PostgreSQL / MySQL) | [github.com/smyrgeorge/sqlx4k](https://github.com/smyrgeorge/sqlx4k) |
| **re.this** | Kotlin Multiplatform Redis client | [github.com/vendelieu/re.this](https://github.com/vendelieu/re.this) |
| **cryptography-kotlin** | Kotlin Multiplatform cryptography (JWT / HMAC) | [github.com/whyoleg/cryptography-kotlin](https://github.com/whyoleg/cryptography-kotlin) |
| **Konform** | Kotlin Multiplatform validation | [github.com/konform-kt/konform](https://github.com/konform-kt/konform) |
| **KSP** | Kotlin Symbol Processing for compile-time codegen | [github.com/google/ksp](https://github.com/google/ksp) |

Thanks to all the authors and contributors of these projects!
