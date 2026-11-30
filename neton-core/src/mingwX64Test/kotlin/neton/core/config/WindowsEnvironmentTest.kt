@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package neton.core.config

import kotlinx.cinterop.memScoped
import kotlinx.cinterop.wcstr
import platform.windows.SetEnvironmentVariableW
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WindowsEnvironmentTest {
    @Test fun unicodeEnvironmentValuesOverrideAnExistingConfigKey() = memScoped {
        val key = "NETON_WINDOWSTEST__SECRETKEY".wcstr.ptr
        val value = "test-\u4fdd\u7559-\uD83D\uDE42=with=equals"
        assertTrue(SetEnvironmentVariableW(key, value.wcstr.ptr) != 0)
        try {
            val env = getEnvMap()
            assertEquals(value, env["NETON_WINDOWSTEST__SECRETKEY"])
            val config = ConfigOverrides.applyModuleOverrides(
                "windowstest", mutableMapOf("secretKey" to "placeholder"), env, emptyArray(),
            )
            assertEquals(value, config["secretKey"])
            assertTrue(env.keys.none { it.isEmpty() || it.startsWith('=') })
        } finally {
            assertNotEquals(0, SetEnvironmentVariableW(key, null))
        }
    }
}
