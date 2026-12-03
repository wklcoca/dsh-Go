package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock

/**
 * One exclusive `$filesDir/runtime/.engine.lock` per runtime, so two launches never share the same
 * rootfs and `$DSH_HOME`. Android's Java API exposes no flock(2); [FileChannel.tryLock] is the
 * closest safe equivalent — an exclusive advisory lock the OS releases when the owning process
 * exits, so a crashed app never leaves the lock held.
 *
 * The file holds `"<pid> <pgid>\n"` for the engine this launch started. A launch that cannot take
 * the lock reads that identity and refuses to start a second engine; a stale identity is
 * overwritten once the lock is ours.
 */
internal class EngineInstanceLock(private val file: File) {
    private var holder: RandomAccessFile? = null
    private var channel: FileChannel? = null
    private var lock: FileLock? = null

    sealed class Result {
        object Acquired : Result()
        data class Busy(val owner: EngineLockFile.Owner?) : Result()
    }

    /** Try to take the lock without waiting. */
    fun acquire(): Result {
        file.parentFile?.mkdirs()
        val raf = RandomAccessFile(file, "rw")
        val acquired = try {
            raf.channel.tryLock()
        } catch (_: Exception) {
            null
        }
        if (acquired == null) {
            val owner = EngineLockFile.parseOwner(runCatching { file.readText() }.getOrNull())
            runCatching { raf.close() }
            return Result.Busy(owner)
        }
        holder = raf
        channel = raf.channel
        lock = acquired
        return Result.Acquired
    }

    /** Record the started engine's pid and process group, flushed to disk before launch continues. */
    fun record(pid: Int, pgid: Int) {
        val raf = holder ?: return
        raf.setLength(0)
        raf.seek(0)
        raf.write("$pid $pgid\n".toByteArray(Charsets.UTF_8))
        raf.fd.sync()
    }

    /** Idempotent. The OS also drops the lock when this process dies. */
    fun release() {
        runCatching { lock?.release() }
        runCatching { channel?.close() }
        runCatching { holder?.close() }
        lock = null
        channel = null
        holder = null
    }
}

/** Pure parsing of the lock file, kept free of Android types so it can be unit tested. */
internal object EngineLockFile {
    data class Owner(val pid: Int, val pgid: Int)

    fun parseOwner(text: String?): Owner? {
        val parts = text?.trim()?.split(Regex("\\s+")) ?: return null
        if (parts.size < 2) return null
        val pid = parts[0].toIntOrNull() ?: return null
        val pgid = parts[1].toIntOrNull() ?: return null
        if (pid <= 0 || pgid < 0) return null
        return Owner(pid, pgid)
    }

    fun alive(pid: Int): Boolean = pid > 0 && File("/proc/$pid").exists()
}
