package neton.ksp

import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.*
import neton.ksp.keys.KeySourceResolver
import java.io.OutputStreamWriter
import java.io.ByteArrayOutputStream
import com.google.devtools.ksp.validate

class ControllerProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
    private val options: Map<String, String> = emptyMap()
) : SymbolProcessor {
    private val moduleFragments = ModuleFragmentSink.forCompilation(codeGenerator)


    private val moduleId: String? = options["neton.moduleId"]?.takeIf { it.isNotBlank() }
    private val contractMetadata = options["neton.contractMetadata"] == "true"
    private var supportsWireSource = false

    // 注解的完全限定名称 - 不再直接依赖类
    private val controllerAnnotationName = "neton.core.annotations.Controller"
    private val lockAnnotationName = "neton.redis.lock.Lock"


    private lateinit var resolver: Resolver

    private val operationOrigins = mutableMapOf<String, String>()
    private val names = linkedSetOf<String>()
    private var pending = emptyList<String>()
    private var publish: (() -> Unit)? = null

    override fun process(resolver: Resolver): List<KSAnnotated> {
        this.resolver = resolver
        val discovered = resolver.getSymbolsWithAnnotation(controllerAnnotationName)
            .filterIsInstance<KSClassDeclaration>().toList()
        reportWeavableAnnotationsOutsideControllers(resolver, discovered)
        if (discovered.isEmpty() && pending.isEmpty()) return emptyList()
        discovered.forEach { controller ->
            controller.qualifiedName?.asString()?.let(names::add)
                ?: logger.error("NETON_CONTROLLER_NAME: expected a qualified name", controller)
        }
        // KSP symbols belong to one round. Resolve the entire inventory in this round.
        val controllers = names.map { name ->
            checkNotNull(resolver.getClassDeclarationByName(resolver.getKSNameFromString(name))) { name }
        }
        val deferred = controllers.filterNot { it.validate(apiFeatures = apiFeatures) }
        pending = deferred.map { it.qualifiedName!!.asString() }
        publish = null
        if (deferred.isEmpty() && controllers.isNotEmpty()) {
            moduleId?.let(moduleFragments::resetRoutes)
            operationOrigins.clear()
            supportsWireSource = contractMetadata && resolver.getClassDeclarationByName(
                resolver.getKSNameFromString("neton.core.http.ControllerWireSource")
            ) != null
            generateInitializer(controllers)
        }
        return deferred
    }

    override fun finish() {
        if (pending.isNotEmpty()) {
            logger.error("NETON_CONTROLLER_UNRESOLVED: " + pending.joinToString())
            moduleId?.let(moduleFragments::clear)
        } else publish?.invoke()
    }

    override fun onError() {
        publish = null
        moduleId?.let(moduleFragments::clear)
    }

    /**
     * @Lock / @Cacheable 这类注解只在 @Controller 的**路由方法**上织入——织入点就是生成的
     * RouteHandler。标在 Logic/Service 上、或标在 Controller 里没有 HTTP 注解的辅助方法上，
     * 此前既不生成代码也不吭声，使用者会以为自己加了缓存或分布式锁。这里把「静默无效」
     * 变成编译期错误。
     */
    private fun reportWeavableAnnotationsOutsideControllers(
        resolver: Resolver,
        controllers: List<KSClassDeclaration>,
    ) {
        val controllerNames = controllers.mapNotNull { it.qualifiedName?.asString() }.toSet()
        val weavable = listOf(
            lockAnnotationName,
            "neton.cache.Cacheable",
            "neton.cache.CachePut",
            "neton.cache.CacheEvict",
        )
        for (annotationName in weavable) {
            val simpleName = annotationName.substringAfterLast('.')
            resolver.getSymbolsWithAnnotation(annotationName)
                .filterIsInstance<KSFunctionDeclaration>()
                .forEach { function ->
                    val owner = function.parentDeclaration as? KSClassDeclaration
                    val ownerName = owner?.qualifiedName?.asString()
                    val inController = ownerName != null && ownerName in controllerNames
                    // Controller 里的普通辅助方法同样不会被织入：代码生成只走带 HTTP 注解的方法
                    val isRoute = function.annotations.any { it.routeMethod() != null }
                    if (inController && isRoute) return@forEach

                    val reason = if (inController) {
                        "it has no HTTP method annotation, so no route handler is generated for it"
                    } else {
                        "its declaring class is not a @Controller"
                    }
                    logger.error(
                        "Neton @$simpleName on ${ownerName ?: "<top level>"}#${function.simpleName.asString()}: " +
                            "this annotation is only woven into @Controller route handlers, and $reason. Here it " +
                            "would compile but never take effect. Annotate a route method instead, or call the " +
                            "behaviour explicitly (LockManager.withLock / CacheManager) from this class.",
                        function,
                    )
                }
        }
    }

    private fun generateInitializer(controllers: List<KSClassDeclaration>) {
        // 模块模式：生成 internal 路由帮助类 + 写 sink 片段
        // 兼容模式：生成全局 GeneratedInitializer
        val generatedPkg = if (moduleId != null) "neton.module.$moduleId.generated" else "neton.core.generated"
        val generatedClassName =
            if (moduleId != null) "${moduleId.toPascalCase()}RouteInitializer" else "GeneratedInitializer"

        if (moduleId != null) {
            // 写 sink 片段：ModuleInitializer 委托调用
            moduleFragments.addStat(moduleId, "routes", getTotalRouteCount(controllers))
            moduleFragments.addImport(moduleId, "import $generatedPkg.$generatedClassName")
            moduleFragments.addFragment(
                moduleId,
                "routes",
                "注册路由（${controllers.size} 个控制器）",
                "        $generatedClassName.initialize(ctx)"
            )
        }

        val file = ByteArrayOutputStream()
        publish = {
            codeGenerator.createNewFile(Dependencies.ALL_FILES, generatedPkg, generatedClassName)
                .use { file.writeTo(it) }
        }

        OutputStreamWriter(file, Charsets.UTF_8).use { writer ->
                writer.write(
                    """
                package $generatedPkg

                import neton.core.interfaces.RequestEngine
                import neton.core.interfaces.RouteDefinition
                import neton.core.interfaces.RouteHandler
                import neton.core.http.HttpContext
                import neton.core.http.HandlerArgs
                import neton.core.http.HttpMethod
                import neton.core.http.ParamConverters
                import neton.core.http.UnsupportedMediaTypeException
                import neton.core.interfaces.Identity
                import neton.core.interfaces.SecurityAttributes
                import neton.core.http.UploadFile
                import neton.core.http.UploadFiles

                """.trimIndent()
            )

            // 控制器使用全限定名实例化，不生成 import（避免不同包同名类冲突）
            // 收集 Body 参数类型（@Body 或约定推断的 POST/PUT/PATCH 复杂类型）
            val bodyParamTypes = controllers.flatMap { c ->
                val base = controllerPath(c)
                c.getAllFunctions().flatMap routes@{ f ->
                    val route = f.annotations.singleOrNull { it.routeMethod() != null } ?: return@routes emptyList()
                    val method = checkNotNull(route.routeMethod())
                    val placeholders = KeySourceResolver.placeholdersOf(routePath(base, route)).toSet()
                    f.parameters.mapNotNull { p ->
                        val type = p.type.resolve()
                        val name = type.declaration.qualifiedName?.asString() ?: return@mapNotNull null
                        type.takeIf {
                            name !in unboundTypes && !isUploadFileList(type) &&
                                parameterBinding(p, name, placeholders, method).source == BindingSource.BODY
                        }
                    }
                }
            }.toSet()
            // 收集所有 import 到 Set 中去重
            val extraImports = linkedSetOf<String>()
            extraImports.add("neton.core.http.ValidationException")
            extraImports.add("neton.core.http.ValidationError")
            val anyLock = controllers.any { c ->
                c.getAllFunctions().any { f -> f.annotations.any { it.shortName.asString() == "Lock" } }
            }
            val anyCache = controllers.any { c ->
                c.getAllFunctions().any { f ->
                    f.annotations.any { it.shortName.asString() in listOf("Cacheable", "CachePut", "CacheEvict") }
                }
            }
            val cacheReturnTypes = mutableSetOf<String>()
            if (anyCache) {
                controllers.forEach { c ->
                    c.getAllFunctions().forEach { f ->
                        if (f.annotations.any { it.shortName.asString() in listOf("Cacheable", "CachePut") }) {
                            val rt = f.returnType?.resolve()?.declaration ?: return@forEach
                            val q = (rt as? KSClassDeclaration)?.qualifiedName?.asString()
                            if (q != null && q != "kotlin.Unit" && q != "kotlin.Nothing") cacheReturnTypes.add(q)
                        }
                    }
                }
            }
            if (anyLock) {
                extraImports.add("neton.redis.lock.LockManager")
                extraImports.add("kotlin.time.Duration.Companion.milliseconds")
            }
            if (anyCache) {
                extraImports.add("neton.cache.CacheManager")
                extraImports.add("neton.cache.getCache")
                extraImports.add("neton.cache.CacheKeyHash")
                extraImports.add("neton.core.http.HttpException")
                extraImports.add("neton.core.http.HttpStatus")
                extraImports.add("kotlin.time.Duration.Companion.milliseconds")
                cacheReturnTypes.forEach { extraImports.add(it) }
            }
            val anyLog = controllers.any { c ->
                c.primaryConstructor?.parameters?.any { p ->
                    val decl = p.type.resolve().declaration
                    (decl as? KSClassDeclaration)?.qualifiedName?.asString() == "neton.logging.Logger" ||
                            p.type.resolve().toString().contains("neton.logging.Logger")
                } == true
            }
            if (anyLog) {
                extraImports.add("neton.logging.LoggerFactory")
            }
            // 收集 @Serializable 返回类型（用于 JSON 序列化）
            val serializableReturnImports = mutableSetOf<String>()
            var hasSerializableReturn = false
            controllers.forEach { c ->
                c.getAllFunctions()
                    .filter { f -> f.annotations.any { it.routeMethod() != null } }
                    .forEach { f ->
                        val rt = f.returnType?.resolve() ?: return@forEach
                        val expr = buildSerializerExpression(rt)
                        if (expr != null) {
                            hasSerializableReturn = true
                            collectSerializableImports(rt, serializableReturnImports)
                        }
                    }
            }
            val needsJson = bodyParamTypes.isNotEmpty() || hasSerializableReturn
            if (needsJson) {
                extraImports.add("kotlinx.serialization.json.Json")
                // 基本类型 serializer 扩展函数（String.serializer() 等）
                extraImports.add("kotlinx.serialization.builtins.serializer")
                extraImports.add("kotlinx.serialization.builtins.nullable")
            }
            if (bodyParamTypes.isNotEmpty()) {
                bodyParamTypes.forEach { type ->
                    type.declaration.qualifiedName?.asString()?.let { extraImports.add(it) }
                    collectSerializableImports(type, extraImports)
                }
            }
            if (hasSerializableReturn) {
                extraImports.add("neton.core.http.JsonContent")
                serializableReturnImports.forEach { extraImports.add(it) }
            }
            // 统一写入去重后的 import
            extraImports.forEach { writer.write("import $it\n") }

            writer.write(
                """

/**
 * KSP 自动生成的路由初始化器
 *
 * 此文件由 Neton KSP 处理器自动生成，请勿手动编辑。
 * 包含 ${controllers.size} 个控制器的路由注册。
 */
                ${if (moduleId != null) "internal object $generatedClassName {" else
                    "object $generatedClassName : neton.core.module.ModuleInitializer" +
                        (if (contractMetadata) ", neton.core.module.ContractRouteContributor" else "") + " {"}
${
                    if (hasSerializableReturn) """
    /**
     * 响应体序列化 Json。
     *
     * `encodeDefaults = true` 是**契约要求**，不是可选项：kotlinx 的裸 `Json` 默认
     * `encodeDefaults = false`，会把任何「当前值恰好等于声明默认值」的字段**从响应
     * JSON 里整个删掉**。对客户端而言这与「字段不存在」无法区分——例如提现单
     * `fee = 0` / `status = 0(待审核)` 被丢掉后，H5 拿到 `undefined` 渲染出
     * `¥NaN.NaN` 与状态「未知」（2026-07-26 生产实测）。响应字段集必须由类型决定，
     * 不能由运行时取值决定。
     */
    private val responseJson = Json { encodeDefaults = true }
""" else ""
                }"""
            )

            writer.write(
                if (moduleId != null) """
    /** 由模块 manifest 在模块初始化时调用。 */
    fun initialize(ctx: neton.core.component.NetonContext?) {
        if (ctx == null) return
        val engine = ctx.get(neton.core.interfaces.RequestEngine::class)
        registerRoutes(engine, ctx)
    }
""" else """
    override val moduleId: String = "application"

    override val stats: Map<String, Int> = mapOf("routes" to ${getTotalRouteCount(controllers)})

    ${if (contractMetadata) """
    override fun registerContractRoutes(engine: RequestEngine) = registerRoutes(engine, null)
""" else ""}

    /**
     * 由 neton.application.Neton 自动装配。仅使用手动入口时显式传入 modules(GeneratedInitializer)。
     *
     * 框架不再自动调用它。之前靠「应用里生成一个与 neton-core 内 stub 同名的对象、
     * 链接时覆盖」来做到零配置，但那只对源码依赖成立——用发布到 Maven 的 klib 时，
     * 框架的调用绑定到自己的 stub，应用的控制器路由全部静默 404。显式注册没有这个问题。
     */
    override fun initialize(ctx: neton.core.component.NetonContext) {
        val engine = ctx.get(neton.core.interfaces.RequestEngine::class)
        registerRoutes(engine, ctx)
    }
"""
            )

            writer.write(
                """
    /**
     * 注册所有路由到请求引擎
     */
    ${if (contractMetadata && moduleId != null) "internal" else "private"} fun registerRoutes(
        engine: RequestEngine, ctx: neton.core.component.NetonContext${if (contractMetadata) "?" else ""},
    ) {
"""
            )

            // 为每个控制器生成路由注册代码
            controllers.forEach { controller ->
                generateControllerRoutes(writer, controller, if (contractMetadata) "checkNotNull(ctx)" else "ctx")
            }

            writer.write(
                """
    }

    /**
     * 获取总路由数量
     */
    private fun getTotalRoutes(): Int {
        return ${getTotalRouteCount(controllers)}
    }

    /**
     * 获取控制器统计信息
     */
    fun getControllerStats(): String {
        return "Controllers: ${controllers.size}, Routes: ${'$'}{getTotalRoutes()}"
    }
}
"""
            )
        }
    }

    /**
     * 构建 Controller 实例化表达式：按主构造参数顺序解析注入。
     * NetonContext -> ctx；Logger -> ctx.get(LoggerFactory::class).get("完全限定类名")；其余 -> ctx.get(ParamType::class)。
     */
    private fun buildControllerInstantiation(controller: KSClassDeclaration, ctxParam: String): String {
        val controllerName = controller.qualifiedName!!.asString()
        val params = controller.primaryConstructor?.parameters ?: return "$controllerName()"
        if (params.isEmpty()) return "$controllerName()"
        val args = params.map { p ->
            val decl = p.type.resolve().declaration
            val typeName = (decl as? KSClassDeclaration)?.qualifiedName?.asString() ?: p.type.resolve().toString()
            val typeStr = p.type.resolve().toString()
            when {
                typeName == "neton.core.component.NetonContext" || typeStr.contains("NetonContext") -> ctxParam
                typeName == "neton.logging.Logger" || typeStr.contains("neton.logging.Logger") -> "$ctxParam.get(neton.logging.LoggerFactory::class).get(\"$controllerName\")"
                else -> "$ctxParam.get($typeName::class)"
            }
        }
        return "$controllerName(${args.joinToString(", ")})"
    }

    /**
     * 目录约定（neton-docs routing.md §路由组与挂载）：controller 包段之后的第一段为路由组；
     * controller 直下 = 默认组（null）。编译期确定，运行时不再解析类名。
     */
    private fun routeGroupFromPackage(controller: KSClassDeclaration): String? {
        val segments = controller.packageName.asString().split('.')
        val idx = segments.indexOf("controller")
        if (idx == -1) return null
        return segments.getOrNull(idx + 1)
    }

    private fun generateControllerRoutes(writer: OutputStreamWriter, controller: KSClassDeclaration, ctxParam: String) {
        val controllerName = controller.qualifiedName!!.asString()
        val controllerClassName = controller.simpleName.asString()
        val controllerInstantiation = buildControllerInstantiation(controller, ctxParam)

        // 获取控制器基础路径
        val controllerBasePath = controllerPath(controller)

        writer.write(
            """
        // === ${controllerClassName} 控制器路由 ===
"""
        )

        for (function in controller.getAllFunctions()) {
            val routes = function.annotations.filter { it.routeMethod() != null }.toList()
            if (routes.isEmpty()) continue
            if (routes.size > 1) {
                val message = if (routes.any { it.qualifiedName() == WEBSOCKET_ANNOTATION }) {
                    "Neton @WebSocket cannot be combined with an HTTP method annotation"
                } else {
                    "NETON_HTTP_AMBIGUOUS_ROUTE: declare exactly one HTTP method annotation per handler"
                }
                logger.error(message, function)
                continue
            }
            val route = routes.single()
            generateRouteRegistration(writer, controller, function, route, controllerBasePath, controllerInstantiation)
        }
    }

    private fun generateRouteRegistration(
        writer: OutputStreamWriter,
        controller: KSClassDeclaration,
        function: KSFunctionDeclaration,
        httpAnnotation: KSAnnotation,
        controllerBasePath: String,
        controllerInstantiation: String = "${controller.qualifiedName!!.asString()}()"
    ) {
        val controllerName = controller.qualifiedName!!.asString()
        val methodName = function.simpleName.asString()
        val httpMethod = checkNotNull(httpAnnotation.routeMethod())
        val websocket = httpAnnotation.qualifiedName() == WEBSOCKET_ANNOTATION
        if (websocket) {
            val sessions = function.parameters.filter { it.type.resolve().declaration.qualifiedName?.asString() == "neton.websocket.WebSocketSession" }
            if (Modifier.SUSPEND !in function.modifiers || sessions.size != 1 || sessions.single().type.resolve().isMarkedNullable ||
                function.returnType?.resolve()?.declaration?.qualifiedName?.asString() != "kotlin.Unit") {
                logger.error("Neton @WebSocket requires suspend fun, Unit return and exactly one non-null WebSocketSession", function)
                return
            }
            if (function.annotations.any { it.shortName.asString() in setOf("Lock", "Cacheable", "CachePut", "CacheEvict") } ||
                function.parameters.any { it.annotations.any { a -> a.isCoreAnnotation("Body") || a.isCoreAnnotation("FormParam") } ||
                    it.type.resolve().declaration.qualifiedName?.asString() in setOf("neton.core.http.HttpResponse", "neton.core.http.UploadFile", "neton.core.http.UploadFiles") }) {
                logger.error("Neton @WebSocket does not support HTTP response/body bindings, caching or locks around the session", function)
                return
            }
        }
        val fullPath = routePath(controllerBasePath, httpAnnotation)
        if (!validateParameterBindings(function, fullPath, httpMethod)) return

        val lockAnn = function.annotations.firstOrNull { it.shortName.asString() == "Lock" }
        val lockKeyExpr: String?
        val ttlMs: Long
        val waitMs: Long
        val retryMs: Long
        if (lockAnn != null) {
            val keyArg = lockAnn.arguments.firstOrNull { it.name?.asString() == "key" }?.value as? String ?: "lock"
            validateKeySources(function, "@Lock", keyArg, argsNameByParam(function, fullPath, httpMethod))
            lockKeyExpr = resolveLockKeyExpression(keyArg)
            ttlMs = (lockAnn.arguments.firstOrNull { it.name?.asString() == "ttlMs" }?.value as? Long) ?: 10_000L
            waitMs = (lockAnn.arguments.firstOrNull { it.name?.asString() == "waitMs" }?.value as? Long) ?: 0L
            retryMs = (lockAnn.arguments.firstOrNull { it.name?.asString() == "retryMs" }?.value as? Long) ?: 50L
        } else {
            lockKeyExpr = null
            ttlMs = 0L
            waitMs = 0L
            retryMs = 50L
        }

        val allowAnonymous = function.annotations.any { it.isCoreAnnotation("AllowAnonymous") } ||
                controller.annotations.any { it.isCoreAnnotation("AllowAnonymous") }
        val requireAuth = function.annotations.any { it.isCoreAnnotation("RequireAuth") } ||
                controller.annotations.any { it.isCoreAnnotation("RequireAuth") }
        // @FreshAuth: 类级或方法级（任一即生效）。Phase A dormant：只生成元数据，不影响运行时。
        val freshAuth = function.annotations.any { it.isCoreAnnotation("FreshAuth") } ||
                controller.annotations.any { it.isCoreAnnotation("FreshAuth") }
        // @Permission: 方法级覆盖类级，不允许多个（fail-fast）
        val methodPermissions = function.annotations.filter { it.isCoreAnnotation("Permission") }.toList()
        if (methodPermissions.size > 1) {
            logger.error(
                "Neton: Multiple @Permission annotations on ${controller.simpleName.asString()}#${function.simpleName.asString()} is not allowed. Use a single @Permission with a composite key like \"module:action\".",
                function
            )
        }
        val classPermissions = controller.annotations.filter { it.isCoreAnnotation("Permission") }.toList()
        if (classPermissions.size > 1) {
            logger.error(
                "Neton: Multiple @Permission annotations on ${controller.simpleName.asString()} is not allowed.",
                controller
            )
        }
        val permissionAnn = methodPermissions.firstOrNull()
            ?: classPermissions.firstOrNull()
        val permission = permissionAnn?.arguments?.firstOrNull()?.value as? String
        if (contractMetadata) {
            val origin = sourceOrigin(function, "$controllerName.$methodName")
            val id = function.explicitOperationId()
            if (id.isNotEmpty()) {
                val previous = operationOrigins.putIfAbsent(id, origin)
                if (previous != null) {
                    logger.error("NETON_DOC_DUPLICATE_ID: $id at $previous and $origin", function)
                }
            }
            if (allowAnonymous && (requireAuth || freshAuth || permission != null)) {
                logger.error("NETON_DOC_SECURITY: anonymous and protected route at $origin", function)
            }
        }
        val routeGroup = routeGroupFromPackage(controller)
        moduleId?.let { id ->
            moduleFragments.addRoute(id, ManifestRoute(
                method = httpMethod,
                pattern = fullPath,
                group = routeGroup.orEmpty(),
                permission = permission,
                allowAnonymous = allowAnonymous,
                requireAuth = requireAuth,
                freshAuth = freshAuth,
                capabilities = if (websocket) listOf("PROTOCOL_UPGRADE") else emptyList(),
                operationId = if (contractMetadata) function.explicitOperationId() else "",
                origin = sourceOrigin(function, "$controllerName.$methodName"),
            ))
        }

        // @RateLimit: parse at method level only
        val rateLimitAnn = function.annotations.firstOrNull { ann ->
            (ann.annotationType.resolve().declaration as? KSClassDeclaration)?.qualifiedName?.asString() == "neton.core.annotations.RateLimit"
        }
        var rateLimitCode = "null"
        if (rateLimitAnn != null) {
            val windowSeconds = (rateLimitAnn.arguments.firstOrNull { it.name?.asString() == "windowSeconds" }?.value as? Int) ?: 60
            val maxRequests = (rateLimitAnn.arguments.firstOrNull { it.name?.asString() == "maxRequests" }?.value as? Int) ?: 60
            val scopeExpr = rateLimitAnn.arguments
                .firstOrNull { it.name?.asString() == "scope" }
                ?.enumName() ?: "USER"
            val key = (rateLimitAnn.arguments.firstOrNull { it.name?.asString() == "key" }?.value as? String) ?: ""
            val strategyExpr = rateLimitAnn.arguments
                .firstOrNull { it.name?.asString() == "strategy" }
                ?.enumName() ?: "FIXED_WINDOW"
            val message = (rateLimitAnn.arguments.firstOrNull { it.name?.asString() == "message" }?.value as? String)
                ?.takeIf { it.isNotEmpty() } ?: "RATE_LIMITED"
            // message 原样进响应信封：必须是机器码（客户端按它翻译），不能是句子
            if (!MACHINE_CODE.matches(message)) {
                logger.error(
                    "Neton @RateLimit: message=\"$message\" is not a machine code. Use an UPPER_SNAKE_CASE code " +
                        "(e.g. LOGIN_RATE_LIMITED) from the module's ErrorCodes catalogue, or omit it for RATE_LIMITED.",
                    function
                )
            }
            // Validate strategy at compile time
            if (strategyExpr != "FIXED_WINDOW") {
                logger.error(
                    "Neton @RateLimit: strategy=$strategyExpr is not supported in v1. Only FIXED_WINDOW is allowed.",
                    function
                )
            }
            rateLimitCode = """neton.core.interfaces.RateLimitConfig(
                    windowSeconds = $windowSeconds,
                    maxRequests = $maxRequests,
                    scope = neton.core.annotations.RateLimitScope.$scopeExpr,
                    key = "$key",
                    strategy = neton.core.annotations.RateLimitStrategy.FIXED_WINDOW,
                    message = "$message"
                )"""
        }

        val cacheableAnn = function.annotations.firstOrNull { ann ->
            (ann.annotationType.resolve().declaration as? KSClassDeclaration)?.qualifiedName?.asString() == "neton.cache.Cacheable"
        }
        val cachePutAnn = function.annotations.firstOrNull { ann ->
            (ann.annotationType.resolve().declaration as? KSClassDeclaration)?.qualifiedName?.asString() == "neton.cache.CachePut"
        }
        val cacheEvictAnn = function.annotations.firstOrNull { ann ->
            (ann.annotationType.resolve().declaration as? KSClassDeclaration)?.qualifiedName?.asString() == "neton.cache.CacheEvict"
        }

        if (websocket) {
            val protocols = (httpAnnotation.arguments.firstOrNull { it.name?.asString() == "subprotocols" }?.value as? List<*>)
                .orEmpty().filterIsInstance<String>()
            val policy = httpAnnotation.arguments.firstOrNull { it.name?.asString() == "inboundPolicy" }?.enumName() ?: "BACKPRESSURE"
            val auth = if (function.annotations.any {
                    it.annotationType.resolve().declaration.qualifiedName?.asString() ==
                        "neton.websocket.annotations.ContinuousWebSocketAuthentication"
                })
                ", continuousAuthentication = true" else ""
            fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + "\""
            val bindings = function.parameters.mapIndexedNotNull { i, p ->
                if (p.type.resolve().declaration.qualifiedName?.asString() == "neton.websocket.WebSocketSession") null
                else "val wsArg$i = ${generateMethodCallParameters(function, fullPath, httpMethod, p)}"
            }.joinToString("\n                    ")
            val arguments = function.parameters.mapIndexed { i, p ->
                if (p.type.resolve().declaration.qualifiedName?.asString() == "neton.websocket.WebSocketSession") "session" else "wsArg$i"
            }.joinToString(", ")
            writer.write("""
        engine.registerRoute(RouteDefinition(
            pattern = ${quote(fullPath)}, method = HttpMethod.GET,
            handler = object : RouteHandler {
                override suspend fun invoke(context: HttpContext, args: HandlerArgs): Any? = error("Upgrade required")
            },
            upgrade = neton.websocket.preparedWebSocketEndpoint(listOf(${protocols.joinToString(", ") { quote(it) }}), inboundPolicy = neton.websocket.InboundPolicy.$policy$auth) { context, args ->
                val ctrl = $controllerInstantiation
                $bindings
                val runSession: suspend (neton.websocket.WebSocketSession) -> Unit = { session -> ctrl.$methodName($arguments) }
                runSession
            },
            controllerClass = ${quote(controllerName)}, methodName = ${quote(methodName)},
            routeGroup = ${routeGroup?.let(::quote) ?: "null"},
            allowAnonymous = $allowAnonymous, requireAuth = $requireAuth,
            permission = ${permission?.let(::quote) ?: "null"}, rateLimit = $rateLimitCode, freshAuth = $freshAuth
        ))
""")
            return
        }
        val innerInvoke = "ctrl.$methodName(${generateMethodCallParameters(function, fullPath, httpMethod)})"
        // 检查返回类型是否为 @Serializable，如果是则在编译期生成 JSON 序列化代码
        val returnType = function.returnType?.resolve()
        val serializerExpr = returnType?.let { buildSerializerExpression(it) }
        val isReturnNullable = returnType?.isMarkedNullable == true
        val responseCodec = serializerExpr?.let { if (isReturnNullable) "$it.nullable" else it }
        val wire = if (contractMetadata) controllerWireCode(function, fullPath, httpMethod,
            returnType, responseCodec, lockAnn != null || cacheableAnn != null || cachePutAnn != null || cacheEvictAnn != null)
            else null
        val responseBinding = if (wire != null && responseCodec != null) "netonResponseSerializer" else responseCodec
        val source = if (wire != null && supportsWireSource && function.location is FileLocation)
            sourceOrigin(function, "").trim() else null

        /**
         * 将控制器方法调用包装为 JsonContent（如果返回 @Serializable 类型）。
         * 生成: val _r = ctrl.method(...); return JsonContent(responseJson.encodeToString(Serializer, _r))
         * 这样 Ktor 不需要在运行时通过 guessSerializer() 解析泛型类型。
         * 当返回类型可空时，使用 .nullable serializer 处理 null 值。
         */
        fun wrapWithJsonContent(invokeExpr: String): String {
            return if (serializerExpr != null) {
                "val _r = $invokeExpr\n                        return JsonContent(responseJson.encodeToString($responseBinding, _r))"
            } else {
                "return $invokeExpr"
            }
        }

        val cacheBody = buildCacheBody(
            function, innerInvoke, cacheableAnn, cachePutAnn, cacheEvictAnn,
            argsNameByParam(function, fullPath, httpMethod),
        )
        val body = if (lockKeyExpr != null) {
            val innerBlock = when {
                cacheBody != null -> cacheBody.replaceFirst("return ", "")
                else -> if (serializerExpr != null) {
                    "val _r = $innerInvoke\n                            JsonContent(responseJson.encodeToString($responseBinding, _r))"
                } else {
                    innerInvoke
                }
            }
            """
                        val ctx = context.getApplicationContext() ?: throw IllegalStateException("@Lock requires NetonContext")
                        val lockManager = ctx.getOrNull(LockManager::class) ?: throw IllegalStateException("LockManager not bound. Install redis { } to enable @Lock.")
                        return lockManager.withLock(
                            key = $lockKeyExpr,
                            ttl = ${ttlMs}L.milliseconds,
                            wait = ${waitMs}L.milliseconds,
                            retryInterval = ${retryMs}L.milliseconds
                        ) {
                            $innerBlock
                        }
"""
        } else {
            if (cacheBody != null) """
                        $cacheBody
""" else """
                        ${wrapWithJsonContent(innerInvoke)}
"""
        }

        writer.write(
            """
        engine.registerRoute(
            RouteDefinition(
                pattern = ${kotlinString(fullPath)},
                method = HttpMethod.$httpMethod,
                handler = object : RouteHandler${if (wire != null) ", neton.core.http.ControllerWireV2" else ""}${if (source != null) ", neton.core.http.ControllerWireSource" else ""} {
                    ${source?.let { "override fun sourceLocation() = " + kotlinString(it) }.orEmpty()}
                    ${if (wire != null && responseCodec != null) "private val netonResponseSerializer get() = $responseCodec" else ""}
                    ${wire.orEmpty()}
                    override suspend fun invoke(context: HttpContext, args: HandlerArgs): Any? {
                        val ctrl = $controllerInstantiation
                        $body
                    }
                },
                controllerClass = "$controllerName",
                methodName = "$methodName",
                routeGroup = ${routeGroup?.let(::kotlinString) ?: "null"},
                allowAnonymous = $allowAnonymous,
                requireAuth = $requireAuth,
                permission = ${permission?.let(::kotlinString) ?: "null"},
                rateLimit = $rateLimitCode,
                freshAuth = $freshAuth
            )
        )
"""
        )
    }

    private fun generateMethodCallParameters(
        function: KSFunctionDeclaration,
        fullPath: String,
        httpMethod: String,
        only: KSValueParameter? = null,
    ): String {
        val pathParamNames = KeySourceResolver.placeholdersOf(fullPath).toSet()

        return function.parameters.filter { only == null || it == only }.joinToString(", ") { param ->
            val paramName = param.name!!.asString()
            val paramType = param.type.resolve().declaration.qualifiedName?.asString() ?: "kotlin.Any"
            val isNullable = param.type.resolve().isMarkedNullable

            when {
                paramType == "neton.core.http.HttpContext" || paramType == "neton.core.http.Ctx" -> "context"
                paramType == "neton.core.http.HttpRequest" -> "context.request"
                paramType == "neton.core.http.HttpResponse" -> "context.response"
                paramType == "neton.core.http.HttpSession" -> "context.session"
                paramType == "neton.core.interfaces.Identity" -> {
                    if (isNullable) {
                        "context.getAttribute(SecurityAttributes.IDENTITY) as? Identity"
                    } else {
                        // 非 nullable Identity 参数：未鉴权时抛 UnauthorizedException 而非 NPE。
                        // framework 的全局异常处理器把它映射到 HTTP 401 + envelope.code=10000 (AUTH_REQUIRED)。
                        "(context.getAttribute(SecurityAttributes.IDENTITY) as? Identity ?: throw neton.core.http.UnauthorizedException())"
                    }
                }

                paramType == "neton.core.http.UploadFile" -> {
                    if (isNullable) "context.request.uploadFiles().first(\"$paramName\")" else "context.request.uploadFiles().require(\"$paramName\")"
                }

                paramType == "neton.core.http.UploadFiles" -> {
                    "context.request.uploadFiles()"
                }

                paramType == "kotlin.collections.List" && param.type.resolve().arguments.firstOrNull()?.type?.resolve()?.declaration?.qualifiedName?.asString() == "neton.core.http.UploadFile" -> {
                    "context.request.uploadFiles().get(\"$paramName\")"
                }

                else -> {
                    val binding = parameterBinding(param, paramType, pathParamNames, httpMethod)
                    val actualParamName = binding.name

                    when (binding.source) {
                        BindingSource.BODY -> {
                            val resolvedType = param.type.resolve()
                            val bodySerializerExpr = if (contractMetadata && only == null) {
                                "netonRequestSerializer"
                            } else requestCodec(resolvedType)
                            // path="\$" in generated source → literal "$" in JSON (Kotlin string escape)
                            """run {
                                val ct = context.request.contentType?.lowercase() ?: ""
                                if (!ct.contains("application/json")) throw UnsupportedMediaTypeException()
                                val raw = context.request.text()
                                val body = try {
                                    Json.decodeFromString($bodySerializerExpr, raw)
                                } catch (e: Exception) {
                                    throw neton.core.http.HttpException(neton.core.http.NetonErrorCode.INVALID_JSON, "INVALID_JSON", listOf(ValidationError.of("\$", "INVALID_JSON")))
                                }
                                ${bodyValidation(resolvedType)}
                                body
                            }"""
                        }

                        BindingSource.HEADER -> {
                            val h = actualParamName
                            if (isNullable) "context.request.header(${kotlinString(h)})" else "context.request.header(${kotlinString(h)}) ?: \"\""
                        }

                        BindingSource.COOKIE -> {
                            val c = actualParamName
                            if (isNullable) "context.request.cookie(${kotlinString(c)})?.value" else "(context.request.cookie(${kotlinString(c)})?.value ?: throw ValidationException(listOf(ValidationError.of(${kotlinString(c)}, \"REQUIRED\"))))"
                        }

                        else -> generateArgConversion(param, actualParamName, paramType, isNullable)
                    }
                }
            }
        }
    }

    private enum class BindingSource { PATH, QUERY, BODY, HEADER, COOKIE, FORM, PRINCIPAL }

    private fun requestCodec(type: KSType): String =
        buildSerializerExpression(type) ?: "${type.declaration.simpleName.asString()}.serializer()"

    private fun controllerWireCode(
        function: KSFunctionDeclaration, path: String, method: String, result: KSType?, responseCodec: String?,
        dynamic: Boolean,
    ): String {
        val docs = ControllerDocs(function, options["neton.doc.includeKDoc"] == "true")
        val placeholders = KeySourceResolver.placeholdersOf(path).toSet()
        val keys = mutableSetOf<Pair<BindingSource, String>>()
        val parameters = mutableListOf<String>()
        var input: KSType? = null
        var unsupported: String? = if (dynamic) "cache or lock middleware" else null
        for (param in function.parameters) {
            val type = param.type.resolve()
            val name = type.declaration.qualifiedName?.asString() ?: "kotlin.Any"
            if (name in unboundTypes || isUploadFileList(type)) {
                unsupported = "injected request, identity or upload"
                continue
            }
            val binding = parameterBinding(param, name, placeholders, method)
            if (binding.source == BindingSource.BODY) input = type else {
                val key = if (binding.source == BindingSource.HEADER) binding.name.lowercase() else binding.name
                val problem = when {
                    key.isBlank() -> "empty name"
                    binding.source == BindingSource.PATH && key !in placeholders -> "missing placeholder"
                    binding.source == BindingSource.QUERY && key in placeholders -> "shadowed by path"
                    !keys.add(binding.source to key) -> "duplicate binding"
                    else -> null
                }
                if (problem != null) logger.error(
                    "NETON_DOC_BINDING: $problem ${binding.source} ${binding.name} on $method $path", param)
                docs.parameter(param, type, if (param.hasDefault && !type.isMarkedNullable && type.arguments.isEmpty())
                    literalDefault(param, name, warn = false) else null)
                parameters += "neton.core.http.ControllerWireParameter(${kotlinString(binding.source.name)}, " +
                    "${kotlinString(binding.name)}, ${kotlinString(name)}, ${type.isMarkedNullable}, ${param.hasDefault})"
            }
        }
        val requestSerializer = input?.let { "private val netonRequestSerializer get() = ${requestCodec(it)}" }.orEmpty()
        if (input != null && !canDescribeJsonCodec(input)) unsupported = "unverified request serializer"
        if (result == null || (result.declaration.qualifiedName?.asString() != "kotlin.Unit" &&
                (responseCodec == null || !canDescribeJsonCodec(result)))) unsupported = "unverified response serializer"
        val validator = input?.let(::bodyValidator)
        val bounds = if (unsupported == null && validator?.perElement == false)
            "neton.core.http.ControllerWireBounds.from(${validator.reference})" else "null"
        val inputDescriptor = if (input != null && unsupported == null) "netonRequestSerializer.descriptor" else "null"
        val outputDescriptor = if (responseCodec != null && unsupported == null) "netonResponseSerializer.descriptor" else "null"
        return """$requestSerializer
                    ${docs.generate(input, result)}
                    override fun wireMetadata() = neton.core.http.ControllerWire(
                        listOf(${parameters.joinToString()}), $inputDescriptor, ${validator?.reference?.let(::kotlinString) ?: "null"},
                        $bounds, $outputDescriptor, ${unsupported?.let(::kotlinString) ?: "null"},
                    )"""
    }

    private fun controllerPath(controller: KSClassDeclaration): String =
        controller.annotations.firstOrNull { it.isCoreAnnotation("Controller") }
            ?.arguments?.firstOrNull()?.value as? String ?: ""

    private fun routePath(controllerPath: String, route: KSAnnotation): String {
        val base = controllerPath.trimEnd('/')
        val path = (route.arguments.firstOrNull()?.value as? String).orEmpty().trimEnd('/')
        return when {
            base.isEmpty() -> path.ifEmpty { "/" }
            path.isEmpty() -> if (base.startsWith("/")) base else "/$base"
            else -> "/${base.trimStart('/')}/$path"
        }.replace("//", "/").ifEmpty { "/" }
    }

    private data class ParameterBinding(val source: BindingSource, val name: String)

    private val bindingNames = setOf(
        "PathVariable", "QueryParam", "Query", "Body", "Header", "Cookie", "FormParam",
        "CurrentUser", "AuthenticationPrincipal",
    ).mapTo(hashSetOf()) { CORE_ANNOTATIONS + it }
    private val bodyMethods = setOf("POST", "PUT", "PATCH")
    private val unboundTypes = setOf(
        "neton.core.http.HttpContext", "neton.core.http.Ctx", "neton.core.http.HttpRequest",
        "neton.core.http.HttpResponse", "neton.core.http.HttpSession", "neton.core.interfaces.Identity",
        "neton.core.http.UploadFile", "neton.core.http.UploadFiles", "neton.websocket.WebSocketSession",
    )

    private fun KSValueParameter.bindingAnnotations() =
        annotations.filter { it.qualifiedName() in bindingNames }.toList()

    private fun parameterBinding(
        param: KSValueParameter, type: String, placeholders: Set<String>, method: String,
    ): ParameterBinding {
        val name = param.name!!.asString()
        val annotation = param.bindingAnnotations().singleOrNull()
        val alias = annotation?.arguments?.firstOrNull()?.value as? String
        return when (annotation?.qualifiedName()?.removePrefix(CORE_ANNOTATIONS)) {
            "PathVariable" -> ParameterBinding(BindingSource.PATH, alias?.ifEmpty { name } ?: name)
            "Query" -> ParameterBinding(BindingSource.QUERY, alias?.ifEmpty { name } ?: name)
            "QueryParam" -> ParameterBinding(BindingSource.QUERY, alias ?: name)
            "Body" -> ParameterBinding(BindingSource.BODY, "body")
            "Header" -> ParameterBinding(BindingSource.HEADER, alias ?: name)
            "Cookie" -> ParameterBinding(BindingSource.COOKIE, alias ?: name)
            "FormParam" -> ParameterBinding(BindingSource.FORM, alias ?: name)
            "CurrentUser", "AuthenticationPrincipal" -> ParameterBinding(BindingSource.PRINCIPAL, "identity")
            else -> when {
                name in placeholders -> ParameterBinding(BindingSource.PATH, name)
                method in bodyMethods && type !in SIMPLE_TYPES -> ParameterBinding(BindingSource.BODY, "body")
                else -> ParameterBinding(BindingSource.QUERY, name)
            }
        }
    }

    private fun isUploadFileList(type: KSType): Boolean =
        type.declaration.qualifiedName?.asString() == "kotlin.collections.List" &&
            type.arguments.firstOrNull()?.type?.resolve()?.declaration?.qualifiedName?.asString() == "neton.core.http.UploadFile"

    private fun validateParameterBindings(
        function: KSFunctionDeclaration, fullPath: String, httpMethod: String,
    ): Boolean {
        val placeholders = KeySourceResolver.placeholdersOf(fullPath).toSet()
        val bodies = mutableListOf<String>()
        var valid = true
        for (param in function.parameters) {
            if (param.bindingAnnotations().size > 1) {
                logger.error("NETON_HTTP_AMBIGUOUS_PARAMETER: '${param.name?.asString()}' has conflicting binding annotations", param)
                valid = false
                continue
            }
            val type = param.type.resolve()
            val name = type.declaration.qualifiedName?.asString() ?: "kotlin.Any"
            if (name in unboundTypes || isUploadFileList(type)) continue
            if (parameterBinding(param, name, placeholders, httpMethod).source != BindingSource.BODY) continue
            bodies += param.name!!.asString()
            if (httpMethod in setOf("GET", "HEAD", "DELETE")) {
                logger.error("Neton: GET/DELETE/HEAD with @Body is not allowed. Use POST/PUT or query params.", param)
                valid = false
            }
        }
        if (bodies.size > 1) {
            logger.error("Neton binding ambiguity: multiple body candidates: ${bodies.joinToString()}", function)
            valid = false
        }
        return valid
    }

    private val SIMPLE_TYPES = setOf(
        "kotlin.String",
        "kotlin.Int",
        "kotlin.Long",
        "kotlin.Boolean",
        "kotlin.Double",
        "kotlin.Float",
        "java.lang.String",
        "java.lang.Integer",
        "java.lang.Long",
        "java.lang.Boolean",
        "java.lang.Double",
        "java.lang.Float"
    )

    /** 单值/List 逐元素 parse（规范 v1.0.2）；必填时先 Missing 再 Type，Int/Long→integer、Double/Float→number */
    /**
     * 请求体校验：有约束的 DTO **直接调用**它的生成校验器（按确定名字引用，见 validatorFqnFor）。
     * 不查运行期注册表——注册表曾是「先装的模块赢」的 bindIfAbsent，后装模块的 DTO 查不到校验器就被静默跳过。
     * 引用不到（校验器没生成）就编译失败，所以不存在「有约束却没校验」的运行时路径。
     */
    private data class BodyValidator(val reference: String, val perElement: Boolean)

    private fun bodyValidator(type: KSType): BodyValidator? {
        val decl = type.declaration as? KSClassDeclaration ?: return null
        val perElement = decl.qualifiedName?.asString() in neton.ksp.validation.VALIDATABLE_COLLECTIONS
        val validated = if (perElement) type.arguments.firstOrNull()?.type?.resolve() ?: return null
            else type.makeNotNullable()
        val ref = neton.ksp.validation.validatorRefFor(resolver, validated) ?: return null
        return BodyValidator(ref, perElement)
    }

    private fun bodyValidation(type: KSType): String {
        val validator = bodyValidator(type) ?: return ""
        val ref = validator.reference
        if (validator.perElement) {
            return """run {
                                    val errors = mutableListOf<ValidationError>()
                                    body.forEachIndexed { _i, _item -> _item?.let { _x -> $ref.validate(_x).forEach { e -> errors += e.copy(path = "[" + _i + "]." + e.path) } } }
                                    if (errors.isNotEmpty()) throw ValidationException(errors)
                                }"""
        }
        return if (type.isMarkedNullable) {
            "body?.let { _b -> $ref.validate(_b).takeIf { it.isNotEmpty() }?.let { throw ValidationException(it) } }"
        } else {
            "$ref.validate(body).takeIf { it.isNotEmpty() }?.let { throw ValidationException(it) }"
        }
    }

    private fun canDescribeJsonCodec(type: KSType, path: List<String> = emptyList()): Boolean {
        val declaration = type.declaration as? KSClassDeclaration ?: return false
        val name = declaration.qualifiedName?.asString() ?: return false
        if (type.annotations.any { it.qualifiedName()?.startsWith("kotlinx.serialization.") == true }) return false
        if (name in setOf("kotlin.String", "kotlin.Boolean", "kotlin.Int", "kotlin.Long")) return true
        if (path.size >= 24 || (name in path && name !in setOf("kotlin.collections.List", "kotlin.collections.Map"))) return false
        if (name == "kotlin.collections.Map") {
            val key = type.arguments.first().type?.resolve() ?: return false
            if (key.isMarkedNullable || key.declaration.qualifiedName?.asString() != "kotlin.String" ||
                !canDescribeJsonCodec(key, path + name)) return false
            return type.arguments.last().type?.resolve()?.let { canDescribeJsonCodec(it, path + name) } == true
        }
        if (name == "kotlin.collections.List") return type.arguments.singleOrNull()?.type?.resolve()
            ?.let { canDescribeJsonCodec(it, path + name) } == true
        if (type.arguments.any { it.type == null }) return false
        val source = declaration.containingFile ?: return false
        if ((Modifier.DATA !in declaration.modifiers && declaration.classKind != ClassKind.ENUM_CLASS) || source.annotations.any {
                it.qualifiedName() in setOf("kotlinx.serialization.UseSerializers", "kotlinx.serialization.UseContextualSerialization")
            }) return false
        val serializable = declaration.annotations.singleOrNull {
            it.qualifiedName() == "kotlinx.serialization.Serializable"
        } ?: return false
        if (serializable.arguments.any {
                it.name?.asString() == "with" &&
                    (it.value as? KSType)?.declaration?.qualifiedName?.asString() != "kotlinx.serialization.KSerializer"
            }) return false
        if (declaration.classKind == ClassKind.ENUM_CLASS) return true
        val constructor = declaration.primaryConstructor ?: return false
        val properties = declaration.getAllProperties().toList()
        if (properties.map { it.simpleName.asString() }.toSet() !=
            constructor.parameters.mapNotNull { it.name?.asString() }.toSet()) return false
        val allowed = setOf("neton.doc.annotations.ApiField", "kotlinx.serialization.SerialName", "kotlinx.serialization.Transient") +
            neton.ksp.validation.VALIDATION_ANNOTATIONS
        // A constrained property with an alias needs an explicit property-to-wire mapping.
        val aliased = (constructor.parameters + properties).any { node ->
            node.annotations.any { it.qualifiedName() == "kotlinx.serialization.SerialName" }
        }
        if (aliased && neton.ksp.validation.hasConstraints(declaration)) return false
        return constructor.parameters.all { parameter ->
            parameter.isVal && parameter.annotations.all { it.qualifiedName() in allowed }
        } && properties.all { property ->
            // A transient backing value has no wire descriptor. Never expose or traverse its type.
            // A validator on this value, however, cannot be represented by a JSON field.
            if (property.annotations.any { it.qualifiedName() == "kotlinx.serialization.Transient" }) {
                val parameter = constructor.parameters.first { it.name?.asString() == property.simpleName.asString() }
                return@all parameter.hasDefault && (parameter.annotations + property.annotations).none {
                    it.qualifiedName() in neton.ksp.validation.VALIDATION_ANNOTATIONS
                }
            }
            val member = if (declaration.typeParameters.isEmpty()) property.type.resolve()
                else property.asMemberOf(type.makeNotNullable())
            property.annotations.all { annotation ->
                annotation.qualifiedName() in allowed ||
                    (annotation.qualifiedName() == "kotlinx.serialization.Serializable" &&
                        member.declaration.qualifiedName?.asString() == "kotlin.Long" &&
                        (annotation.arguments.firstOrNull { it.name?.asString() == "with" }?.value as? KSType)
                            ?.declaration?.qualifiedName?.asString() == "kotlinx.serialization.builtins.LongAsStringSerializer")
            } && canDescribeJsonCodec(member, path + name)
        }
    }

    private fun generateArgConversion(
        param: com.google.devtools.ksp.symbol.KSValueParameter,
        actualParamName: String,
        paramType: String,
        isNullable: Boolean
    ): String {
        val raw = "args.first(${kotlinString(actualParamName)}) as? String"
        val rawOrEmpty = "($raw ?: \"\")"
        val hasDefault = param.hasDefault
        val required = !isNullable && !hasDefault
        // 参数省略时用声明的默认值。KSP 拿不到默认值表达式，这里从源码读出**字面量**默认值；
        // 不是字面量（常量引用、函数调用）时退回类型零值并给出构建警告——那种写法应改成可空参数。
        val literal = if (hasDefault && !isNullable) literalDefault(param, paramType) else null
        fun fallback(zero: String) = literal ?: zero
        fun missingThrow() =
            "throw ValidationException(listOf(ValidationError.of(${kotlinString(actualParamName)}, \"REQUIRED\")))"

        // 类型不符的字段码：INVALID_INTEGER / INVALID_NUMBER / INVALID_BOOLEAN / INVALID_VALUE（机器码，客户端翻译）
        fun typeThrow(code: String) =
            "throw ValidationException(listOf(ValidationError.of(${kotlinString(actualParamName)}, \"$code\")))"
        return when (paramType) {
            "kotlin.collections.List" -> {
                val elemType = param.type.element?.typeArguments?.firstOrNull()?.type?.resolve()?.toString()
                    ?.substringAfterLast('.') ?: "String"
                val typeMsg = when (elemType) {
                    "Int", "Long" -> "INVALID_INTEGER"
                    "Double", "Float" -> "INVALID_NUMBER"
                    "Boolean" -> "INVALID_BOOLEAN"
                    else -> "INVALID_VALUE"
                }
                val parseExpr = when (elemType) {
                    "Int" -> "ParamConverters.parseInt(s) ?: ${typeThrow(typeMsg)}"
                    "Long" -> "ParamConverters.parseLong(s) ?: ${typeThrow(typeMsg)}"
                    "Double" -> "ParamConverters.parseDouble(s) ?: ${typeThrow(typeMsg)}"
                    "Float" -> "ParamConverters.parseDouble(s)?.toFloat() ?: ${typeThrow(typeMsg)}"
                    "Boolean" -> "ParamConverters.parseBoolean(s) ?: ${typeThrow(typeMsg)}"
                    else -> null
                }
                val rawList = "args.all(${kotlinString(actualParamName)})"
                if (parseExpr == null) {
                    // List<String> or unsupported: no parse, no fail-fast
                    if (isNullable) "($rawList ?: null)" else if (required) "run { val _raw = $rawList; if (_raw == null) ${missingThrow()}; _raw }" else "($rawList ?: emptyList())"
                } else {
                    // List<Int/Long/Double/Float/Boolean>: fail-fast, 禁止 silent drop（v1 冻结）
                    val bodyLoop = "buildList { for (s in _raw) { add($parseExpr) } }"
                    when {
                        isNullable -> "run { val _raw = $rawList; if (_raw == null) null else $bodyLoop }"
                        required -> "run { val _raw = $rawList; if (_raw == null) ${missingThrow()}; $bodyLoop }"
                        else -> "run { val _raw = $rawList; if (_raw == null) emptyList() else $bodyLoop }"
                    }
                }
            }

            "kotlin.String" -> if (isNullable) raw else if (required) "run { val _r = $raw; if (_r == null) ${missingThrow()}; _r }" else "($raw ?: ${fallback("\"\"")})"
            "kotlin.Int" -> if (isNullable) "ParamConverters.parseInt($rawOrEmpty)" else if (hasDefault) "ParamConverters.parseInt($rawOrEmpty) ?: ${fallback("0")}" else "run { val _r = $raw; if (_r == null) ${missingThrow()}; ParamConverters.parseInt(_r) ?: ${
                typeThrow(
                    "INVALID_INTEGER"
                )
            } }"

            "kotlin.Long" -> if (isNullable) "ParamConverters.parseLong($rawOrEmpty)" else if (hasDefault) "ParamConverters.parseLong($rawOrEmpty) ?: ${fallback("0L")}" else "run { val _r = $raw; if (_r == null) ${missingThrow()}; ParamConverters.parseLong(_r) ?: ${
                typeThrow(
                    "INVALID_INTEGER"
                )
            } }"

            "kotlin.Boolean" -> if (isNullable) "ParamConverters.parseBoolean($rawOrEmpty)" else if (hasDefault) "ParamConverters.parseBoolean($rawOrEmpty) ?: ${fallback("false")}" else "run { val _r = $raw; if (_r == null) ${missingThrow()}; ParamConverters.parseBoolean(_r) ?: ${
                typeThrow(
                    "INVALID_BOOLEAN"
                )
            } }"

            "kotlin.Double" -> if (isNullable) "ParamConverters.parseDouble($rawOrEmpty)" else if (hasDefault) "ParamConverters.parseDouble($rawOrEmpty) ?: ${fallback("0.0")}" else "run { val _r = $raw; if (_r == null) ${missingThrow()}; ParamConverters.parseDouble(_r) ?: ${
                typeThrow(
                    "INVALID_NUMBER"
                )
            } }"

            "kotlin.Float" -> if (isNullable) "ParamConverters.parseDouble($rawOrEmpty)?.toFloat()" else if (hasDefault) "ParamConverters.parseDouble($rawOrEmpty)?.toFloat() ?: ${fallback("0f")}" else "run { val _r = $raw; if (_r == null) ${missingThrow()}; ParamConverters.parseDouble(_r)?.toFloat() ?: ${
                typeThrow(
                    "INVALID_NUMBER"
                )
            } }"

            else -> if (isNullable) "($raw as? ${paramType.substringAfterLast('.')})" else if (required) "run { val _r = $raw; if (_r == null) ${missingThrow()}; (_r as? ${
                paramType.substringAfterLast(
                    '.'
                )
            }) ?: ${typeThrow("INVALID_VALUE")} }" else "($raw as ${paramType.substringAfterLast('.')}) ?: ${typeThrow("INVALID_VALUE")}"
        }
    }

    /**
     * 读取参数在源码里声明的字面量默认值（数字、布尔、不含模板的字符串），按参数类型返回 Kotlin 字面量。
     * 读不到或不是字面量时返回 null，并给出构建警告。
     */
    private fun literalDefault(param: com.google.devtools.ksp.symbol.KSValueParameter, paramType: String, warn: Boolean = true): String? {
        val name = param.name?.asString() ?: return null
        val location = param.location as? com.google.devtools.ksp.symbol.FileLocation
        val source = location?.let { runCatching { java.io.File(it.filePath).readLines() }.getOrNull() }
        val expr = source?.let { lines ->
            val tail = lines.drop((location.lineNumber - 1).coerceAtLeast(0)).joinToString("\n")
            Regex("""\b${Regex.escape(name)}\s*:\s*[\w.<>?]+\s*=\s*("(?:[^"\\$]|\\.)*"|-?\d+(?:\.\d+)?[LfF]?|true|false)""")
                .find(tail)?.groupValues?.get(1)
        }
        val literal = when {
            expr == null -> null
            paramType == "kotlin.String" -> expr.takeIf { it.startsWith("\"") }
            paramType == "kotlin.Boolean" -> expr.takeIf { it == "true" || it == "false" }
            paramType == "kotlin.Int" -> expr.takeIf { Regex("-?\\d+").matches(it) }
            paramType == "kotlin.Long" -> expr.removeSuffix("L").takeIf { Regex("-?\\d+").matches(it) }?.let { "${it}L" }
            paramType == "kotlin.Double" -> expr.trimEnd('f', 'F').takeIf { Regex("-?\\d+(\\.\\d+)?").matches(it) }?.let { if ('.' in it) it else "$it.0" }
            paramType == "kotlin.Float" -> expr.trimEnd('f', 'F').takeIf { Regex("-?\\d+(\\.\\d+)?").matches(it) }?.let { "${it}f" }
            else -> null
        }
        if (literal == null && warn) {
            logger.warn(
                "@Query 参数 `$name` 的默认值不是字面量，省略时将使用类型零值。请改为可空参数并在代码里给默认值。",
                param,
            )
        }
        return literal
    }

    /** 为 @Cacheable / @CachePut / @CacheEvict 生成织入代码；无缓存注解时返回 null */
    private fun buildCacheBody(
        function: KSFunctionDeclaration,
        innerInvoke: String,
        cacheableAnn: KSAnnotation?,
        cachePutAnn: KSAnnotation?,
        cacheEvictAnn: KSAnnotation?,
        argsNames: Map<String, String?>
    ): String? {
        val ann = cacheableAnn ?: cachePutAnn ?: cacheEvictAnn ?: return null
        val label = when {
            cacheableAnn != null -> "@Cacheable"
            cachePutAnn != null -> "@CachePut"
            else -> "@CacheEvict"
        }
        val name = ann.arguments.firstOrNull { it.name?.asString() == "name" }?.value as? String ?: return null
        val keyTemplate = (ann.arguments.firstOrNull { it.name?.asString() == "key" }?.value as? String) ?: ""
        val allEntriesArg =
            (ann.arguments.firstOrNull { it.name?.asString() == "allEntries" }?.value as? Boolean) ?: false
        // allEntries 清空整个 cache，压根不算 key
        if (!allEntriesArg) validateKeySources(function, label, keyTemplate, argsNames)
        val ttlMs = (ann.arguments.firstOrNull { it.name?.asString() == "ttlMs" }?.value as? Long) ?: 0L
        val returnType = function.returnType?.resolve()?.declaration ?: return null
        val returnTypeQualified =
            (returnType as? KSClassDeclaration)?.qualifiedName?.asString() ?: returnType.toString()
        val returnTypeSimple =
            (returnType as? KSClassDeclaration)?.simpleName?.asString() ?: returnTypeQualified.substringAfterLast('.')
        // hash 必须按 args 里的键名取值——参数用 @PathVariable("id") 起了别名时，
        // Kotlin 参数名在 args 里根本不存在，取到 null 就等于没参与 hash
        val hashKeyNames = KeySourceResolver.hashKeyNames(argsNames)

        val keyExpr = if (keyTemplate.isEmpty()) {
            "neton.cache.CacheKeyHash.stableHash(args, listOf(${hashKeyNames.joinToString(", ") { "\"$it\"" }}))"
        } else {
            resolveLockKeyExpression(keyTemplate)
        }
        val ctxBlock = """
                        val ctx = context.getApplicationContext() ?: throw IllegalStateException("Cache annotations require NetonContext")
                        val cacheManager = ctx.getOrNull(neton.cache.CacheManager::class) ?: throw IllegalStateException("CacheManager not bound. Install cache { } to enable @Cacheable.")
""".trimIndent()
        val ttlExpr = if (ttlMs > 0) "${ttlMs}L.milliseconds" else "null"

        return when {
            cacheableAnn != null -> {
                if (returnTypeQualified == "kotlin.Unit" || returnTypeQualified == "kotlin.Nothing") {
                    logger.error(
                        "Neton @Cacheable on ${function.simpleName.asString()}: return type $returnTypeQualified cannot be " +
                            "cached — there is no value to store. Remove the annotation or return a @Serializable value.",
                        function,
                    )
                    return null
                }
                """
                        $ctxBlock
                        val cache = cacheManager.getCache<$returnTypeSimple>("$name")
                        val key = $keyExpr
                        val ttl = $ttlExpr
                        return cache.getOrPut(key, ttl) { $innerInvoke }
""".trimIndent()
            }

            cachePutAnn != null -> {
                if (returnTypeQualified == "kotlin.Unit" || returnTypeQualified == "kotlin.Nothing") {
                    logger.error(
                        "Neton @CachePut on ${function.simpleName.asString()}: return type $returnTypeQualified cannot be " +
                            "cached — there is no value to store. Remove the annotation or return a @Serializable value.",
                        function,
                    )
                    return null
                }
                """
                        val result = $innerInvoke
                        $ctxBlock
                        val cache = cacheManager.getCache<$returnTypeSimple>("$name")
                        val key = $keyExpr
                        val ttl = $ttlExpr
                        cache.put(key, result, ttl)
                        return result
""".trimIndent()
            }

            cacheEvictAnn != null -> {
                val allEntries = allEntriesArg
                // evict 与值类型无关：被标注的方法常返回 Unit，拿不到可序列化的值类型，
                // 所以走 CacheManager 的类型无关入口（它会清 L2 + 所有类型分片的 L1）。
                """
                        val result = $innerInvoke
                        $ctxBlock
                        ${if (allEntries) "cacheManager.evictAll(\"$name\")" else "val key = $keyExpr\n                        cacheManager.evict(\"$name\", key)"}
                        return result
""".trimIndent()
            }

            else -> null
        }
    }


    /**
     * 能参与 @Lock / @Cacheable key 的参数名。
     *
     * 生成的 key 表达式读的是运行时的 [HandlerArgs]，而它只装 path 和 query 两类值。
     * body、header、cookie、表单字段、以及注入的框架类型（HttpContext/Identity/上传文件等）
     * 在 args 里一律取到 null。让它们参与 hash 等于没参与——两个 body 不同的请求会算出同一个
     * key，@Cacheable 就会把 A 的响应返回给 B。所以这些情况必须在编译期拦下来，而不是运行时错命中。
     */
    /** 把 KSP 的参数符号翻译成 [KeySourceResolver] 的纯数据模型 */
    private fun argsNameByParam(
        function: KSFunctionDeclaration,
        fullPath: String,
        httpMethod: String,
    ): Map<String, String?> {
        val pathParamNames = KeySourceResolver.placeholdersOf(fullPath).toSet()
        val params = function.parameters.mapNotNull { param ->
            val kotlinName = param.name?.asString() ?: return@mapNotNull null
            val resolved = param.type.resolve()
            fun aliasOf(annotationName: String): String? = param.annotations
            .firstOrNull { it.isCoreAnnotation(annotationName) }
                ?.arguments?.firstOrNull()?.value as? String

            KeySourceResolver.KeyParam(
                kotlinName = kotlinName,
                typeQualified = resolved.declaration.qualifiedName?.asString() ?: "kotlin.Any",
                annotations = param.bindingAnnotations().mapNotNull { it.qualifiedName()?.removePrefix(CORE_ANNOTATIONS) }.toSet(),
                pathVariableAlias = aliasOf("PathVariable"),
                queryParamAlias = aliasOf("QueryParam"),
                queryAlias = aliasOf("Query"),
                isUploadFileList = resolved.declaration.qualifiedName?.asString() == "kotlin.collections.List" &&
                    resolved.arguments.firstOrNull()?.type?.resolve()
                        ?.declaration?.qualifiedName?.asString() == "neton.core.http.UploadFile",
            )
        }
        return KeySourceResolver.resolveArgsNames(params, pathParamNames, httpMethod)
    }

    /**
     * 校验 key 的来源是否都能真正参与运算，不能则编译期报错。
     *
     * @param keyTemplate 空串表示走默认的 hash(所有参数)
     * @param argsNames Kotlin 参数名 → args 键名；值为 null 表示这个参数取不到
     */
    private fun validateKeySources(
        function: KSFunctionDeclaration,
        annotationLabel: String,
        keyTemplate: String,
        argsNames: Map<String, String?>,
    ) {
        val where = function.simpleName.asString()
        KeySourceResolver.validate(keyTemplate, argsNames).forEach { problem ->
            logger.error(KeySourceResolver.describe(problem, annotationLabel, where), function)
        }
    }

    /** 解析 @Lock key 模板 "order:{orderId}" → 生成 "order:" + (args.first("orderId") as? String ?: "") 形式 */
    private fun resolveLockKeyExpression(keyTemplate: String): String {
        val paramNames = Regex("\\{([^}]+)\\}").findAll(keyTemplate).map { it.groupValues[1] }.toList()
        if (paramNames.isEmpty()) return "\"${keyTemplate.replace("\"", "\\\"")}\""
        val parts = keyTemplate.split(Regex("\\{[^}]+\\}"))
        return parts.mapIndexed { i, literal ->
            val escaped = literal.replace("\\", "\\\\").replace("\"", "\\\"")
            if (i < paramNames.size) {
                val p = paramNames[i]
                (if (escaped.isNotEmpty()) "\"$escaped\" + " else "") + "(args.first(\"$p\") as? String ?: \"\")"
            } else "\"$escaped\""
        }.joinToString(" + ")
    }

    private fun getTotalRouteCount(controllers: List<KSClassDeclaration>): Int {
        return controllers.sumOf { controller ->
            controller.getAllFunctions()
                .count { function ->
                    function.annotations.any { annotation ->
                        annotation.routeMethod() != null
                    }
                }
        }
    }

    /**
     * 检查一个 KSType 的声明是否标注了 @Serializable
     */
    private fun isSerializableType(type: KSType): Boolean {
        val decl = type.declaration as? KSClassDeclaration ?: return false
        val qn = decl.qualifiedName?.asString() ?: return false
        if (qn in SIMPLE_TYPES || qn == "kotlin.Unit" || qn == "kotlin.Nothing") return false
        return decl.annotations.any {
            val annQn = (it.annotationType.resolve().declaration as? KSClassDeclaration)?.qualifiedName?.asString()
            annQn == "kotlinx.serialization.Serializable"
        }
    }

    /**
     * 构建 kotlinx.serialization 序列化器表达式。
     * 对于 PageResponse<UserVO> 生成: PageResponse.serializer(UserVO.serializer())
     * 对于 UserVO 生成: UserVO.serializer()
     * 对于 List<UserVO> 生成: kotlinx.serialization.builtins.ListSerializer(UserVO.serializer())
     */
    private fun argumentSerializer(type: KSType): String? =
        buildSerializerExpression(type)?.let { if (type.isMarkedNullable) "$it.nullable" else it }

    private fun buildSerializerExpression(type: KSType): String? {
        val decl = type.declaration
        val qn = (decl as? KSClassDeclaration)?.qualifiedName?.asString() ?: return null
        val simpleName = qn.substringAfterLast('.')

        // 基本类型 serializer（通过 kotlinx.serialization.builtins 中的 Companion 扩展函数）
        val builtinSerializer = when (qn) {
            "kotlin.String" -> "String.serializer()"
            "kotlin.Int" -> "Int.serializer()"
            "kotlin.Long" -> "Long.serializer()"
            "kotlin.Double" -> "Double.serializer()"
            "kotlin.Float" -> "Float.serializer()"
            "kotlin.Boolean" -> "Boolean.serializer()"
            else -> null
        }
        if (builtinSerializer != null) return builtinSerializer

        // List/Set 等集合
        if (qn == "kotlin.collections.List" || qn == "kotlin.collections.MutableList") {
            val elemType = type.arguments.firstOrNull()?.type?.resolve() ?: return null
            val elemSerializer = argumentSerializer(elemType) ?: return null
            return "kotlinx.serialization.builtins.ListSerializer($elemSerializer)"
        }

        // Map 类型
        if (qn == "kotlin.collections.Map" || qn == "kotlin.collections.MutableMap") {
            val keyType = type.arguments.getOrNull(0)?.type?.resolve() ?: return null
            val valType = type.arguments.getOrNull(1)?.type?.resolve() ?: return null
            val keySerializer = argumentSerializer(keyType) ?: return null
            val valSerializer = argumentSerializer(valType) ?: return null
            return "kotlinx.serialization.builtins.MapSerializer($keySerializer, $valSerializer)"
        }

        if (!isSerializableType(type)) return null

        val typeArgs = type.arguments
        return if (typeArgs.isEmpty()) {
            "$simpleName.serializer()"
        } else {
            val argSerializers = typeArgs.mapNotNull { arg ->
                val argType = arg.type?.resolve() ?: return@mapNotNull null
                argumentSerializer(argType)
            }
            if (argSerializers.size != typeArgs.size) return null
            "$simpleName.serializer(${argSerializers.joinToString(", ")})"
        }
    }

    /**
     * 递归收集一个类型及其泛型参数中涉及的所有 @Serializable 类型的完全限定名（用于 import）。
     */
    private fun collectSerializableImports(type: KSType, out: MutableSet<String>) {
        val decl = type.declaration as? KSClassDeclaration ?: return
        val qn = decl.qualifiedName?.asString() ?: return
        if (isSerializableType(type)) {
            out.add(qn)
        }
        type.arguments.forEach { arg ->
            arg.type?.resolve()?.let { collectSerializableImports(it, out) }
        }
    }

    private fun KSAnnotation.routeMethod(): String? = httpAnnotations[qualifiedName()]

    private val httpAnnotations = mapOf(
        "${CORE_ANNOTATIONS}Get" to "GET",
        "${CORE_ANNOTATIONS}Post" to "POST",
        "${CORE_ANNOTATIONS}Put" to "PUT",
        "${CORE_ANNOTATIONS}Delete" to "DELETE",
        "${CORE_ANNOTATIONS}Patch" to "PATCH",
        "${CORE_ANNOTATIONS}Head" to "HEAD",
        "${CORE_ANNOTATIONS}Options" to "OPTIONS",
        WEBSOCKET_ANNOTATION to "GET",
    )
}

