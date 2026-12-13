package sample

import neton.io.bytes.Buffer
import neton.io.codec.Decoder
import neton.io.codec.Encoder

/** Big-endian u16 length followed by 1..4096 UTF-8 bytes. */
object DemoCodec : Decoder<String>, Encoder<String> {
    override fun decode(buf: Buffer): String? {
        if (buf.readableBytes < 2) return null
        val size = buf.getUnsignedShort(0)
        require(size in 1..4096)
        if (buf.readableBytes < 2 + size) return null
        buf.skip(2)
        return buf.readBytes(size).decodeToString(throwOnInvalidSequence = true)
    }

    override fun encode(item: String, out: Buffer) {
        val bytes = item.encodeToByteArray()
        require(bytes.size in 1..4096)
        out.writeShort(bytes.size)
        out.writeBytes(bytes)
    }
}
