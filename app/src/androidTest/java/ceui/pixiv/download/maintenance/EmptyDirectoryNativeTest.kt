package ceui.pixiv.download.maintenance

import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class EmptyDirectoryNativeTest {
    @Test fun lateArrivalAndSymlinksCannotBeUnlinked() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, UUID.randomUUID().toString())
        val dir = File(root, "作者")
        assertTrue(dir.mkdirs())
        val stat = Os.lstat(dir.path)
        fun remove(file: File) = EmptyDirectoryNative.remove(file.path.toByteArray(), stat.st_dev, stat.st_ino)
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
        Os.unlink(link.path)
        assertFalse(EmptyDirectoryNative.remove(dir.path.toByteArray(), stat.st_dev, stat.st_ino + 1))
        assertTrue(remove(dir))
        assertTrue(root.delete())
    }
}
