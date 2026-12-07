package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class RootEngineReclaimTest {
    private val base = Files.createTempDirectory("root-reclaim").toFile()
    @After fun cleanup() { base.deleteRecursively() }

    private fun run(root: File): Pair<Int, List<String>> {
        val bin = File(base, "bin").apply { mkdirs() }
        val log = File(base, "calls")
        File(bin, "chown").apply {
            writeText("#!/bin/sh\nprintf '%s\\n' \"\$*\" >> " + RootMode.quote(log.path) + "\n")
            setExecutable(true)
        }
        val process = ProcessBuilder("sh", "-c", RootMode.engineReclaimCommand(root, 12345))
        process.environment()["PATH"] = bin.path + ":" + System.getenv("PATH")
        val child = process.start()
        return child.waitFor() to if (log.exists()) log.readLines() else emptyList()
    }

    @Test fun reclaimsExactEngineTreesButNotWholeSystemDirectories() {
        val root = File(base, "root fs'").apply { mkdirs() }
        File(root, "opt/dsh").mkdirs()
        File(root, "usr/local/bin").mkdirs()
        Files.createSymbolicLink(File(root, "usr/local/bin/node").toPath(), java.nio.file.Path.of("/missing/node"))
        val (exit, calls) = run(root)
        assertEquals(0, exit)
        assertTrue(calls.contains("-hR 12345:12345 ${root.path}/opt/dsh"))
        assertTrue(calls.contains("-hR 12345:12345 ${root.path}/usr/local/bin/node"))
        assertFalse(calls.any { it == "-hR 12345:12345 ${root.path}/opt" || it == "-hR 12345:12345 ${root.path}/usr" })
    }

    @Test fun preservesRootLaunchEnvironmentAndArgumentBoundaries() {
        val value = "a value with 'quotes'\nand a second line"
        val argument = "a literal \$name with spaces"
        val argv = listOf("sh", "-c", "printf '%s\\000' \"\$PREVIEW_VALUE\" \"\$1\"", "preview", argument)
        val command = RootMode.commandWithEnv(argv, mapOf("PREVIEW_VALUE" to value))
        val process = ProcessBuilder("sh", "-c", command).start()
        val output = process.inputStream.use { it.readBytes() }
        assertEquals(0, process.waitFor())
        assertArrayEquals("$value\u0000$argument\u0000".toByteArray(), output)
    }

    @Test fun refusesInvalidRootLaunchEnvironmentNames() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            RootMode.commandWithEnv(listOf("true"), mapOf("INVALID NAME" to "value"))
        }
        assertEquals("invalid environment variable name for root launcher", failure.message)
    }

    @Test fun recoveryUsesAnOldInstallPathOnlyForTheSamePackageAndAbi() {
        val pkg = "io.github.ccch1mneyyy.dsh_app.preview"
        val current = "/data/app/~~New=/$pkg-New=/lib/arm64/libproot.so"
        val previous = "/data/app/~~Old=/$pkg-Old=/lib/arm64/libproot.so"
        assertEquals(previous, RootMode.recoveryExecutable(previous, current, pkg))
        assertEquals(current, RootMode.recoveryExecutable(current, current, pkg))
        assertNull(RootMode.recoveryExecutable(previous.replace(".preview", ".dev"), current, pkg))
        assertNull(RootMode.recoveryExecutable(previous.replace("/arm64/", "/x86_64/"), current, pkg))
        assertNull(RootMode.recoveryExecutable(previous.replace("/lib/", "/../lib/"), current, pkg))
        assertNull(RootMode.recoveryExecutable("", current, pkg))
    }

    @Test fun signalsOnlyTheRootProcessForThisExactPackageAndRootfs() {
        val proc = File(base, "proc").apply { mkdirs() }
        val rootfs = "/data/user/0/io.github.ccch1mneyyy.dsh_app.preview/files/runtime/rootfs"
        val executable = "/data/app/preview/lib/arm64/libproot.so"
        val log = File(base, "signals")
        fun process(pid: Int, procExe: String, argv: List<String>, uid: Int = 0) {
            val dir = File(proc, pid.toString()).apply { mkdirs() }
            Files.createSymbolicLink(File(dir, "exe").toPath(), java.nio.file.Path.of(procExe))
            File(dir, "status").writeText("Uid:\t$uid\t$uid\t$uid\t$uid\n")
            File(dir, "stat").writeText("$pid (libproot.so) S ${List(19) { "42" }.joinToString(" ")}\n")
            File(dir, "cmdline").writeText((listOf(procExe) + argv).joinToString("\u0000", postfix = "\u0000"))
        }
        File(proc, "1").mkdirs()
        File(proc, "1/stat").writeText("1 (init)\n")
        process(101, executable, listOf("--rootfs=$rootfs", "/usr/bin/env"))
        process(102, executable, listOf("--rootfs=$rootfs-other", "/usr/bin/env"))
        process(103, "/data/app/stable/lib/arm64/libproot.so", listOf("--rootfs=$rootfs", "/usr/bin/env"))
        process(104, executable, listOf("--rootfs=$rootfs", "/usr/bin/env"), uid = 12345)
        process(105, executable, listOf("--rootfs=$rootfs-other", "/usr/bin/env", "--rootfs=$rootfs"))
        val script = """
            id() { printf '0\n'; }
            sleep() { :; }
            kill() {
                [ "${'$'}1" = -QUIT ] && [ "${'$'}2" = 101 ] || exit 99
                printf '%s\n' "${'$'}2" >> ${RootMode.quote(log.path)}
                unlink ${RootMode.quote(File(proc, "101/exe").path)}
            }
        """.trimIndent() + "\n" + RootMode.stopProotCommand(rootfs, executable, proc.path)
        val child = ProcessBuilder("bash", "-c", script).inheritIO().start()
        assertEquals(0, child.waitFor())
        assertEquals(listOf("101"), log.readLines())

        // A successful kill command is not proof that the process stopped.
        process(100, executable, listOf("--rootfs=$rootfs", "/usr/bin/env"))
        val stillRunning = """
            id() { printf '0\n'; }
            sleep() { :; }
            kill() {
                [ "${'$'}1" = -QUIT ] && [ "${'$'}2" = 100 ] || exit 99
                printf '%s\n' "${'$'}2" >> ${RootMode.quote(log.path)}
            }
        """.trimIndent() + "\n" + RootMode.stopProotCommand(rootfs, executable, proc.path)
        assertEquals(1, ProcessBuilder("bash", "-c", stillRunning).start().waitFor())
        assertEquals(listOf("101", "100"), log.readLines())

        assertTrue(File(proc, "100/exe").delete())
        process(106, executable, listOf("--rootfs=$rootfs", "--rootfs=$rootfs-other", "/usr/bin/env"))
        val ambiguous = ProcessBuilder("bash", "-c", script).start()
        // An ambiguous entry is skipped (SELinux may hide it), never turned into a fatal stop.
        assertEquals(0, ambiguous.waitFor())
        assertEquals(listOf("101", "100"), log.readLines())
    }

    @Test fun refusesSymlinkedParentsBeforeAnyChown() {
        val root = File(base, "rootfs").apply { mkdirs() }
        val outside = File(base, "outside").apply { mkdirs() }
        Files.createSymbolicLink(File(root, "opt").toPath(), outside.toPath())
        val (exit, calls) = run(root)
        assertNotEquals(0, exit)
        assertTrue(calls.isEmpty())
    }
}
