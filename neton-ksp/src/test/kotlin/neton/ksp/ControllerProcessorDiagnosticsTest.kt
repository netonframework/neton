package neton.ksp

import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.KSAnnotated
import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import com.tschuchort.compiletesting.kspSourcesDir
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 真正跑一遍 kotlinc + KSP，验证诊断**能阻断编译**。
 *
 * [neton.ksp.keys.KeySourceResolverTest] 测的是纯判定逻辑，覆盖不到「KSP 符号 → KeyParam 的翻译」
 * 和「报错是否真的让构建失败」这两层——参数别名那个 bug 恰恰就落在翻译层，纯函数测试看不见。
 *
 * 注解在这里用同名桩重新声明：处理器一律按**全限定名字符串**识别注解，不依赖运行时模块，
 * 所以 Native-only 的 neton-core / neton-cache 不需要（也不可能）出现在 JVM 测试的 classpath 上。
 */
@OptIn(ExperimentalCompilerApi::class)
class ControllerProcessorDiagnosticsTest {
    @Test fun foreignAnnotationsDoNotChangeRoutesBindingsOrAuthorization() {
        val compiled = compile("""
            @foreign.Get("/not-a-route") fun hidden() = Unit
            @Get("/real") @foreign.Permission("not-a-permission")
            fun real(@foreign.QueryParam("wrong") id: Long) = id
        """)
        assertFalse(compiled.result.messages.lineSequence().any { it.startsWith("e: [ksp]") }, compiled.result.messages)
        assertContains(compiled.generatedSource, "pattern = \"/fixture/real\"")
        assertContains(compiled.generatedSource, "args.first(\"id\")")
        assertContains(compiled.generatedSource, "permission = null")
        assertFalse("not-a-route" in compiled.generatedSource)
        assertFalse("wrong" in compiled.generatedSource)
    }

    @Test fun ambiguousAnnotationsDoNotSilentlyChooseARouteOrBinder() {
        assertRejected("""@Get("/read") @Post("/write") fun both() = Unit""", "NETON_HTTP_AMBIGUOUS_ROUTE")
        assertRejected("""@Get("/{id}") fun both(@PathVariable @QueryParam("key") id: Long) = id""",
            "NETON_HTTP_AMBIGUOUS_PARAMETER")
        assertRejected("""@Post("/write") fun both(@neton.core.annotations.Body first: Payload, second: Payload) = Unit""",
            "multiple body candidates: first, second")
    }

    @Test fun websocketSignatureIsChecked() {
        assertRejected("@neton.websocket.annotations.WebSocket(\"/ws\") fun socket(session: neton.websocket.WebSocketSession) {}", "requires suspend")
        assertRejected("@neton.websocket.annotations.WebSocket(\"/ws\") suspend fun socket() {}", "exactly one")
        assertRejected("@neton.websocket.annotations.WebSocket(\"/ws\") suspend fun socket(session: neton.websocket.WebSocketSession): String = \"x\"", "Unit return")
        assertRejected("@Get(\"/ws\") @neton.websocket.annotations.WebSocket(\"/ws\") suspend fun socket(session: neton.websocket.WebSocketSession) {}", "cannot be combined")
    }

    @Test fun websocketBindsParametersBeforeUpgrade() {
        val compiled = compile("""
            @neton.websocket.annotations.WebSocket("/ws/{room}", subprotocols = ["chat"], inboundPolicy = neton.websocket.InboundPolicy.REJECT_DATA)
            suspend fun socket(session: neton.websocket.WebSocketSession, room: Long) {}
        """)
        // Runtime types are Native-only; full generated-code compilation is covered by websocket-echo.
        assertFalse(compiled.result.messages.contains("Neton @WebSocket requires"), compiled.result.messages)
        assertContains(compiled.generatedSource, "neton.websocket.preparedWebSocketEndpoint(listOf(\"chat\"), inboundPolicy = neton.websocket.InboundPolicy.REJECT_DATA)")
        assertContains(compiled.generatedSource, "val wsArg1 =")
        assertContains(compiled.generatedSource, "ctrl.socket(session, wsArg1)")
        assertTrue(compiled.generatedSource.indexOf("val wsArg1 =") < compiled.generatedSource.indexOf("val runSession:"))
    }

