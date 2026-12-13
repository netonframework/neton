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
            message == "GET" || message.startsWith("SET ") -> handler.handle(context, message)
            else -> "UNKNOWN"
        }
}

@Handler
class StatusHandler(private val logic: StatusLogic) : MessageHandler<DemoSession, String, String> {
    override suspend fun handle(context: DemoSession, message: String): String {
        checkNotNull(context.user)
        if (message == "GET") return logic.read()
        val value = message.removePrefix("SET ")
        if (value.isEmpty()) return "EMPTY"
        logic.update(value)
        return "OK"
    }
}
