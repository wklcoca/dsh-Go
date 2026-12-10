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

    // Every su child goes through the reviewed Java launcher in DshProcess.kt; this object
    // only composes the fixed command text.
    private fun runSu(command: String, seconds: Long = 10): Boolean = runSuCommand(command, seconds)

    /**
     * Runs a fixed script in the host mount namespace. On this device `su -c` sees only the app's
     * restricted namespace (no real /proc, no /data), so process scans, kills and chown fail there
     * unless the script is entered through `nsenter -t 1 -m`. The script travels base64-encoded to
     * avoid nested-shell quoting, in a root-only temp file that is always removed.
     */
    private fun isolated(script: String, seconds: Long = 15): Boolean = runSu(wrapIsolated(script), seconds)

    private fun captureIsolated(script: String, seconds: Long = 10): String? = runSuCapture(wrapIsolated(script), seconds)

    internal fun wrapIsolated(script: String): String {
        val encoded = java.util.Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_8))
        val path = "/data/local/tmp/.dsh-root-" + System.nanoTime() + ".sh"
        return "f=" + quote(path) + "; " +
            "b64='base64 -d'; command -v base64 >/dev/null 2>&1 || b64='toybox base64 -d'; " +
            "printf '%s' " + quote(encoded) + " | ${'$'}b64 > \"${'$'}f\" || exit 90; " +
            "chmod 700 \"${'$'}f\" 2>/dev/null; " +
            "if command -v nsenter >/dev/null 2>&1; then PATH=/system/bin:/system/xbin nsenter -t 1 -m -- /system/bin/sh \"${'$'}f\"; rc=${'$'}?; " +
            "else PATH=/system/bin:/system/xbin /system/bin/sh \"${'$'}f\"; rc=${'$'}?; fi; " +
            "rm -f \"${'$'}f\"; exit ${'$'}rc"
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
        isolated(stopProotCommand(rootfs.canonicalPath, executable))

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
                case "${'$'}?" in 1) continue ;; 2) continue ;; esac
                [ "${'$'}pass" = quit ] || exit 1
                started=${'$'}(start_time "${'$'}proc") || exit 1
                owned "${'$'}proc" && [ "${'$'}(start_time "${'$'}proc")" = "${'$'}started" ] || exit 1
                kill -QUIT "${'$'}{proc##*/}" || exit 1
            done
            [ "${'$'}pass" = check ] || sleep 1
        done
    """.trimIndent()

    /** Give the guest-writable trees back after the root engine has stopped. */
    fun reclaim(rootfs: File): Boolean = isolated(reclaimCommand(rootfs, android.os.Process.myUid()))

    internal fun reclaimCommand(rootfs: File, uid: Int): String {
        val root = quote(rootfs.absolutePath)
        val targets = listOf("root", "tmp", "var/lib/dsh-app").joinToString(" ") { quote(File(rootfs, it).absolutePath) }
        return "[ ! -L $root ] && [ ! -L $root/var ] && [ ! -L $root/var/lib ] || exit 1; " +
            "for path in $targets; do if [ -e \"\$path\" ] || [ -L \"\$path\" ]; then " +
            "chown -hR $uid:$uid \"\$path\" || exit 1; fi; done"
    }

    /** Reclaim only the exact engine payload and its parent directories before an in-place upgrade.
     * Never traverse a symlinked parent (which could lead outside this rootfs). */
    fun reclaimEngine(rootfs: File): Boolean = isolated(engineReclaimCommand(rootfs, android.os.Process.myUid()))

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

    /** How the `.root-dirty` marker's content maps to recovery, without touching the filesystem. */
    internal fun markerContent(content: String?, currentExecutable: String, packageName: String): RootMarker {
        if (content == null) return RootMarker.Absent
        // An interrupted write leaves an empty marker: there is no identity to clean, so treat it
        // as "no residue" instead of a permanent refusal (the P0 deadlock).
        if (content.isBlank()) return RootMarker.Blank
        val executable = recoveryExecutable(content, currentExecutable, packageName) ?: return RootMarker.Corrupt
        return RootMarker.Recoverable(executable)
    }

    /** Process group id (field 5) from `/proc/PID/stat`; the comm can contain spaces and parentheses. */
    internal fun processGroup(stat: String): Int? {
        val fields = stat.substringAfterLast(") ", "").trim().split(Regex(" +"))
        return fields.getOrNull(2)?.toIntOrNull()
    }

    /** This app's own process group. A group kill must never target it. */
    internal fun appProcessGroup(): Int = runCatching {
        processGroup(File("/proc/${android.os.Process.myPid()}/stat").readText())
    }.getOrNull() ?: 0

    /**
     * Kill this rootfs's PRoot process groups through su before a new launch.
     *
     * Matches any executable named `libproot.so` whose guest command names this rootfs, so an
     * orphan left by an older install path is caught too. The whole group is killed (node and
     * relay.cjs are children of PRoot). Returns true only when a re-scan shows no owned process
     * and no ambiguity; a group equal to the app's own is never signalled.
     */
    fun stopProotGroups(rootfs: File): Boolean =
        isolated(stopProotGroupsCommand(rootfs.canonicalPath, appProcessGroup()), 15)

    internal fun stopProotGroupsCommand(root: String, appGroup: Int = 0, procRoot: String = "/proc"): String = """
        [ "${'$'}(id -u)" = 0 ] || exit 1
        proc_root=${quote(procRoot)}
        expected=${quote("--rootfs=$root")}
        app_group=$appGroup
        [ -r "${'$'}proc_root/1/stat" ] && [ -r "${'$'}proc_root" ] && [ -x "${'$'}proc_root" ] || exit 1
        ${ownedProotFunction()}
        group_of() {
            IFS= read -r stat < "${'$'}1/stat" || return 1
            set -- ${'$'}{stat##*) }
            [ "${'$'}#" -ge 3 ] || return 1
            printf '%s' "${'$'}{3}"
        }
        groups=''
        uncertain=0
        for proc in "${'$'}proc_root"/[0-9]*; do
            owned "${'$'}proc"
            case "${'$'}?" in 1) continue ;; 2) uncertain=1; continue ;; esac
            group=${'$'}(group_of "${'$'}proc") || { uncertain=1; continue; }
            [ "${'$'}app_group" -gt 0 ] && [ "${'$'}group" = "${'$'}app_group" ] && { uncertain=1; continue; }
            case " ${'$'}groups " in *" ${'$'}group "*) ;; *) groups="${'$'}groups ${'$'}group" ;; esac
        done
        for group in ${'$'}groups; do
            kill -9 "-${'$'}group" 2>/dev/null || uncertain=1
        done
        [ -z "${'$'}groups" ] || sleep 1
        for proc in "${'$'}proc_root"/[0-9]*; do
            owned "${'$'}proc"
            case "${'$'}?" in 1) continue ;; 2) continue ;; esac
            exit 1
        done
        # Unreadable entries (SELinux) are "unknown", not "left over"; never block on them.
        exit 0
    """.trimIndent()

    /** The process group of this rootfs's live PRoot, or null (none, unknown, or shared with the app). */
    fun prootGroup(rootfs: File): Int? {
        val app = appProcessGroup()
        val text = captureIsolated(prootGroupCommand(rootfs.canonicalPath, app)) ?: return null
        val group = text.trim().toIntOrNull() ?: return null
        return group.takeIf { it > 0 && it != app }
    }

    internal fun prootGroupCommand(root: String, appGroup: Int = 0, procRoot: String = "/proc"): String = """
        [ "${'$'}(id -u)" = 0 ] || exit 1
        proc_root=${quote(procRoot)}
        expected=${quote("--rootfs=$root")}
        app_group=$appGroup
        [ -r "${'$'}proc_root/1/stat" ] && [ -r "${'$'}proc_root" ] && [ -x "${'$'}proc_root" ] || exit 1
        ${ownedProotFunction()}
        for proc in "${'$'}proc_root"/[0-9]*; do
            owned "${'$'}proc"
            case "${'$'}?" in 1) continue ;; 2) exit 1 ;; esac
            IFS= read -r stat < "${'$'}proc/stat" || exit 1
            set -- ${'$'}{stat##*) }
            [ "${'$'}#" -ge 3 ] || exit 1
            group=${'$'}{3}
            [ "${'$'}app_group" -gt 0 ] && [ "${'$'}group" = "${'$'}app_group" ] && exit 1
            printf '%s' "${'$'}group"
            exit 0
        done
        exit 0
    """.trimIndent()

    /** Kill one process group through su. Never signals the app's own group. */
    fun killGroup(pgid: Int): Boolean {
        if (pgid <= 0 || pgid == appProcessGroup()) return false
        return isolated("kill -9 -$pgid 2>/dev/null", 10)
    }

    /** The `owned()` predicate shared by the group sweep and the group lookup. */
    private fun ownedProotFunction(): String = """
        owned() {
            target=${'$'}(readlink "${'$'}1/exe") || {
                IFS= read -r comm < "${'$'}1/comm" || return 1
                [ "${'$'}comm" = libproot.so ] && return 2
                return 1
            }
            case "${'$'}target" in *" (deleted)") target=${'$'}{target% (deleted)} ;; esac
            [ "${'$'}{target##*/}" = libproot.so ] || return 1
            selected_root=''
            reached_guest=0
            while IFS= read -r -d '' arg; do
                if [ "${'$'}arg" = /usr/bin/env ]; then reached_guest=1; break; fi
                case "${'$'}arg" in
                    --rootfs=*) [ -z "${'$'}selected_root" ] || return 2; selected_root=${'$'}arg ;;
                esac
            done < "${'$'}1/cmdline"
            [ "${'$'}reached_guest" = 1 ] && [ -n "${'$'}selected_root" ] || return 2
            [ "${'$'}selected_root" = "${'$'}expected" ]
        }
    """.trimIndent()

}

/**
 * What the `.root-dirty` marker's content means for recovery. [Absent] and [Blank] carry no live
 * identity; [Corrupt] means the content names no usable executable and needs a process-group sweep.
 */
internal sealed class RootMarker {
    object Absent : RootMarker()
    object Blank : RootMarker()
    data class Recoverable(val executable: String) : RootMarker()
    object Corrupt : RootMarker()
}

/** What to do when the default port is already taken. */
internal enum class PortAction { BIND, RECLAIM, FALLBACK }

/**
 * Pure port decision: bind when free; reclaim (stop this runtime's PRoot group, then retry 3080)
 * when our own engine held it; otherwise move to another free port but log who holds 3080, so the
 * shift is never silent and an unrelated program can never block the app from starting.
 */
internal fun portAction(initialFree: Boolean, reclaimedOwnProot: Boolean): PortAction = when {
    initialFree -> PortAction.BIND
    reclaimedOwnProot -> PortAction.RECLAIM
    else -> PortAction.FALLBACK
}