    @Test fun websocketPreservesContinuousAuthenticationOptIn() {
        val compiled = compile("""
            @neton.websocket.annotations.WebSocket("/ws")
            @neton.websocket.annotations.ContinuousWebSocketAuthentication
            suspend fun socket(session: neton.websocket.WebSocketSession) {}
        """)
        assertContains(compiled.generatedSource, "continuousAuthentication = true")
    }
    private val websocketApi = SourceFile.kotlin("WebSocketStubs.kt", """
        package neton.websocket
        enum class InboundPolicy { BACKPRESSURE, REJECT_DATA, DISCARD_DATA }
        interface WebSocketSession
    """.trimIndent())

    private val httpAnnotations = SourceFile.kotlin(
        "HttpAnnotationStubs.kt",
        """
        package neton.core.annotations

        annotation class Controller(val value: String = "")
        annotation class Get(val value: String = "")
        annotation class Post(val value: String = "")
        annotation class Module(val id: String)
        annotation class AllowAnonymous
        annotation class RequireAuth
        annotation class Body
        annotation class PathVariable(val value: String = "")
        annotation class QueryParam(val value: String = "")
        """.trimIndent(),
    )

    private val cacheAnnotations = SourceFile.kotlin(
        "CacheAnnotationStubs.kt",
        """
        package neton.cache

        annotation class Cacheable(val name: String, val key: String = "", val ttlMs: Long = 0L)
        annotation class CachePut(val name: String, val key: String = "", val ttlMs: Long = 0L)
        annotation class CacheEvict(val name: String, val key: String = "", val allEntries: Boolean = false)
        """.trimIndent(),
    )

    private val lockAnnotation = SourceFile.kotlin(
        "LockAnnotationStub.kt",
        """
        package neton.redis.lock

        annotation class Lock(val key: String = "lock", val ttlMs: Long = 30000L)
        """.trimIndent(),
    )

    private class Compiled(val result: JvmCompilationResult, val generatedSource: String)

    private fun compile(body: String, late: Boolean = false, classDocs: String = ""): Compiled {
        val fixture = SourceFile.kotlin(
            "Fixture.kt",
            """
            package fixture

            import neton.core.annotations.Controller
            import neton.core.annotations.Get
            import neton.core.annotations.Post
            import neton.core.annotations.PathVariable
            import neton.core.annotations.QueryParam
            import neton.cache.Cacheable
            import neton.cache.CachePut
            import neton.cache.CacheEvict
            import neton.redis.lock.Lock

            data class Payload(val q: String)
            data class Reply(val v: String)

            ${if (late) "@neton.core.annotations.Module(\"fixture\") object Anchor" else ""}
            $classDocs
            @Controller("/fixture")
            class FixtureController {
            $body
            }
            """.trimIndent(),
        )
        val compilation = KotlinCompilation().apply {
            sources = listOf(httpAnnotations, cacheAnnotations, lockAnnotation, websocketApi,
                SourceFile.kotlin("Serializable.kt", """
                    package kotlinx.serialization
                    interface KSerializer
                    annotation class Serializable(val with: kotlin.reflect.KClass<*> = KSerializer::class)
                """.trimIndent()),
                SourceFile.kotlin("Docs.kt", """
                    package neton.doc.annotations
                    annotation class ApiTag(val value: String, val description: String)
                    annotation class ApiOperation(val id: String, val tags: Array<String> = [])
                    @Repeatable annotation class ApiResponse(val status: Int, val description: String)
                """.trimIndent()),
                SourceFile.kotlin("ForeignAnnotations.kt", """
                    package foreign
                    annotation class Get(val value: String)
                    annotation class QueryParam(val value: String)
                    annotation class Permission(val value: String)
                """.trimIndent()),
                SourceFile.kotlin("WebSocketAnnotation.kt", """
                    package neton.websocket.annotations
                    import neton.websocket.InboundPolicy
                    annotation class WebSocket(val value: String = "", val subprotocols: Array<String> = [], val inboundPolicy: InboundPolicy = InboundPolicy.BACKPRESSURE)
                    annotation class ContinuousWebSocketAuthentication
                """.trimIndent()), fixture)
            inheritClassPath = true
            messageOutputStream = java.io.OutputStream.nullOutputStream()
            configureKsp {
                symbolProcessorProviders += ControllerProcessorProvider()
                if (late) {
                    processorOptions["neton.moduleId"] = "fixture"
                    processorOptions["neton.contractMetadata"] = "true"
                    symbolProcessorProviders += ModuleInitializerProcessorProvider()
                    symbolProcessorProviders += object : SymbolProcessorProvider {
                        override fun create(environment: SymbolProcessorEnvironment) = object : SymbolProcessor {
                            var round = 0
                            override fun process(resolver: Resolver): List<KSAnnotated> {
                                val (name, code) = when (++round) {
                                    1 -> "Late" to """@Controller("/late") class Late {
                                        @Get("/b") fun b(): LaterDto = LaterDto("b")
                                    }"""
                                    2 -> "LaterDto" to "@kotlinx.serialization.Serializable data class LaterDto(val text: String)"
                                    else -> return emptyList()
                                }
                                environment.codeGenerator.createNewFile(Dependencies.ALL_FILES, "fixture", name)
                                    .bufferedWriter().use { it.write("package fixture\nimport neton.core.annotations.*\n$code") }
                                return emptyList()
                            }
                        }
                    }
                }
                // 生成的源码引用 Native-only 的运行时类型，在 JVM 上编译不过；
                // 这里要验证的是 KSP 阶段的诊断，所以只跑处理器不跑后续编译
                withCompilation = false
            }
        }
        val result = compilation.compile()
        val generated = compilation.kspSourcesDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { it.readText() }
        return Compiled(result, generated)
    }

