package neton.net

import neton.core.messaging.MessageDispatcher
import neton.io.codec.Decoder
import neton.io.codec.Encoder

/** Adapt an existing bidirectional IO codec once when composing a service. */
fun <I : Any, O : Any, T> Codec(codec: T): Codec<I, O> where T : Decoder<I>, T : Encoder<O> =
    Codec(codec, codec)

/** A typed dispatcher can be a trailing lambda, a named class or a shared MessagePipeline. */
fun <C, I : Any, O : Any, R> Codec<I, O>.endpoint(
    maxFrameBytes: Int = DEFAULT_FRAME_BYTES,
    policy: NetworkPolicy = NetworkPolicy(),
    dispatcher: MessageDispatcher<C, I, R>,
): MessageEndpoint<C, I, O, R> = MessageEndpoint(this, dispatcher, maxFrameBytes, policy)
