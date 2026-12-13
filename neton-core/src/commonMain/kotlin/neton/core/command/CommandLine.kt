package neton.core.command

import com.github.ajalt.clikt.core.*
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.nullableFlag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.*
import kotlinx.coroutines.CancellationException
import neton.core.NETON_VERSION
import neton.core.Neton
import neton.core.config.ConfigOverrideException

/** Embedded entry. Never calls exitProcess, including on help, cancellation and usage errors. */
class CommandLine(
    private val commands: List<CommandSpec>,
    private val bindings: List<CommandBinding> = emptyList(),
    private val diagnostic: (String) -> Unit = { println(it) },
) {
    /** Null delegates to the normal serving path. The generated Native main owns process exit. */
    fun dispatch(args: Array<String>, hasServer: Boolean, block: Neton.LaunchBuilder.() -> Unit): Int? {
        val prefix = args.takeWhile { isConfig(it) }
        val rest = args.drop(prefix.size)
        if (rest.isEmpty() && hasServer) return null
        if (rest.firstOrNull() == "serve") {
            if (hasServer && prefix.isEmpty() && rest.drop(1).all { isConfig(it) }) return null
            return usage("Expected serve followed by configuration overrides in a server application.")
        }
        val cli = when {
            rest.isEmpty() -> emptyList()
            rest.first() in listOf("--version", "-V", "list", "--help", "-h", "help") -> rest
            else -> listOf(rest.first()) + prefix + rest.drop(1)
        }
        return kotlinx.coroutines.runBlocking { execute(cli.toTypedArray(), block) }
    }

    suspend fun execute(args: Array<String>, block: Neton.LaunchBuilder.() -> Unit = {}): Int {
        val name = args.firstOrNull() ?: "list"
        if ((name in listOf("list", "--help", "-h", "--version", "-V") && args.size > 1) ||
            (name == "help" && args.size > 2)) return usage("Unexpected arguments.")
        if (name == "--version" || name == "-V") {
            println("Neton $NETON_VERSION")
            return 0
        }
        if (name in listOf("list", "--help", "-h", "help") && (name != "help" || args.size == 1)) {
            println("Usage: <command> [arguments] [options]   (--help for details)")
            commands.sortedBy { it.name }.forEach { println("  ${it.name}  ${it.description}") }
            return 0
        }
        val target = if (name == "help") args[1] else name
        val spec = commands.singleOrNull { it.name == target }
            ?: return usage("Unknown command. Run list for available commands.")
        val parser = CliParser(spec)
        val overrides = mutableListOf<String>()
        try {
            parser.parse(if (name == "help") listOf("--help") else parser.split(args.drop(1), overrides))
        } catch (help: PrintHelpMessage) {
            println(parser.getFormattedHelp(help))
            return 0
        } catch (_: CliktError) {
            return usage("Invalid arguments for ${spec.name}. Run ${spec.name} --help.")
        }
        return try {
            val call = CommandCall(spec, bindings, parser.values, diagnostic)
            Neton.LaunchBuilder().runCommand(overrides.toTypedArray(), call, block)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (busy: Neton.RuntimeActive) {
            diagnostic(busy.message.orEmpty())
            1
        } catch (_: ConfigOverrideException) {
            usage("Unknown configuration override.")
        } catch (failure: Exception) {
            diagnostic("Command ${spec.name} failed (${failure::class.simpleName})")
            1
        }
    }

    private fun usage(message: String): Int {
        diagnostic(message)
        return 2
    }
}

private fun isConfig(token: String): Boolean =
    token.startsWith("--") && '=' in token && ('.' in token.substringBefore('=') || token.startsWith("--env="))

private class CliParser(private val spec: CommandSpec) : CoreCliktCommand(spec.name) {
    private val read = linkedMapOf<String, () -> Any?>()
    val values = mutableMapOf<String, Any>()
    override fun help(context: Context) = spec.description

    init {
        for (p in spec.parameters) {
            if (p.name.startsWith("--")) {
                val raw = option(p.name, help = p.help)
                val typed = when (p.type) {
                    Int::class -> raw.int()
                    Long::class -> raw.long()
                    Double::class -> raw.double()
                    Boolean::class -> raw.nullableFlag()
                    else -> raw
                }
                registerOption(typed)
                read[p.name] = { typed.value }
            } else {
                val raw = argument(p.name, help = p.help)
                val typed = when (p.type) {
                    Int::class -> raw.int()
                    Long::class -> raw.long()
                    Double::class -> raw.double()
                    Boolean::class -> raw.boolean()
                    else -> raw
                }
                registerArgument(typed)
                read[p.name] = { typed.value }
            }
        }
    }

    override fun run() {
        read.forEach { (name, value) -> value()?.let { values[name] = it } }
    }

    // Keep values attached to their owner. Clikt receives positionals after -- so negative
    // numbers stay positional even when command options follow them.
    fun split(tokens: List<String>, overrides: MutableList<String>): List<String> {
        val options = mutableListOf<String>()
        val arguments = mutableListOf<String>()
        val iterator = tokens.iterator()
        while (iterator.hasNext()) {
            val token = iterator.next()
            val key = token.substringBefore('=')
            val p = spec.parameters.find { it.name == key && key.startsWith("--") }
            when {
                token == "--" -> {
                    arguments.addAll(iterator.asSequence())
                    break
                }
                p != null && p.type != Boolean::class && '=' !in token -> {
                    if (!iterator.hasNext()) throw UsageError("Missing option value")
                    options += "$key=${iterator.next()}"
                }
                isConfig(token) -> overrides += token
                token.startsWith('-') && token != "-" && token.toDoubleOrNull() == null -> options += token
                else -> arguments += token
            }
        }
        return options + "--" + arguments
    }
}