    @Test fun laterRoundsResolveBothControllersBeforeWritingOneInventory() {
        val compiled = compile("""@Get("/a") fun a(): LaterDto = LaterDto("a")""", late = true)
        assertFalse("NETON_CONTROLLER_UNRESOLVED" in compiled.result.messages, compiled.result.messages)
        for (path in listOf("/fixture/a", "/late/b")) {
            assertEquals(1, compiled.generatedSource.split("pattern = \"$path\"").size - 1, compiled.result.messages)
        }
        assertContains(compiled.generatedSource, "FixtureRouteInitializer.initialize(ctx)")
        assertContains(compiled.generatedSource, "registerContractRoutes")
        assertContains(compiled.generatedSource, "LaterDto.serializer()")
    }

    @Test fun methodTagsNeverInheritAnUnnamedClassDescription() {
        val compiled = compile("""
            @Get("/x")
            @neton.doc.annotations.ApiOperation("read", tags = [" Receipt ", "Receipt", " ", "Audit"])
            fun read() = "ok"
        """, late = true, classDocs = """@neton.doc.annotations.ApiTag(" ", "orphan description")""")
        assertContains(compiled.generatedSource, """listOf("Receipt", "Audit")""")
        assertFalse("orphan description" in compiled.generatedSource)
    }

    @Test fun unverifiedPropertyCodecDoesNotInheritTheLongSchema() {
        val compiled = compile("""
            object OtherCodec
            @kotlinx.serialization.Serializable
            data class Wrapped(@kotlinx.serialization.Serializable(with = OtherCodec::class) val value: Long)
            @Get("/wrapped") fun wrapped(): Wrapped = Wrapped(7L)
        """, late = true)
        assertContains(compiled.generatedSource, "unverified response serializer")
    }

    @Test fun mapKeysAndResponseOverridesAreCheckedBeforeExport() {
        val map = compile("""@Get("/x") fun x(): Map<Int, String> = emptyMap()""", late = true)
        assertContains(map.generatedSource, "unverified response serializer")
        val duplicate = compile("""
            @Get("/x")
            @neton.doc.annotations.ApiResponse(200, "first")
            @neton.doc.annotations.ApiResponse(200, "second")
            fun x() = "ok"
        """, late = true)
        assertContains(duplicate.result.messages, "NETON_DOC_DUPLICATE_RESPONSE")
        assertContains(duplicate.result.messages, "and @ApiResponse(200)")
    }

    @Test fun ambiguousBindingsAreRejectedAtTheirSource() {
        val result = compile("""
            @Get("/x") fun a(@QueryParam("ref") x: Long, @QueryParam("ref") y: Long) = x
            @Get("/y/{id}") fun b(@PathVariable("other") id: Long) = id
            @Get("/z/{id}") fun c(@QueryParam("id") key: Long) = key
        """, late = true).result
        for (reason in listOf("duplicate binding QUERY ref", "missing placeholder PATH other", "shadowed by path QUERY id"))
            assertContains(result.messages, "NETON_DOC_BINDING: $reason")
    }

