package neton.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.selects.select
import neton.core.service.ServiceRegistry
import neton.core.service.ServiceSupervisor
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import neton.core.http.adapter.HttpAdapter
import neton.core.http.adapter.HttpCapability
import neton.core.http.adapter.HttpCapabilityRequirements
import neton.core.http.adapter.validateHttpCapabilities
import neton.core.interfaces.*
import neton.core.config.ConfigLoader
import neton.core.config.ExternalConfig
import neton.core.config.ExternalConfigSnapshot
import neton.core.config.ExternalConfigSource
import neton.core.config.EmptyNetonConfigRegistry
import neton.core.config.NetonConfigRegistry
import neton.core.http.*
import neton.core.security.AuthenticationContext
import neton.core.component.NetonComponent
import neton.core.component.NetonContext
import neton.core.module.ModuleInitializer
import neton.logging.Logger
import neton.logging.LoggerFactory
import kotlin.reflect.KClass

/**
 * Neton 应用入口，支持 HTTP 和常驻服务
 *
 * 使用 Neton.run(args) { http { }; routing { }; onStart { } } 启动应用
 */
class Neton private constructor() {
    internal class RuntimeActive : IllegalStateException("A Neton runtime is already active in this process")


    companion object {
        /** 框架版本，用于启动 banner。由构建从 gradle.properties 的 netonVersion 生成。 */
        val VERSION = NETON_VERSION
        private const val DEFAULT_PORT = 8080  // 与 application.conf 默认端口保持一致

        /**
         * 🚀 主要的 Neton DSL 入口方法 - 现代化体验 (非挂起版本)
         *
         * 自动处理协程启动，用户无需手动 runBlocking
         *
         * 灵感来自：
         * - Spring Boot 的 SpringApplication.run()
         * - Ktor 的 embeddedServer {}
         * - Compose 的 compose {}
         *
         * 使用示例：
         * ```kotlin
         * fun main(args: Array<String>) {
         *     Neton.run(args) {
         *         components(
         *             SecurityComponent(),
         *             RoutingComponent(),
         *             HttpComponent()
         *         )
         *
         *         configure {
         *             security {
         *                 registerMockAuthenticator("admin", listOf("admin", "user"))
         *             }
         *         }
         *
         *         onStart {
         *             val log = get(LoggerFactory::class).get("neton.app")
         *             log.info("app.ready", mapOf("url" to "http://localhost:\${getPort()}", "port" to getPort()))
         *         }
         *     }
         * }
         * ```
         */
        fun run(args: Array<String> = emptyArray(), block: LaunchBuilder.() -> Unit) {
            try {
                val builder = LaunchBuilder()
                builder.block()
                launchInCoroutineScope(builder, args)
            } catch (e: Exception) {
                throw e
            }
        }

        /**
         * 🚀 推荐的统一启动方法 - 自动处理协程启动
         *
         * 优势：
         * - 自动处理协程启动，无需手动 runBlocking
         * - 单一入口点，语义清晰
         * - Builder 模式统一管理配置顺序
         * - 避免复杂的链式调用
         */
        fun launch(args: Array<String>, block: LaunchBuilder.() -> Unit) {
            val builder = LaunchBuilder()
            builder.block()

            // 在同步环境中启动协程
            launchInCoroutineScope(builder, args)
        }

        /**
         * 同步等待所选 HTTP 和常驻服务退出。
         */
        private fun launchInCoroutineScope(builder: LaunchBuilder, args: Array<String>) {
            try {
                builder.startSync(args)
            } catch (e: Throwable) {
                CoreLog.logOrBootstrap().error("neton.launch.failed", mapOf("message" to (e.message ?: "")), cause = e)
                throw e
            }
        }

    }

    // 存储配置块，按正确顺序执行
    private var userConfigBlock: (suspend KotlinApplication.() -> Unit)? = null
    private var componentConfigBlock: (ComponentConfigurator.() -> Unit)? = null

    /**
     * 组件配置器 - 配置已注册的组件（从 ctx 获取服务）
     */
    class ComponentConfigurator(private val ctx: NetonContext, private val app: Neton) {

