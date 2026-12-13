package sample

import neton.core.annotations.*
import neton.core.messaging.*
import neton.core.service.ServiceContext

@Controller("/status")
class StatusController(private val logic: StatusLogic) {
    @Get
    suspend fun read(): String = logic.read()
}

/** Accessed sequentially by one connection. No socket or pooled buffer crosses dispatchers. */
class DemoSession(
    override val service: ServiceContext,
    override val id: String,
) : SessionContext<String> {
    override var user: String? = null
        private set

    fun login() { user = "guest" }
}

// Fixture handshake only. Replace with the application's credential verifier.
object Authenticate : MessageInterceptor<DemoSession, String, String> {
    override suspend fun intercept(
        context: DemoSession, message: String, next: suspend (DemoSession, String) -> String,
    ): String = when {
        message == "HELLO" -> {
            context.login()
            "OK"
        }
        context.user == null -> "LOGIN_REQUIRED"
        else -> next(context, message)
    }
}

@Dispatcher
class DemoDispatcher(private val handler: StatusHandler) : MessageDispatcher<DemoSession, String, String> {
    override suspend fun dispatch(context: DemoSession, message: String): String =
        when {
            message == "GET" -> handler.read(context)
            message.startsWith("SET ") -> handler.update(context, message.removePrefix("SET "))
            else -> "UNKNOWN"
        }
}

class EmptyStatus : IllegalArgumentException("A status is required")

@Handler
class StatusHandler(private val logic: StatusLogic) {
    suspend fun read(session: DemoSession): String {
        checkNotNull(session.user)
        return logic.read()
    }

    suspend fun update(session: DemoSession, value: String): String {
        checkNotNull(session.user)
        if (value.isEmpty()) throw EmptyStatus()
        logic.update(value)
        return "OK"
    }
}
