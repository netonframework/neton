@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package neton.core.config

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.get
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.O_RDONLY
import platform.posix.close
import platform.posix.open
import platform.posix.read
import platform.windows.FreeEnvironmentStringsW
import platform.windows.GetEnvironmentStringsW

actual fun readConfigFile(path: String): String? {
    val fd = open(path, O_RDONLY)
    if (fd < 0) return null
    return try {
        val chunks = mutableListOf<ByteArray>()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = buf.usePinned { pinned ->
                read(fd, pinned.addressOf(0), 8192u)
            }
            if (n <= 0) break
            chunks.add(buf.copyOf(n.toInt()))
            total += n.toInt()
        }
        ByteArray(total).let { out ->
            var off = 0
            for (chunk in chunks) {
                chunk.copyInto(out, off)
                off += chunk.size
            }
            out.decodeToString()
        }
    } finally {
        close(fd)
    }
}

actual fun getEnvMap(): Map<String, String> {
    val block = GetEnvironmentStringsW() ?: return emptyMap()
    return try {
        buildMap {
            var index = 0
            while (block[index].toInt() != 0) {
                val entry = buildString {
                    while (block[index].toInt() != 0) {
                        append(block[index++].toInt().toChar())
                    }
                }
                index++
                val separator = entry.indexOf('=')
                // Windows also exposes per-drive working directories as entries starting with '='.
                if (separator > 0) put(entry.substring(0, separator), entry.substring(separator + 1))
            }
        }
    } finally {
        FreeEnvironmentStringsW(block)
    }
}

actual fun getProcessId(): Int = platform.posix._getpid()

actual fun getEnv(key: String): String? {
    val ptr = platform.posix.getenv(key) ?: return null
    return ptr.toKString()
}
