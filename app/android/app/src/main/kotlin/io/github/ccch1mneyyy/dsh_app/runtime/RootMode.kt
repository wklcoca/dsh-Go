package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * EXPERIMENTAL "real root" launch mode.
 *
 * When a working `su` exists (KernelSU / Magisk), [DshProcess] can launch the bundled
 * proot *through* su so proot itself runs as uid 0. Then proot's `-b host:guest` binds
 * can reach root-only paths (e.g. /data) that the app uid cannot read.
 *
 * Because proot is then root-owned, the app (an unprivileged uid) can no longer signal
 * it with [android.system.Os.kill]; process cleanup goes through `su -c kill`. That is
 * only ever done for identities the App can verify belong to *this* rootfs (see
 * [DshProcess]): the preview and release packages use different rootfs paths, so a root
 * engine for one build is never touched by the other. This mode is opt-in by availability
 * and must be verified on a rooted device. Default behaviour when su is absent is unchanged.
 */
object RootMode {
    private val CANDIDATES = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/debug_ramdisk/su",
    )

    fun suPath(): String? = CANDIDATES.firstOrNull { path ->
        val f = File(path)
        f.isFile && f.canExecute()
    }

    fun available(): Boolean = suPath() != null

    /**
     * Ask su to prove it grants root now (`id -u` == 0). On KernelSU/Magisk the first
     * call shows the grant prompt (user has up to 20s); a denial returns false so the
     * caller falls back to the normal unprivileged launch instead of failing.
     */
    fun granted(): Boolean = runSu("[ \"$(id -u)\" = 0 ]", 20)

    private fun runSu(command: String, seconds: Long = 10): Boolean {
        val su = suPath() ?: return false
        return try {
            val p = ProcessBuilder(su, "-c", command)
                .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
                .redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start()
            try {
                p.waitFor(seconds, TimeUnit.SECONDS) && p.exitValue() == 0
            } finally {
                if (p.isAlive) p.destroyForcibly()
            }
        } catch (_: Exception) { false }
    }

    fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** `KEY=VALUE ... exec argv...` for `su -c`, so su's env reset does not lose ours. */
    fun commandWithEnv(argv: List<String>, env: Map<String, String>): String {
        val validName = Regex("[A-Za-z_][A-Za-z0-9_]*")
        require(env.keys.all(validName::matches)) { "invalid environment variable name for root launcher" }
        // Quote values only: a quoted name does not form a shell assignment.
        val assigns = env.entries.joinToString(" ") { (k, v) -> "$k=${quote(v)}" }
        val cmd = argv.joinToString(" ") { quote(it) }
        return if (assigns.isEmpty()) "exec $cmd" else "export $assigns; exec $cmd"
    }

    /** A reinstall can change Android's randomized install directory while PRoot still uses the old executable. */
    internal fun recoveryExecutable(recorded: String, current: String, packageName: String): String? {
        if (recorded == current) return current
        val packageDir = Regex.escape(packageName) + "-[A-Za-z0-9_=-]+"
        val path = Regex("/data/app/(?:~~[A-Za-z0-9_=-]+/)?$packageDir/lib/([A-Za-z0-9_]+)/libproot\\.so")
        val previousAbi = path.matchEntire(recorded)?.groupValues?.get(1) ?: return null
        val currentAbi = path.matchEntire(current)?.groupValues?.get(1) ?: return null
        return recorded.takeIf { previousAbi == currentAbi }
    }

    /** Stop only this package's PRoot. A failed scan/signal leaves recovery pending. */
    fun stopProot(rootfs: File, executable: String): Boolean =
        runSu(stopProotCommand(rootfs.canonicalPath, executable))

    internal fun stopProotCommand(root: String, executable: String, procRoot: String = "/proc"): String = """
        [ "${'$'}(id -u)" = 0 ] || exit 1
        proc_root=${quote(procRoot)}
        [ -r "${'$'}proc_root/1/stat" ] && [ -r "${'$'}proc_root" ] && [ -x "${'$'}proc_root" ] || exit 1
        expected=${quote("--rootfs=$root")}
        executable=${quote(executable)}
        owned() {
            target=${'$'}(readlink "${'$'}1/exe") || {
                IFS= read -r comm < "${'$'}1/comm" || return 1
                [ "${'$'}comm" = libproot.so ] && return 2
                return 1
            }
            case "${'$'}target" in
                "${'$'}executable"|"${'$'}executable (deleted)") ;;
                *) return 1 ;;
            esac
            uid=''
            while read -r key value remainder; do
                if [ "${'$'}key" = Uid: ]; then
                    uid=${'$'}value
                    break
                fi
            done < "${'$'}1/status" || return 2
            case "${'$'}uid" in 0) ;; ''|*[!0-9]*) return 2 ;; *) return 1 ;; esac
            selected_root=''
            reached_guest=0
            while IFS= read -r -d '' arg; do
                if [ "${'$'}arg" = /usr/bin/env ]; then
                    reached_guest=1
                    break
                fi
                case "${'$'}arg" in
                    --rootfs=*)
                        [ -z "${'$'}selected_root" ] || return 2
                        selected_root=${'$'}arg ;;
                esac
            done < "${'$'}1/cmdline"
            [ "${'$'}reached_guest" = 1 ] && [ -n "${'$'}selected_root" ] || return 2
            [ "${'$'}selected_root" = "${'$'}expected" ]
        }
        start_time() {
            IFS= read -r stat < "${'$'}1/stat" || return 1
            set -- ${'$'}{stat##*) }
            [ "${'$'}#" -ge 20 ] || return 1
            printf '%s' "${'$'}{20}"
        }
        for pass in quit check; do
            for proc in "${'$'}proc_root"/[0-9]*; do
                owned "${'$'}proc"
                case "${'$'}?" in 1) continue ;; 2) exit 1 ;; esac
                [ "${'$'}pass" = quit ] || exit 1
                started=${'$'}(start_time "${'$'}proc") || exit 1
                owned "${'$'}proc" && [ "${'$'}(start_time "${'$'}proc")" = "${'$'}started" ] || exit 1
                kill -QUIT "${'$'}{proc##*/}" || exit 1
            done
            [ "${'$'}pass" = check ] || sleep 1
        done
    """.trimIndent()

    /** Give the guest-writable trees back after the root engine has stopped. */
    fun reclaim(rootfs: File): Boolean = runSu(reclaimCommand(rootfs, android.os.Process.myUid()))

    internal fun reclaimCommand(rootfs: File, uid: Int): String {
        val root = quote(rootfs.absolutePath)
        val targets = listOf("root", "tmp", "var/lib/dsh-app").joinToString(" ") { quote(File(rootfs, it).absolutePath) }
        return "[ ! -L $root ] && [ ! -L $root/var ] && [ ! -L $root/var/lib ] || exit 1; " +
            "for path in $targets; do if [ -e \"\$path\" ] || [ -L \"\$path\" ]; then " +
            "chown -hR $uid:$uid \"\$path\" || exit 1; fi; done"
    }

    /** Reclaim only the exact engine payload and its parent directories before an in-place upgrade.
     * Never traverse a symlinked parent (which could lead outside this rootfs). */
    fun reclaimEngine(rootfs: File): Boolean = runSu(engineReclaimCommand(rootfs, android.os.Process.myUid()))

    internal fun engineReclaimCommand(rootfs: File, uid: Int): String {
        val paths = ENGINE_PATHS.map { File(rootfs, it) }
        val parents = linkedSetOf<File>()
        for (path in paths) {
            var parent = path.parentFile
            while (parent != null) {
                parents.add(parent)
                if (parent == rootfs) break
                parent = parent.parentFile
            }
        }
        val checks = parents.joinToString("; ") { "[ ! -L ${quote(it.absolutePath)} ] || exit 1" }
        val reclaimParents = parents.joinToString("; ") {
            val path = quote(it.absolutePath)
            "if [ -e $path ]; then chown -h $uid:$uid $path || exit 1; fi"
        }
        val reclaimPayload = paths.joinToString("; ") {
            val path = quote(it.absolutePath)
            "if [ -e $path ] || [ -L $path ]; then chown -hR $uid:$uid $path || exit 1; fi"
        }
        return "$checks; $reclaimParents; $reclaimPayload"
    }
}
