package neton.core.annotations

/** A long-running application entry. KSP generates a factory, never a singleton instance. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class Service(
    val name: String = "",
    val dependsOn: Array<String> = [],
    val required: Boolean = true,
)