        /**
         * 确定服务器端口 - 配置优先级处理
         *
         * 优先级：命令行参数 > application.conf > 默认值
         */
        private fun determineServerPort(applicationConfig: Map<String, Any>?, commandLinePort: Int): Int {
            val log = CoreLog.logOrBootstrap()
            if (commandLinePort != DEFAULT_PORT) {
                log.info("neton.port.source", mapOf("source" to "commandLine", "port" to commandLinePort))
                return commandLinePort
            }
            applicationConfig?.let { config ->
                val port = ConfigLoader.getConfigValue(config, "server.port") as? Number
                if (port != null) {
                    val appPort = port.toInt()
                    log.info("neton.port.source", mapOf("source" to "application.conf", "port" to appPort))
                    return appPort
                }
            }
            log.info("neton.port.source", mapOf("source" to "default", "port" to DEFAULT_PORT))
            return DEFAULT_PORT
        }

        /**
         * 配置安全组件
         */
        fun security(configure: SecurityBuilder.() -> Unit) {
            CoreLog.logOrBootstrap().info("neton.config.security")
            ctx.getOrNull(SecurityBuilder::class)?.let { configure(it) }
                ?: error("SecurityBuilder not in ctx. Add: security { }")
            CoreLog.logOrBootstrap().info("neton.config.security.done")
        }

        fun routing(configure: RequestEngine.() -> Unit) {
            CoreLog.logOrBootstrap().info("neton.config.routing")
            ctx.getOrNull(RequestEngine::class)?.let { configure(it) }
                ?: error("RequestEngine not in ctx. Add: routing { }")
            CoreLog.logOrBootstrap().info("neton.config.routing.done")
        }

        fun http(configure: HttpAdapter.() -> Unit) {
            CoreLog.logOrBootstrap().info("neton.config.http")
            ctx.getOrNull(HttpAdapter::class)?.let { configure(it) }
                ?: error("HttpAdapter not in ctx. Add: http { port = 8080 }")
            CoreLog.logOrBootstrap().info("neton.config.http.done")
        }
    }

    /**
     * 🚀 Launch Builder - 统一应用启动构建器
     *
     * 简化的 API，将复杂的链式调用封装成更清晰的配置块
     */
    class LaunchBuilder {
        private var typedConfigs: ((ExternalConfig?, Array<String>) -> neton.core.config.ConfigRegistry)? = null

        fun configs(vararg specs: neton.core.config.ConfigSpec<*>, validate: (ExternalConfigSnapshot) -> Unit = {}) {
            check(typedConfigs == null)
            typedConfigs = { source, args -> neton.core.config.ConfigRegistry(specs.toList(), source, args, validate) }
        }

        private companion object {
            // Configuration overlays, native shutdown handlers and the log bridge are process-wide.
            val runtime = kotlinx.coroutines.sync.Mutex()
        }

        private val app = Neton()
        private var userBlock: (suspend KotlinApplication.() -> Unit)? = null
        private var readyBlock: (suspend KotlinApplication.() -> Unit)? = null
        private var configRegistry: NetonConfigRegistry? = null
        private var externalConfigFactory: ((Array<String>) -> ExternalConfig)? = null
        private val moduleInitializers = mutableListOf<ModuleInitializer>()
        private val deferredBindings = mutableListOf<(NetonContext) -> Unit>()

        @Suppress("UNCHECKED_CAST")
        private val installs = mutableListOf<Pair<NetonComponent<*>, (Any).() -> Unit>>()

        private val defaults = mutableListOf<Pair<KClass<*>, NetonComponent<*>>>()

        /** Generated entry defaults run after explicit init and only for unbound contracts. */
        fun installDefault(contract: KClass<*>, component: NetonComponent<*>) {
            defaults += contract to component
        }

        internal fun getApp(): Neton = app

        /**
         * 预绑定实例到 NetonContext（DSL 阶段收集，启动时执行）。
         * 用于在模块初始化之前绑定共享的构建器或服务。
         */
        fun <T : Any> bind(type: KClass<T>, impl: T) {
            deferredBindings.add { ctx -> ctx.bind(type, impl) }
        }

