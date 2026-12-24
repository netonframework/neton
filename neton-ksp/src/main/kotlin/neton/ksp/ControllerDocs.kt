package neton.ksp

import com.google.devtools.ksp.symbol.*

private fun KSAnnotated.named(name: String) = annotations.filter {
    it.annotationType.resolve().declaration.qualifiedName?.asString() == name
}
private fun KSAnnotated.api(name: String) = named("neton.doc.annotations.$name")
private fun KSAnnotation?.docArg(key: String) = this?.arguments?.firstOrNull { it.name?.asString() == key }?.value
private fun KSAnnotation?.text(key: String = "value") = (docArg(key) as? String).orEmpty().trim()

internal fun KSFunctionDeclaration.explicitOperationId() = api("ApiOperation").firstOrNull().text("id")

internal class ControllerDocs(private val function: KSFunctionDeclaration, private val includeKDoc: Boolean) {
    private val fields = linkedMapOf<String, String>()
    private val parameters = mutableListOf<String>()
    private val prefix = "neton.core.http"

    private fun KSDeclaration.comment() = if (includeKDoc) docString.orEmpty().trimIndent().trim() else ""
    private fun KSDeclaration.mainText() = comment().lines().takeWhile { !it.trimStart().startsWith("@") }
        .joinToString("\n").trim()
    private fun KSDeclaration.fieldText(name: String) = comment().lines().map { it.trim().split(Regex("\\s+"), limit = 3) }
        .firstOrNull { it.size == 3 && it[0] in listOf("@param", "@property") && it[1] == name }?.last().orEmpty()

    private fun field(nodes: List<KSAnnotated>, fallback: String): String? {
        val annotations = nodes.flatMap { node -> node.api("ApiField").map { node to it }.toList() }
        val values = annotations.map { (_, it) -> it.text() to it.text("example") }.distinct()
        require(values.size <= 1) {
            val sources = annotations.joinToString(" and ") { (owner, annotation) ->
                val source = (listOf(annotation, annotation.annotationType) + annotation.arguments)
                    .firstOrNull { it.location is FileLocation } ?: owner
                val site = if (owner is KSValueParameter) "param" else "property"
                sourceOrigin(source, "@$site:ApiField")
            }
            "NETON_DOC_FIELD_CONFLICT: $sources"
        }
        val value = values.firstOrNull()
        if (value == null && fallback.isEmpty()) return null
        return "$prefix.WireFieldInfo(${kotlinString(value?.first.orEmpty().ifBlank { fallback })}, " +
            "${kotlinString(value?.second.orEmpty())})"
    }

    fun parameter(param: KSValueParameter, type: KSType, literal: String?) {
        val info = field(listOf(param), function.fieldText(param.name!!.asString()))
            ?: "$prefix.WireFieldInfo(\"\", \"\")"
        val element = type.arguments.singleOrNull()?.type?.resolve()?.declaration?.qualifiedName?.asString()
        parameters += "$prefix.WireParameterInfo($info, ${element?.let(::kotlinString)}, ${literal?.let { "($it).toString()" }})"
    }

