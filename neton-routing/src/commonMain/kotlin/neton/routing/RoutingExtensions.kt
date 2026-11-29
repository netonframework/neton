@file:OptIn(neton.core.annotations.InternalNetonApi::class)

package neton.routing

import neton.core.Neton
import neton.core.annotations.InternalNetonApi
import neton.core.component.NetonComponent
import neton.core.component.NetonContext
import neton.core.interfaces.RateLimitGate
import neton.core.interfaces.ConfiguredRouteGroups
import neton.core.interfaces.RouteGroupMounts
import neton.core.interfaces.RequestEngine
import neton.core.interfaces.RouteGroupSecurityConfig
import neton.core.interfaces.RouteGroupSecurityConfigs
import neton.core.config.ConfigLoader
import neton.logging.Logger
import neton.logging.LoggerFactory
import neton.routing.engine.DefaultRequestEngine
import neton.routing.ratelimit.*

/** 模块内 Logger 注入点，由 RoutingComponent.init 设置 */
internal object RoutingLog {
    var log: Logger? = null
}

/**
 * Routing 组件 - 单实体，直接实现 NetonComponent（无 wrapper）
 */
object RoutingComponent : NetonComponent<RequestEngine> {

    override fun defaultConfig(): RequestEngine = RoutingRequestEngineAdapter(DefaultRequestEngine())

    override suspend fun init(ctx: NetonContext, config: RequestEngine) {
        RoutingLog.log = ctx.getOrNull(LoggerFactory::class)?.get("neton.routing")
        val log = RoutingLog.log

        val rawConfig = ConfigLoader.loadModuleConfig(
            "routing",
            configPath = "config",
            environment = ConfigLoader.resolveEnvironment(ctx.args),
            args = ctx.args
        )

        // 初始化限流拦截器并注入到引擎。
        // 可信代理来自 routing.conf 的 `[ratelimit] trusted_proxies = "10.0.0.1,10.0.0.2"`
        //（逗号分隔：本项目的 TOML 解析器不支持数组）。不配就按传输层对端计，安全默认值。
        val trustedProxies = rawConfig
            ?.let { ConfigLoader.getString(it, "ratelimit.trusted_proxies") }
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
            .orEmpty()
        val store = createRateLimitStore(ctx)
        ctx.bind(neton.core.http.ClientAddressResolver::class, neton.core.http.ClientAddressResolver { request ->
            neton.routing.ratelimit.ClientIpResolver.resolve(
                request.peerAddress, request.header("X-Forwarded-For"), null, trustedProxies,
            )
        })
        val rlInterceptor = RateLimitInterceptor(
            limiter = FixedWindowRateLimiter(store),
            resolver = DefaultRateLimitKeyResolver(),
        )
        // HTTP 适配器直接调用 RouteDefinition.handler（KSP 生成的 lambda），
        // 所以限流必须以 RateLimitGate 的形式 bind 给适配器，由它在分发前执行。
        ctx.bind(RateLimitGate::class, rlInterceptor)
        log?.info("rateLimit.initialized", mapOf(
            "store" to if (store is RedisRateLimitStore) "redis" else "local",
            "trustedProxies" to trustedProxies.size,
        ))
        val configProfile = parseRoutingConfig(rawConfig)
        val profile = profileBindings(configProfile)
        ctx.bind(profile.groups)
        ctx.bind(profile.mounts)
        if (configProfile != null) ctx.bind(profile.security)
        ctx.bind(RequestEngine::class, config)
        (config as? RoutingRequestEngineAdapter)?.setLogger(log)
    }

    @InternalNetonApi
    fun contractProfile(args: Array<String>): RoutingContractProfile =
        profileBindings(parseRoutingConfig(ConfigLoader.loadModuleConfig(
            "routing", configPath = "config", environment = ConfigLoader.resolveEnvironment(args), args = args,
        )))

    @OptIn(InternalNetonApi::class)
    private fun profileBindings(config: RoutingConfig?): RoutingContractProfile {
        val groups = config?.groups.orEmpty()
        return RoutingContractProfile(
            ConfiguredRouteGroups(groups.map { it.group }.toSet()),
            RouteGroupMounts(groups.filter { it.mount.type == RouteMountType.PATH }.associate { it.group to it.mount.value }),
            RouteGroupSecurityConfigs(groups.associate {
                it.group to RouteGroupSecurityConfig(it.requireAuth, it.allowAnonymous.toSet())
            }),
        )
    }

    /**
     * 文件名 = 命名空间：routing.conf → config.routing.*
     * 冻结：routing.conf 根级平铺（debug/groups），禁止 [routing]。
     */
    private fun parseRoutingConfig(rawConfig: Map<String, Any?>?): RoutingConfig? {
        if (rawConfig == null) return null
        try {
            val debug = rawConfig["debug"] as? Boolean ?: false

            @Suppress("UNCHECKED_CAST")
            val groupsData = (rawConfig["groups"] as? List<*>) ?: emptyList<Map<*, *>>()
            val routeGroups = groupsData.mapNotNull { item ->
                val groupData = item as? Map<*, *> ?: return@mapNotNull null
                val group = groupData["group"] as? String ?: return@mapNotNull null
                val mount = groupData["mount"] as? String ?: return@mapNotNull null
                val requireAuth = groupData["requireAuth"] as? Boolean ?: false

                @Suppress("UNCHECKED_CAST")
                val allowAnonymous =
                    (groupData["allowAnonymous"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                RouteGroup(group, RouteMountConfig(RouteMountType.PATH, mount), requireAuth, allowAnonymous)
            }
            return RoutingConfig(debug = debug, groups = routeGroups)
        } catch (_: Exception) {
            return null
        }
    }

    /**
     * 创建限流存储：优先 Redis，无 Redis 时降级 LocalStore
     */
    private fun createRateLimitStore(ctx: NetonContext? = null): RateLimitStore {
        val redis = try {
            ctx?.getOrNull(neton.redis.RedisClient::class)
        } catch (_: Exception) {
            null
        }
        return if (redis != null) {
            RedisRateLimitStore(redis)
        } else {
            LocalRateLimitStore()
        }
    }
}

@InternalNetonApi
data class RoutingContractProfile(
    val groups: ConfiguredRouteGroups,
    val mounts: RouteGroupMounts,
    val security: RouteGroupSecurityConfigs,
)

fun Neton.LaunchBuilder.routing(block: RequestEngine.() -> Unit) = install(RoutingComponent, block)