        /**
         * 声明本应用需要的 HTTP 引擎能力
         * （spec http-engine-capabilities §2.3）。
         *
         * 引擎不具备时**启动即失败**，而不是降级运行——比如在不支持真流式的引擎上
         * 跑 SSE 不会报错，只会把事件全堆到响应结束才一次吐出，那种故障极难定位。
         *
         * 组件也可以自己登记（取 ctx 里的 [HttpCapabilityRequirements]），
         * 框架取并集。
         */
        fun requireHttpCapabilities(
            vararg capabilities: HttpCapability,
            requiredBy: String = "application",
        ) {
            deferredBindings.add { ctx ->
                val req = ctx.getOrNull(HttpCapabilityRequirements::class)
                    ?: HttpCapabilityRequirements().also { ctx.bind(HttpCapabilityRequirements::class, it) }
                req.require(capabilities.toList(), requiredBy)
            }
        }

        /**
         * 传入 KSP 生成的配置注册表，供 @NetonConfig 自动应用
         * 不调用则使用空注册表（不应用任何业务配置器）
         */
        fun configRegistry(registry: NetonConfigRegistry) {
            configRegistry = registry
        }

        /**
         * Opt in before component initialization. Files are restart-only unless explicitly hot.
         * The validator must validate the complete effective group without mutating runtime state.
         */
        fun externalConfig(
            source: ExternalConfigSource,
            hotFiles: Set<String> = emptySet(),
            pollMillis: Long = 5_000,
            retryMillis: Long = 500,
            validate: (ExternalConfigSnapshot) -> Unit,
        ) {
            check(externalConfigFactory == null)
            require(pollMillis in 50..300_000 && retryMillis in 50..30_000)
            val files = hotFiles.toSet()
            externalConfigFactory = { args -> ExternalConfig(source, args, files, validate, pollMillis, retryMillis) }
        }

        /**
         * 注册模块初始化器
         *
         * 每个模块由 KSP 生成一个 ModuleInitializer 实现，在此显式声明加载哪些模块。
         * 框架按声明顺序依次调用 initialize(ctx)，完成路由、仓库、校验器等注册。
         *
         * 执行时机（已冻结）：
         * 1. 所有 component init/configure 完成后
         * 2. component prepare/start 之前
         * 3. Context freeze 和 httpAdapter.start 之前
         *
         * modules() 的调用位置不影响执行时机，DSL 仅收集，不立即执行。
         *
         * ```kotlin
         * Neton.run(args) {
         *     modules(SystemModuleInitializer, MemberModuleInitializer)
         *     http { port = 8080 }
         *     routing { }
         * }
         * ```
         */
        fun modules(vararg initializers: ModuleInitializer) {
            moduleInitializers.addAll(initializers)
        }

        /**
         * 安装组件：install(HttpComponent) { port = 8080 } 或 http { port = 8080 }
         */
        @Suppress("UNCHECKED_CAST")
        fun <C : Any> install(component: NetonComponent<C>, block: C.() -> Unit) {
            installs.add(component to (block as (Any).() -> Unit))
        }

        /** Context freeze 与组件启动前的最后一个应用配置回调。 */
        fun onStart(block: suspend KotlinApplication.() -> Unit) {
            userBlock = block
        }

        /** HTTP adapter 确认监听成功后的回调；此时 Context 已冻结。 */
        fun onReady(block: suspend KotlinApplication.() -> Unit) {
            readyBlock = block
        }

        /**
         * 同步启动方法 - 供 launch API 使用
         */
        fun startSync(args: Array<String>) {
            try {
                if (installs.isEmpty() && defaults.isEmpty() && moduleInitializers.isEmpty()) {
                    error("No application entry. Install HTTP or a service module.")
                }
                kotlinx.coroutines.runBlocking { startSyncWithInstalls(args) }
            } catch (e: Throwable) {
                throw e
            }
        }

        /** Return only after the shared shutdown path completes. */
        internal suspend fun runCommand(
            args: Array<String>, call: neton.core.command.CommandCall, block: LaunchBuilder.() -> Unit,
        ): Int {
            startSyncWithInstalls(args, call, block)
            return if (call.cleanupFailed && call.result == 0) 1 else call.result
        }

