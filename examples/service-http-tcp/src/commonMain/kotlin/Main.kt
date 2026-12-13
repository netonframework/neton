package sample

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import neton.application.Neton
import neton.core.annotations.*
import neton.core.messaging.*
import neton.core.service.ServiceContext
import neton.http.http
import neton.routing.routing

fun main(args: Array<String>) = Neton.run(args) {
    http { port = 18080 }
    routing { }
}

/** Single-entry cache shared across both transports. */
@Logic
class StatusLogic {
    private val lock = Mutex()
    private var cached = "empty"

    suspend fun read(): String = lock.withLock { cached }
    suspend fun update(value: String) = lock.withLock { cached = value }
}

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
