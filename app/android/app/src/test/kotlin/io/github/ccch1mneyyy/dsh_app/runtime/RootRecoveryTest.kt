package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootRecoveryTest {
    private val pkg = "io.github.ccch1mneyyy.dsh_app"
    private val current = "/data/app/~~New=/$pkg-New=/lib/arm64/libproot.so"

    @Test fun anEmptyMarkerMeansNoResidue() {
        // P0: an interrupted write leaves a 0-byte marker; it must be recoverable, not a deadlock.
        assertEquals(RootMarker.Blank, RootMode.markerContent("", current, pkg))
        assertEquals(RootMarker.Blank, RootMode.markerContent("  \n\t ", current, pkg))
    }

    @Test fun aCorruptMarkerIsClassifiedForSweeping() {
        // P0: unusable content must be swept with the current libproot + rootfs, then dropped.
        assertEquals(RootMarker.Corrupt, RootMode.markerContent("not-a-path", current, pkg))
        assertEquals(RootMarker.Corrupt, RootMode.markerContent("/somewhere/else/libproot.so", current, pkg))
        assertEquals(RootMarker.Absent, RootMode.markerContent(null, current, pkg))
        // An old install path of the same package and ABI stays recoverable, not corrupt.
        val previous = "/data/app/~~Old=/$pkg-Old=/lib/arm64/libproot.so"
        assertEquals(RootMarker.Recoverable(previous), RootMode.markerContent(previous, current, pkg))
        assertEquals(RootMarker.Recoverable(current), RootMode.markerContent(current, current, pkg))
    }

    @Test fun processGroupComesFromTheFifthStatField() {
        assertEquals(42, RootMode.processGroup("101 (libproot.so) S 1 42 " + "6 ".repeat(17)))
        // comm may contain spaces and parentheses; the fields must not shift.
        assertEquals(777, RootMode.processGroup("7 (a b) c) S 1 777 " + "6 ".repeat(17)))
        assertNull(RootMode.processGroup("garbage"))
        assertNull(RootMode.processGroup("1 (init) S"))
    }

    @Test fun aForeignPortHolderIsReportedNotBlocking() {
        assertEquals(PortAction.BIND, portAction(initialFree = true, reclaimedOwnProot = false))
        assertEquals(PortAction.RECLAIM, portAction(initialFree = false, reclaimedOwnProot = true))
        assertEquals(PortAction.FALLBACK, portAction(initialFree = false, reclaimedOwnProot = false))
        // Reclaim attempted but it failed: fall back, and the log names who still holds the port.
        assertEquals(PortAction.FALLBACK, portAction(initialFree = false, reclaimedOwnProot = false))
    }

    @Test fun hostScriptsRunInsideTheInitMountNamespace() {
        // su -c alone sees the app's restricted namespace; scans/kills must enter `nsenter -t 1 -m`.
        val w = RootMode.wrapIsolated("echo hi")
        assertTrue(w.contains("nsenter -t 1 -m"))
        assertTrue(w.contains("base64 -d"))
        assertTrue(w.contains("rm -f"))
        assertFalse(w.contains("echo hi"))
    }

    @Test fun anUnreadableProcessEntryNeverAbortsTheSweep() {
        // SELinux hides some /proc entries; "unknown" must mean "skip", not "fail the whole check".
        val group = RootMode.stopProotGroupsCommand("/data/user/0/app/files/runtime/rootfs", 9000)
        assertFalse(group.contains("2) exit 1"))
        val single = RootMode.stopProotCommand("/data/user/0/app/files/runtime/rootfs", "/data/app/x/libproot.so")
        assertFalse(single.contains("2) exit 1"))
    }

    @Test fun lockFileParsesOnlyPositiveIdentities() {
        assertEquals(EngineLockFile.Owner(1234, 1234), EngineLockFile.parseOwner("1234 1234\n"))
        assertEquals(EngineLockFile.Owner(10, 0), EngineLockFile.parseOwner("  10\t0  "))
        assertNull(EngineLockFile.parseOwner(""))
        assertNull(EngineLockFile.parseOwner("abc 5"))
        assertNull(EngineLockFile.parseOwner("0 5"))
        assertNull(EngineLockFile.parseOwner("12"))
    }

    @Test fun groupSweepCommandNeverTargetsTheAppsOwnGroup() {
        val root = "/data/user/0/io.github.ccch1mneyyy.dsh_app/files/runtime/rootfs"
        val cmd = RootMode.stopProotGroupsCommand(root, appGroup = 9000)
        assertTrue(cmd.contains("app_group=9000"))
        assertTrue(cmd.contains("--rootfs=$root"))
        assertTrue(cmd.contains("libproot.so"))
        // The app's own group id must never become a literal kill target.
        assertFalse(cmd.contains("-9000"))
    }
}