        private suspend fun startSyncWithInstalls(
            args: Array<String>,
            command: neton.core.command.CommandCall? = null,
            configure: (LaunchBuilder.() -> Unit)? = null,
        ) {
            if (!runtime.tryLock()) throw RuntimeActive()
            try {
                configure?.invoke(this)
                runOwned(args, command)
            } finally {
                runtime.unlock()
            }
        }

        private suspend fun runOwned(args: Array<String>, command: neton.core.command.CommandCall?) {
            val ctx = NetonContext(args)
            val initialized = mutableListOf<NetonComponent<Any>>()
            var log: Logger? = null
            var httpAdapter: HttpAdapter? = null
            var shutdownMonitor: kotlinx.coroutines.Job? = null
            val services = ServiceRegistry(ctx)
            val scope = CoroutineScope(currentCoroutineContext())
            var supervisor: ServiceSupervisor? = null
            var failureMonitor: kotlinx.coroutines.Job? = null
            val external = externalConfigFactory?.invoke(args)
            var overlayInstalled = false

            ctx.markRegistering()
            try {
                ctx.bind(NetonContext::class, ctx)
                ctx.bind(ServiceRegistry::class, services)
                typedConfigs?.invoke(external, args)?.let { ctx.bind(neton.core.config.ConfigRegistry::class, it) }
                if (external != null) {
                    ConfigLoader.installStartupOverlay(external.initialize())
                    overlayInstalled = true
                    ctx.bind(ExternalConfig::class, external)
                }
                ctx.bind(NetonConfigRegistry::class, configRegistry ?: EmptyNetonConfigRegistry)
                // 事件总线由框架绑定，而不是让每个应用在装配层自己 bind。
                // 发布方在模块初始化时就要取到它，取不到就写成 `events?.publish(...)`，
                // 于是漏装配的后果是全链路静默空转——曾经真的发生过（在线充值不自动到账）。
                // 由框架保证它一定存在，这个失败模式就不存在了。
                // 错误回调在调用时才去取 CoreLog：总线绑定早于 Logger 就绪，构造期拿不到。
                // 不能用默认的空回调——BEST_EFFORT 的契约是"失败被记录"，空回调让它变成静默吞掉。
                ctx.bind(neton.core.event.DomainEventBus::class, neton.core.event.DomainEventBus(onError = ::logListenerFailure))
                for (binding in deferredBindings) binding(ctx)

                ctx.bindIfAbsent(neton.core.service.NetonExecution::class, neton.core.service.NetonExecution())
                val env = ConfigLoader.resolveEnvironment(args)
                val appConfig = ConfigLoader.loadApplicationConfig("config", env, args)
                @Suppress("UNCHECKED_CAST")
                val loggingSection = appConfig?.let {
                    ConfigLoader.getConfigValue(it, "logging") as? Map<String, Any?>
                }
                ctx.bindIfAbsent(LoggerFactory::class, neton.logging.defaultLoggerFactory(loggingSection))
                log = ctx.getOrNull(LoggerFactory::class)?.get("neton.core")
                CoreLog.log = log

                suspend fun initialize(rawComponent: NetonComponent<*>, block: (Any).() -> Unit) {
                    val config = rawComponent.defaultConfig()
                    block(config)
                    @Suppress("UNCHECKED_CAST")
                    val component = rawComponent as NetonComponent<Any>
                    component.init(ctx, config)
                    initialized += component
                }
                if (command != null) {
                    val resources = command.resources(ctx, installs.map { it.first })
                    for (resource in resources) initialize(resource, installs.single { it.first === resource }.second)
                    initialized.forEach { it.configure(ctx) }
                    ConfigLoader.validateOverrides("config", env, args)
                    command.execute(ctx, initialized)
                    return
                }
                for ((component, block) in installs) initialize(component, block)
                for ((contract, component) in defaults) {
                    if (ctx.getOrNull(contract) == null) initialize(component) {}
                }
                for (component in initialized) component.configure(ctx)

                initializeInfrastructure(ctx, log)
                for (component in initialized) component.prepare(ctx)
                executeComponentConfiguration(ctx, log)
                val adapter = ctx.getOrNull<HttpAdapter>()
                if (adapter != null) {
                    configureRequestEngineFromCtx(ctx, buildSecurityConfigurationFromCtx(ctx, log))
                    ctx.getOrNull<HttpCapabilityRequirements>()?.let { required ->
                        validateHttpCapabilities(adapter.adapterName(), adapter.capabilities, required)
                    }
                    httpAdapter = adapter
                } else {
                    check(ctx.getOrNull<RequestEngine>() == null && ctx.getOrNull<HttpCapabilityRequirements>() == null) {
                        "HTTP routing or capabilities require an HTTP adapter"
                    }
                }
                val application = KotlinApplication(adapter?.port() ?: NO_HTTP_PORT, ctx)
                userBlock?.invoke(application)

                // 全部配置（application.conf + 各模块命名空间）都已加载：每个 CLI 覆盖必须落到某份
                // 配置上，否则启动失败（spec 5.4.2）。漏了命名空间前缀的 `--default.uri=...`
                // 曾被静默忽略，脚本连着默认开发库跑了两个月。
                val config = if (services.isEmpty) emptyMap() else {
                    ConfigLoader.loadModuleConfig("service", "config", env, args).orEmpty()
                }
                val plan = services.plan(config)
                check(adapter != null || plan.isNotEmpty()) { "No HTTP adapter or enabled service" }
                if (plan.isNotEmpty()) {
                    supervisor = ServiceSupervisor(scope, plan, ctx.get(), registry = services, execution = ctx.get()) { name, error ->
                        (log ?: CoreLog.logOrBootstrap()).error(
                            "service.failed", mapOf("service" to name, "type" to error::class.simpleName.orEmpty())
                        )
                    }
                    ctx.lifecycle.register("neton.services", supervisor)
                }
                ConfigLoader.validateOverrides("config", env, args)

                ctx.markValidating()
                // 监听者与持久化设施都登记完了：转只读，并校验 RETRYABLE 有落库设施
                ctx.getOrNull(neton.core.event.DomainEventBus::class)?.seal()
                ctx.freeze()
                ctx.markStarting()

                for (component in initialized) component.start(ctx)
                ctx.lifecycle.startAll()
                external?.start(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()))

                ProcessShutdownSignals.install()
                suspend fun withdraw() {
                    supervisor?.withdraw()
                    ctx.markStopping()
                    ctx.lifecycle.beforeDrain { name, error ->
                        logLifecycleStopFailure(log, "withdraw:$name", error)
                    }
                    adapter?.stop()
                }
                shutdownMonitor = scope.launch {
                    while (isActive && !ProcessShutdownSignals.isRequested()) kotlinx.coroutines.delay(100)
                    log?.info("neton.shutdown.signal")
                    withdraw()
                }

                if (adapter == null) {
                    val running = checkNotNull(supervisor)
                    running.markServing()
                    ctx.markReady()
                    readyBlock?.invoke(application)
                    select<Unit> {
                        running.failure.onAwait { throw it }
                        running.completed.onAwait { running.checkFailure() }
                        shutdownMonitor.onJoin { }
                    }
                } else {
                    if (supervisor != null) {
                        failureMonitor = scope.launch {
                            supervisor.failure.await()
                            withdraw()
                        }
                    }
                    var ready = false
                    adapter.start(ctx) readyCallback@ { coldStartMs ->
                        supervisor?.markServing()
                        if (!ctx.lifecycle.serving(ctx::markReady)) return@readyCallback
                        ready = true
                        printStartupBanner(adapter, coldStartMs, ConfigLoader.resolveEnvironment(ctx.args))
                        readyBlock?.invoke(application)
                    }
                    supervisor?.checkFailure()
                    check(ready || ProcessShutdownSignals.isRequested()) {
                        "HTTP adapter stopped before reporting READY"
                    }
                }
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    supervisor?.withdraw()
                    ctx.markStopping()
                    failureMonitor?.cancelAndJoin()
                    external?.stop()
                    if (overlayInstalled) ConfigLoader.clearStartupOverlay()
                    try {
                        kotlinx.coroutines.withTimeout(5_000) { shutdownMonitor?.cancelAndJoin() }
                    } catch (error: Throwable) {
                        logLifecycleStopFailure(log, "shutdown-monitor", error)
                    }
                    if (command == null) ProcessShutdownSignals.reset()
                    ctx.lifecycle.beforeDrain { name, error ->
                        logLifecycleStopFailure(log, "withdraw:$name", error)
                    }
                    httpAdapter?.let { adapter ->
                        try {
                            kotlinx.coroutines.withTimeout(30_000) { adapter.stop() }
                        } catch (error: Throwable) {
                            logLifecycleStopFailure(log, "http:${adapter.adapterName()}", error)
                        }
                    }
                    ctx.lifecycle.stopStarted { name, error ->
                        logLifecycleStopFailure(log, "lifecycle:$name", error)
                    }
                    for (component in initialized.asReversed()) {
                        try {
                            kotlinx.coroutines.withTimeout(30_000) { component.stop(ctx) }
                        } catch (error: Throwable) {
                            if (command == null) {
                                logLifecycleStopFailure(log, "component:${component::class.simpleName}", error)
                            } else {
                                command.cleanupFailed = true
                                command.diagnostic("Command cleanup failed (${component::class.simpleName})")
                            }
                        }
                    }
                    try {
                        ctx.getOrNull(LoggerFactory::class)?.close()
                    } catch (error: Throwable) {
                        command?.cleanupFailed = true
                        if (command == null) kotlin.io.println("Logger shutdown failed: ${error.message ?: error}")
                    }
                    CoreLog.log = null
                    ctx.markStopped()
                }
            }
        }

        private fun logLifecycleStopFailure(log: Logger?, owner: String, error: Throwable) {
            try {
                (log ?: CoreLog.logOrBootstrap()).error(
                    "lifecycle.stop.failed",
                    mapOf("owner" to owner, "error" to (error.message ?: error.toString())),
                    cause = error,
                )
            } catch (_: Throwable) {
                kotlin.io.println("Lifecycle shutdown failed for $owner: ${error.message ?: error}")
            }
        }

        /**
         * BEST_EFFORT 监听者失败的记录方式。走 [CoreLog] 是因为总线在 Logger 就绪之前
         * 就要绑定；[CoreLog.ensureBootstrap] 保证即使 Logger 从未装配也有输出可去，
         * 不会退化成空操作。
         */
        private fun logListenerFailure(
            event: neton.core.event.DomainEvent,
            listener: neton.core.event.DomainEventListener<*>,
            error: Throwable,
        ) {
            CoreLog.ensureBootstrap().warn(
                "event.listener.failed",
                mapOf(
                    "listener" to listener.listenerId,
                    "event" to (event::class.qualifiedName ?: event::class.simpleName ?: "?"),
                    "mode" to listener.mode.name,
                ),
                error,
            )
        }

        private fun initializeInfrastructure(ctx: NetonContext, log: Logger?) {
            if (moduleInitializers.isNotEmpty()) {
                // 依赖验证 + 拓扑排序
                val sorted = topologicalSort(moduleInitializers, log)

                // 输出模块加载概览
                val moduleIds = sorted.map { it.moduleId }
                log?.info(
                    "modules.loaded", mapOf(
                        "version" to VERSION,
                        "count" to sorted.size,
                        "modules" to moduleIds.joinToString(", ")
                    )
                )

                // 逐模块初始化（按拓扑序）
                for (initializer in sorted) {
                    try {
                        initializer.initialize(ctx)
                        val statsMap = mutableMapOf<String, Any>("moduleId" to initializer.moduleId)
                        initializer.stats.forEach { (k, v) -> statsMap[k] = v }
                        log?.info("module.initialized", statsMap)
                    } catch (e: Exception) {
                        log?.error(
                            "module.init.failed",
                            mapOf("moduleId" to initializer.moduleId, "error" to (e.message ?: "")),
                            cause = e
                        )
                        throw e
                    }
                }
                // 汇总所有模块统计
                val totalStats = mutableMapOf<String, Int>()
                for (initializer in sorted) {
                    initializer.stats.forEach { (k, v) -> totalStats[k] = (totalStats[k] ?: 0) + v }
                }
                val summary = mutableMapOf<String, Any>(
                    "version" to VERSION,
                    "totalModules" to sorted.size,
                    "moduleIds" to moduleIds
                )
                totalStats.forEach { (k, v) -> summary["total" + k.replaceFirstChar { c -> c.uppercaseChar() }] = v }
                log?.info("modules.summary", summary)
            }

            // Both generated and manual entry points pass their initializers through modules().
            warnIfRoutingHasNoRoutes(ctx, log)
        }

        /**
         * 装了 routing { } 却一条路由都没有，最常见的原因是写了 @Controller 但忘了
         * `modules(GeneratedInitializer)`。这种情况下所有接口都是 404 且没有任何报错，
         * 所以启动时给一条明确的提示。DSL 路由或模块路由存在时不会触发。
         */
        private fun warnIfRoutingHasNoRoutes(ctx: NetonContext, log: Logger?) {
            val engine = ctx.getOrNull(RequestEngine::class) ?: return
            if (engine.getRoutes().isNotEmpty()) return
            log?.warn(
                "routing.no_routes",
                mapOf(
                    "hint" to "No routes are registered. If this application declares @Controller classes, " +
                        "pass the KSP-generated initializer explicitly: Neton.run(args) { modules(GeneratedInitializer) }",
                ),
            )
        }

        private fun executeComponentConfiguration(ctx: NetonContext, log: Logger?) {
            app.componentConfigBlock?.let { configBlock ->
                val configurator = ComponentConfigurator(ctx, app)
                configBlock(configurator)
            }
        }

        private fun buildSecurityConfigurationFromCtx(ctx: NetonContext, log: Logger?): SecurityConfiguration {
            val securityBuilder = ctx.getOrNull(SecurityBuilder::class)
            return if (securityBuilder != null) {
                securityBuilder.build()
            } else {
                SecurityConfiguration(
                    isEnabled = false,
                    authenticatorCount = 0,
                    guardCount = 0,
                    authenticationContext = neton.core.security.DisabledAuthenticationContext(),
                    defaultAuthenticator = null,
                    defaultGuard = null
                )
            }
        }

        private fun configureRequestEngineFromCtx(
            ctx: NetonContext,
            securityConfig: SecurityConfiguration
        ): RequestEngine {
            val requestEngine =
                ctx.getOrNull(RequestEngine::class) ?: error("Routing component not installed - add routing { }")
            ctx.bind(SecurityConfiguration::class, securityConfig)
            return requestEngine
        }

        /**
         * 拓扑排序模块初始化器，确保依赖模块先于当前模块初始化。
         * fail-fast：缺失依赖或循环依赖直接抛异常。
         * 无依赖关系的模块保持用户声明顺序。
         */
        private fun topologicalSort(initializers: List<ModuleInitializer>, log: Logger?): List<ModuleInitializer> {
            val byId = mutableMapOf<String, ModuleInitializer>()
            for (init in initializers) {
                if (byId.containsKey(init.moduleId)) {
                    error("NETON_ARCH_DUPLICATE_MODULE: duplicate moduleId '${init.moduleId}' in modules()")
                }
                byId[init.moduleId] = init
            }

            if (initializers.all { it.dependsOn.isEmpty() }) return initializers

            // 校验：所有 dependsOn 引用的模块必须存在
            for (init in initializers) {
                val seen = mutableSetOf<String>()
                for (dep in init.dependsOn) {
                    if (!seen.add(dep)) {
                        error("NETON_ARCH_DUPLICATE_DEPENDENCY: ${init.moduleId} -> $dep")
                    }
                    if (dep !in byId) {
                        error("Module '${init.moduleId}' depends on '$dep', but '$dep' is not registered in modules()")
                    }
                }
            }

            // Kahn's algorithm（稳定拓扑排序）
            val inDegree = mutableMapOf<String, Int>()
            for (init in initializers) inDegree[init.moduleId] = 0
            for (init in initializers) {
                for (dep in init.dependsOn) {
                    inDegree[init.moduleId] = (inDegree[init.moduleId] ?: 0) + 1
                }
            }

            // 用原始顺序的队列保证稳定性
            val queue = ArrayDeque<String>()
            for (init in initializers) {
                if (inDegree[init.moduleId] == 0) queue.addLast(init.moduleId)
            }

            val result = mutableListOf<ModuleInitializer>()
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                result.add(byId[id]!!)
                // 找所有依赖 id 的模块，减少入度
                for (init in initializers) {
                    if (id in init.dependsOn) {
                        val newDegree = (inDegree[init.moduleId] ?: 1) - 1
                        inDegree[init.moduleId] = newDegree
                        if (newDegree == 0) queue.addLast(init.moduleId)
                    }
                }
            }

            if (result.size != initializers.size) {
                val remaining = initializers.filter { it.moduleId !in result.map { r -> r.moduleId }.toSet() }
                    .map { it.moduleId }
                error("Circular module dependency detected among: ${remaining.joinToString(", ")}")
            }

            val before = initializers.map { it.moduleId }
            val after = result.map { it.moduleId }
            if (before != after) {
                log?.info("modules.order", mapOf("before" to before, "after" to after))
            }
            return result
        }

    }
}

