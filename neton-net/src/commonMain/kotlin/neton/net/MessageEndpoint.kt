package neton.net

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import neton.core.messaging.MessageDispatcher
import neton.io.bytes.Buffer
import neton.io.codec.Decoder
import neton.io.codec.Encoder
import neton.io.core.IoStream

/** Decode one complete input and encode one output. A partial input must remain untouched. */
interface Codec<out I : Any, in O : Any> : Decoder<I>, Encoder<O>

/** Adapt existing IO codecs without changing their protocol or copying frames. */
fun <I : Any, O : Any> Codec(decoder: Decoder<I>, encoder: Encoder<O>): Codec<I, O> =
    object : Codec<I, O>, Decoder<I> by decoder, Encoder<O> by encoder {}

private const val DEFAULT_FRAME_BYTES = 1 shl 20

/**
 * One per service generation. Pass a factory for connection-local codecs, or a stateless codec
 * instance. R is the dispatch decision, which need not be an outbound frame for push protocols.
 * The caller owns the transport, admission, cancellation, deadlines and stream closure.
 */
@MustUseReturnValues
class MessageEndpoint<C, I : Any, O : Any, R>(
    private val codecFactory: () -> Codec<I, O>,
    dispatcher: MessageDispatcher<C, I, R>,
    private val maxFrameBytes: Int = DEFAULT_FRAME_BYTES,
) : MessageDispatcher<C, I, R> by dispatcher {
    constructor(
        codec: Codec<I, O>,
        dispatcher: MessageDispatcher<C, I, R>,
        maxFrameBytes: Int = DEFAULT_FRAME_BYTES,
    ) : this({ codec }, dispatcher, maxFrameBytes)

    init { require(maxFrameBytes > 0) }

    fun open(stream: IoStream): MessageConnection<I, O> =
        MessageConnection(stream, codecFactory(), maxFrameBytes)
}

/** Sequential request/reply on the caller's transport dispatcher. EOF completes normally. */
suspend fun <C, I : Any, O : Any> MessageEndpoint<C, I, O, O>.serve(stream: IoStream, context: C) {
    val connection = open(stream)
    while (true) {
        val request = connection.receive() ?: return
        connection.send(dispatch(context, request))
    }
}

/**
 * One reader on the transport owner. Concurrent sends on that owner serialize encoding and writing.
 * The codec should reject invalid declared lengths before allocating. After failure discard this
 * connection; the owner closes the stream. No job or thread is created here.
 */
class MessageConnection<I : Any, O : Any>(
    private val stream: IoStream,
    private val codec: Codec<I, O>,
    private val maxFrameBytes: Int = DEFAULT_FRAME_BYTES,
) {
    init { require(maxFrameBytes > 0) }

    private val input = Buffer()
    private val output = Buffer()
    private val writes = Mutex()
    private var writable = true

    /** Wait only for the first byte so idle time can have a separate budget. */
    suspend fun awaitInput(): Boolean {
        if (input.readableBytes > 0) return true
        input.clear()
        return stream.read(input) >= 0
    }

    suspend fun receive(): I? {
        if (!awaitInput()) return null
        while (true) {
            val before = input.readableBytes
            val message = codec.decode(input)
            val consumed = before - input.readableBytes
            if (message != null) {
                require(consumed in 1..maxFrameBytes) { "Invalid decoded frame length" }
                return message
            }
            check(consumed == 0) { "Decoder consumed incomplete input" }
            require(before < maxFrameBytes) { "Incomplete frame at byte limit" }
            input.discardReadBytes()
            require(stream.read(input) > 0) { "Truncated frame at EOF" }
        }
    }

    suspend fun send(message: O) {
        writes.withLock {
            check(writable) { "Previous frame write failed" }
            writable = false
            output.clear()
            codec.encode(message, output)
            val size = output.readableBytes
            require(size in 1..maxFrameBytes) { "Invalid encoded frame length" }
            check(stream.write(output) == size) { "Incomplete frame write" }
            stream.flush()
            writable = true
        }
    }
}