    @Test fun duplicateIdsAndConflictingSecurityPointAtHandlers() {
        val result = compile("""
            @Get("/x") @neton.doc.annotations.ApiOperation("same") fun first() = "a"
            @Get("/y") @neton.doc.annotations.ApiOperation("same") fun second() = "b"
            @Get("/z") @neton.core.annotations.AllowAnonymous @neton.core.annotations.RequireAuth fun both() = "c"
        """, late = true).result
        assertContains(result.messages, "NETON_DOC_DUPLICATE_ID: same")
        assertContains(result.messages, "first (Fixture.kt:")
        assertContains(result.messages, "second (Fixture.kt:")
        assertContains(result.messages, "NETON_DOC_SECURITY")
    }

    @Test fun unresolvedControllerCannotPublishPartialRoutes() {
        val compiled = compile("""@Get("/missing") fun missing(): Missing = error("missing")""")
        assertContains(compiled.result.messages, "NETON_CONTROLLER_UNRESOLVED")
        assertFalse("GeneratedInitializer" in compiled.generatedSource)
    }

    private fun assertRejected(body: String, vararg expectedFragments: String) {
        val compiled = compile(body)
        assertEquals(
            KotlinCompilation.ExitCode.COMPILATION_ERROR,
            compiled.result.exitCode,
            "诊断必须让编译失败，否则等于没拦住：\n${compiled.result.messages}",
        )
        expectedFragments.forEach { assertContains(compiled.result.messages, it) }
    }

    private fun assertAccepted(body: String) {
        val messages = compile(body).result.messages
        assertFalse(
            messages.lineSequence().any { it.startsWith("e:") && it.contains("Neton @") },
            "不该报 Neton 诊断，实际输出：\n$messages",
        )
    }

    // ---- 绑定别名：args 里的键是别名，不是 Kotlin 参数名 ----

    @Test
    fun keyUsingParameterNameInsteadOfAliasIsRejected() = assertRejected(
        """
        @Get("/a/{id}")
        @Cacheable(name = "c", key = "{userId}")
        suspend fun a(@PathVariable("id") userId: Long): Reply = Reply("x")
        """,
        "{userId}",
        "use {id} instead of {userId}",
    )

    @Test
    fun keyUsingTheBindingAliasIsAccepted() = assertAccepted(
        """
        @Get("/a/{id}")
        @Cacheable(name = "c", key = "{id}")
        suspend fun a(@PathVariable("id") userId: Long): Reply = Reply("x")
        """,
    )

    @Test
    fun queryParamAliasIsHonoured() = assertAccepted(
        """
        @Get("/a")
        @Cacheable(name = "c", key = "{page}")
        suspend fun a(@QueryParam("page") pageNo: Int): Reply = Reply("x")
        """,
    )

    // ---- 取不到值的 key 来源 ----

    @Test
    fun bodyParameterInDefaultKeyIsRejected() = assertRejected(
        """
        @Post("/a")
        @Cacheable(name = "c")
        suspend fun a(payload: Payload): Reply = Reply(payload.q)
        """,
        "cannot take part in the default key",
        "payload",
    )

    @Test
    fun nestedPlaceholderIsRejected() = assertRejected(
        """
        @Get("/a/{id}")
        @Cacheable(name = "c", key = "{user.id}")
        suspend fun a(id: Long): Reply = Reply("x")
        """,
        "{user.id}",
        "Nested paths",
    )

    @Test
    fun pathParameterInDefaultKeyIsAccepted() = assertAccepted(
        """
        @Get("/a/{id}")
        @Cacheable(name = "c")
        suspend fun a(id: Long): Reply = Reply("x")
        """,
    )

    // ---- 织入点：只有路由方法才会生成 handler ----

    @Test
    fun cacheOnNonRouteMethodInsideControllerIsRejected() = assertRejected(
        """
        @Get("/a")
        @Cacheable(name = "c", key = "fixed")
        suspend fun a(): Reply = Reply("a")

        @Cacheable(name = "c", key = "helper")
        suspend fun helper(): Reply = Reply("h")
        """,
        "helper",
        "no HTTP method annotation",
    )