private const val NO_HTTP_PORT = -1

/** Application hooks may also be invoked with no HTTP adapter installed. */
class KotlinApplication(
    private val port: Int,
    private val ctx: NetonContext? = null
) {
    fun getHttpPortOrNull(): Int? = port.takeUnless { it == NO_HTTP_PORT }

    fun getPort(): Int = checkNotNull(getHttpPortOrNull()) { "HTTP is not installed" }

    fun <T : Any> get(type: kotlin.reflect.KClass<T>): T = (ctx ?: error("NetonContext is not initialized. Ensure the application is fully started before accessing components.")).get(type)

    /** inline 泛型：get<LoggerFactory>() */
    inline fun <reified T : Any> get(): T = get(T::class)

    fun printInfo(message: String) {
        CoreLog.logOrBootstrap().info("neton.info", mapOf("message" to message))
    }

    fun getRegisteredRoutes(): List<RouteDefinition> {
        return ctx?.getOrNull(RequestEngine::class)?.getRoutes() ?: emptyList()
    }

    fun getSecurityStatus(): SecurityConfiguration {
        return ctx?.getOrNull(SecurityConfiguration::class)
            ?: ctx?.getOrNull(SecurityBuilder::class)?.build()
            ?: SecurityConfiguration(false, 0, 0, neton.core.security.DisabledAuthenticationContext(), null, null)
    }
}

/**
 * 安全状态信息
 */
data class SecurityStatus(
    val isEnabled: Boolean,
    val authenticatorCount: Int,
    val guardCount: Int
) {
    fun printSummary() {
        CoreLog.logOrBootstrap().info(
            "neton.security.status",
            mapOf("enabled" to isEnabled, "authenticators" to authenticatorCount, "guards" to guardCount)
        )
    }
}

/** 框架层启动 banner，仅在服务器成功启动后打印 */
private fun printStartupBanner(adapter: HttpAdapter, coldStartMs: Long, environment: String) {
    val pid = neton.core.config.getProcessId()
    kotlin.io.println(
        """

        |░█▀█░█▀▀░▀█▀░█▀█░█▀█
        |░█░█░█▀▀░░█░░█░█░█░█
        |░▀░▀░▀▀▀░░▀░░▀▀▀░▀░▀░
        |
        |Neton ${Neton.VERSION}
        |Kotlin/Native Runtime
        |
        |Adapter     : ${adapter.adapterName()}
        |Environment : $environment
        |Port        : ${adapter.port()}
        |PID         : $pid
        |Cold Start  : $coldStartMs ms
        |
        |Ready → http://localhost:${adapter.port()}

    """.trimMargin()
    )
}