private const val CORE_ANNOTATIONS = "neton.core.annotations."
private const val WEBSOCKET_ANNOTATION = "neton.websocket.annotations.WebSocket"

private fun KSAnnotation.qualifiedName(): String? = annotationType.resolve().declaration.qualifiedName?.asString()

private fun KSAnnotation.isCoreAnnotation(name: String): Boolean = qualifiedName() == CORE_ANNOTATIONS + name

class ControllerProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor {
        return ControllerProcessor(environment.codeGenerator, environment.logger, environment.options)
    }
}

/** 将 kebab-case / snake_case / dot-case 转为 PascalCase */
private fun String.toPascalCase(): String {
    return split('-', '_', '.').joinToString("") { part ->
        part.replaceFirstChar { it.uppercaseChar() }
    }
}

/** KSP 枚举注解参数提取：value 是 KSType，取 declaration.simpleName */
/**
 * 注解里枚举实参的项名。KSP 对枚举项的表示随版本变化：K1 时期是 [KSType]，
 * Kotlin 2.x 起是枚举项自身的 [KSClassDeclaration]。只认前者会让 `scope = IP`
 * 静默退化成默认的 USER —— 匿名路由上的限流因此形同虚设，而且不报任何错。
 */
private fun KSValueArgument.enumName(): String? = when (val v = value) {
    is KSType -> v.declaration.simpleName.asString()
    is KSClassDeclaration -> v.simpleName.asString()
    is KSDeclaration -> v.simpleName.asString()
    else -> null
}
