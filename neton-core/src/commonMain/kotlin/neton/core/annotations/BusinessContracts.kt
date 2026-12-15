package neton.core.annotations

/** Module file stem shared by the local loader and external configuration. */
@Target(AnnotationTarget.CLASS)
annotation class Config(val module: String)

/** Stable wire identity, independent of Kotlin class and method names. */
@Target(AnnotationTarget.CLASS)
annotation class Event(val name: String, val version: Int)

/** One stable Durable target. Each public suspend (DbContext, Event) method handles one wire contract. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class EventHandler(val subscription: String)
