package ceui.pixiv.download.maintenance

import android.provider.DocumentsContract as Docs
import android.view.accessibility.AccessibilityNodeInfo
import ceui.pixiv.ui.settings.DownloadPathSettingsFragment
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.view.View
import android.view.ViewGroup
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.pixiv.ui.navigation.TemplateRoute
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class EmptyDirectoryNativeTest {
    @Test fun downloadPathCleanupOpensTreePickerAndAllowsCancellation() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val intent = Intent(inst.targetContext, TemplateActivity::class.java)
            .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.DOWNLOAD_PATH_SETTINGS.key)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = inst.startActivitySync(intent)
        val monitor = inst.addMonitor(IntentFilter(Intent.ACTION_OPEN_DOCUMENT_TREE),
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
        try {
            inst.waitForIdleSync()
            inst.runOnMainSync {
                val matches = arrayListOf<View>()
                activity.window.decorView.findViewsWithText(matches,
                    activity.getString(R.string.empty_dir_info), View.FIND_VIEWS_WITH_TEXT)
                val card = matches.single().parent as ViewGroup
                assertTrue(card.getChildAt(1).performClick())
            }
            inst.waitForIdleSync()
            fun awaitText(label: String): AccessibilityNodeInfo {
                repeat(80) {
                    val match = inst.uiAutomation.rootInActiveWindow
                        ?.findAccessibilityNodeInfosByText(label)?.firstOrNull { it.text?.toString() == label }
                    if (match != null) return match
                    android.os.SystemClock.sleep(100)
                }
                error("Missing cleanup UI: $label")
            }
            val choose = activity.getString(R.string.cleanup_other)
            awaitText(choose)
            assertEquals(0, monitor.hits)

            // A displayed grant may have been revoked since the list was read.
            val uri = Docs.buildTreeDocumentUri(ArchiveRestore.LOCAL, "primary:Pictures/expired-test")
            val grant = requireNotNull(CleanupGrant.from(uri, true, true))
            val host = activity as TemplateActivity
            fun showSaved() = inst.runOnMainSync {
                val fragment = host.supportFragmentManager.fragments.filterIsInstance<DownloadPathSettingsFragment>().single()
                fragment.cleanupFlow.showCleanupGrants(listOf(grant))
            }
            showSaved()
            assertTrue(awaitText(grant.id).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            awaitText(activity.getString(R.string.empty_dir_failed))
            assertEquals(0, monitor.hits)
            showSaved()
            assertTrue(awaitText(choose).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            inst.waitForIdleSync()
            assertEquals(1, monitor.hits)
        } finally {
            inst.removeMonitor(monitor)
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test fun lateArrivalAndSymlinksCannotBeUnlinked() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, UUID.randomUUID().toString())
        val dir = File(root, "作者")
        assertTrue(dir.mkdirs())
        val anchor = root.path.toByteArray().size
        val stat = Os.lstat(dir.path)
        fun remove(file: File) = EmptyDirectoryNative.remove(file.path.toByteArray(), anchor, stat.st_dev, stat.st_ino)
        for (name in listOf(".nomedia", "new.jpg", ".hidden")) {
            val child = File(dir, name)
            child.writeText("keep")
            assertFalse(remove(dir))
            assertEquals("keep", child.readText())
            assertTrue(child.delete())
        }
        val link = File(root, "link")
        Os.symlink(dir.path, link.path)
        assertFalse(remove(link))
        assertTrue(link.delete())
        assertFalse(EmptyDirectoryNative.remove(dir.path.toByteArray(), anchor, stat.st_dev, stat.st_ino + 1))
        assertTrue(remove(dir))
        assertTrue(root.delete())
    }
}
