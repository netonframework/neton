@file:OptIn(neton.core.annotations.InternalNetonApi::class)

package neton.doc

import kotlinx.serialization.json.*
import neton.core.Neton
import neton.core.component.NetonComponent
import neton.core.component.NetonContext
import neton.core.config.*
import neton.core.http.*
import neton.core.http.adapter.HttpAdapter
import neton.core.interfaces.*
import neton.core.module.ModuleInitializer
import neton.http.adapter.*

class DocPath(var path: String)

class DocConfig {
    var title = ""
    var version = ""
    var description = ""
    internal val json = DocPath("/openapi.json")
    internal val ui = DocPath("/docs")
    fun openApi(block: DocPath.() -> Unit) = json.apply(block)
    fun scalar(block: DocPath.() -> Unit) = ui.apply(block)

    internal fun paths(): Set<String> {
        val paths = setOf(json.path, ui.path, ui.path + "/scalar.js")
        require(paths.size == 3 && paths.all { it.matches(Regex("(/[A-Za-z0-9_-]+)+(\\.[A-Za-z0-9_-]+)?")) }) {
            "NETON_DOC_PATH_CONFLICT"
        }
        return paths
    }
}

fun Neton.LaunchBuilder.doc(block: DocConfig.() -> Unit = {}) {
    install(DocComponent, block)
}

/** The coverage ledger is for CI and must never be published as part of the public document. */
class DocExport internal constructor(val document: JsonObject, val coverage: JsonArray)

fun exportDoc(
    modules: List<ModuleInitializer>,
    block: DocConfig.() -> Unit,
): DocExport = exportDoc(modules, OpenApiProfile(ConfiguredRouteGroups(emptySet()), RouteGroupMounts(emptyMap()),
    RouteGroupSecurityConfigs(emptyMap()), false), block)

@neton.core.annotations.InternalNetonApi
fun exportDoc(
    modules: List<ModuleInitializer>,
    profile: OpenApiProfile,
    block: DocConfig.() -> Unit,
): DocExport = render(DocConfig().apply(block), contractRoutes(modules), profile)

private fun render(config: DocConfig, routes: List<RouteDefinition>, profile: OpenApiProfile): DocExport {
    require(config.title.isNotBlank() && config.version.isNotBlank()) { "NETON_DOC_INFO: set title and version" }
    val ledger = mutableListOf<JsonObject>()
    val base = assembleOpenApiRoutes(config.title, config.version, routes, profile, config.paths()) { endpoint, reason ->
        ledger += buildJsonObject {
            put("method", endpoint.method.name)
            put("path", endpoint.pattern)
            if (reason != null) put("excluded", reason)
        }
    }
    val info = base.getValue("info").jsonObject
    val document = if (config.description.isBlank()) base else JsonObject(base + ("info" to
        JsonObject(info + ("description" to JsonPrimitive(config.description)))))
    validateText(document)
    return DocExport(document, JsonArray(ledger))
}

// Keep the public description surface plain text. Reject embedded HTML and Markdown links.
private val unsafe = Regex("""<[/!a-zA-Z]|\]\s*[(\[]|javascript:|data:text/html""", RegexOption.IGNORE_CASE)

private fun validateText(node: JsonElement) {
    when (node) {
        is JsonObject -> node.forEach { (key, value) ->
            if (key in setOf("title", "description", "summary", "example") && value is JsonPrimitive) {
                require(!unsafe.containsMatchIn(value.content)) { "NETON_DOC_UNSAFE_TEXT: $key" }
            }
            validateText(value)
        }
        is JsonArray -> node.forEach(::validateText)
        else -> Unit
    }
}

private object DocComponent : NetonComponent<DocConfig> {
    override fun defaultConfig() = DocConfig()

    override suspend fun init(ctx: NetonContext, config: DocConfig) {
        check(ctx.bindIfAbsent(DocConfig::class, config)) { "NETON_DOC_DUPLICATE" }
    }

    override suspend fun start(ctx: NetonContext) {
        // resolveEnvironment defaults to dev. Online publication requires an explicit selection.
        val env = ConfigOverrides.cliToOverrides(ctx.args)["env"] as? String
            ?: getEnv("NETON_ENV") ?: getEnv("ENV") ?: getEnv("NODE_ENV")
        if (env?.trim() !in setOf("dev", "development")) return
        check(ctx.getOrNull<HttpAdapter>() != null) { "NETON_DOC_HTTP: install http()" }
        val engine = ctx.get<RequestEngine>()
        val config = ctx.get<DocConfig>()
        val app = ConfigLoader.loadApplicationConfig(environment = env?.trim(), args = ctx.args)
            ?.get("application") as? Map<*, *>
        if (config.title.isBlank()) config.title = app?.get("name") as? String ?: ""
        if (config.version.isBlank()) config.version = app?.get("version") as? String ?: ""
        val security = ctx.getOrNull<RouteGroupSecurityConfigs>() ?: RouteGroupSecurityConfigs(emptyMap())
        val profile = OpenApiProfile(ctx.getOrNull() ?: ConfiguredRouteGroups(emptySet()),
            ctx.getOrNull() ?: RouteGroupMounts(emptyMap()), security,
            ctx.getOrNull<SecurityConfiguration>()?.isEnabled == true || security.configs.isNotEmpty())
        val document = render(config, engine.getRoutes(), profile).document.toString()
        val json = config.json.path
        val ui = config.ui.path
        val script = "$ui/scalar.js"
        val js = lazy { checkNotNull(readConfigFile("doc-assets/scalar.js")) { "NETON_DOC_SCALAR_MISSING" } }
        engine.serve(json, "application/json") { document }
        engine.serve(ui, "text/html") {
            """<!doctype html><meta charset="utf-8"><title>API</title><div id="app" data-url="$json"></div><script src="$script"></script>"""
        }
        engine.serve(script, "application/javascript") { js.value }
    }
}

private fun RequestEngine.serve(path: String, type: String, body: () -> String) {
    registerRoute(RouteDefinition(path, HttpMethod.GET, object : RouteHandler {
        override suspend fun invoke(context: HttpContext, args: HandlerArgs) {
            context.response.header("X-Content-Type-Options", "nosniff")
            context.response.header("Cache-Control", "no-store")
            context.response.header("Content-Security-Policy",
                "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; connect-src 'self'; img-src data:; frame-ancestors 'none'")
            context.response.text(body(), "$type; charset=utf-8")
        }
    }))
}
