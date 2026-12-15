package neton.core.annotations

/** Application-scoped, constructor-injected Net protocol handler. Pass sessions per call. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class Handler