    private fun model(type: KSType, path: String, seen: List<String> = emptyList()) {
        val cls = type.declaration as? KSClassDeclaration ?: return
        val name = cls.qualifiedName?.asString() ?: return
        val container = name == "kotlin.collections.List" || name == "kotlin.collections.Map"
        if (seen.size >= 24 || (name in seen && !container)) return
        if (container) {
            type.arguments.lastOrNull()?.type?.resolve()?.let { model(it, "$path/*", seen + name) }
            return
        }
        if (cls.containingFile == null) return
        val text = cls.api("ApiModel").firstOrNull().text().ifBlank { cls.mainText() }
        if (text.isNotEmpty() && path !in fields) fields[path] = "$prefix.WireFieldInfo(${kotlinString(text)}, \"\")"
        if (cls.classKind == ClassKind.ENUM_CLASS) {
            for (entry in cls.declarations.filterIsInstance<KSClassDeclaration>()) {
                if (entry.classKind != ClassKind.ENUM_ENTRY) continue
                val key = entry.named("kotlinx.serialization.SerialName").firstOrNull().text().ifEmpty { entry.simpleName.asString() }
                field(listOf(entry), entry.mainText())?.let { fields["$path/@$key"] = it }
            }
            return
        }
        val props = cls.getAllProperties().associateBy { it.simpleName.asString() }
        for (param in cls.primaryConstructor?.parameters.orEmpty()) {
            val key = param.name?.asString() ?: continue
            val prop = props[key] ?: continue
            if (prop.named("kotlinx.serialization.Transient").any()) continue
            val alias = prop.named("kotlinx.serialization.SerialName").firstOrNull().text().ifEmpty { key }
            val child = "$path/" + alias.replace("~", "~0").replace("/", "~1")
            val item = field(listOf(param, prop), cls.fieldText(key).ifBlank { prop.mainText() })
            if (item != null) fields[child] = item
            val member = if (cls.typeParameters.isEmpty()) prop.type.resolve() else prop.asMemberOf(type.makeNotNullable())
            model(member, child, seen + name)
        }
    }

    fun generate(input: KSType?, result: KSType?): String {
        val owner = function.parentDeclaration!!
        val tag = owner.api("ApiTag").firstOrNull()
        val op = function.api("ApiOperation").firstOrNull()
        val hidden = owner.api("ApiHidden").firstOrNull() ?: function.api("ApiHidden").firstOrNull()
        val paragraphs = function.mainText().split(Regex("\\n\\s*\\n"), limit = 2)
        val summary = op.text("summary").ifBlank { paragraphs.first() }
        val description = op.text("description").ifBlank { paragraphs.getOrNull(1).orEmpty() }
        val tags = (listOf(tag.text()) + (op.docArg("tags") as? List<*>)?.filterIsInstance<String>().orEmpty())
            .map { it.trim() }.filter(String::isNotBlank).distinct().joinToString(transform = ::kotlinString)
        val declared = mutableMapOf<Int, String>()
        val responses = function.api("ApiResponse").joinToString { annotation ->
            val status = annotation.docArg("status") as Int
            val source = (listOf(annotation, annotation.annotationType) + annotation.arguments)
                .firstOrNull { it.location is FileLocation } ?: function
            val origin = sourceOrigin(source, "@ApiResponse($status)")
            val previous = declared.put(status, origin)
            require(previous == null) { "NETON_DOC_DUPLICATE_RESPONSE: $previous and $origin" }
            val body = (annotation.docArg("body") as? KSType)?.declaration?.qualifiedName?.asString()
                ?.takeUnless { it == "kotlin.Unit" }
            require(body == null || body == result?.declaration?.qualifiedName?.asString()) {
                "NETON_DOC_RESPONSE_TYPE: ${function.qualifiedName} $body"
            }
            require(annotation.text("description").isNotBlank() && (status == 200 || status == 400 && body == null)) {
                "NETON_DOC_UNVERIFIED_RESPONSE: $origin"
            }
            "$prefix.WireResponseInfo($status, ${kotlinString(annotation.text("description"))}, ${body?.let(::kotlinString)})"
        }
        input?.let {
            model(it, "request")
            val body = function.parameters.first { p -> p.type.resolve() == it }
            field(listOf(body), function.fieldText(body.name!!.asString()))?.let { fields["request"] = it }
        }
        result?.let { model(it, "response") }
        val entries = fields.entries.joinToString { "${kotlinString(it.key)} to ${it.value}" }
        val reason = hidden?.let { kotlinString(it.text("reason").ifBlank { "@ApiHidden" }) }
        val deprecated = function.named("kotlin.Deprecated").any() || owner.named("kotlin.Deprecated").any()
        return """override fun documentation() = $prefix.ControllerDocumentation(
            ${kotlinString(function.explicitOperationId())}, ${kotlinString(summary)}, ${kotlinString(description)},
            listOf($tags), ${kotlinString(if (tag.text().isBlank()) "" else tag.text("description"))}, $reason, $deprecated,
            listOf(${parameters.joinToString()}), mapOf($entries), listOf($responses))"""
    }
}
