package neton.ksp

import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.symbol.*

/** Emit one atomic subscription per component. Never derive the target from a source name. */
internal fun eventRegistration(
    owner: KSClassDeclaration, subscription: String, subscriptions: MutableSet<String>, logger: KSPLogger,
): String? {
    if (owner.classKind != ClassKind.CLASS || owner.typeParameters.isNotEmpty() ||
        owner.modifiers.any { it in setOf(Modifier.ABSTRACT, Modifier.PRIVATE, Modifier.INNER) } ||
        listOf("Handler", "Logic", "Service", "Controller").any { owner.mark(it) != null }) {
        logger.error("@EventHandler requires a standalone concrete class without another component role", owner)
        return null
    }
    if (!contractName.matches(subscription) || !subscriptions.add(subscription)) {
        logger.error("Invalid or duplicate event subscription: $subscription", owner)
        return null
    }
    val routes = mutableMapOf<Pair<String, Int>, String>()
    for (fn in owner.declarations.filterIsInstance<KSFunctionDeclaration>()) {
        if (fn.simpleName.asString() == "<init>" || fn.origin == Origin.SYNTHETIC ||
            Modifier.PRIVATE in fn.modifiers || Modifier.PROTECTED in fn.modifiers) continue
        val tx = fn.parameters.firstOrNull()?.type?.resolve()
        val event = fn.parameters.lastOrNull()?.type?.resolve()
        val result = fn.returnType?.resolve()
        val mark = event?.declaration?.mark("Event")
        if (fn.parameters.size != 2 || Modifier.SUSPEND !in fn.modifiers ||
            fn.typeParameters.isNotEmpty() || fn.extensionReceiver != null ||
            tx?.declaration?.qualifiedName?.asString() != "neton.database.api.DbContext" || tx.isMarkedNullable ||
            event == null || event.isMarkedNullable || mark == null ||
            result?.declaration?.qualifiedName?.asString() != "kotlin.Unit" || result.isMarkedNullable) {
            logger.error("Expected @EventHandler suspend fun (DbContext, @Event DTO): Unit", fn)
            continue
        }
        val wire = mark.arg("name") to mark.arg("version").toInt()
        if (wire in routes) {
            logger.error("Duplicate event route in $subscription: ${wire.first} v${wire.second}", fn)
            continue
        }
        val token = event.declaration.qualifiedName!!.asString() + "Event"
        routes[wire] = "on($token, instance::`${fn.simpleName.asString()}`)"
    }
    if (routes.isEmpty()) {
        logger.error("@EventHandler requires at least one event method", owner)
        return null
    }
    val type = owner.qualifiedName!!.asString()
    return buildString {
        appendLine("ctx.get(neton.durable.EventHandlers::class).register(\"$subscription\") {")
        appendLine("            val instance = ctx.get($type::class)")
        routes.values.forEach { appendLine("            $it") }
        append("        }")
    }
}
