package sample

import neton.application.Neton
import neton.core.annotations.*
import neton.core.command.NetonCommand

fun main(args: Array<String>) = Neton.run(args)

@Logic
class GreetingLogic {
    fun greet(name: String) = "Hello, $name"
}

@Command("demo:greet", "Print a greeting")
class Greet(private val logic: GreetingLogic) : NetonCommand {
    @Argument("Who to greet")
    lateinit var name: String

    @Option("--times", "Number of greetings (1 to 10)")
    var times = 1

    @Option("--loud", "Use uppercase")
    var loud = false

    override suspend fun execute(): Int {
        if (times !in 1..10) return 3
        val message = logic.greet(name)
        repeat(times) { println(if (loud) message.uppercase() else message) }
        return 0
    }
}
