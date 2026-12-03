package io.github.ccch1mneyyy.dsh_app.rootexec

import io.github.ccch1mneyyy.dsh_app.phone.PhoneGuest
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class RootExecGuestTest {
    private val base = Files.createTempDirectory("root-exec-guest").toFile()

    @After fun cleanup() {
        base.deleteRecursively()
    }

    @Test fun clientScriptPassesNodeSyntaxCheck() {
        assumeTrue("node is required for the guest client syntax check", nodeAvailable())
        val script = File(base, "dsh-root.cjs")
        script.writeText(RootExecGuest.CLIENT_JS)
        val process = ProcessBuilder("node", "--check", script.path)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertTrue("node --check failed:\n$output", process.waitFor(30, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
    }

    @Test fun clientScriptReadsTheEndpointFromBridgeJsonAndSupportsTheFlags() {
        val js = RootExecGuest.CLIENT_JS
        assertTrue(js.startsWith("#!/usr/bin/env node"))
        assertTrue(js.contains("'/var/lib/dsh-app/root/bridge.json'"))
        assertTrue(js.contains("--timeout-ms"))
        assertTrue(js.contains("--background"))
        assertTrue(js.contains("'root_exec'"))
        assertTrue(js.contains("token"))
        assertTrue(js.contains("cfg.abstract"))
        assertTrue(js.contains("cfg.tcpPort"))
    }

    @Test fun writesTheClientAsAnExecutableScript() {
        val rootfs = File(base, "rootfs").apply { mkdirs() }
        File(rootfs, "usr/local/bin").mkdirs()
        RootExecGuest.writeClient(rootfs)
        val client = File(rootfs, "usr/local/bin/dsh-root")
        assertTrue(client.isFile)
        assertEquals(RootExecGuest.CLIENT_JS, client.readText())
        assertTrue(client.canExecute())
    }

    @Test fun writesAndClearsTheOwnerOnlyBridgeConfig() {
        val rootfs = File(base, "rootfs").apply { mkdirs() }
        val endpoint = PhoneGuest.Endpoint("dsh-app.root.test", 41000, "secret-token")
        RootExecGuest.writeConfig(rootfs, endpoint)
        val config = File(rootfs, "var/lib/dsh-app/root/bridge.json")
        assertTrue(config.isFile)
        val text = config.readText()
        assertTrue(text.contains("\"token\":\"secret-token\""))
        assertTrue(text.contains("\"abstract\":\"dsh-app.root.test\""))
        assertTrue(text.contains("\"tcpPort\":41000"))
        RootExecGuest.clearConfig(rootfs)
        assertTrue(!config.exists())
    }

    private fun nodeAvailable(): Boolean = try {
        val probe = ProcessBuilder("node", "--version").redirectErrorStream(true).start()
        probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0
    } catch (_: Exception) {
        false
    }
}
