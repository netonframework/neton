package neton.core.annotations

/** Application-scoped, constructor-injected message handler. Pass sessions per call. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class Handler

/** Application-scoped dispatcher. Routing is defined by the application. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class Dispatcher
