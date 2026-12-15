package neton.durable

import kotlinx.serialization.builtins.serializer
import kotlin.test.*

class EventHandlersTest {
    private val handlers = EventHandlers(OutboxScope("orders", "local", "payment"), "history")
    private val first = EventType(String::class, "payment", 1, String.serializer())
    private val second = EventType(Long::class, "payment", 2, Long.serializer())

    @Test fun subscriptionIsAtomicAndOwnedByOneComponent() {
        assertFailsWith<IllegalStateException> {
            handlers.register("audit") {
                on(first) { _, _ -> }
                on(first) { _, _ -> }
            }
        }
        handlers.register("audit") {
            on(first) { _, _ -> }
            on(second) { _, _ -> }
        }
        assertFailsWith<IllegalStateException> {
            handlers.register("audit") { on(second) { _, _ -> } }
        }
        handlers.register("copy") { on(first) { _, _ -> } }
    }

    @Test fun modulesMustAgreeOnWireType() {
        handlers.register("audit") { on(first) { _, _ -> } }
        val conflict = EventType(Long::class, "payment", 1, Long.serializer())
        assertFailsWith<IllegalStateException> {
            handlers.register("copy") { on(conflict) { _, _ -> } }
        }
        handlers.register("copy") { on(first) { _, _ -> } }
    }
}
