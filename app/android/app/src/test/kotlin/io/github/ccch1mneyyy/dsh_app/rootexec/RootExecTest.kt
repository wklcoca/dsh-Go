package io.github.ccch1mneyyy.dsh_app.rootexec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootExecTest {
    @Test fun refusesMissingOrBlankCommand() {
        assertNull(RootExec.parse(emptyMap()))
        assertNull(RootExec.parse(mapOf("cmd" to "")))
        assertNull(RootExec.parse(mapOf("cmd" to "   \n\t ")))
        assertNull(RootExec.parse(mapOf("cmd" to 42)))
    }

    @Test fun trimsTheCommandAndKeepsItVerbatim() {
        assertEquals("id -u && whoami", RootExec.parse(mapOf("cmd" to "  id -u && whoami  "))?.cmd)
    }

    @Test fun defaultsToTwoMinutesWithoutATimeout() {
        assertEquals(120_000L, RootExec.parse(mapOf("cmd" to "true"))?.timeoutMs)
        assertEquals(120_000L, RootExec.parse(mapOf("cmd" to "true", "timeout_ms" to "nope"))?.timeoutMs)
    }

    @Test fun clampsTheTimeoutToTheSupportedBounds() {
        // 1s floor keeps a runaway su child from hanging the bridge forever.
        assertEquals(1_000L, RootExec.parse(mapOf("cmd" to "true", "timeout_ms" to 1))?.timeoutMs)
        assertEquals(1_000L, RootExec.parse(mapOf("cmd" to "true", "timeout_ms" to -5))?.timeoutMs)
        // 10min ceiling bounds one call; the CLI also defaults to 120s.
        assertEquals(600_000L, RootExec.parse(mapOf("cmd" to "true", "timeout_ms" to 10_000_000))?.timeoutMs)
        assertEquals(600_000L, RootExec.parse(mapOf("cmd" to "true", "timeout_ms" to 600_000))?.timeoutMs)
        assertEquals(30_000L, RootExec.parse(mapOf("cmd" to "true", "timeout_ms" to 30_000))?.timeoutMs)
    }

    @Test fun backgroundRequiresARealBoolean() {
        assertTrue(RootExec.parse(mapOf("cmd" to "true", "background" to true))?.background == true)
        assertFalse(RootExec.parse(mapOf("cmd" to "true", "background" to "true"))?.background == true)
        assertFalse(RootExec.parse(mapOf("cmd" to "true"))?.background == true)
    }

    @Test fun toolSchemaRequiresCmd() {
        @Suppress("UNCHECKED_CAST")
        val schema = RootExec.tool["inputSchema"] as Map<String, Any?>
        assertEquals(listOf("cmd"), schema["required"])
        assertEquals("root_exec", RootExec.tool["name"])
    }
}