    @Test
    fun lockOnNonRouteMethodIsRejected() = assertRejected(
        """
        @Get("/a")
        suspend fun a(): Reply = Reply("a")

        @Lock(key = "helper")
        suspend fun helper(): Reply = Reply("h")
        """,
        "Neton @Lock",
        "helper",
    )

    // ---- 返回类型 ----

    @Test
    fun cacheableOnUnitReturnIsRejected() = assertRejected(
        """
        @Get("/a/{id}")
        @Cacheable(name = "c", key = "{id}")
        suspend fun a(id: Long) {}
        """,
        "cannot be",
        "cached",
    )

    @Test
    fun cacheEvictOnUnitReturnIsAccepted() = assertAccepted(
        """
        @Get("/a/{id}")
        @CacheEvict(name = "c", key = "{id}")
        suspend fun a(id: Long) {}
        """,
    )

    @Test
    fun cacheEvictAllEntriesNeedsNoKey() = assertAccepted(
        """
        @Post("/a")
        @CacheEvict(name = "c", allEntries = true)
        suspend fun a(payload: Payload) {}
        """,
    )

    // ---- @Lock 的 key 走同一套校验 ----

    @Test
    fun lockKeyWithUnknownPlaceholderIsRejected() = assertRejected(
        """
        @Get("/a/{id}")
        @Lock(key = "order:{orderId}")
        suspend fun a(id: Long): Reply = Reply("x")
        """,
        "Neton @Lock",
        "{orderId}",
    )

    @Test
    fun lockKeyWithPathPlaceholderIsAccepted() = assertAccepted(
        """
        @Get("/a/{id}")
        @Lock(key = "order:{id}")
        suspend fun a(id: Long): Reply = Reply("x")
        """,
    )

    @Test
    fun lockKeyUsesParameterNameForDefaultPathVariableAlias() = assertAccepted(
        """
        @Get("/a/{id}")
        @Lock(key = "order:{id}")
        suspend fun a(@PathVariable id: Long): Reply = Reply("x")
        """,
    )

    // ---- 生成的代码本身 ----

    @Test
    fun generatedHandlerHashesTheBindingNameNotTheParameterName() {
        val compiled = compile(
            """
            @Get("/a/{id}")
            @Cacheable(name = "c")
            suspend fun a(@PathVariable("id") userId: Long): Reply = Reply("x")
            """,
        )
        assertTrue(compiled.generatedSource.isNotBlank(), "应当生成路由初始化器")
        assertContains(compiled.generatedSource, """stableHash(args, listOf("id"))""")
        assertFalse(
            compiled.generatedSource.contains(""""userId""""),
            "hash 不能用 Kotlin 参数名：\n${compiled.generatedSource}",
        )
    }

    @Test
    fun generatedHandlerResolvesLockKeyFromArgs() {
        val compiled = compile(
            """
            @Get("/a/{id}")
            @Lock(key = "order:{id}")
            suspend fun a(id: Long): Reply = Reply("x")
            """,
        )
        assertContains(compiled.generatedSource, """args.first("id")""")
        assertContains(compiled.generatedSource, "lockManager.withLock")
    }

    // ---- 非模块应用的注册方式：显式，而不是靠链接期同名覆盖 ----

    /**
     * 生成物必须是 ModuleInitializer，让应用能 `modules(GeneratedInitializer)` 显式传入。
     * 之前靠应用里的同名对象覆盖 neton-core 内的 stub——用发布出去的 klib 时不成立，
     * 所有 @Controller 路由静默 404（neton-start 首次对接 Central 产物时发现）。
     */
    @Test
    fun generatedInitializerIsAnExplicitModuleInitializer() {
        val compiled = compile(
            """
            @Get("/a")
            suspend fun a(): Reply = Reply("a")
            """,
        )
        assertContains(compiled.generatedSource, "object GeneratedInitializer : neton.core.module.ModuleInitializer")
        assertContains(compiled.generatedSource, "override val moduleId: String = \"application\"")
        assertContains(compiled.generatedSource, "override fun initialize(ctx: neton.core.component.NetonContext)")
        assertFalse(compiled.generatedSource.contains("NetonContext?)"), "非模块模式不该再有可空 ctx 的旧签名")
    }
}
